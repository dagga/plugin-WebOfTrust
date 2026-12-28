/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database.h2;

import static org.junit.Assert.*;
import static plugins.WebOfTrust.database.h2.PersistentObjects.create;
import static plugins.WebOfTrust.database.h2.PersistentObjects.get;
import static plugins.WebOfTrust.database.h2.PersistentObjects.set;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.Trust;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.database.DatabaseSnapshot;
import plugins.WebOfTrust.database.Query;

/** Tests that the file stays small, see {@link FileCompactor}. */
public final class H2FileSizeTest extends AbstractJUnit4BaseTest {

	private File mFile;

	private H2Database mDatabase;

	private List<Trust> mTrusts;

	@Before public void setUp() throws Exception {
		mFile = new File(mTempFolder.newFolder(), "test" + H2Database.FILE_EXTENSION);
		mDatabase = H2Database.open(mFile, PersistentObjects.CLASSES);
		mTrusts = new ArrayList<Trust>();
		for(int i = 0; i < 3000; ++i) {
			mTrusts.add(create(Trust.class, "mID", i + "@" + mRandom.nextLong()));
			mDatabase.store(mTrusts.get(i));
		}
		mDatabase.commit();
	}

	@After public void tearDown() {
		mDatabase.close();
	}

	@Override protected WebOfTrust getWebOfTrust() {
		return null;
	}

	private void changeRandomTrusts(int commits, int changesPerCommit) {
		for(int i = 0; i < commits; ++i) {
			for(int j = 0; j < changesPerCommit; ++j) {
				final Trust trust = mTrusts.get(mRandom.nextInt(mTrusts.size()));
				set(trust, "mID", mRandom.nextInt(3000) + "@" + mRandom.nextLong());
				mDatabase.store(trust);
			}
			mDatabase.commit();
		}
	}

	private long countWrites() throws Exception {
		final ResultSet row = mDatabase.getConnection().query("SELECT SETTING_VALUE FROM "
			+ "INFORMATION_SCHEMA.SETTINGS WHERE SETTING_NAME = 'info.FILE_WRITE'");
		try {
			assertTrue(row.next());
			return row.getLong(1);
		} finally {
			row.close();
		}
	}

	@Test public void testFileStaysSmall() {
		long maxLength = 0;
		for(int i = 0; i < 10; ++i) {
			changeRandomTrusts(50, 20);
			maxLength = Math.max(maxLength, mFile.length());
		}
		mDatabase.close();
		final long length = mFile.length();
		assertTrue(maxLength + " bytes before closing, " + length + " afterwards",
			maxLength < 6 * length);
		assertTrue("Length: " + length, length < 600 * 1000);
	}

	/** While it is open the space of what it can read is not used again. */
	@Test public void testFileStaysSmallAfterASnapshotWasOpen() {
		try(DatabaseSnapshot snapshot = mDatabase.openSnapshot()) {
			changeRandomTrusts(300, 20);
			// It would be 80 MB if each commit copied the old pages again
			assertTrue("Length: " + mFile.length(), mFile.length() < 40 * 1000 * 1000);
		}
		changeRandomTrusts(100, 20);
		assertTrue("Length: " + mFile.length(), mFile.length() < 3 * 1000 * 1000);
	}

	/** If the node is never shut down but only killed, the file must not stay large. */
	@Test public void testFileIsMadeSmallWhenItIsOpenedAfterACrash() throws Exception {
		mDatabase.openSnapshot();
		changeRandomTrusts(100, 20);
		mDatabase.getConnection().execute("SHUTDOWN IMMEDIATELY");
		mDatabase.close();
		assertTrue("Length: " + mFile.length(), mFile.length() > 3 * 1000 * 1000);

		mDatabase = H2Database.open(mFile, PersistentObjects.CLASSES);
		assertTrue("Length: " + mFile.length(), mFile.length() < 1000 * 1000);
		final Query query = mDatabase.query();
		query.constrain(Trust.class);
		final Set<Object> expected = new HashSet<Object>();
		for(Trust trust : mTrusts)
			expected.add(get(trust, "mID"));
		for(Trust trust : query.<Trust>execute())
			assertTrue(expected.remove(get(trust, "mID")));
		assertEquals(0, expected.size());
	}

	/** The objects may contain private keys. */
	@Test public void testDefragmentedFileDoesNotContainDeletedObjects() throws Exception {
		final String id = "Deleted" + mRandom.nextLong();
		set(mTrusts.get(0), "mID", id);
		mDatabase.store(mTrusts.get(0));
		mDatabase.commit();
		mDatabase.close();
		mDatabase = H2Database.open(mFile, PersistentObjects.CLASSES);
		final Query query = mDatabase.query();
		query.constrain(Trust.class);
		query.descend("mID").constrain(id);
		mDatabase.delete(query.<Trust>execute().next());
		mDatabase.commit();
		mDatabase.close();
		assertTrue("This test needs a file from which it was not removed", contains(id));

		mDatabase = H2Database.open(mFile, PersistentObjects.CLASSES);
		assertTrue(mDatabase.closeAndDefragment());
		assertTrue(mDatabase.isClosed());
		assertFalse(contains(id));
		mDatabase = H2Database.open(mFile, PersistentObjects.CLASSES);
		final Query all = mDatabase.query();
		all.constrain(Trust.class);
		assertEquals(mTrusts.size() - 1, all.execute().size());
	}

	private boolean contains(String string) throws Exception {
		return new String(Files.readAllBytes(mFile.toPath()), StandardCharsets.ISO_8859_1).contains(string);
	}

	/** Getting IDs for new objects made H2 write all changed pages, again and again. */
	@Test public void testLargeTransactionIsWrittenOnce() throws Exception {
		final long writes = countWrites();
		for(int i = 0; i < 2000; ++i)
			mDatabase.store(create(Trust.class, "mID", i + "@" + mRandom.nextLong()));
		assertEquals(writes, countWrites());
		mDatabase.commit();
		assertTrue(countWrites() > writes);
	}

}
