/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr;

import static java.util.Arrays.asList;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import freenet.keys.FreenetURI;
import freenet.support.Logger;
import freenet.support.Logger.LogLevel;
import freenet.support.LoggerHook;
import plugins.WebOfTrust.AbstractDatabaseFileNodeTest;
import plugins.WebOfTrust.Configuration;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.Score;
import plugins.WebOfTrust.Trust;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.database.Database;
import plugins.WebOfTrust.database.h2.H2Database;
import plugins.WebOfTrust.database.Query;
import plugins.WebOfTrust.tnr.dbfixture.DatabaseContentDump;
import plugins.WebOfTrust.tnr.dbfixture.Format7FixtureGenerator;

/**
 * Non-regression test (TNR) of the upgrade of databases of the format versions older than 7, the
 * format of build0021. There are no fixtures created by the old WoT versions which used them, so
 * this test derives databases of format 4, 5 and 6 from the format 7 fixture of
 * {@link DatabaseUpgradeFromFormat7Test} by undoing what the upgrade functions of those formats
 * do, see {@link #createDatabaseOfFormat(int, boolean)}:
 * - Format &lt;= 6: The dates of the last defragmentation and Score verification don't exist.
 * - Format &lt;= 5: The URIs of the identities are stored as {@link FreenetURI} objects, not as
 *   String.
 * - Format &lt;= 4: Optionally, a non-own {@link Identity} duplicates an {@link OwnIdentity}, the
 *   aftermath of https://bugs.freenetproject.org/view.php?id=6207 which the upgrade of format 4
 *   repairs.
 * - Format 1: {@link Trust}s and {@link Score}s have no ID.
 * The upgrade must produce the same database content as the upgrade of the format 7 fixture.
 *
 * Databases of format 3 and older are not supported anymore, see GitHub issue #12 /
 * https://bugs.freenetproject.org/view.php?id=6129: WoT must refuse them without modifying
 * them. The same derivation is used to create them: Before the upgrade code was removed, they
 * were upgraded to the same content as the format 7 fixture. */
public final class DatabaseUpgradeFromOldFormatsTest extends AbstractDatabaseFileNodeTest {

	/** Expected content of the format 4 database with a duplicate of O after the upgrade. */
	static final String GOLDEN_DUMP_DUPLICATE = "db/wot-format4-duplicate-ownidentity.dump.txt";

	private final ErrorLogRecorder mErrors = new ErrorLogRecorder();

	@Before public void installErrorLogRecorder() {
		mErrors.install();
	}

	@After public void uninstallErrorLogRecorder() {
		mErrors.uninstall();
	}

	@Test public void testUpgradeFromFormat6() throws Exception {
		assertUpgradedLikeFormat7(6);
	}

	@Test public void testUpgradeFromFormat5() throws Exception {
		assertUpgradedLikeFormat7(5);
	}

	@Test public void testUpgradeFromFormat4() throws Exception {
		assertUpgradedLikeFormat7(4);
	}

	/** The first start only upgrades the db4o database, the second one copies it to H2. */
	@Test public void testUpgradeFromFormat4ThenCopyToH2() throws Exception {
		final String property = "WOT_test_database";
		final String previousValue = System.getProperty(property);
		System.setProperty(property, "h2");
		try {
			WebOfTrust wot = loadWoTWithDatabase(createDatabaseOfFormat(4, false), 4);
			assertFalse(wot.getDatabase() instanceof H2Database);
			unloadWoT();

			wot = loadWoT();
			assertTrue(wot.getDatabase() instanceof H2Database);
			GoldenFiles.assertMatches(DatabaseUpgradeFromFormat7Test.GOLDEN_DUMP,
				DatabaseUpgradeFromFormat7Test.dump(wot));
			assertTrue(wot.verifyDatabaseIntegrity());
			assertTrue(wot.verifyAndCorrectStoredScores());
			assertNoErrorLogged();
		} finally {
			if(previousValue != null)
				System.setProperty(property, previousValue);
			else
				System.clearProperty(property);
		}
	}

	/** GitHub issue #12: The upgrade code of format 3 and older was removed. */
	@Test public void testFormat3IsRefusedUnchanged() throws Exception {
		assertRefusedUnchanged(3);
	}

