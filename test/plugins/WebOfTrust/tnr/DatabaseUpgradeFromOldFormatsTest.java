/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr;

import static java.util.Arrays.asList;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.db4o.Db4o;
import com.db4o.ObjectSet;
import com.db4o.ext.ExtObjectContainer;
import com.db4o.query.Query;

import freenet.keys.FreenetURI;
import plugins.WebOfTrust.AbstractDatabaseFileNodeTest;
import plugins.WebOfTrust.Configuration;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.Score;
import plugins.WebOfTrust.Trust;
import plugins.WebOfTrust.WebOfTrust;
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
 * them. */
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

	@Test public void testUpgradeFromFormat3() throws Exception {
		assertUpgradedLikeFormat7(3);
	}

	@Test public void testUpgradeFromFormat2() throws Exception {
		assertUpgradedLikeFormat7(2);
	}

	@Test public void testUpgradeFromFormat1() throws Exception {
		assertUpgradedLikeFormat7(1);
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
		ExtObjectContainer db = wot.getDatabase();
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
					|| e.startsWith("WebOfTrust: ") || e.startsWith("IdentityDownloader"))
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

		// A WebOfTrust which is not started, only for the configuration of db4o, and as the
		// WebOfTrustInterface of the duplicate Identity.
		WebOfTrust wot = new WebOfTrust();
		Method getConfiguration = WebOfTrust.class.getDeclaredMethod(
			"getNewDatabaseConfiguration", boolean.class);
		getConfiguration.setAccessible(true);
		com.db4o.config.Configuration config
			= (com.db4o.config.Configuration) getConfiguration.invoke(wot, false);
		ExtObjectContainer db = Db4o.openFile(config, database.getAbsolutePath()).ext();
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

	private static <T> T querySingle(ExtObjectContainer db, Class<T> c) {
		List<T> result = queryAll(db, c);
		assertEquals(1, result.size());
		return result.get(0);
	}

	@SuppressWarnings("unchecked")
	private static <T> List<T> queryAll(ExtObjectContainer db, Class<T> c) {
		Query q = db.query();
		q.constrain(c);
		return new ArrayList<T>((ObjectSet<T>) q.execute());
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
