/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust;

import static java.util.Arrays.asList;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Date;
import java.util.TreeSet;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import plugins.WebOfTrust.database.Database;
import plugins.WebOfTrust.database.h2.H2Database;
import plugins.WebOfTrust.tnr.dbfixture.DatabaseContentDump;

/**
 * Tests that {@link WebOfTrust} replaces a db4o database by a {@link H2Database} when it opens it,
 * and continues with the db4o one if that fails. {@link DatabaseMigrationTest} tests the copying
 * itself. The databases of older formats are tested by {@link DatabaseFormat7SafetyTest} and by
 * plugins.WebOfTrust.tnr.DatabaseUpgradeFromFormat7Test, if they run with the H2 database. */
public final class DatabaseMigrationAtStartupTest extends AbstractJUnit4BaseTest {

	private String mPreviousTestDatabase;

	private File mDb4oFile;

	/** The content of the db4o database which {@link #setUp()} creates. */
	private String mContent;

	@Before public void setUp() throws Exception {
		mPreviousTestDatabase = System.getProperty(WebOfTrust.TEST_DATABASE_PROPERTY);
		mDb4oFile = new File(mTempFolder.newFolder(), WebOfTrust.DATABASE_FILENAME);

		WebOfTrust wot = open("db4o", Db4oDatabase.class);
		wot.createOwnIdentity(getRandomInsertURI(), "first", true, null);
		wot.createOwnIdentity(getRandomInsertURI(), "second", true, null);
		mContent = close(wot);
	}

	@After public void restoreTestDatabase() {
		if(mPreviousTestDatabase != null)
			System.setProperty(WebOfTrust.TEST_DATABASE_PROPERTY, mPreviousTestDatabase);
		else
			System.clearProperty(WebOfTrust.TEST_DATABASE_PROPERTY);
	}

	private WebOfTrust open(String testDatabase, Class<? extends Database> expected) {
		System.setProperty(WebOfTrust.TEST_DATABASE_PROPERTY, testDatabase);
		final WebOfTrust result = new WebOfTrust(mDb4oFile.getPath());
		assertEquals(expected, result.getDatabase().getClass());
		return result;
	}

	/** @return The content of the database. */
	private static String close(WebOfTrust wot) throws Exception {
		assertTrue(wot.verifyDatabaseIntegrity());
		assertTrue(wot.verifyAndCorrectStoredScores());
		final String result = DatabaseContentDump.dumpAll(wot);
		wot.terminate();
		assertTrue(wot.isTerminated());
		return result;
	}

	private void assertFiles(String... names) {
		assertEquals(new TreeSet<String>(asList(names)),
			new TreeSet<String>(asList(mDb4oFile.getParentFile().list())));
	}

	@Test public void testDb4oDatabaseIsCopiedOnce() throws Exception {
		WebOfTrust wot = open("h2", H2Database.class);
		assertFiles("WebOfTrust.db4o", "WebOfTrust.mv.db", "WebOfTrust.mv.db.copied-from");
		wot.createOwnIdentity(getRandomInsertURI(), "third", true, null);
		final String content = close(wot);
		assertFalse(mContent.equals(content));

		// If it was copied again the third identity would be missing.
		assertEquals(content, close(open("h2", H2Database.class)));
		assertFiles("WebOfTrust.db4o", "WebOfTrust.mv.db", "WebOfTrust.mv.db.copied-from");
		// An older version of WebOfTrust can still use the previous content.
		assertEquals(mContent, close(open("db4o", Db4oDatabase.class)));
	}

	@Test public void testContentIsTheSame() throws Exception {
		assertEquals(mContent, close(open("h2", H2Database.class)));
	}

	@Test public void testNewDatabaseIsNotDb4o() throws Exception {
		assertTrue(mDb4oFile.delete());
		close(open("h2", H2Database.class));
		assertFiles("WebOfTrust.mv.db");
	}