	@Test public void testFormat2IsRefusedUnchanged() throws Exception {
		assertRefusedUnchanged(2);
	}

	@Test public void testFormat1IsRefusedUnchanged() throws Exception {
		assertRefusedUnchanged(1);
	}

	/** Control: The derivation of {@link #createDatabaseOfFormat(int, boolean)} with format 7
	 *  produces a database which upgrades like the fixture itself. */
	@Test public void testUpgradeFromDerivedFormat7() throws Exception {
		assertUpgradedLikeFormat7(7);
	}

	/**
	 * The upgrade of format 4 deletes OwnIdentitys which have a non-own duplicate and restores
	 * them from the non-own one, see WebOfTrust.upgradeDatabaseFormatVersion4(). The restored
	 * OwnIdentity has lost the trusts which the deleted one gave, which changes the Scores.
	 * 
	 * The deletion and restoring compute all Scores while the IdentityDownloaders are not
	 * started yet, so the Score computation logs that their state is wrong for the other
	 * OwnIdentitys E and F, and "corrects" it. That is harmless: IdentityDownloaderController.start()
	 * then computes their state from the database, which the test checks. */
	@Test public void testUpgradeFromFormat4WithDuplicateOwnIdentity() throws Exception {
		File source = createDatabaseOfFormat(4, true);
		WebOfTrust wot = loadWoTWithDatabase(source, 4);
		List<String> errors = takeRelevantErrors();
		assertEquals(errors.toString(), 4, errors.size());
		for(String e : errors) {
			assertTrue(e, e.startsWith("WebOfTrust: Correcting wrong IdentityDownloader state")
				|| e.startsWith("IdentityDownloaderFast: selfTest(): Download state is false"));
			assertTrue(e, e.contains("mNickname: E;") || e.contains(
				Format7FixtureGenerator.REQUEST_F.substring("USK@".length(),
				Format7FixtureGenerator.REQUEST_F.indexOf(','))));
		}

		Identity o = wot.getIdentityByURI(Keys.REQUEST_O);
		assertTrue(o instanceof OwnIdentity);
		assertEquals(0, wot.getGivenTrusts(o).size());
		assertUpgradedContent(wot, GOLDEN_DUMP_DUPLICATE);
	}

	/**
	 * Both the node and the unit test constructor must refuse a database of the given format
	 * without modifying it and without creating any file, with a message which tells the user
	 * what to do. */
	private void assertRefusedUnchanged(int format) throws Exception {
		File source = createDatabaseOfFormat(format, false);
		byte[] hash = sha256(source);

		File copy = DatabaseContentDump.copy(source, mTempFolder.newFolder());
		long lastModified = copy.lastModified();
		try {
			new WebOfTrust(copy.getPath()).terminate();
			fail("The unit test constructor must refuse format " + format);
		} catch(UnsupportedOperationException e) {
			assertTooOldMessage(format, copy, e.getMessage());
		}
		assertArrayEquals(hash, sha256(copy));
		assertEquals(lastModified, copy.lastModified());
		assertEquals(asList(copy.getName()), asList(copy.getParentFile().list()));

		File database = installDatabase(source);
		lastModified = database.lastModified();
		StartupErrorRecorder startupError = new StartupErrorRecorder();
		Logger.globalAddHook(startupError);
		try {
			assertNull("WoT must not load", tryLoadWoT());
		} finally {
			Logger.globalRemoveHook(startupError);
		}
		// The node shows the message of the exception to the user, see
		// PluginManager.PluginLoadFailedUserAlert.
		assertNotNull(startupError.mError);
		assertTrue(startupError.mError.toString(),
			startupError.mError instanceof UnsupportedOperationException);
		assertTooOldMessage(format, database, startupError.mError.getMessage());

		assertArrayEquals(hash, sha256(database));
		assertEquals(lastModified, database.lastModified());
		// No backup, defragmentation backup, temporary file or lock file was created.
		List<String> files = new ArrayList<String>();
		for(File f : database.getParentFile().listFiles()) {
			if(f.isFile())
				files.add(f.getName());
		}
		assertEquals(asList(database.getName()), files);
		// The database was not opened for writing, so it is still of the given format.
		assertEquals(DatabaseContentDump.dumpStoredClasses(copy),
			DatabaseContentDump.dumpStoredClasses(database));
		assertEquals(asList("WebOfTrust: Error during startup"), takeRelevantErrors());
	}

