/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;

import org.junit.Test;

import com.db4o.ext.ExtObjectContainer;
import com.db4o.ext.StoredClass;

import freenet.keys.FreenetURI;
import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.tnr.dbfixture.DatabaseContentDump;
import plugins.WebOfTrust.tnr.dbfixture.Format7FixtureGenerator;

/**
 * Non-regression test (TNR) of the database compatibility: Opens databases of format version 7
 * created by the release build0021 and by branch "next" with the current code, see
 * test/fixtures/db/README.txt for how they were created by {@link Format7FixtureGenerator}.
 *
 * On branch "next" the current format is also 7, so this tests "open a release database with the
 * new code": the content must be unchanged and the database must stay usable.
 * On the IdentityFetcher rewrite branch the format is 8 and the database must be upgraded, see
 * test/fixtures/db/EXPECTED-DIFFERENCES-rewrite.md for how to run this test there and for the
 * expected differences.
 *
 * The fixtures are copied to a temporary directory before being opened, they are never
 * modified. */
public final class DatabaseUpgradeFromFormat7Test extends AbstractJUnit4BaseTest {

	static final String FIXTURE_BUILD0021 = "db/wot-format7-build0021.db4o";
	static final String FIXTURE_NEXT = "db/wot-format7-next.db4o";

	/** Expected content of both fixtures after opening them. */
	static final String GOLDEN_DUMP = "db/wot-format7-build0021.dump.txt";
	/** Expected raw content of both fixture files, i.e. before opening them with WoT. */
	static final String GOLDEN_STORED_CLASSES = "db/wot-format7-build0021.stored-classes.txt";
	/** Expected content after {@link #mutate(WebOfTrust)}. */
	static final String GOLDEN_DUMP_AFTER_MUTATIONS
		= "db/wot-format7-build0021.after-mutations.dump.txt";

	/** Format version of the fixtures. */
	static final int FIXTURE_FORMAT_VERSION = 7;

	/** Prefix of the names of the classes of the commands of the legacy IdentityFetcher. */
	static final String FETCHER_COMMAND_CLASS_PREFIX = "plugins.WebOfTrust.IdentityFetcher$";

	private WebOfTrust mWoT;

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	/** @return A copy of the given fixture in a new temporary directory. */
	private File copyFixture(String fixture) throws IOException {
		File source = GoldenFiles.getFile(fixture);
		assertTrue("Fixture missing: " + source, source.isFile());
		return DatabaseContentDump.copy(source, mTempFolder.newFolder());
	}

	/** The raw fixture files contain what the generator created, including the pending commands
	 *  of the IdentityFetcher which are deleted when opening the database. The fixtures of
	 *  build0021 and of "next" contain the same objects. */
	@Test public void testFixtureFilesRawContent() throws IOException {
		String build0021 = DatabaseContentDump.dumpStoredClasses(copyFixture(FIXTURE_BUILD0021));
		GoldenFiles.assertMatches(GOLDEN_STORED_CLASSES, build0021);
		String next = DatabaseContentDump.dumpStoredClasses(copyFixture(FIXTURE_NEXT));
		assertEquals(build0021, next);
		assertTrue(build0021.contains(FETCHER_COMMAND_CLASS_PREFIX + "StartFetchCommand"));
	}

	@Test public void testOpenBuild0021Database() throws IOException {
		mWoT = new WebOfTrust(copyFixture(FIXTURE_BUILD0021).getPath());
		assertOpenedDatabase(mWoT);
	}

	@Test public void testOpenNextDatabase() throws IOException {
		mWoT = new WebOfTrust(copyFixture(FIXTURE_NEXT).getPath());
		assertOpenedDatabase(mWoT);
	}

	private static void assertOpenedDatabase(WebOfTrust wot) {
		assertEquals(FIXTURE_FORMAT_VERSION, wot.getConfig().getDatabaseFormatVersion());
		GoldenFiles.assertMatches(GOLDEN_DUMP, DatabaseContentDump.dumpAll(wot));
		// The constructor of the unit tests starts the IdentityFetcher which deletes all its
		// commands. It cannot create new ones as it has no node.
		assertEquals(0, countFetcherCommands(wot.getDatabase()));
		assertTrue(wot.verifyDatabaseIntegrity());
		assertTrue(wot.verifyAndCorrectStoredScores());
		// verifyAndCorrectStoredScores() would have corrected wrong Scores: Ensure it did not.
		GoldenFiles.assertMatches(GOLDEN_DUMP, DatabaseContentDump.dumpAll(wot));
	}

	private static int countFetcherCommands(ExtObjectContainer db) {
		int count = 0;
		for(StoredClass c : db.storedClasses()) {
			if(c.getName().startsWith(FETCHER_COMMAND_CLASS_PREFIX))
				count += c.getIDs().length;
		}
		return count;
	}

	/** The opened database is usable: The usual operations work, and the database survives a
	 *  restart. The {@code @After} function of the base class verifies the integrity once more
	 *  after reopening it. */
	@Test public void testMutationsAfterOpen() throws Exception {
		File database = copyFixture(FIXTURE_BUILD0021);
		mWoT = new WebOfTrust(database.getPath());

		mutate(mWoT);
		assertTrue(mWoT.verifyDatabaseIntegrity());
		assertTrue(mWoT.verifyAndCorrectStoredScores());
		String dump = DatabaseContentDump.dumpAll(mWoT);
		GoldenFiles.assertMatches(GOLDEN_DUMP_AFTER_MUTATIONS, dump);

		mWoT.terminate();
		assertTrue(mWoT.isTerminated());
		mWoT = new WebOfTrust(database.getPath());
		assertEquals(FIXTURE_FORMAT_VERSION, mWoT.getConfig().getDatabaseFormatVersion());
		assertEquals(dump, DatabaseContentDump.dumpAll(mWoT));
	}

