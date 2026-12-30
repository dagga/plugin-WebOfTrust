/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database.h2;

import static java.util.Arrays.asList;
import static org.junit.Assert.*;
import static plugins.WebOfTrust.database.h2.PersistentObjects.create;
import static plugins.WebOfTrust.database.h2.PersistentObjects.get;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import org.h2.engine.Constants;
import org.h2.engine.SessionLocal;
import org.h2.jdbc.JdbcConnection;
import org.h2.store.fs.FilePath;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.Trust;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.database.ObjectSet;
import plugins.WebOfTrust.database.Query;

/**
 * Tests what {@link H2Database} does with its file, and the settings of H2. What all databases do is
 * tested by H2DatabaseContractTest. Also see {@link H2PowerFailureTest} and {@link H2FileSizeTest}.
 */
public final class H2DatabaseTest extends AbstractJUnit4BaseTest {

	private static final int BLOCK_SIZE = 4096;

	private static final int HEADER_SIZE = 2 * BLOCK_SIZE;

	/** Only public because H2 creates the objects by reflection. */
	public static final class FullDiskFilePath extends SafeFilePath {
		static volatile boolean sIsFull = false;

		@Override DiskFile openDiskFile(String path, String mode) throws IOException {
			return new DiskFile(path, mode) {
				@Override public void write(byte[] bytes, int offset, int length) throws IOException {
					if(sIsFull)
						throw new IOException("No space left on device");
					super.write(bytes, offset, length);
				}
			};
		}
	}

	/** Its sync() waits until it is allowed to continue, like the one of a slow disk.
	 *  Only public because H2 creates the objects by reflection. */
	public static final class SlowDiskFilePath extends SafeFilePath {
		static volatile CountDownLatch sIsSyncing;

		static volatile CountDownLatch sContinue;

		@Override DiskFile openDiskFile(String path, String mode) throws IOException {
			return new DiskFile(path, mode) {
				@Override void sync() throws IOException {
					sIsSyncing.countDown();
					try {
						sContinue.await();
					} catch(InterruptedException e) {
						throw new IOException(e);
					}
					super.sync();
				}
			};
		}
	}

	private File mDirectory;

	private File mFile;

	private H2Database mDatabase;

	@Before public void setUp() throws Exception {
		mDirectory = mTempFolder.newFolder();
		mFile = new File(mDirectory, "test" + H2Database.FILE_EXTENSION);
		open();
	}

	/** Also checks that there are no other files, such as a log. */
	@After public void tearDown() {
		Thread.interrupted();
		mDatabase.close();
		assertEquals(asList(mFile.getName()), asList(mDirectory.list()));
	}

	@Override protected WebOfTrust getWebOfTrust() {
		return null;
	}

	private void open() {
		mDatabase = H2Database.open(mFile, PersistentObjects.CLASSES);
	}

	/** Closes the file without writing anything, as if the node was killed. */
	private void crash() throws Exception {
		execute("SHUTDOWN IMMEDIATELY");
	}

	private void crashAndOpen() throws Exception {
		crash();
		open();
	}

	private void execute(String sql) throws SQLException {
		mDatabase.getConnection().execute(sql);
	}

	/** @return The first column of the first row. */
	private String select(String sql) throws SQLException {
		final ResultSet result = mDatabase.getConnection().query(sql);
		try {
			return result.next() ? result.getString(1) : null;
		} finally {
			result.close();
		}
	}

	private String getSetting(String name) throws SQLException {
		return select("SELECT SETTING_VALUE FROM INFORMATION_SCHEMA.SETTINGS WHERE SETTING_NAME = '"
			+ name + "'");
	}

	private long countWrites() throws SQLException {
		return Long.parseLong(getSetting("info.FILE_WRITE"));
	}

	private Identity storeIdentity(String id) {
		final Identity identity
			= create(Identity.class, "mID", id, "mNickname", "nickname of " + id);
		mDatabase.store(identity);
		return identity;
	}

