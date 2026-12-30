/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static java.util.Arrays.asList;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeFalse;
import static org.junit.Assume.assumeTrue;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashSet;

import org.junit.Test;

import plugins.WebOfTrust.tnr.GoldenFiles;
import plugins.WebOfTrust.tnr.dbfixture.DatabaseContentDump;

/**
 * Safety net for users' databases: The upgrade of database format version 7, which is the format
 * of the release build0021, to the current format only works in one direction. Thus before
 * upgrading, {@link WebOfTrust#runPlugin(freenet.pluginmanager.PluginRespirator)} copies the
 * database file to a backup next to it, see {@link Db4oDatabaseFile#backupDatabaseBeforeUpgrade(File,
 * int)}. With that backup the user can go back to the release.
 * If the backup cannot be created the upgrade must be refused WITHOUT modifying the database.
 *
 * The unit test constructor {@link WebOfTrust#WebOfTrust(String)} does not upgrade, it must
 * refuse old databases without modifying them.
 *
 * The test opens copies of the format 7 fixtures of the non-regression tests (see
 * test/fixtures/db/README.txt), the fixtures themselves are never modified.
 * The full content of the upgraded database is checked by the non-regression test
 * plugins.WebOfTrust.tnr.DatabaseUpgradeFromFormat7Test. */
public final class DatabaseFormat7SafetyTest extends AbstractDatabaseFileNodeTest {

	private static final String FIXTURE_BUILD0021 = "db/wot-format7-build0021.db4o";

	private static final String FIXTURE_NEXT = "db/wot-format7-next.db4o";

	private static final String BACKUP_NAME
		= WebOfTrust.DATABASE_FILENAME + Db4oDatabaseFile.DATABASE_UPGRADE_BACKUP_SUFFIX + "7";


	@Test public void testBuild0021DatabaseIsBackedUpAndUpgraded() throws Exception {
		assertBackedUpAndUpgraded(FIXTURE_BUILD0021);
	}

	@Test public void testNextDatabaseIsBackedUpAndUpgraded() throws Exception {
		assertBackedUpAndUpgraded(FIXTURE_NEXT);
	}

	private void assertBackedUpAndUpgraded(String fixture) throws Exception {
		File source = getFixture(fixture);
		File database = installDatabase(source);
		File backup = new File(database.getParentFile(), BACKUP_NAME);
		assertFalse(backup.exists());

		WebOfTrust wot = loadWoT();
		assertEquals(WebOfTrust.DATABASE_FORMAT_VERSION, wot.getConfig().getDatabaseFormatVersion());
		assertEquals(database.getAbsoluteFile(), wot.getDatabaseFile().getAbsoluteFile());

		// The backup is an exact copy of the database before the upgrade.
		assertTrue(backup.isFile());
		assertEquals(source.length(), backup.length());
		assertArrayEquals(sha256(source), sha256(backup));
		// No temporary file of the backup is left behind.
		assertEquals(new HashSet<String>(asList(database.getName(), backup.getName())),
			databaseFilesIn(database.getParentFile()));

		WebOfTrust reopened = unloadWoTAndReopenDatabase();
		reopened.terminate();
		// The upgraded database is a different file. On Windows it cannot be read while it is open.
		assertFalse(Arrays.equals(sha256(source), sha256(database)));
		// Restarting WoT with the upgraded database does not create another backup.
		loadWoT();
		unloadWoT();
		HashSet<String> expectedFiles
			= new HashSet<String>(asList(database.getName(), backup.getName()));
		// Restarting it with the H2 database has copied the upgraded database to that.
		if(!"db4o".equals(System.getProperty(WebOfTrust.TEST_DATABASE_PROPERTY))) {
			String copy = DatabaseMigration.getFile(database).getName();
			expectedFiles.add(copy);
			expectedFiles.add(copy + DatabaseMigration.FINGERPRINT_FILE_EXTENSION);
		}
		assertEquals(expectedFiles, databaseFilesIn(database.getParentFile()));
		assertArrayEquals(sha256(source), sha256(backup));
	}