	private static void assertTooOldMessage(int format, File database, String message) {
		assertEquals(
			"The format version of your WoT database is " + format + ". It is too old: This "
			+ "version of the WoT plugin can only upgrade format version 4 and newer. The "
			+ "database was not changed. To keep your identities and trust values, load WoT "
			+ "0.4.5 build0021 once, which upgrades the database to format version 7, then load "
			+ "this version. Or move the database file away to start with a new database: "
			+ database, message);
	}

	/** Records the exception with which {@link WebOfTrust#runPlugin(
	 *  freenet.pluginmanager.PluginRespirator)} fails. */
	private static final class StartupErrorRecorder extends LoggerHook {
		volatile Throwable mError;

		StartupErrorRecorder() {
			super(LogLevel.ERROR);
		}

		@Override public void log(Object o, Class<?> source, String message, Throwable e,
				LogLevel priority) {
			if(o instanceof WebOfTrust && "Error during startup".equals(message))
				mError = e;
		}
	}

	private void assertUpgradedLikeFormat7(int format) throws Exception {
		File source = createDatabaseOfFormat(format, false);
		WebOfTrust wot = loadWoTWithDatabase(source, format);
		assertUpgradedContent(wot, DatabaseUpgradeFromFormat7Test.GOLDEN_DUMP);
	}

	/**
	 * Installs the given database of the given format, loads WoT, which upgrades it, and checks
	 * the backup of the database before the upgrade. */
	private WebOfTrust loadWoTWithDatabase(File source, int format) throws Exception {
		File database = installDatabase(source);
		WebOfTrust wot = loadWoT();
		assertEquals(WebOfTrust.DATABASE_FORMAT_VERSION,
			wot.getConfig().getDatabaseFormatVersion());

		File backup = new File(database.getParentFile(),
			database.getName() + ".backup-format" + format);
		assertArrayEquals(sha256(source), sha256(backup));
		return wot;
	}

	private void assertUpgradedContent(WebOfTrust wot, String golden) throws Exception {
		GoldenFiles.assertMatches(golden, DatabaseUpgradeFromFormat7Test.dump(wot));
		Database db = wot.getDatabase();
		// The upgrade of format 5 converts all FreenetURI objects to String.
		assertEquals(0,
			DatabaseContentDump.countStoredInstances(db, FreenetURI.class.getName()));
		for(Identity i : wot.getAllIdentities()) {
			assertNull(getField(i, Identity.class, "mRequestURI"));
			if(i instanceof OwnIdentity)
				assertNull(getField(i, OwnIdentity.class, "mInsertURI"));
		}
		// The upgrade of format 6 initializes the dates.
		assertNotNull(wot.getConfig().getLastDefragDate());
		assertNotNull(wot.getConfig().getLastVerificationOfScoresDate());

		assertTrue(wot.verifyDatabaseIntegrity());
		assertTrue(wot.verifyAndCorrectStoredScores());
		GoldenFiles.assertMatches(golden, DatabaseUpgradeFromFormat7Test.dump(wot));
		assertNoErrorLogged();

		String dump = DatabaseUpgradeFromFormat7Test.dump(wot);
		WebOfTrust reopened = unloadWoTAndReopenDatabase();
		try {
			assertEquals(dump, DatabaseUpgradeFromFormat7Test.dump(reopened));
		} finally {
			reopened.terminate();
		}
	}

	private void assertNoErrorLogged() {
		assertEquals(Collections.<String>emptyList(), takeRelevantErrors());
	}

	/** @return The ERRORs logged by WoT since the previous call. */
	private List<String> takeRelevantErrors() {
		List<String> errors = new ArrayList<String>();
		for(String e : mErrors.takeMessages()) {
			if(e.contains(DatabaseUpgradeFromFormat7Test.WRONG_FETCHER_STATE_ERROR)
					|| e.startsWith("WebOfTrust: ")
					|| e.startsWith("Db4oDatabase") || e.startsWith("IdentityDownloader"))
				errors.add(e);
		}
		return errors;
	}