	/** @param id Null for all identities. */
	private List<String> getIDs(String id) {
		final Query query = mDatabase.query();
		query.constrain(Identity.class);
		if(id != null)
			query.descend("mID").constrain(id);
		query.descend("mID").orderAscending();
		final List<String> result = new ArrayList<String>();
		final ObjectSet<Identity> identities = query.execute();
		for(Identity identity : identities)
			result.add((String)get(identity, "mID"));
		return result;
	}

	private void assertIDs(String... ids) {
		assertEquals(asList(ids), getIDs(null));
		for(String id : ids) // Uses the index
			assertEquals(asList(id), getIDs(id));
	}

	@Test public void testCommittedObjectsSurviveACrash() throws Exception {
		storeIdentity("a");
		mDatabase.commit();
		storeIdentity("b");
		crashAndOpen();
		assertIDs("a");
	}

	/** If the last block of a commit is missing the previous commit is used, see SafeFilePath. */
	@Test public void testIncompleteCommitIsIgnored() throws Exception {
		storeIdentity("a");
		mDatabase.commit();
		storeIdentity("b");
		final byte[] before = Files.readAllBytes(mFile.toPath());
		mDatabase.commit();
		crash();
		final byte[] after = Files.readAllBytes(mFile.toPath());
		int lastBlock = -1;
		for(int i = HEADER_SIZE; i < after.length; i += BLOCK_SIZE) {
			if(i >= before.length || !Arrays.equals(Arrays.copyOfRange(after, i, i + BLOCK_SIZE),
					Arrays.copyOfRange(before, i, i + BLOCK_SIZE)))
				lastBlock = i;
		}
		assertTrue(lastBlock != -1);
		final RandomAccessFile file = new RandomAccessFile(mFile, "rw");
		file.write(before, 0, HEADER_SIZE); // H2 writes the header after the commit
		file.seek(lastBlock);
		file.write(new byte[BLOCK_SIZE]);
		file.close();
		open();
		assertIDs("a");

		storeIdentity("c");
		mDatabase.commit();
		crashAndOpen();
		assertIDs("a", "c");
	}

	/** H2 writes a part of the changes before the commit if there are many. */
	@Test public void testLargeTransactionIsUndoneAfterACrash() throws Exception {
		storeIdentity("a");
		mDatabase.commit();
		final String text = String.join("", Collections.nCopies(100 * 1000, "x"));
		final List<Identity> identities = new ArrayList<Identity>(); // Keeps them in memory
		final long writes = countWrites();
		for(int i = 0; i < 300; ++i) {
			identities.add(create(Identity.class, "mID", "b" + i, "mNickname", text));
			mDatabase.store(identities.get(i));
		}
		assertTrue(countWrites() > writes);
		crashAndOpen();
		assertIDs("a");

		for(Identity identity : identities) {
			mDatabase.store(create(Identity.class,
				"mID", get(identity, "mID"), "mNickname", text));
		}
		mDatabase.rollback();
		assertIDs("a");
		mDatabase.commit();
		crashAndOpen();
		assertIDs("a");
	}

	@Test public void testCommitWithoutChangesDoesNotWrite() throws Exception {
		storeIdentity("a");
		mDatabase.commit();
		final long writes = countWrites();
		mDatabase.commit();
		assertIDs("a");
		mDatabase.commit();
		assertEquals(writes, countWrites());

		storeIdentity("b");
		mDatabase.commit();
		assertTrue(countWrites() > writes);
	}

	/** WebOfTrust interrupts its threads to stop them. This must neither close the file nor be
	 *  forgotten. */
	@Test public void testInterruptedThread() throws Exception {
		Thread.currentThread().interrupt();
		storeIdentity("a");
		mDatabase.commit();
		mDatabase.purge();
		assertIDs("a");
		assertTrue(Thread.interrupted());

		Thread.currentThread().interrupt();
		crashAndOpen();
		assertIDs("a");
		assertTrue(Thread.interrupted());
	}