	/** An existing backup, e.g. of a previous attempt to upgrade, is never overwritten. */
	@Test public void testExistingBackupIsNotOverwritten() throws Exception {
		File source = getFixture(FIXTURE_BUILD0021);
		File database = installDatabase(source);
		File oldBackup = new File(database.getParentFile(), BACKUP_NAME);
		byte[] oldBackupContent = "Backup of a previous attempt".getBytes("UTF-8");
		write(oldBackup, oldBackupContent);

		loadWoT();

		assertArrayEquals(oldBackupContent, read(oldBackup));
		File newBackup = new File(database.getParentFile(), BACKUP_NAME + "-2");
		assertArrayEquals(sha256(source), sha256(newBackup));
		assertEquals(
			new HashSet<String>(asList(database.getName(), oldBackup.getName(),
				newBackup.getName())),
			databaseFilesIn(database.getParentFile()));

		unloadWoTAndReopenDatabase().terminate();
	}

	/**
	 * If the backup cannot be written, here because the directory is not writable, WoT must not
	 * load, and the database must not be modified. Once the backup can be written WoT must then
	 * be able to upgrade the very same database. */
	@Test public void testFailedBackupRefusesUpgradeAndLeavesDatabaseUnchanged() throws Exception {
		File source = getFixture(FIXTURE_BUILD0021);
		File database = installDatabase(source);
		File directory = database.getParentFile();
		long lastModified = database.lastModified();

		assumeTrue("Not possible on Windows", directory.setWritable(false, false));
		try {
			// Root can write to read-only directories, the test cannot work then.
			assumeFalse("Running as root?", directory.canWrite()
				&& new File(directory, "probe").createNewFile());

			assertNull("WoT must not load without a backup", tryLoadWoT());
		} finally {
			assertTrue(directory.setWritable(true, true));
		}

		assertEquals(source.length(), database.length());
		assertArrayEquals(sha256(source), sha256(database));
		assertEquals(lastModified, database.lastModified());
		// No backup, defragmentation backup, temporary file or lock file was created.
		assertEquals(asList(database.getName()), asList(directory.list()));
		// It is still a format 7 database with the content of the fixture.
		assertEquals(DatabaseContentDump.dumpStoredClasses(copyFixture(FIXTURE_BUILD0021)),
			DatabaseContentDump.dumpStoredClasses(database));

		// The failed attempt did not break anything.
		WebOfTrust wot = loadWoT();
		assertEquals(WebOfTrust.DATABASE_FORMAT_VERSION, wot.getConfig().getDatabaseFormatVersion());
		assertArrayEquals(sha256(source), sha256(new File(directory, BACKUP_NAME)));
		unloadWoTAndReopenDatabase().terminate();
	}

	/**
	 * If Java may not use enough memory for the upgrade, WoT must not load, and neither modify
	 * the database nor leave a backup behind: Each failed attempt would leave one otherwise.
	 * Once the memory suffices WoT must upgrade the very same database. */
	@Test public void testTooSmallHeapRefusesUpgradeAndLeavesDatabaseUnchanged() throws Exception {
		File source = getFixture(FIXTURE_BUILD0021);
		File database = installDatabase(source);
		File directory = database.getParentFile();
		long lastModified = database.lastModified();

		System.setProperty(Db4oDatabaseFile.UPGRADE_MAX_HEAP_TEST_PROPERTY,
			Long.toString(Db4oDatabaseFile.UPGRADE_HEAP_BASE - 1));
		try {
			assertNull("WoT must not upgrade with too little memory", tryLoadWoT());
			// Also not at the next attempt.
			assertNull(tryLoadWoT());
		} finally {
			System.clearProperty(Db4oDatabaseFile.UPGRADE_MAX_HEAP_TEST_PROPERTY);
		}

		assertArrayEquals(sha256(source), sha256(database));
		assertEquals(lastModified, database.lastModified());
		assertEquals(asList(database.getName()), asList(directory.list()));

		WebOfTrust wot = loadWoT();
		assertEquals(WebOfTrust.DATABASE_FORMAT_VERSION, wot.getConfig().getDatabaseFormatVersion());
		assertArrayEquals(sha256(source), sha256(new File(directory, BACKUP_NAME)));
		unloadWoTAndReopenDatabase().terminate();
	}

