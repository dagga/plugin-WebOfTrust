/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database.h2;

import static org.junit.Assert.*;
import static plugins.WebOfTrust.database.h2.PersistentObjects.create;
import static plugins.WebOfTrust.database.h2.PersistentObjects.get;
import static plugins.WebOfTrust.database.h2.PersistentObjects.set;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import org.h2.store.fs.FilePath;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.Persistent;
import plugins.WebOfTrust.Trust;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.database.ObjectSet;
import plugins.WebOfTrust.database.Query;

/**
 * Simulates that the power fails at any time while {@link H2Database} writes: Of what was written
 * after the last sync of the file, the disk only has some of the blocks. When the database is opened
 * again it must contain all confirmed commits, and no part of an unconfirmed one.
 */
public final class H2PowerFailureTest extends AbstractJUnit4BaseTest {

	private static final String RECORDED_FILE = "recorded" + H2Database.FILE_EXTENSION;

	private static final int BLOCK_SIZE = 4096;

	private static final int HEADER_SIZE = 2 * BLOCK_SIZE;

	/** Is changed by each commit in all objects of {@link #mFixed}: The number of the commit. */
	private static final String COMMIT = "mTrusterTrustListEdition";

	/** Something which was done with the file. */
	private static final class Operation {
		/**
		 * Null if the file was truncated to {@link #mPosition}. If that is -1 the file was synced, or
		 * replaced by one with this content if it is not null, which is on the disk already.
		 */
		final byte[] mBytes;

		final long mPosition;

		/** The number of commits which were confirmed before. */
		final int mConfirmed = sConfirmed;

		Operation(byte[] bytes, long position) {
			mBytes = bytes;
			mPosition = position;
		}

		boolean isSync() {
			return mPosition == -1;
		}
	}

	private static final class RecordingFile extends DiskFile {
		RecordingFile(String path, String mode) throws IOException {
			super(path, mode);
		}

		@Override public void write(byte[] bytes, int offset, int length) throws IOException {
			sOperations.add(new Operation(Arrays.copyOfRange(bytes, offset, offset + length),
				getFilePointer()));
			super.write(bytes, offset, length);
		}

		@Override public void setLength(long length) throws IOException {
			sOperations.add(new Operation(null, length));
			super.setLength(length);
		}

		@Override void sync() {
			sOperations.add(new Operation(null, -1));
		}
	}

	/** The copy by which H2 replaces the file when it is closed, or the file of a new database. */
	private static final class TemporaryFile extends DiskFile {
		TemporaryFile(String path, String mode) throws IOException {
			super(path, mode);
		}

		@Override public void write(byte[] bytes, int offset, int length) throws IOException {
			sReplacement.add("write");
			super.write(bytes, offset, length);
		}

		@Override void sync() throws IOException {
			sReplacement.add("sync");
			super.sync();
		}
	}

	/** Only public because H2 creates the objects by reflection. */
	public static final class RecordingFilePath extends SafeFilePath {
		@Override DiskFile openDiskFile(String path, String mode) throws IOException {
			if(path.endsWith(RECORDED_FILE))
				return new RecordingFile(path, mode);
			if(path.endsWith(".tempFile") || path.endsWith(".new" + H2Database.FILE_EXTENSION))
				return new TemporaryFile(path, mode);
			return new DiskFile(path, mode) {
				@Override void sync() { } // Faster
			};
		}

		@Override void forceDirectory(File directory) {
			sReplacement.add(directory.list().length + " file");
			super.forceDirectory(directory);
			final File file = new File(directory, RECORDED_FILE);
			if(file.exists()) {
				try {
					sOperations.add(new Operation(Files.readAllBytes(file.toPath()), -1));
				} catch(IOException e) {
					throw new RuntimeException(e);
				}
			}
		}
	}

	private static final List<Operation> sOperations
		= Collections.synchronizedList(new ArrayList<Operation>());

	private static volatile int sConfirmed;

	/** What was done with the {@link TemporaryFile} and the directory. */
	private static final List<String> sReplacement
		= Collections.synchronizedList(new ArrayList<String>());

	private H2Database mDatabase;

	private List<Trust> mFixed;

	private List<Trust> mOthers;

	/** Index = number of a commit, value = the number of objects after it. */
	private List<Integer> mSizes;

	private int mNextID;