	/** H2 closes the database if it cannot write. */
	@Test public void testRollbackOpensTheDatabaseAgainAfterAnError() throws Exception {
		final Identity a = storeIdentity("a");
		mDatabase.commit();
		final long id = mDatabase.getID(a);
		final Identity b = storeIdentity("b");
		crash();

		try {
			getIDs(null);
			fail("Must not return an empty result");
		} catch(DatabaseException e) { }
		try {
			mDatabase.commit();
			fail();
		} catch(DatabaseException e) { }

		assertFalse(mDatabase.isClosed());
		mDatabase.rollback();
		assertIDs("a");
		assertEquals(id, mDatabase.getID(a));
		assertFalse(mDatabase.isStored(b));
		mDatabase.store(b);
		mDatabase.commit();
		assertTrue(mDatabase.getID(b) > id);
		crashAndOpen();
		assertIDs("a", "b");
	}

	@Test public void testFullDisk() throws Exception {
		mDatabase.close();
		FilePath.register(new FullDiskFilePath());
		try {
			open();
			storeIdentity("a");
			mDatabase.commit();
			storeIdentity("b");
			FullDiskFilePath.sIsFull = true;
			try {
				mDatabase.commit();
				fail();
			} catch(RuntimeException e) {
				assertTrue(mDatabase.isDatabaseFailure(e));
			}
			FullDiskFilePath.sIsFull = false;

			mDatabase.rollback();
			assertIDs("a");
			storeIdentity("c");
			mDatabase.commit();
			crashAndOpen();
			assertIDs("a", "c");
		} finally {
			FullDiskFilePath.sIsFull = false;
			FilePath.register(new SafeFilePath());
		}
	}

	/** Clients which only read must not wait for the disk while a trust list is committed. */
	@Test(timeout = 60 * 1000) public void testReadsDoNotWaitForWrites() throws Exception {
		SlowDiskFilePath.sIsSyncing = new CountDownLatch(1);
		SlowDiskFilePath.sContinue = new CountDownLatch(1);
		FilePath.register(new SlowDiskFilePath());
		final FileChannel file;
		try {
			file = FilePath.get(SafeFilePath.PREFIX + new File(mTempFolder.newFolder(), "slow"))
				.open("rw");
		} finally {
			FilePath.register(new SafeFilePath());
		}
		try {
			assertEquals(BLOCK_SIZE, file.write(ByteBuffer.wrap(filledBlock(1)), 0)); // No sync() needed
			final AtomicReference<Throwable> error = new AtomicReference<Throwable>();
			final Thread writer = new Thread(() -> {
				try {
					file.write(ByteBuffer.wrap(filledBlock(2)), BLOCK_SIZE);
				} catch(Throwable e) {
					error.set(e);
				}
			});
			writer.start();
			SlowDiskFilePath.sIsSyncing.await();

			// The operating system has it already, although the disk hasn't.
			assertArrayEquals(filledBlock(1), readBlock(file, 0));
			assertTrue(writer.isAlive());

			SlowDiskFilePath.sContinue.countDown();
			writer.join();
			assertNull(error.get());
			assertArrayEquals(filledBlock(2), readBlock(file, BLOCK_SIZE));

			// Reading must not change the position, which only affects relative writes.
			file.position(BLOCK_SIZE);
			assertArrayEquals(filledBlock(1), readBlock(file, 0));
			assertEquals(BLOCK_SIZE, file.position());
			assertEquals(-1, file.read(ByteBuffer.allocate(1), 2 * BLOCK_SIZE));
		} finally {
			SlowDiskFilePath.sContinue.countDown();
			file.close();
		}
	}

	private static byte[] filledBlock(int value) {
		final byte[] result = new byte[BLOCK_SIZE];
		Arrays.fill(result, (byte)value);
		return result;
	}

	private static byte[] readBlock(FileChannel file, long position) throws IOException {
		final ByteBuffer result = ByteBuffer.allocate(BLOCK_SIZE);
		assertEquals(BLOCK_SIZE, file.read(result, position));
		return result.array();
	}