	/** The memory which the upgrade needs, calibrated on the measurements of GitHub issue #7. */
	@Test public void testHeapNeededForUpgrade() {
		final long mebibyte = 1024 * 1024;
		// 369136 Trusts: Succeeded with -Xmx512m, whose Runtime.maxMemory() was 494 MiB, and
		// ran out of memory with -Xmx384m.
		long measured = Db4oDatabaseFile.getHeapNeededForUpgrade(369136);
		assertTrue(measured <= 494 * mebibyte);
		assertTrue(measured > 384 * mebibyte);
		Db4oDatabaseFile.checkHeapForUpgrade(369136, 494 * mebibyte, 7);
		Db4oDatabaseFile.checkHeapForUpgrade(369136, Long.MAX_VALUE, 7);
		// Small databases need little memory.
		Db4oDatabaseFile.checkHeapForUpgrade(0, 64 * mebibyte, 7);
		Db4oDatabaseFile.checkHeapForUpgrade(10000, 128 * mebibyte, 7);

		try {
			Db4oDatabaseFile.checkHeapForUpgrade(369136, 370 * mebibyte, 7);
			fail("Must refuse");
		} catch(UnsupportedOperationException e) {
			String message = e.getMessage();
			assertTrue(message, message.contains(" 7 "));
			assertTrue(message, message.contains("369136 trust values"));
			assertTrue(message, message.contains("about 451 MiB"));
			assertTrue(message, message.contains("maximum is 370 MiB"));
			assertTrue(message, message.contains("not changed"));
			assertTrue(message, message.contains("wrapper.java.maxmemory=512"));
		}
	}

	/** The backup function itself: Copies, never overwrites, refuses if it cannot. */
	@Test public void testBackupDatabaseBeforeUpgrade() throws Exception {
		File database = new File(mTempFolder.newFolder(), WebOfTrust.DATABASE_FILENAME);
		assertTrue(copyFixture(FIXTURE_BUILD0021).renameTo(database));
		File directory = database.getParentFile();
		byte[] hash = sha256(database);
		long lastModified = database.lastModified();

		File first = Db4oDatabaseFile.backupDatabaseBeforeUpgrade(database, 7);
		assertEquals(new File(directory, BACKUP_NAME), first);
		File second = Db4oDatabaseFile.backupDatabaseBeforeUpgrade(database, 7);
		assertEquals(new File(directory, BACKUP_NAME + "-2"), second);
		File third = Db4oDatabaseFile.backupDatabaseBeforeUpgrade(database, 7);
		assertEquals(new File(directory, BACKUP_NAME + "-3"), third);
		File otherFormat = Db4oDatabaseFile.backupDatabaseBeforeUpgrade(database, 5);
		assertEquals(new File(directory,
			WebOfTrust.DATABASE_FILENAME + Db4oDatabaseFile.DATABASE_UPGRADE_BACKUP_SUFFIX + "5"),
			otherFormat);
		for(File backup : asList(first, second, third, otherFormat))
			assertArrayEquals(hash, sha256(backup));
		assertArrayEquals(hash, sha256(database));
		assertEquals(lastModified, database.lastModified());
		assertEquals(5, directory.list().length);

		// All names taken: Refuse instead of overwriting.
		for(int i = 4; i <= Db4oDatabaseFile.DATABASE_UPGRADE_BACKUP_MAX_COUNT; ++i)
			assertTrue(new File(directory, BACKUP_NAME + "-" + i).createNewFile());
		try {
			Db4oDatabaseFile.backupDatabaseBeforeUpgrade(database, 7);
			fail("Must refuse if all backup names are taken");
		} catch(IOException e) {
			assertTrue(e.getMessage(), e.getMessage().contains(BACKUP_NAME));
		}
		assertArrayEquals(hash, sha256(first));
		assertEquals(Db4oDatabaseFile.DATABASE_UPGRADE_BACKUP_MAX_COUNT + 2, directory.list().length);

		// A missing database cannot be copied.
		try {
			Db4oDatabaseFile.backupDatabaseBeforeUpgrade(new File(directory, "missing.db4o"), 7);
			fail("Must refuse to back up a missing file");
		} catch(IOException e) {}
		assertEquals(Db4oDatabaseFile.DATABASE_UPGRADE_BACKUP_MAX_COUNT + 2, directory.list().length);
	}