	@Before public void setUp() {
		SafeFilePath.register();
		FilePath.register(new RecordingFilePath());
	}

	@After public void tearDown() {
		FilePath.register(new SafeFilePath());
		sOperations.clear();
		sReplacement.clear();
	}

	@Override protected WebOfTrust getWebOfTrust() {
		return null;
	}

	@Test public void testPowerFailure() throws Exception {
		for(int i = 0; i < Integer.getInteger("H2PowerFailureTest.rounds", 4); ++i) {
			recordCommits(150);
			simulatePowerFailures(100);
		}
	}

	/** Otherwise the disk could have an incomplete file after a power failure, or the old one although
	 *  commits were written to the new one. */
	@Test public void testFileIsReplacedInTheRightOrder() throws Exception {
		recordCommits(20);
		final int size = sReplacement.size();
		assertTrue(sReplacement.contains("write"));
		assertEquals(Arrays.asList("sync", "1 file"), sReplacement.subList(size - 2, size));
	}

	@Test public void testNewFileIsRenamedInTheRightOrder() throws Exception {
		H2Database.open(new File(mTempFolder.newFolder(), RECORDED_FILE), PersistentObjects.CLASSES)
			.close();
		final int renamed = sReplacement.indexOf("1 file");
		assertTrue(sReplacement.subList(0, renamed).contains("write"));
		assertEquals("sync", sReplacement.get(renamed - 1));
	}

	private void recordCommits(int commits) throws Exception {
		sOperations.clear();
		sConfirmed = 0;
		mFixed = new ArrayList<Trust>();
		mOthers = new ArrayList<Trust>();
		mSizes = new ArrayList<Integer>(Arrays.asList(0));
		mNextID = 0;
		final File file = new File(mTempFolder.newFolder(), RECORDED_FILE);
		mDatabase = H2Database.open(file, PersistentObjects.CLASSES);
		for(int i = 0; i < 20; ++i)
			mFixed.add(newTrust());
		for(int commit = 1; commit <= commits; ++commit) {
			if(commit % 50 == 0)
				crashAndOpen(file);
			for(Trust trust : mFixed) {
				set(trust, COMMIT, (long)commit);
				mDatabase.store(trust);
			}
			// Sometimes only the same objects are changed, so all data of the previous commits is unused
			final int newObjects = mRandom.nextInt(20) == 0 ? 300 : commit / 20 % 2 == 0 ? 3 : 0;
			for(int i = 0; i < newObjects; ++i) {
				final Trust trust = newTrust();
				mDatabase.store(trust);
				mOthers.add(trust);
			}
			while(mOthers.size() > 400)
				mDatabase.delete(mOthers.remove(mRandom.nextInt(mOthers.size())));
			mSizes.add(mFixed.size() + mOthers.size());
			mDatabase.commit();
			sConfirmed = commit;
			sOperations.add(new Operation(new byte[0], 0)); // The power can fail before the next write
		}
		mDatabase.close();
	}

	/** So the simulated power failures also happen while the file is recovered. */
	private void crashAndOpen(File file) throws Exception {
		mDatabase.getConnection().execute("SHUTDOWN IMMEDIATELY");
		mDatabase.close();
		mDatabase = H2Database.open(file, PersistentObjects.CLASSES);
		final Query query = mDatabase.query();
		query.constrain(Trust.class);
		final List<Trust> all = query.<Trust>execute().toList();
		mFixed = new ArrayList<Trust>(all.subList(0, 20));
		mOthers = new ArrayList<Trust>(all.subList(20, all.size()));
	}

	private Trust newTrust() {
		final byte[] text = new byte[200];
		mRandom.nextBytes(text);
		return create(Trust.class, "mID", mRandom.nextInt(1000) + "@" + mNextID++,
			"mComment", Arrays.toString(text));
	}