	/** The deleted objects stay in the unused space of the file until it is defragmented. {@link WebOfTrust#deleteOwnIdentity(String)} shall
	 *  cause that at the next start, see {@link Configuration#scheduleDefragmentationWithoutCommit()}. */
	@Test public void testPrivateKeyOfDeletedIdentityIsRemovedFromFile() throws Exception {
		final File file = DatabaseMigration.getFile(mDb4oFile);
		WebOfTrust wot = open("h2", H2Database.class);
		// So one deleted identity is not enough to make the file smaller anyway when it is closed.
		for(int i = 0; i < 100; ++i)
			wot.createOwnIdentity(getRandomInsertURI(), "other" + i, true, null);
		final OwnIdentity identity = wot.createOwnIdentity(getRandomInsertURI(), "deleted", true, null);
		final String id = identity.getID();
		final String privateKey = identity.getInsertURI().toString().split("[@,]")[1];
		close(wot);
		assertTrue(contains(file, privateKey));

		wot = open("h2", H2Database.class);
		wot.deleteOwnIdentity(id);
		assertEquals(new Date(0), wot.getConfig().getLastDefragDate());
		final String content = close(wot);
		wot = open("h2", H2Database.class);
		assertFalse(contains(file, privateKey));
		assertTrue(wot.getConfig().getLastDefragDate().after(new Date(0)));
		assertEquals(content.replaceAll("mLastDefragDate.*", ""), close(wot).replaceAll("mLastDefragDate.*", ""));
	}

	/** @return True if the file contains a part of the key. H2 may have compressed the file, which splits the key. */
	private static boolean contains(File file, String key) throws IOException {
		final int partLength = 10;
		final String content = new String(Files.readAllBytes(file.toPath()), StandardCharsets.ISO_8859_1);
		for(int i = 0; i + partLength <= key.length(); ++i) {
			if(content.contains(key.substring(i, i + partLength)))
				return true;
		}
		return false;
	}

	/** For example by tools/wotutil. */
	@Test public void testH2DatabaseCanBeOpenedByItsFileName() throws Exception {
		WebOfTrust wot = open("h2", H2Database.class);
		wot.createOwnIdentity(getRandomInsertURI(), "third", true, null);
		final String content = close(wot);

		mDb4oFile = DatabaseMigration.getFile(mDb4oFile);
		assertEquals(content, close(open("h2", H2Database.class)));
		assertFiles("WebOfTrust.db4o", "WebOfTrust.mv.db", "WebOfTrust.mv.db.copied-from");
	}

	/** If copying fails WebOfTrust must work with db4o, and copy at the next start. */
	@Test public void testDb4oDatabaseIsUsedIfCopyingFails() throws Exception {
		// Cannot be replaced by the temporary file of the copy, because it is not empty.
		final File obstacle = new File(mDb4oFile.getParentFile(),
			DatabaseMigration.INCOMPLETE_FILE_PREFIX + "WebOfTrust.mv.db");
		final File fileInObstacle = new File(obstacle, "file");
		assertTrue(obstacle.mkdir());
		assertTrue(fileInObstacle.createNewFile());

		WebOfTrust wot = open("h2", Db4oDatabase.class);
		assertFiles("WebOfTrust.db4o", obstacle.getName());
		assertEquals(mContent, DatabaseContentDump.dumpAll(wot));
		wot.createOwnIdentity(getRandomInsertURI(), "third", true, null);
		final String content = close(wot);
		assertFalse(mContent.equals(content));

		assertTrue(fileInObstacle.delete());
		assertTrue(obstacle.delete());
		assertEquals(content, close(open("h2", H2Database.class)));
		assertFiles("WebOfTrust.db4o", "WebOfTrust.mv.db", "WebOfTrust.mv.db.copied-from");
	}

	/** If the user goes back to an older version of WebOfTrust, and then to this one again, what
	 *  was done meanwhile must not be lost. */
	@Test public void testDatabaseOfOlderVersionIsCopiedAgain() throws Exception {
		close(open("h2", H2Database.class));

		WebOfTrust wot = open("db4o", Db4oDatabase.class);
		wot.createOwnIdentity(getRandomInsertURI(), "third", true, null);
		final String content = close(wot);
		// The resolution of the dates of the files can be low.
		assertTrue(mDb4oFile.setLastModified(System.currentTimeMillis() + 10 * 1000));

		assertEquals(content, close(open("h2", H2Database.class)));
		assertFiles("WebOfTrust.db4o", "WebOfTrust.mv.db", "WebOfTrust.mv.db.copied-from",
			"WebOfTrust.mv.db" + DatabaseMigration.REPLACED_FILE_EXTENSION);
	}

	/** Each test uses several databases, and checks them in {@link #close(WebOfTrust)}. */
	@Override protected WebOfTrust getWebOfTrust() {
		return null;
	}

}