	/** The unit test constructor does not upgrade: It refuses old databases unchanged. */
	@Test public void testUnitTestConstructorRefusesBuild0021DatabaseUnchanged() throws Exception {
		assertRefusedAndUnchanged(FIXTURE_BUILD0021);
	}

	@Test public void testUnitTestConstructorRefusesNextDatabaseUnchanged() throws Exception {
		assertRefusedAndUnchanged(FIXTURE_NEXT);
	}

	/** Opening it a second time must fail the same way: The first attempt must not have left
	 *  e.g. a partially upgraded database or a defragmentation backup behind. */
	@Test public void testUnitTestConstructorRepeatedOpeningIsRefusedAndUnchanged()
			throws Exception {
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
		WebOfTrust wot = constructEmptyWebOfTrust();
		assertEquals(WebOfTrust.DATABASE_FORMAT_VERSION,
			wot.getConfig().getDatabaseFormatVersion());
		File database = wot.getDatabaseFile();
		wot.terminate();

		wot = new WebOfTrust(database.getPath());
		assertEquals(WebOfTrust.DATABASE_FORMAT_VERSION,
			wot.getConfig().getDatabaseFormatVersion());
		wot.terminate();
		// The current format is not backed up.
		assertEquals(1, database.getParentFile().list().length);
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
		// No backup, defragmentation backup or other file was created next to the database.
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
			fail("The unit test constructor must not open a database of format version 7");
		} catch(RuntimeException e) {
			assertTrue(e.toString(), e.getMessage().contains("7"));
		}
	}

	/** @return The names of the files in the given directory which belong to the database, i.e.
	 *      without the directories of e.g. the IdentityFileDiskQueue. */
	private static HashSet<String> databaseFilesIn(File directory) {
		HashSet<String> result = new HashSet<String>();
		for(File f : directory.listFiles()) {
			if(f.isFile())
				result.add(f.getName());
		}
		return result;
	}

	private static File getFixture(String fixture) {
		File source = GoldenFiles.getFile(fixture);
		assertTrue("Fixture missing: " + source, source.isFile());
		return source;
	}

	/** @return A copy of the given fixture in a new temporary directory. */
	private File copyFixture(String fixture) throws IOException {
		File source = getFixture(fixture);
		File copy = DatabaseContentDump.copy(source, mTempFolder.newFolder());
		assertArrayEquals(sha256(source), sha256(copy));
		assertFalse(copy.equals(source));
		return copy;
	}

	private static void write(File file, byte[] content) throws IOException {
		FileOutputStream out = new FileOutputStream(file);
		try {
			out.write(content);
		} finally {
			out.close();
		}
	}

	private static byte[] read(File file) throws IOException {
		byte[] result = new byte[(int)file.length()];
		InputStream in = new FileInputStream(file);
		try {
			int offset = 0;
			int read;
			while(offset < result.length
					&& (read = in.read(result, offset, result.length - offset)) > 0)
				offset += read;
			assertEquals(result.length, offset);
		} finally {
			in.close();
		}
		return result;
	}

	private static byte[] sha256(File file) throws IOException {
		assertNotNull(file);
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