	private void simulatePowerFailures(int count) throws Exception {
		int first = 0;
		while(sOperations.get(first).mConfirmed == 0)
			++first;
		// Most problems occur if a write which replaces old data is interrupted
		final List<Integer> replacing = new ArrayList<Integer>();
		final List<Integer> commits = new ArrayList<Integer>();
		long length = 0;
		for(int i = 0; i < sOperations.size(); ++i) {
			final Operation operation = sOperations.get(i);
			if(operation.isSync()) {
				if(operation.mBytes != null)
					length = operation.mBytes.length;
				continue;
			}
			final boolean isTruncate = operation.mBytes == null;
			if(!isTruncate && operation.mBytes.length == 0) {
				commits.add(i);
				continue;
			}
			final long end = operation.mPosition + (isTruncate ? 0 : operation.mBytes.length);
			if(i >= first && !isTruncate && end < length && operation.mPosition >= HEADER_SIZE)
				replacing.add(i);
			length = isTruncate ? end : Math.max(length, end);
		}
		assertFalse(replacing.isEmpty());
		final int[] lastOperations = new int[count];
		for(int i = 0; i < count; ++i) {
			lastOperations[i] = i % 4 == 0 ? commits.get(mRandom.nextInt(commits.size()))
				: i % 4 != 1 ? replacing.get(mRandom.nextInt(replacing.size()))
				: first + mRandom.nextInt(sOperations.size() - first);
		}
		Arrays.sort(lastOperations);

		final File file = new File(mTempFolder.newFolder(), "test" + H2Database.FILE_EXTENSION);
		final Disk synced = new Disk();
		int syncedOperations = 0;
		for(int last : lastOperations) {
			int lastSync = last;
			while(!sOperations.get(lastSync).isSync())
				--lastSync;
			for(; syncedOperations <= lastSync; ++syncedOperations)
				synced.execute(sOperations.get(syncedOperations));

			final Disk disk = new Disk(synced);
			final double probability = mRandom.nextInt(3) / 2.0;
			for(int i = lastSync + 1; i <= last; ++i)
				disk.execute(sOperations.get(i), mRandom, probability);
			Files.write(file.toPath(), Arrays.copyOf(disk.mContent, disk.mLength));
			try {
				check(file, sOperations.get(last).mConfirmed);
			} catch(Exception | AssertionError e) {
				throw new AssertionError("Power failure at operation " + last + " of "
					+ sOperations.size() + ", with probability " + probability, e);
			}
		}
	}

	private void check(File file, int confirmed) throws Exception {
		final H2Database database = H2Database.open(file, PersistentObjects.CLASSES);
		try {
			Query query = database.query();
			query.constrain(Trust.class);
			final ObjectSet<Trust> all = query.execute();
			assertTrue("Lost all", all.size() >= 20);
			final long commit = (Long)get(all.get(0), COMMIT);
			assertTrue("Has commit " + commit + ", confirmed is " + confirmed, commit >= confirmed);
			assertEquals((int)mSizes.get((int)commit), all.size());
			for(int i = 0; i < all.size(); ++i) {
				final Trust trust = all.get(i);
				if(i < 20)
					assertEquals(commit, get(trust, COMMIT));
				query = database.query();
				query.constrain(Trust.class);
				query.descend("mID").constrain(get(trust, "mID"));
				final ObjectSet<Trust> result = query.execute();
				assertEquals(1, result.size());
				assertSame(trust, result.next());
			}
		} finally {
			database.close();
		}
	}

	/** The content of the file on the disk. */
	private static final class Disk {
		byte[] mContent;
		int mLength;

		Disk() {
			mContent = new byte[BLOCK_SIZE];
		}

		Disk(Disk other) {
			mContent = other.mContent.clone();
			mLength = other.mLength;
		}

		void execute(Operation operation) {
			execute(operation, null, 1);
		}

		/** @param probability For each block, that the disk has it. */
		void execute(Operation operation, Random random, double probability) {
			if(operation.isSync()) {
				if(operation.mBytes != null) {
					mContent = operation.mBytes.clone();
					mLength = mContent.length;
				}
				return;
			}
			if(operation.mBytes == null) {
				if(random == null || random.nextDouble() < probability) {
					final int length = Math.min(mLength, (int)operation.mPosition);
					Arrays.fill(mContent, length, mLength, (byte)0);
					mLength = length;
				}
				return;
			}
			for(int offset = 0; offset < operation.mBytes.length; offset += BLOCK_SIZE) {
				if(random != null && random.nextDouble() >= probability)
					continue;
				final int position = (int)operation.mPosition + offset;
				final int length = Math.min(BLOCK_SIZE, operation.mBytes.length - offset);
				if(position + length > mContent.length)
					mContent = Arrays.copyOf(mContent, 2 * (position + length));
				System.arraycopy(operation.mBytes, offset, mContent, position, length);
				mLength = Math.max(mLength, position + length);
			}
		}
	}

}
