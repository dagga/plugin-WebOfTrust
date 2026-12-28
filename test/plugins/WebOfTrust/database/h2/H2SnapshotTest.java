/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database.h2;

import static org.junit.Assert.*;
import static plugins.WebOfTrust.database.h2.PersistentObjects.create;
import static plugins.WebOfTrust.database.h2.PersistentObjects.set;

import java.io.File;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.Persistent;
import plugins.WebOfTrust.Trust;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.database.Database;
import plugins.WebOfTrust.database.DatabaseSnapshot;
import plugins.WebOfTrust.database.ObjectSet;
import plugins.WebOfTrust.database.Query;

/** Tests {@link H2Database#openSnapshot()}. */
public final class H2SnapshotTest extends AbstractJUnit4BaseTest {

	private static final int TIMEOUT_SECONDS = 30;

	private final ExecutorService mThreads = Executors.newCachedThreadPool();

	private File mFile;

	private H2Database mDatabase;

	private Identity mTruster;

	private Trust mTrust;

	@Before public void setUp() throws Exception {
		mFile = new File(mTempFolder.newFolder(), "test" + H2Database.FILE_EXTENSION);
		open();
		mTruster = create(Identity.class, "mID", "truster", "mNickname", "0");
		mTrust = create(Trust.class, "mID", "trust", "mTruster", mTruster, "mComment", "0");
		mDatabase.store(mTrust);
		mDatabase.commit();
	}

