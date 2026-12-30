/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database.h2;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.util.concurrent.atomic.AtomicReference;

import org.h2.mvstore.MVStore;
import org.h2.store.fs.FileBase;
import org.h2.store.fs.FilePath;
import org.h2.store.fs.FilePathWrapper;

import freenet.support.Logger;

/**
 * The access of H2 to the file of the database, for file names which start with {@link #PREFIX}.
 * Unlike the default one:
 * <ul>
 * <li>It does not accept the write of a commit which is incomplete because of a power failure. H2
 * writes the pages of a commit at once, as a "chunk", and when it opens the file it only checks the
 * beginning and the end of the chunk. So this forces all but the last block to the disk before it
 * writes the last one: If the end is there everything is.</li>
 * <li>A chunk is on the disk before anything else is written. The next one may overwrite pages which
 * are only unused since the previous one. H2 waits for 45 seconds instead, and hopes that the disk
 * has everything then.</li>
 * <li>If the file was not closed, all chunks are searched to find the last one, see
 * {@link #recover(String)}.</li>
 * <li>{@link Thread#interrupt()} does not close the file, as it does for the {@link FileChannel}s of
 * Java.</li>
 * </ul>
 * Like with the default one, reading does not wait for a write or for the disk: Otherwise clients which
 * only read would be slow while trust lists are imported, as each commit waits for the disk.
 * Only public because H2 creates the objects by reflection.
 */
public class SafeFilePath extends FilePathWrapper {

	private static final String SCHEME = "weboftrust";

	static final String PREFIX = SCHEME + ":";

	/** Disks write a block of this size completely or not at all. Is also the block size of the files of H2. */
	private static final int BLOCK_SIZE = 4096;

	/** The size of the header of the file: It consists of two blocks with the same content. */
	private static final int HEADER_SIZE = 2 * BLOCK_SIZE;

	/** H2 adds this to the header when it closes the file, and removes it at the next write. */
	private static final String CLOSED_MARK = "clean:1";

	/**
	 * The only byte which is locked, far behind the end of the file. H2 wants to lock the whole file, but
	 * on Windows nothing else can read what is locked then, not even {@link SafeFile#mReader}. Locking
	 * something which does not exist is allowed. It is part of what build0023 and H2 itself lock, so
	 * they still cannot open the file at the same time.
	 */
	private static final long LOCKED_BYTE = Long.MAX_VALUE - 1;

	/** True while the current thread is executing {@link #recover(String)}, which opens the file too. */
	private static final ThreadLocal<Boolean> sIsRecovering
		= ThreadLocal.withInitial(() -> Boolean.FALSE);

	static {
		FilePath.register(new SafeFilePath());
	}

	/** Must be called before {@link #PREFIX} is used. */
	static void register() { } // The class is initialized by the call

	@Override public String getScheme() {
		return SCHEME;
	}

	@Override public final FileChannel open(String mode) throws IOException {
		final String path = getBase().toString();
		boolean hasClosedMark = hasClosedMark(path);
		if(!hasClosedMark && !sIsRecovering.get() && new File(path).length() != 0) {
			sIsRecovering.set(true);
			try {
				recover(toString());
			} finally {
				sIsRecovering.remove();
			}
			hasClosedMark = hasClosedMark(path);
		}
		final DiskFile file = openDiskFile(path, mode);
		try {
			return new SafeFile(file, new RandomAccessFile(path, "r"), hasClosedMark);
		} catch(IOException e) {
			file.close();
			throw e;
		}
	}

	/** @return True if the file was closed, and nothing was written afterwards. */
	private static boolean hasClosedMark(String path) throws IOException {
		final byte[] block = new byte[BLOCK_SIZE];
		try(RandomAccessFile file = new RandomAccessFile(path, "r")) {
			if(file.length() < HEADER_SIZE)
				return false;
			for(int i = 0; i < HEADER_SIZE; i += BLOCK_SIZE) {
				file.readFully(block);
				if(!new String(block, StandardCharsets.ISO_8859_1).contains(CLOSED_MARK))
					return false;
			}
			return true;
		} catch(FileNotFoundException e) {
			return false;
		}
	}

	/**
	 * Opens and closes a file which was not closed, because the node was killed or the power failed.
	 *
	 * By default H2 searches the last chunk by following the references from the one in the header of
	 * the file, which is not updated by each commit, and at the end of the file. If the write which was
	 * interrupted has overwritten one of these chunks, H2 would find an old one, and silently use it if
	 * its pages still exist: All later commits would be lost. The recovery mode searches the whole file.
	 */
	private static void recover(String fileName) {
		final AtomicReference<Throwable> error = new AtomicReference<Throwable>();
		final MVStore store = new MVStore.Builder().fileName(fileName).recoveryMode()
			.autoCommitDisabled()
			.backgroundExceptionHandler((thread, exception) -> error.compareAndSet(null, exception))
			.open();
		if(error.get() != null) { // The recovery mode replaces damaged pages by empty ones
			store.closeImmediately();
			throw new DatabaseException("The file of the database is damaged: " + fileName, error.get());
		}
		store.close();
	}