	/** The ID of an object which was rolled back may be used again only if no other object got it. */
	@Test public void testIDsAreNotUsedTwice() throws Exception {
		storeIdentity("a");
		mDatabase.rollback();
		final long id = mDatabase.getID(storeIdentity("b"));
		mDatabase.commit();
		crashAndOpen();
		assertTrue(mDatabase.getID(storeIdentity("c")) > id);
		mDatabase.commit();
		assertIDs("b", "c");
	}

	/** For example because the disk was removed. An empty database would seem to be the real one. */
	@Test public void testMissingFileIsNotReplacedByAnEmptyOne() throws Exception {
		storeIdentity("a");
		mDatabase.commit();
		crash();
		final File moved = new File(mTempFolder.newFolder(), mFile.getName());
		Files.move(mFile.toPath(), moved.toPath());
		try {
			mDatabase.openSnapshot();
			fail();
		} catch(DatabaseException e) { }
		try {
			mDatabase.rollback();
			fail();
		} catch(DatabaseException e) { }
		assertEquals(0, mDirectory.list().length);

		Files.move(moved.toPath(), mFile.toPath());
		mDatabase.rollback();
		assertIDs("a");
	}

	/** The write of a commit may have failed after it was complete, so it is not undone when the
	 *  database is opened again. */
	@Test public void testRollbackAfterACommitWhichWasWritten() throws Exception {
		final Identity a = storeIdentity("a");
		mDatabase.commit();
		final Identity b = storeIdentity("b");
		mDatabase.delete(a);
		mDatabase.getConnection().commit();
		crash();
		try {
			mDatabase.commit();
			fail();
		} catch(DatabaseException e) { }

		mDatabase.rollback();
		assertIDs("b");
		assertTrue(mDatabase.isStored(b));
		assertFalse(mDatabase.isStored(a));
	}

	@Test public void testCloseAfterAnError() throws Exception {
		storeIdentity("a");
		mDatabase.commit();
		crash();
		mDatabase.close();
		assertTrue(mDatabase.isClosed());
		open();
		assertIDs("a");
	}

	/** An index or a column which was added by a new version of WebOfTrust. */
	@Test public void testMissingIndexAndColumnAreAdded() throws Exception {
		storeIdentity("a");
		storeIdentity("b");
		mDatabase.commit();
		final String countIndices = "SELECT COUNT(*) FROM INFORMATION_SCHEMA.INDEXES "
			+ "WHERE INDEX_NAME = 'INDEX_IDENTITY_ID'";
		assertEquals("1", select(countIndices));
		execute("DROP INDEX \"INDEX_IDENTITY_ID\"");
		assertEquals("0", select(countIndices));
		execute("ALTER TABLE \"IDENTITY\" DROP COLUMN \"NICKNAME\"");
		execute("ALTER TABLE \"IDENTITY\" DROP COLUMN \"DOES_PUBLISH_TRUST_LIST\"");

		crashAndOpen();
		assertIDs("a", "b");
		assertEquals("1", select(countIndices));
		assertEquals("2", select("SELECT COUNT(*) FROM \"IDENTITY\" WHERE \"NICKNAME\" IS NULL "
			+ "AND NOT \"DOES_PUBLISH_TRUST_LIST\""));
	}

	/** H2 replaces the table by a copy with this name to add a column. The node may be killed before it
	 *  renames the copy. */
	@Test public void testInterruptedAdditionOfColumnIsFinished() throws Exception {
		storeIdentity("a");
		mDatabase.commit();
		execute("ALTER TABLE \"IDENTITY\" DROP COLUMN \"NICKNAME\"");
		execute("ALTER TABLE \"IDENTITY\" RENAME TO \"IDENTITY_COPY_12_0\"");
		crashAndOpen();
		assertIDs("a");

		execute("CREATE TABLE \"IDENTITY_COPY_13_0\"(\"OBJECT_ID\" BIGINT)");
		crashAndOpen();
		assertIDs("a");
		assertEquals("0", select("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES "
			+ "WHERE TABLE_NAME LIKE '%COPY%'"));
	}

