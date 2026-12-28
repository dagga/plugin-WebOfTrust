/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */

/*
 * Is loaded into the JVM by LD_PRELOAD. Observes what it does with the files below $FILELOG_DIR, so the
 * crash tests need no changes of the database engine, and test exactly what reaches the operating system.
 *
 * - If $FILELOG is set, every change is appended to this file. The power failure test uses it.
 * - After "FULL n" was written to the control file, writing fails like on a full disk as soon as
 *   n more bytes were written. "FREE" ends this. "FULLSYNC n" is the same, but afterwards also fsync() fails.
 *
 * The control file is $FILELOG_DIR/control. Everything else which is written to it is put into
 * the log as a mark.
 *
 * Record = type (1 byte), file (8), position (8), length (4), data. In the byte order of the CPU.
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/uio.h>
#include <unistd.h>

#define MAX_FD 4096

enum { NONE, OBSERVED, DIRECTORY, CONTROL };

static pthread_mutex_t mutex = PTHREAD_MUTEX_INITIALIZER;
static char kinds[MAX_FD];
static int64_t inodes[MAX_FD];
static int log_fd = -1;
static const char *directory;
static int64_t budget = -1; /* -1 = the disk is not full */
static int sync_fails = 0;

#define REAL(name) ((__typeof__(&name))real(#name))

static void *real(const char *name) {
	void *result = dlsym(RTLD_NEXT, name);
	if(!result)
		abort();
	return result;
}

static void write_fully(int fd, const void *data, size_t length) {
	const char *p = data;
	while(length > 0) {
		ssize_t written = REAL(write)(fd, p, length);
		if(written <= 0) {
			perror("filelog: Cannot write the log");
			abort();
		}
		p += written;
		length -= written;
	}
}