	/**
	 * H2 replaces the file by a smaller copy, see {@link H2Database#close()}. The copy was closed, and thus
	 * is on the disk already. Without forcing the directory, the disk could have the old file after a
	 * power failure although commits were written to the new one.
	 */
	@Override public final void moveTo(FilePath target, boolean replace) {
		final File targetFile = new File(((SafeFilePath)target).getBase().toString());
		if(targetFile.exists())
			copyPermissions(targetFile, new File(getBase().toString()));
		super.moveTo(target, replace);
		forceDirectory(targetFile.getParentFile());
	}

	/** The database contains the private keys of the user, who may have forbidden other users of the computer to read it. */
	static void copyPermissions(File source, File target) {
		try {
			if(Files.getFileStore(source.toPath()).supportsFileAttributeView(PosixFileAttributeView.class)) // Not on Windows
				Files.setPosixFilePermissions(target.toPath(), Files.getPosixFilePermissions(source.toPath()));
		} catch(IOException e) {
			Logger.error(SafeFilePath.class, "Cannot copy the permissions of " + source + " to " + target, e);
		}
	}

	/** Must be called after renaming a file in the directory, before something else relies on it. */
	void forceDirectory(File directory) {
		try(FileChannel channel = FileChannel.open(directory.toPath(), StandardOpenOption.READ)) {
			channel.force(true);
		} catch(IOException e) { // Not possible on Windows
			Logger.minor(SafeFilePath.class, "Cannot force the directory to the disk", e);
		}
	}

	/** Tests override this to simulate a power failure. */
	DiskFile openDiskFile(String path, String mode) throws IOException {
		return new DiskFile(path, mode);
	}


	private static final class SafeFile extends FileBase {

		private final DiskFile mFile;

		/**
		 * The same file, for {@link #read(ByteBuffer, long)}. The operating system returns what was
		 * written with {@link #mFile} at once. H2 only reads what was written completely, and does not
		 * overwrite what may still be read.
		 * Is its own lock, which is only held while reading. It is needed because of the position. */
		private final RandomAccessFile mReader;

		/** True if something was written since the last {@link #force(boolean)}. */
		private boolean mIsDirty = false;

		private boolean mHasClosedMark;

		/** @param hasClosedMark See {@link #hasClosedMark(String)}. */
		SafeFile(DiskFile file, RandomAccessFile reader, boolean hasClosedMark) {
			mFile = file;
			mReader = reader;
			mHasClosedMark = hasClosedMark;
		}

		/**
		 * H2 removes the mark after its first write. If that was interrupted, H2 would trust the header,
		 * but may have overwritten what it refers to. An empty second block does not disturb H2.
		 */
		private void removeClosedMark() throws IOException {
			mHasClosedMark = false;
			final long position = mFile.getFilePointer();
			mFile.seek(BLOCK_SIZE);
			mFile.write(new byte[BLOCK_SIZE], 0, BLOCK_SIZE);
			mFile.sync();
			mFile.seek(position);
		}

		@Override public synchronized int read(ByteBuffer target) throws IOException {
			return read(mFile, target);
		}

		/** Not synchronized, see {@link #mReader}. */
		@Override public int read(ByteBuffer target, long position) throws IOException {
			synchronized(mReader) {
				mReader.seek(position);
				return read(mReader, target);
			}
		}

		private static int read(RandomAccessFile file, ByteBuffer target) throws IOException {
			final byte[] bytes = new byte[target.remaining()];
			final int length = file.read(bytes);
			if(length > 0)
				target.put(bytes, 0, length);
			return length;
		}

		@Override public synchronized int write(ByteBuffer source) throws IOException {
			if(mHasClosedMark)
				removeClosedMark();
			if(mIsDirty)
				force(false);
			mIsDirty = true;
			final byte[] bytes = new byte[source.remaining()];
			source.get(bytes);
			final int lastBlock = Math.max(0, bytes.length - BLOCK_SIZE);
			if(lastBlock > 0) {
				mFile.write(bytes, 0, lastBlock);
				mFile.sync();
			}
			mFile.write(bytes, lastBlock, bytes.length - lastBlock);
			return bytes.length;
		}

		@Override public synchronized int write(ByteBuffer source, long position) throws IOException {
			mFile.seek(position);
			return write(source);
		}

		@Override public synchronized long position() throws IOException {
			return mFile.getFilePointer();
		}

		@Override public synchronized FileChannel position(long position) throws IOException {
			mFile.seek(position);
			return this;
		}

		@Override public synchronized long size() throws IOException {
			return mFile.length();
		}

		@Override public synchronized FileChannel truncate(long size) throws IOException {
			if(size < mFile.length())
				mFile.setLength(size);
			return this;
		}

		@Override public synchronized void force(boolean metaData) throws IOException {
			mFile.sync();
			mIsDirty = false;
		}

		/** The operating system releases the lock if the process is killed. See {@link #LOCKED_BYTE}. */
		@Override public FileLock tryLock(long position, long size, boolean shared) throws IOException {
			return mFile.getChannel().tryLock(LOCKED_BYTE, 1, shared);
		}

		@Override protected void implCloseChannel() throws IOException {
			try {
				mFile.close();
			} finally {
				mReader.close();
			}
		}
	}

}
