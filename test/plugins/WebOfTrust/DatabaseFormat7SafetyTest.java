/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

import org.junit.Test;

import plugins.WebOfTrust.tnr.GoldenFiles;
import plugins.WebOfTrust.tnr.dbfixture.DatabaseContentDump;

/**
 * Safety net for users' databases: The upgrade of database format version 7, which is the format
 * of the release build0021, to the current format is not implemented yet, see
 * {@link WebOfTrust#upgradeDatabaseFormatVersion7()}. Opening a format 7 database must thus fail
 * WITHOUT modifying the database file, so a user who tries a build of this code can go back to
 * the release with the very same database.
 *
 * The test opens copies of the format 7 fixtures of the non-regression tests (see
 * test/fixtures/db/README.txt), the fixtures themselves are never modified.
 *
 * It uses the unit test constructor {@link WebOfTrust#WebOfTrust(String)}. That and
 * {@link WebOfTrust#runPlugin(freenet.pluginmanager.PluginRespirator)} both open the database
 * through the same function, which refuses the database before anything else touches it. */
public final class DatabaseFormat7SafetyTest extends AbstractJUnit4BaseTest {

	private static final String FIXTURE_BUILD0021 = "db/wot-format7-build0021.db4o";

	private static final String FIXTURE_NEXT = "db/wot-format7-next.db4o";

	private WebOfTrust mWoT = null;

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	@Test public void testBuild0021DatabaseIsRefusedAndUnchanged() throws Exception {
		assertRefusedAndUnchanged(FIXTURE_BUILD0021);
	}

	@Test public void testNextDatabaseIsRefusedAndUnchanged() throws Exception {
		assertRefusedAndUnchanged(FIXTURE_NEXT);
	}

	/** Opening it a second time must fail the same way: The first attempt must not have left
	 *  e.g. a partially upgraded database or a defragmentation backup behind. */
	@Test public void testRepeatedOpeningIsRefusedAndUnchanged() throws Exception {
		File database = copyFixture(FIXTURE_BUILD0021);
		byte[] hash = sha256(database);
		long length = database.length();

		for(int i = 0; i < 3; ++i)
			assertRefused(database);

		assertEquals(length, database.length());
		assertArrayEquals(hash, sha256(database));
		assertEquals(1, database.getParentFile().list().length);
	}

	/** Control: A new database of the current format must still be created and opened. */
	@Test public void testCurrentFormatIsAccepted() throws Exception {
		mWoT = constructEmptyWebOfTrust();
		assertEquals(WebOfTrust.DATABASE_FORMAT_VERSION,
			mWoT.getConfig().getDatabaseFormatVersion());
		File database = mWoT.getDatabaseFile();
		mWoT.terminate();

		mWoT = new WebOfTrust(database.getPath());
		assertEquals(WebOfTrust.DATABASE_FORMAT_VERSION,
			mWoT.getConfig().getDatabaseFormatVersion());
	}

	private void assertRefusedAndUnchanged(String fixture) throws Exception {
		File database = copyFixture(fixture);
		byte[] hash = sha256(database);
		long length = database.length();
		long lastModified = database.lastModified();

		assertRefused(database);

		assertEquals(length, database.length());
		assertArrayEquals(hash, sha256(database));
		assertEquals(lastModified, database.lastModified());
		// No defragmentation backup or other file was created next to the database.
		assertEquals(1, database.getParentFile().list().length);

		// It is still a format 7 database which the fixture's own test can read.
		assertEquals(
			DatabaseContentDump.dumpStoredClasses(copyFixture(fixture)),
			DatabaseContentDump.dumpStoredClasses(database));
	}

	private static void assertRefused(File database) {
		try {
			WebOfTrust wot = new WebOfTrust(database.getPath());
			wot.terminate();
			fail("A database of format version 7 must not be opened");
		} catch(RuntimeException e) {
			assertTrue(e.toString(), e.getMessage().contains("7"));
		}
	}

	/** @return A copy of the given fixture in a new temporary directory. */
	private File copyFixture(String fixture) throws IOException {
		File source = GoldenFiles.getFile(fixture);
		assertTrue("Fixture missing: " + source, source.isFile());
		File copy = DatabaseContentDump.copy(source, mTempFolder.newFolder());
		assertArrayEquals(sha256(source), sha256(copy));
		assertFalse(copy.equals(source));
		return copy;
	}

	private static byte[] sha256(File file) throws IOException {
		MessageDigest digest;
		try {
			digest = MessageDigest.getInstance("SHA-256");
		} catch(NoSuchAlgorithmException e) {
			throw new RuntimeException(e); // Every Java implementation must support SHA-256
		}
		InputStream in = new FileInputStream(file);
		try {
			byte[] buffer = new byte[64 * 1024];
			int read;
			while((read = in.read(buffer)) > 0)
				digest.update(buffer, 0, read);
		} finally {
			in.close();
		}
		return digest.digest();
	}
}