	/** After a new version of WebOfTrust was used, which added a column. */
	@Test public void testUnknownColumnIsIgnored() throws Exception {
		execute("ALTER TABLE \"IDENTITY\" ADD COLUMN \"NEW\" BIGINT DEFAULT 0 NOT NULL");
		crashAndOpen();
		storeIdentity("a");
		mDatabase.commit();
		crashAndOpen();
		assertIDs("a");
	}

	/** Each of them prevents the loss of data, a file which becomes too large, or slow queries: See the
	 *  comment of H2Database.SETTINGS. */
	@Test public void testSettings() throws Exception {
		assertEquals("0", getSetting("WRITE_DELAY"));
		assertEquals("0", getSetting("RETENTION_TIME"));
		assertEquals("0", getSetting("MAX_COMPACT_TIME"));
		assertEquals("0", getSetting("ANALYZE_AUTO"));
		assertEquals("4096", getSetting("info.PAGE_SIZE"));
		assertEquals("16", getSetting("info.CACHE_MAX_SIZE"));
		assertEquals(Integer.toString(Integer.MAX_VALUE), getSetting("MAX_MEMORY_ROWS"));
	}

	/** WebOfTrust may still use the database while the shutdown hook of H2 is running. */
	@Test public void testH2DoesNotCloseTheDatabaseAtShutdown() throws Exception {
		storeIdentity("a");
		final Field field = H2Connection.class.getDeclaredField("mConnection");
		field.setAccessible(true);
		final JdbcConnection connection = (JdbcConnection)field.get(mDatabase.getConnection());
		final org.h2.engine.Database database
			= ((SessionLocal)connection.getSession()).getDatabase();
		final Method onShutdown = org.h2.engine.Database.class.getDeclaredMethod("onShutdown");
		onShutdown.setAccessible(true);
		onShutdown.invoke(database);
		assertIDs("a");
		mDatabase.commit();
		storeIdentity("b");
		onShutdown.invoke(database);
		crashAndOpen();
		assertIDs("a");
	}

	/** An object can still be in use after its database was closed. */
	@Test public void testObjectsOfAClosedDatabase() throws Exception {
		final Identity a = storeIdentity("a");
		final Trust trust = create(Trust.class, "mID", "trust", "mTruster", a, "mTrustee", a);
		mDatabase.store(trust);
		mDatabase.commit();
		mDatabase.close();
		open();
		mDatabase.activate(a, 1);
		assertEquals("a", get(a, "mID"));

		final Query query = mDatabase.query();
		query.constrain(Trust.class);
		final Identity inactive = (Identity)get(query.<Trust>execute().next(), "mTruster");
		mDatabase.close();
		open();
		try {
			mDatabase.activate(inactive, 1);
			fail("Must not seem to have no content");
		} catch(IllegalArgumentException e) { }
	}

	/** Its thread would write a part of a transaction at any time. */
	@Test public void testH2HasNoBackgroundThread() {
		for(Thread thread : Thread.getAllStackTraces().keySet()) {
			final String name = thread.getName();
			// SHUTDOWN COMPACT writes the new file with such a thread, and doesn't wait for its end. So it can
			// be left over from closing the database of the previous test. No transaction uses that file.
			if(name.endsWith(Constants.SUFFIX_MV_STORE_TEMP_FILE))
				continue;
			assertFalse(name, name.startsWith("MVStore background writer"));
		}
	}

	/** {@link #tearDown()} checks this. */
	@Test public void testErrorsAreNotWrittenToALogFile() throws Exception {
		storeIdentity("a");
		mDatabase.commit();
		crash();
		try {
			mDatabase.commit();
		} catch(DatabaseException e) { }
		mDatabase.rollback();
		try {
			execute("SELECT * FROM \"MISSING\"");
			fail();
		} catch(SQLException e) { }
	}