	/**
	 * @return A copy of the format 7 fixture of build0021 in a new temporary directory, modified
	 *     to look like a database of the given format version, see the class JavaDoc.
	 * @param duplicateOwnIdentity If true, adds a non-own Identity with the ID of the
	 *     OwnIdentity O. Only for format 4 and older. */
	@SuppressWarnings("deprecation")
	private File createDatabaseOfFormat(int format, boolean duplicateOwnIdentity)
			throws Exception {
		assertTrue(format <= 7);
		assertTrue(!duplicateOwnIdentity || format <= 4);
		File source = GoldenFiles.getFile(DatabaseUpgradeFromFormat7Test.FIXTURE_BUILD0021);
		File database = DatabaseContentDump.copy(source, mTempFolder.newFolder());

		// A WebOfTrust which is not started, only as the WebOfTrustInterface of the duplicate
		// Identity.
		WebOfTrust wot = new WebOfTrust();
		Database db = openDb4oDatabase(database);
		try {
			setField(wot, WebOfTrust.class, "mDB", db);

			Configuration c = querySingle(db, Configuration.class);
			db.activate(c, 4);
			assertEquals(7, getField(c, Configuration.class, "mDatabaseFormatVersion"));
			setField(c, Configuration.class, "mDatabaseFormatVersion", format);
			if(format <= 6) {
				setField(c, Configuration.class, "mLastDefragDate", null);
				setField(c, Configuration.class, "mLastVerificationOfScoresDate", null);
			}
			db.store(c);

			if(format <= 1) {
				for(Class<?> clazz : asList(Trust.class, Score.class)) {
					for(Object o : queryAll(db, clazz)) {
						db.activate(o, 1);
						assertNotNull(getField(o, clazz, "mID"));
						setField(o, clazz, "mID", null);
						db.store(o);
					}
				}
			}

			List<Identity> identities = queryAll(db, Identity.class);
			if(duplicateOwnIdentity) {
				Identity duplicate = new Identity(wot, Keys.REQUEST_O, "O", true);
				identities.add(duplicate);
			}

			for(Identity i : identities) {
				db.activate(i, 4);
				if(format <= 5) {
					convertToFreenetURI(i, Identity.class, "mRequestURIString", "mRequestURI");
					if(i instanceof OwnIdentity) {
						convertToFreenetURI(i, OwnIdentity.class, "mInsertURIString",
							"mInsertURI");
					}
				}
				db.store(i);
			}
			db.commit();

			assertEquals(format <= 5 ? identities.size() + queryAll(db, OwnIdentity.class).size()
				: 0, DatabaseContentDump.countStoredInstances(db, FreenetURI.class.getName()));
		} finally {
			db.close();
		}
		return database;
	}

	private static void convertToFreenetURI(Object o, Class<?> c, String stringField,
			String uriField) throws Exception {
		String uri = (String) getField(o, c, stringField);
		assertNotNull(uri);
		assertNull(getField(o, c, uriField));
		setField(o, c, uriField, new FreenetURI(uri));
		setField(o, c, stringField, null);
	}

	private static <T> T querySingle(Database db, Class<T> c) {
		List<T> result = queryAll(db, c);
		assertEquals(1, result.size());
		return result.get(0);
	}

	private static <T> List<T> queryAll(Database db, Class<T> c) {
		Query q = db.query();
		q.constrain(c);
		return q.<T>execute().toList();
	}

	private static Object getField(Object o, Class<?> c, String name) throws Exception {
		Field f = c.getDeclaredField(name);
		f.setAccessible(true);
		return f.get(o);
	}

	private static void setField(Object o, Class<?> c, String name, Object value)
			throws Exception {
		Field f = c.getDeclaredField(name);
		f.setAccessible(true);
		f.set(o, value);
	}

	static byte[] sha256(File file) throws Exception {
		MessageDigest digest = MessageDigest.getInstance("SHA-256");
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