	@After public void tearDown() throws Exception {
		mThreads.shutdownNow();
		assertTrue(mThreads.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS));
		mDatabase.close();
	}

	@Override protected WebOfTrust getWebOfTrust() {
		return null;
	}

	private void open() {
		mDatabase = H2Database.open(mFile, PersistentObjects.CLASSES);
	}

	private static <Type extends Persistent> ObjectSet<Type> getAll(Database database,
			Class<Type> type) {
		final Query query = database.query();
		query.constrain(type);
		return query.execute();
	}

	/** Changes objects of two tables. */
	private void storeVersion(Object version) {
		set(mTruster, "mNickname", "" + version);
		mDatabase.store(mTruster);
		set(mTrust, "mComment", "" + version);
		mDatabase.store(mTrust);
	}

	/** @return The value which {@link #storeVersion(Object)} stored. */
	private static String getVersion(Database database) {
		final Trust trust = getAll(database, Trust.class).next();
		final Identity truster = (Identity)get(trust, "mTruster");
		database.activate(truster, 1);
		final String result = (String)get(trust, "mComment");
		assertEquals(result, get(truster, "mNickname"));
		assertSame(truster, getAll(database, Identity.class).next());
		return result;
	}

	private String readVersion() {
		try(DatabaseSnapshot snapshot = mDatabase.openSnapshot()) {
			return getVersion(snapshot);
		}
	}

	private int countSessions() throws Exception {
		final ResultSet result = mDatabase.getConnection().query(
			"SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS");
		result.next();
		return result.getInt(1);
	}

	private <Type> Type get(Future<Type> future) throws Exception {
		return future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
	}

	private static Object get(Persistent object, String field) {
		return PersistentObjects.get(object, field);
	}

	@Test public void testSnapshotContainsTheLastCommit() {
		storeVersion(1);
		try(DatabaseSnapshot before = mDatabase.openSnapshot()) {
			// Nothing was read yet, so this would fail if each table had its own snapshot
			mDatabase.commit();
			try(DatabaseSnapshot after = mDatabase.openSnapshot()) {
				assertEquals("0", getVersion(before));
				mDatabase.delete(mTrust);
				mDatabase.delete(mTruster);
				mDatabase.commit();
				assertEquals("1", getVersion(after));
			}
			assertEquals("0", getVersion(before));
			try(DatabaseSnapshot empty = mDatabase.openSnapshot()) {
				assertTrue(getAll(empty, Trust.class).isEmpty());
			}
		}
	}

	/** The references of an object can be activated after the referred object was changed. */
	@Test public void testLazyActivation() {
		try(DatabaseSnapshot snapshot = mDatabase.openSnapshot()) {
			final Trust trust = getAll(snapshot, Trust.class).next();
			storeVersion(1);
			mDatabase.commit();
			final Identity truster = (Identity)get(trust, "mTruster");
			assertNull(get(truster, "mNickname"));
			snapshot.activate(truster, 1);
			assertEquals("0", get(truster, "mNickname"));
		}
	}

	/** H2 uses the space of old data again immediately, but not what an open snapshot needs. */
	@Test public void testLongOpenSnapshotStaysValid() {
		final List<Trust> trusts = new ArrayList<Trust>();
		final StringBuilder text = new StringBuilder();
		for(int i = 0; i < 1000; ++i)
			text.append((char)('a' + mRandom.nextInt(26)));
		for(int i = 0; i < 1000; ++i) {
			trusts.add(create(Trust.class, "mID", "t" + i, "mComment", "old " + text + i));
			mDatabase.store(trusts.get(i));
		}
		mDatabase.commit();

		try(DatabaseSnapshot snapshot = mDatabase.openSnapshot()) {
			// Writes more than the cache of H2 contains
			for(int commit = 0; commit < 150; ++commit) {
				for(int i = 0; i < 200; ++i) {
					final Trust trust = trusts.get(mRandom.nextInt(trusts.size()));
					set(trust, "mComment", "new " + text + mRandom.nextInt());
					mDatabase.store(trust);
				}
				mDatabase.commit();
			}
			int count = 0;
			for(Trust trust : getAll(snapshot, Trust.class)) {
				final String id = (String)get(trust, "mID");
				if(id.equals("trust"))
					continue;
				assertEquals("old " + text + id.substring(1), get(trust, "mComment"));
				++count;
			}
			assertEquals(1000, count);
		}
	}

	/** The import of a trust list can take seconds, during which it has the lock of the database. */
	@Test public void testReaderDoesNotWaitForTheWriter() throws Exception {
		synchronized(mDatabase) {
			storeVersion(1);
			// The first one has to open a new connection, the second one uses it again.
			for(int i = 0; i < 2; ++i)
				assertEquals("0", get(mThreads.submit(this::readVersion)));
			storeVersion(2);
			mDatabase.commit();
			assertEquals("2", get(mThreads.submit(this::readVersion)));
		}
	}

	@Test public void testWriterDoesNotWaitForReaders() throws Exception {
		try(DatabaseSnapshot snapshot = mDatabase.openSnapshot()) {
			synchronized(snapshot) {
				assertEquals("0", getVersion(snapshot));
				get(mThreads.submit(() -> {
					storeVersion(1);
					mDatabase.commit();
					storeVersion(2);
					mDatabase.rollback();
				}));
				assertEquals("0", getVersion(snapshot));
			}
		}
		assertEquals("1", readVersion());
	}

	@Test public void testManyThreads() throws Exception {
		final int versions = 300;
		final List<Future<Integer>> readers = new ArrayList<Future<Integer>>();
		for(int i = 0; i < 12; ++i) { // More than the connections which are kept
			readers.add(mThreads.submit(() -> {
				int snapshots = 0;
				for(int last = 0; last < versions; ++snapshots) {
					final int version = Integer.parseInt(readVersion());
					assertTrue(version + " after " + last, version >= last);
					last = version;
				}
				return snapshots;
			}));
		}
		for(int version = 1; version <= versions; ++version) {
			storeVersion(-version);
			mDatabase.rollback();
			storeVersion(version);
			mDatabase.commit();
		}
		for(Future<Integer> reader : readers)
			assertTrue(get(reader) > 0);
	}

	/** The threads which share a snapshot get the same objects. */
	@Test public void testThreadsShareASnapshot() throws Exception {
		try(DatabaseSnapshot snapshot = mDatabase.openSnapshot()) {
			final List<Future<Trust>> readers = new ArrayList<Future<Trust>>();
			for(int i = 0; i < 8; ++i)
				readers.add(mThreads.submit(() -> getAll(snapshot, Trust.class).next()));
			final Trust expected = get(readers.get(0));
			for(Future<Trust> reader : readers)
				assertSame(expected, get(reader));
		}
	}

	private interface Change {
		void apply(DatabaseSnapshot snapshot, Trust trust);
	}

	@Test public void testSnapshotCannotBeChanged() {
		final Change[] changes = {
			(snapshot, trust) -> snapshot.store(trust),
			(snapshot, trust) -> snapshot.storeCollection(new ArrayList<Object>(), 1),
			(snapshot, trust) -> snapshot.delete(trust),
			(snapshot, trust) -> snapshot.deleteCollection(new ArrayList<Object>()),
			(snapshot, trust) -> snapshot.commit(),
			(snapshot, trust) -> snapshot.rollback(),
			(snapshot, trust) -> snapshot.addListener(null) };
		try(DatabaseSnapshot snapshot = mDatabase.openSnapshot()) {
			for(Change change : changes) {
				try {
					change.apply(snapshot, getAll(snapshot, Trust.class).next());
					fail();
				} catch(UnsupportedOperationException e) { }
			}
			assertEquals("0", getVersion(snapshot));
		}
		assertEquals("0", readVersion());
	}

	/** Otherwise the database could store an old value of a snapshot. */
	@Test public void testObjectsAreSeparate() {
		try(DatabaseSnapshot snapshot = mDatabase.openSnapshot();
				DatabaseSnapshot other = mDatabase.openSnapshot()) {
			final Trust trust = getAll(snapshot, Trust.class).next();
			assertNotSame(mTrust, trust);
			assertNotSame(trust, getAll(other, Trust.class).next());
			assertSame(mTrust, getAll(mDatabase, Trust.class).next());
			assertEquals(mDatabase.getID(mTrust), snapshot.getID(trust));
			assertFalse(mDatabase.isStored(trust));
			assertFalse(other.isStored(trust));
			assertFalse(snapshot.isStored(mTrust));

			set(trust, "mComment", "changed");
			final Trust newTrust
				= create(Trust.class, "mID", "new", "mTruster", get(trust, "mTruster"));
			for(Persistent object : new Persistent[] { trust, newTrust }) {
				try {
					mDatabase.store(object);
					fail();
				} catch(IllegalArgumentException e) { }
				mDatabase.rollback();
			}
			try {
				mDatabase.delete(trust);
				fail();
			} catch(IllegalArgumentException e) { }
			for(Database database : new Database[] { mDatabase, other }) {
				final Query query = database.query();
				query.constrain(Trust.class);
				try {
					query.descend("mTruster").constrain(get(trust, "mTruster")).identity();
					query.execute();
					fail("Must not seem to have no result");
				} catch(IllegalArgumentException e) { }
			}
		}
		assertEquals("0", getVersion(mDatabase));
		assertEquals(1, getAll(mDatabase, Trust.class).size());
	}

	@Test public void testConnectionsAreUsedAgain() throws Exception {
		assertEquals(1, countSessions());
		for(int i = 0; i < 20; ++i)
			readVersion();
		assertEquals(2, countSessions());

		final List<DatabaseSnapshot> snapshots = new ArrayList<DatabaseSnapshot>();
		for(int i = 0; i < 20; ++i)
			snapshots.add(mDatabase.openSnapshot());
		assertEquals(21, countSessions());
		for(DatabaseSnapshot snapshot : snapshots) {
			snapshot.close();
			snapshot.close(); // Must not return the connection twice
		}
		assertEquals(9, countSessions());
		storeVersion(1);
		mDatabase.commit();
		assertEquals("1", readVersion());
	}

	@Test public void testClosedSnapshot() {
		final DatabaseSnapshot snapshot = mDatabase.openSnapshot();
		final Trust trust = getAll(snapshot, Trust.class).next();
		snapshot.close();
		assertTrue(snapshot.isClosed());
		snapshot.activate(trust, 1);
		assertEquals("0", get(trust, "mComment"));
		assertClosed(() -> snapshot.activate(get(trust, "mTruster"), 1));
		assertClosed(() -> getVersion(snapshot));
		assertFalse(mDatabase.isClosed());
	}

	private void assertClosed(Runnable reader) {
		try {
			reader.run();
			fail();
		} catch(RuntimeException e) {
			assertTrue(mDatabase.isDatabaseFailure(e));
		}
	}

	@Test public void testCloseOfTheDatabaseClosesSnapshots() throws Exception {
		final DatabaseSnapshot snapshot = mDatabase.openSnapshot();
		mDatabase.openSnapshot().close();
		mDatabase.close();
		assertTrue(snapshot.isClosed());
		assertClosed(() -> getVersion(snapshot));
		assertClosed(() -> mDatabase.openSnapshot());
		snapshot.close();
		open(); // Fails if a connection is still open
		assertEquals("0", readVersion());
	}

	/** While threads open snapshots, none may stay open. */
	@Test public void testCloseWhileThreadsAreReading() throws Exception {
		for(int i = 0; i < 20; ++i) {
			final List<Future<?>> readers = new ArrayList<Future<?>>();
			for(int j = 0; j < 4; ++j) {
				readers.add(mThreads.submit(() -> {
					while(true)
						assertEquals("0", readVersion());
				}));
			}
			Thread.sleep(mRandom.nextInt(10));
			mDatabase.close();
			for(Future<?> reader : readers) {
				try {
					get(reader);
					fail();
				} catch(ExecutionException e) {
					if(!mDatabase.isDatabaseFailure(e.getCause()))
						throw e;
				}
			}
			open();
		}
	}

	/** H2 closes the database if it cannot write. */
	private void closeByError() throws Exception {
		mDatabase.getConnection().execute("SHUTDOWN IMMEDIATELY");
	}

	/** The reader opens the file again before the writer notices the error. */
	@Test public void testSnapshotAfterAnError() throws Exception {
		mDatabase.openSnapshot().close(); // Its connection cannot be used again
		final DatabaseSnapshot old = mDatabase.openSnapshot();
		storeVersion(1);
		closeByError();
		assertClosed(() -> getVersion(old));
		old.close();

		assertEquals("0", readVersion());
		assertClosed(() -> mDatabase.commit());
		try(DatabaseSnapshot snapshot = mDatabase.openSnapshot()) {
			mDatabase.rollback();
			storeVersion(2);
			mDatabase.commit();
			assertEquals("0", getVersion(snapshot));
			assertEquals("2", readVersion());
		}
	}

	@Test public void testErrorsWhileThreadsAreReading() throws Exception {
		final int errors = 20;
		final List<Future<?>> readers = new ArrayList<Future<?>>();
		for(int i = 0; i < 4; ++i) {
			readers.add(mThreads.submit(() -> {
				for(int version = 0; version < errors; ) {
					try {
						version = Integer.parseInt(readVersion());
					} catch(DatabaseException e) { }
				}
			}));
		}
		for(int version = 1; version <= errors; ++version) {
			storeVersion(-1);
			Thread.sleep(mRandom.nextInt(5));
			closeByError();
			mDatabase.rollback();
			storeVersion(version);
			mDatabase.commit();
		}
		for(Future<?> reader : readers)
			get(reader);
		assertEquals("" + errors, getVersion(mDatabase));
	}

}