	/** The statistics of H2 could make it choose other indices. */
	@Test public void testSelectivityIsNotChangedByContent() throws Exception {
		final String selectivity = "SELECT SELECTIVITY FROM INFORMATION_SCHEMA.COLUMNS "
			+ "WHERE TABLE_NAME = 'IDENTITY' AND COLUMN_NAME = 'NICKNAME'";
		assertEquals("100", select(selectivity));
		for(int i = 0; i < 5000; ++i)
			mDatabase.store(create(Identity.class, "mID", "" + i, "mNickname", "same"));
		mDatabase.commit();
		assertEquals("100", select(selectivity));
	}

	/** Such a file remains if the node was killed while it created the database. */
	@Test public void testIncompleteNewDatabaseIsReplaced() throws Exception {
		mDatabase.close();
		assertTrue(mFile.delete());
		Files.write(new File(mDirectory, "test.new" + H2Database.FILE_EXTENSION).toPath(),
			new byte[BLOCK_SIZE]);
		open();
		storeIdentity("a");
		mDatabase.commit();
		crashAndOpen();
		assertIDs("a");
	}

	/** Such files remain if the node was killed while the file was replaced by a smaller one. */
	@Test public void testInterruptedReplacementOfTheFile() throws Exception {
		storeIdentity("a");
		mDatabase.commit();
		mDatabase.close();
		Files.write(new File(mFile + ".tempFile").toPath(), new byte[BLOCK_SIZE]);
		open();
		assertIDs("a");

		// If the operating system cannot replace a file at once
		mDatabase.close();
		Files.move(mFile.toPath(), new File(mFile + ".newFile").toPath());
		open();
		assertIDs("a");
	}

	/** H2 would use empty pages instead, and thus silently lose what they contained. */
	@Test public void testDamagedFileIsNotUsed() throws Exception {
		for(int i = 0; i < 500; ++i)
			storeIdentity("identity" + i);
		mDatabase.commit();
		crash();
		final byte[] content = Files.readAllBytes(mFile.toPath());
		final byte[] damaged = content.clone();
		// The beginning and the end of what each commit wrote remain valid
		for(int i = HEADER_SIZE; i < content.length; i += BLOCK_SIZE)
			Arrays.fill(damaged, i + 1000, i + 3000, (byte)0);
		Files.write(mFile.toPath(), damaged);
		try {
			open();
			fail();
		} catch(DatabaseException e) { }

		Files.write(mFile.toPath(), content);
		open();
		assertEquals(500, getIDs(null).size());
	}

	@Test public void testDatabaseCannotBeOpenedTwice() throws Exception {
		storeIdentity("a");
		mDatabase.commit();
		mDatabase.openSnapshot().close(); // Has another connection
		try {
			H2Database.open(mFile, PersistentObjects.CLASSES);
			fail();
		} catch(DatabaseException e) { }
		assertIDs("a");
	}

	/**
	 * On Windows nothing else can read the locked part of a file, not even the same process if it has
	 * opened the file twice, as {@link SafeFilePath} does. So the content must not be locked: build0023
	 * locked it, and could not open any database on Windows.
	 */
	@Test public void testContentIsNotLocked() throws Exception {
		storeIdentity("a");
		mDatabase.commit();
		try(FileChannel channel = FileChannel.open(mFile.toPath(), StandardOpenOption.WRITE)) {
			final long moreThanPossibleSize = 1L << 60;
			final FileLock lock = channel.tryLock(0, moreThanPossibleSize, false);
			assertNotNull(lock);
			lock.release();
		}
		assertEquals(mFile.length(), Files.readAllBytes(mFile.toPath()).length);
		assertIDs("a");
	}

	/** build0023 locks the whole file. It must not be used by two programs of different versions. */
	@Test public void testFileWhichIsLockedByAnOlderVersionIsNotOpened() throws Exception {
		storeIdentity("a");
		mDatabase.commit();
		mDatabase.close();
		try(FileChannel channel = FileChannel.open(mFile.toPath(), StandardOpenOption.WRITE)) {
			final FileLock lock = channel.tryLock();
			assertNotNull(lock);
			try {
				open();
				fail();
			} catch(DatabaseException e) { }
			lock.release();
		}
		open();
		assertIDs("a");
	}

}
