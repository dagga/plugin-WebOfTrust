/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database.h2;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;

import org.h2.store.fs.FileBase;
import org.h2.store.fs.FilePath;
import org.h2.store.fs.FilePathWrapper;

/**
 * The access of H2 to the file of the database, for file names which start with {@link #PREFIX}. Unlike the default one:
 * <ul>
 * <li>It does not accept the write of a commit which is incomplete because of a power failure. H2 writes the pages of a commit at once,
 * and when it opens the file it only checks the beginning and the end of them. So this forces all but the last block to the disk before it
 * writes the last one: If the end is there everything is.</li>
 * <li>{@link Thread#interrupt()} does not close the file, as it does for the {@link FileChannel}s of Java.</li>
 * </ul>
 * Only public because H2 creates the objects by reflection.
 */
public final class SafeFilePath extends FilePathWrapper {

	private static final String SCHEME = "weboftrust";

	static final String PREFIX = SCHEME + ":";

	/** Disks write a block of this size completely or not at all. Is also the block size of the files of H2. */
	private static final int BLOCK_SIZE = 4096;

	static {
		FilePath.register(new SafeFilePath());
	}

	/** Must be called before {@link #PREFIX} is used. */
	static void register() { } // The class is initialized by the call

	@Override public String getScheme() {
		return SCHEME;
	}

	@Override public FileChannel open(String mode) throws IOException {
		return new SafeFile(new RandomAccessFile(getBase().toString(), mode));
	}


	private static final class SafeFile extends FileBase {

		private final RandomAccessFile mFile;

		SafeFile(RandomAccessFile file) {
			mFile = file;
		}

		@Override public synchronized int read(ByteBuffer target) throws IOException {
			final byte[] bytes = new byte[target.remaining()];
			final int length = mFile.read(bytes);
			if(length > 0)
				target.put(bytes, 0, length);
			return length;
		}

		@Override public synchronized int read(ByteBuffer target, long position) throws IOException {
			mFile.seek(position);
			return read(target);
		}

		@Override public synchronized int write(ByteBuffer source) throws IOException {
			final byte[] bytes = new byte[source.remaining()];
			source.get(bytes);
			final int lastBlock = Math.max(0, bytes.length - BLOCK_SIZE);
			if(lastBlock > 0) {
				mFile.write(bytes, 0, lastBlock);
				force(false);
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

		@Override public void force(boolean metaData) throws IOException {
			mFile.getFD().sync();
		}

		/** The operating system releases the lock if the process is killed. */
		@Override public FileLock tryLock(long position, long size, boolean shared) throws IOException {
			return mFile.getChannel().tryLock(position, size, shared);
		}

		@Override protected void implCloseChannel() throws IOException {
			mFile.close();
		}
	}

}