__attribute__((constructor)) static void initialize(void) {
	directory = getenv("FILELOG_DIR");
	const char *path = getenv("FILELOG");
	if(directory && path)
		log_fd = REAL(open)(path, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
}

static void record(char type, int64_t file, int64_t position, const void *data, uint32_t length) {
	if(log_fd < 0)
		return;
	char header[21];
	header[0] = type;
	memcpy(header + 1, &file, 8);
	memcpy(header + 9, &position, 8);
	memcpy(header + 17, &length, 4);
	write_fully(log_fd, header, sizeof(header));
	write_fully(log_fd, data, length);
}

static int is_below_directory(const char *path) {
	size_t length = directory ? strlen(directory) : 0;
	return length && !strncmp(path, directory, length) && path[length] == '/';
}

/* Must be called with the mutex. */
static void opened(int fd, const char *path) {
	if(fd < 0 || fd >= MAX_FD)
		return;
	kinds[fd] = NONE;
	if(!directory)
		return;
	if(!strcmp(path, directory)) {
		kinds[fd] = DIRECTORY;
		return;
	}
	if(!is_below_directory(path))
		return;
	const char *name = path + strlen(directory) + 1;
	struct stat status;
	if(fstat(fd, &status) || !S_ISREG(status.st_mode))
		return;
	if(!strcmp(name, "control"))
		kinds[fd] = CONTROL;
	else if(strstr(name, ".mv.db")) /* Not the db4o file: Its safety is not tested */
		kinds[fd] = OBSERVED;
	inodes[fd] = status.st_ino;
	if(kinds[fd] == OBSERVED)
		record('O', inodes[fd], 0, name, strlen(name));
}

static int kind(int fd) {
	return fd >= 0 && fd < MAX_FD ? kinds[fd] : NONE;
}

#define OPEN(name) \
int name(const char *path, int flags, ...) { \
	mode_t mode = 0; \
	if(flags & (O_CREAT | __O_TMPFILE)) { \
		va_list arguments; \
		va_start(arguments, flags); \
		mode = va_arg(arguments, mode_t); \
		va_end(arguments); \
	} \
	pthread_mutex_lock(&mutex); \
	int result = REAL(name)(path, flags, mode); \
	int error = errno; \
	opened(result, path); \
	pthread_mutex_unlock(&mutex); \
	errno = error; \
	return result; \
}
OPEN(open)
OPEN(open64)

#define OPENAT(name) \
int name(int at, const char *path, int flags, ...) { \
	mode_t mode = 0; \
	if(flags & (O_CREAT | __O_TMPFILE)) { \
		va_list arguments; \
		va_start(arguments, flags); \
		mode = va_arg(arguments, mode_t); \
		va_end(arguments); \
	} \
	pthread_mutex_lock(&mutex); \
	int result = REAL(name)(at, path, flags, mode); \
	int error = errno; \
	opened(result, path); \
	pthread_mutex_unlock(&mutex); \
	errno = error; \
	return result; \
}
OPENAT(openat)
OPENAT(openat64)

int close(int fd) {
	pthread_mutex_lock(&mutex);
	if(fd >= 0 && fd < MAX_FD)
		kinds[fd] = NONE;
	int result = REAL(close)(fd);
	pthread_mutex_unlock(&mutex);
	return result;
}

static void control(const char *data, size_t length) {
	char text[64];
	if(length >= sizeof(text))
		abort();
	memcpy(text, data, length);
	text[length] = 0;
	if(!strncmp(text, "FULLSYNC ", 9)) {
		budget = atoll(text + 9);
		sync_fails = 1;
	} else if(!strncmp(text, "FULL ", 5)) {
		budget = atoll(text + 5);
		sync_fails = 0;
	} else if(!strcmp(text, "FREE")) {
		budget = -1;
	} else
		record('M', 0, 0, data, length);
}

/* Must be called with the mutex, and only for observed files. position = -1: The current one. */
static ssize_t observed_write(int fd, const void *data, size_t length, off64_t position) {
	if(budget == 0 && length > 0) {
		errno = ENOSPC;
		return -1;
	}
	if(budget > 0 && (int64_t)length > budget)
		length = budget; /* What fits is written, and the next call fails. */
	off64_t start = position >= 0 ? position : REAL(lseek64)(fd, 0, SEEK_CUR);
	ssize_t result = position >= 0 ? REAL(pwrite64)(fd, data, length, position) : REAL(write)(fd, data, length);
	int error = errno;
	if(result > 0) {
		if(budget > 0)
			budget -= result;
		record('W', inodes[fd], start, data, result);
	}
	errno = error;
	return result;
}

ssize_t write(int fd, const void *data, size_t length) {
	int k = kind(fd);
	if(k != OBSERVED && k != CONTROL)
		return REAL(write)(fd, data, length);
	pthread_mutex_lock(&mutex);
	ssize_t result = length;
	if(k == CONTROL)
		control(data, length);
	else
		result = observed_write(fd, data, length, -1);
	pthread_mutex_unlock(&mutex);
	return result;
}

#define PWRITE(name, type) \
ssize_t name(int fd, const void *data, size_t length, type position) { \
	if(kind(fd) != OBSERVED) \
		return REAL(name)(fd, data, length, position); \
	pthread_mutex_lock(&mutex); \
	ssize_t result = observed_write(fd, data, length, position); \
	pthread_mutex_unlock(&mutex); \
	return result; \
}
PWRITE(pwrite, off_t)
PWRITE(pwrite64, off64_t)

/* Writes only the first part, the callers must handle that. */
ssize_t writev(int fd, const struct iovec *parts, int count) {
	if(kind(fd) != OBSERVED || count < 1)
		return REAL(writev)(fd, parts, count);
	return write(fd, parts[0].iov_base, parts[0].iov_len);
}

#define FTRUNCATE(name, type) \
int name(int fd, type length) { \
	pthread_mutex_lock(&mutex); \
	int result = REAL(name)(fd, length); \
	int error = errno; \
	if(!result && kind(fd) == OBSERVED) \
		record('T', inodes[fd], length, "", 0); \
	pthread_mutex_unlock(&mutex); \
	errno = error; \
	return result; \
}
FTRUNCATE(ftruncate, off_t)
FTRUNCATE(ftruncate64, off64_t)

/* Nothing is forced to the disk really: That would only make the tests slower. */
#define SYNC(name) \
int name(int fd) { \
	int k = kind(fd); \
	if(k == NONE) \
		return REAL(name)(fd); \
	int result = 0; \
	pthread_mutex_lock(&mutex); \
	if(budget == 0 && sync_fails) \
		result = -1; \
	else \
		record(k == DIRECTORY ? 'D' : 'F', inodes[fd], 0, "", 0); \
	pthread_mutex_unlock(&mutex); \
	if(result) \
		errno = EIO; \
	return result; \
}
SYNC(fsync)
SYNC(fdatasync)

int rename(const char *from, const char *to) {
	pthread_mutex_lock(&mutex);
	int result = REAL(rename)(from, to);
	int error = errno;
	if(!result && is_below_directory(from) && is_below_directory(to)) {
		char names[2 * PATH_MAX + 2];
		size_t skip = strlen(directory) + 1;
		int length = snprintf(names, sizeof(names), "%s%c%s", from + skip, 0, to + skip);
		record('R', 0, 0, names, length);
	}
	pthread_mutex_unlock(&mutex);
	errno = error;
	return result;
}

#define UNLINK(name) \
int name(const char *path) { \
	pthread_mutex_lock(&mutex); \
	int result = REAL(name)(path); \
	int error = errno; \
	if(!result && is_below_directory(path)) \
		record('U', 0, 0, path + strlen(directory) + 1, strlen(path) - strlen(directory) - 1); \
	pthread_mutex_unlock(&mutex); \
	errno = error; \
	return result; \
}
UNLINK(unlink)
UNLINK(remove)
