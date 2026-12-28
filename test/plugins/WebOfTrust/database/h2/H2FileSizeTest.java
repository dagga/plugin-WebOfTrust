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

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.Trust;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.database.DatabaseSnapshot;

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