	/**
	 * A was a non-own identity whose trust list was imported from edition 2, then it was restored
	 * as OwnIdentity at edition 4 by the fixture generator. */
	@Test public void testTrusterEditionOfRestoredIdentity() throws Exception {
		mWoT = new WebOfTrust(copyFixture(FIXTURE_BUILD0021).getPath());
		Identity a = mWoT.getIdentityByURI(Keys.REQUEST_A);
		Identity s = mWoT.getIdentityByURI(Keys.REQUEST_S);
		Identity c = mWoT.getIdentityByURI(Keys.REQUEST_C);
		assertTrue(a instanceof OwnIdentity);
		assertEquals(4, Compat.getRawEdition(a));

		// CURRENT BEHAVIOUR, looks like a bug: restoreOwnIdentity() re-creates the given trusts
		// of the formerly non-own identity with the edition of the restore as truster edition,
		// although they were imported from trust list edition 2.
		assertEquals(4, mWoT.getTrust(a, s).getTrusterEdition());
		assertEquals(4, mWoT.getTrust(a, c).getTrusterEdition());

		// Consequence: When edition 4 of A is fetched, XMLTransformer only removes the given
		// trusts of a *different* edition, so the trust to C which is not in edition 4 survives.
		String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"no\"?>\n"
			+ "<WebOfTrust Version=\"1\">\n"
			+ "<Identity Name=\"A\" PublishesTrustList=\"true\" Version=\"1\">\n"
			+ "<TrustList>\n"
			+ "<Trust Comment=\"S from A, edition 4\" Identity=\""
			+ new FreenetURI(Keys.REQUEST_S).setSuggestedEdition(3) + "\" Value=\"2\"/>\n"
			+ "</TrustList>\n"
			+ "</Identity>\n"
			+ "</WebOfTrust>\n";
		mWoT.getXMLTransformer().importIdentity(a.getRequestURI().setSuggestedEdition(4),
			new ByteArrayInputStream(xml.getBytes("UTF-8")));
		assertEquals(2, mWoT.getTrust(a, s).getValue());
		// CURRENT BEHAVIOUR, looks like a bug: The trust to C should have been removed.
		assertEquals(15, mWoT.getTrust(a, c).getValue());
		assertEquals(4, mWoT.getTrust(a, c).getTrusterEdition());
		assertTrue(mWoT.verifyDatabaseIntegrity());
		assertTrue(mWoT.verifyAndCorrectStoredScores());
	}

	/** Uses the public API to modify the identities, trusts and puzzles of all kinds which the
	 *  fixture contains. */
	private static void mutate(WebOfTrust wot) throws Exception {
		String o = wot.getIdentityByURI(Keys.REQUEST_O).getID();
		String e = wot.getIdentityByURI(Keys.REQUEST_E).getID();
		String c = wot.getIdentityByURI(Keys.REQUEST_C).getID();
		String m1 = wot.getIdentityByURI(Keys.REQUEST_M1).getID();
		String m3 = wot.getIdentityByURI(Keys.REQUEST_M3).getID();
		Identity s = wot.getIdentityByURI(Keys.REQUEST_S);

		// Trusts: new, changed, removed.
		wot.setTrust(o, m3, (byte)33, "M3 after the upgrade");
		wot.setTrust(o, c, (byte)60, "C changed after the upgrade");
		wot.removeTrust(o, m1);

		// OwnIdentitys: create, restore an unknown one, restore the deleted B, delete E.
		OwnIdentity g = wot.createOwnIdentity(
			new FreenetURI(Format7FixtureGenerator.INSERT_G), "G", true, "TNR");
		wot.setTrust(g.getID(), s.getID(), (byte)-30, "G distrusts S");
		wot.restoreOwnIdentity(new FreenetURI(Format7FixtureGenerator.INSERT_N).setSuggestedEdition(5));
		wot.restoreOwnIdentity(new FreenetURI(Keys.INSERT_B).setSuggestedEdition(1));
		wot.deleteOwnIdentity(e);

		// A new edition of S: Its trust list replaces the old one. H is not in it anymore.
		String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"no\"?>\n"
			+ "<WebOfTrust Version=\"1\">\n"
			+ "<Identity Name=\"S\" PublishesTrustList=\"true\" Version=\"1\">\n"
			+ "<Context Name=\"Introduction\"/>\n"
			+ "<TrustList>\n"
			+ "<Trust Comment=\"M3 from S\" Identity=\""
			+ new FreenetURI(Keys.REQUEST_M3).setSuggestedEdition(9) + "\" Value=\"-7\"/>\n"
			+ "<Trust Comment=\"C still spams\" Identity=\""
			+ new FreenetURI(Keys.REQUEST_C).setSuggestedEdition(4) + "\" Value=\"-60\"/>\n"
			+ "</TrustList>\n"
			+ "</Identity>\n"
			+ "</WebOfTrust>\n";
		wot.getXMLTransformer().importIdentity(s.getRequestURI().setSuggestedEdition(4),
			new ByteArrayInputStream(xml.getBytes("UTF-8")));
		assertEquals(4, Compat.getRawEdition(wot.getIdentityByID(s.getID())));

		assertTrue(wot.getIdentityByID(g.getID()) instanceof OwnIdentity);
		assertTrue(wot.getIdentityByURI(Keys.REQUEST_B) instanceof OwnIdentity);
		assertFalse(wot.getIdentityByID(e) instanceof OwnIdentity);
	}

}
