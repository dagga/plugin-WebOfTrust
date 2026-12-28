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
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.db4o.ext.StoredClass;

import freenet.keys.FreenetURI;
import plugins.WebOfTrust.AbstractDatabaseFileNodeTest;
import plugins.WebOfTrust.Db4oDatabase;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.Identity.FetchState;
import plugins.WebOfTrust.Identity.IdentityID;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.Trust;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.database.Database;
import plugins.WebOfTrust.network.input.EditionHint;
import plugins.WebOfTrust.network.input.IdentityDownloaderController;
import plugins.WebOfTrust.tnr.dbfixture.DatabaseContentDump;
import plugins.WebOfTrust.tnr.dbfixture.Format7FixtureGenerator;

/**
 * Non-regression test (TNR) of the database compatibility: Opens databases of format version 7
 * created by the release build0021 and by branch "next" with the current code, see
 * test/fixtures/db/README.txt for how they were created by {@link Format7FixtureGenerator}.
 *
 * On branch "next" the current format is also 7, so this tests "open a release database with the
 * new code": the content must be unchanged and the database must stay usable.
 * On the IdentityFetcher rewrite branch the format is 8 and the database is upgraded by
 * {@link WebOfTrust#runPlugin(freenet.pluginmanager.PluginRespirator)}, so this test loads WoT
 * into a node as a real plugin, with the fixture as its database ("variant A" of
 * test/fixtures/db/EXPECTED-DIFFERENCES-rewrite.md, which also lists the expected differences).
 * The unit test constructor {@link WebOfTrust#WebOfTrust(String)} does not upgrade databases.
 *
 * Loading WoT into a node creates the seed identities, and the OwnIdentity created by
 * {@link #mutate(WebOfTrust)} then trusts them. They are not part of the fixture, so the dumps
 * leave out every line which mentions a seed, see {@link #dump(WebOfTrust)}.
 *
 * The fixtures are copied to a temporary directory before being opened, they are never
 * modified. */
public final class DatabaseUpgradeFromFormat7Test extends AbstractDatabaseFileNodeTest {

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

	/** Beginning of the ERROR which the Score computation logs if the state of the
	 *  IdentityDownloaders doesn't match the Score database, see
	 *  WebOfTrust.computeAllScoresWithoutCommit(): "Correcting wrong IdentityFetcher shouldFetch
	 *  state" with getShouldFetchState(), "Correcting wrong IdentityDownloader state" with
	 *  IdentityDownloader.selfTest(). */
	static final String WRONG_FETCHER_STATE_ERROR = "Correcting wrong Identity";

	private final ErrorLogRecorder mErrors = new ErrorLogRecorder();

	@Before public void installErrorLogRecorder() {
		mErrors.install();
	}

	@After public void uninstallErrorLogRecorder() {
		mErrors.uninstall();
	}

	/** @return A copy of the given fixture in a new temporary directory. */
	private File copyFixture(String fixture) throws IOException {
		File source = GoldenFiles.getFile(fixture);
		assertTrue("Fixture missing: " + source, source.isFile());
		return DatabaseContentDump.copy(source, mTempFolder.newFolder());
	}

	/** Puts a copy of the given fixture in place as the database of WoT and loads WoT, which
	 *  upgrades it. */
	private WebOfTrust loadWoTWithFixture(String fixture) throws IOException {
		installDatabase(GoldenFiles.getFile(fixture));
		return loadWoT();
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

	@Test public void testOpenBuild0021Database() throws Exception {
		assertOpenedDatabase(loadWoTWithFixture(FIXTURE_BUILD0021));
		assertReopenedDatabase();
	}

	@Test public void testOpenNextDatabase() throws Exception {
		assertOpenedDatabase(loadWoTWithFixture(FIXTURE_NEXT));
		assertReopenedDatabase();
	}

	private void assertOpenedDatabase(WebOfTrust wot) throws Exception {
		assertEquals(WebOfTrust.DATABASE_FORMAT_VERSION, wot.getConfig().getDatabaseFormatVersion());
		GoldenFiles.assertMatches(GOLDEN_DUMP, dump(wot));
		// The upgrade deletes the commands of the legacy IdentityFetcher.
		assertEquals(0, countFetcherCommands(wot.getDatabase()));
		assertConstantRandomPadInitialized(wot);
		// Format 8 relies on the date of the last fetch being set for fetched editions.
		for(Identity i : wot.getAllIdentities()) {
			if(i.getCurrentEditionFetchState() != Identity.FetchState.NotFetched)
				assertFalse(i.toString(), i.getLastFetchedDate().equals(new Date(0)));
		}
		// The upgrade does not know which edition of its trustee each truster had seen.
		for(Trust t : wot.getAllTrusts())
			assertEquals(t.toString(), Long.valueOf(-1), getTrusteeEdition(t));
		assertTrue(wot.verifyDatabaseIntegrity());
		// This is the first Score computation after the upgrade. It also checks whether the
		// IdentityDownloaders download what the Scores say should be downloaded.
		assertTrue(wot.verifyAndCorrectStoredScores());
		// verifyAndCorrectStoredScores() would have corrected wrong Scores: Ensure it did not.
		GoldenFiles.assertMatches(GOLDEN_DUMP, dump(wot));
		assertNoErrorLogged();
	}

	/** Restarting WoT keeps the content of the upgraded database. The upgrade scheduled a
	 *  defragmentation, so the restart also defragments the database. */
	private void assertReopenedDatabase() throws Exception {
		WebOfTrust wot = getWebOfTrust();
		String dump = dump(wot);
		assertEquals(new Date(0), wot.getConfig().getLastDefragDate());

		unloadWoT();
		wot = loadWoT();
		assertEquals(WebOfTrust.DATABASE_FORMAT_VERSION, wot.getConfig().getDatabaseFormatVersion());
		assertTrue("Not defragmented", wot.getConfig().getLastDefragDate().after(new Date(0)));
		assertEquals(dump, dump(wot));
		assertTrue(wot.verifyDatabaseIntegrity());
		assertTrue(wot.verifyAndCorrectStoredScores());
		assertEquals(dump, dump(wot));
		assertNoErrorLogged();

		WebOfTrust reopened = unloadWoTAndReopenDatabase();
		try {
			assertEquals(dump, dump(reopened));
		} finally {
			reopened.terminate();
		}
	}

	private void assertNoErrorLogged() throws Exception {
		List<String> errors = new ArrayList<String>();
		for(String e : mErrors.takeMessages()) {
			if(e.contains(WRONG_FETCHER_STATE_ERROR) || e.startsWith("WebOfTrust: ")
					|| e.startsWith("Db4oDatabase") || e.startsWith("IdentityDownloader"))
				errors.add(e);
		}
		assertEquals(Collections.<String>emptyList(), errors);
	}

	private static int countFetcherCommands(Database db) {
		int count = 0;
		for(StoredClass c : ((Db4oDatabase)db).getContainer().storedClasses()) {
			if(c.getName().startsWith(FETCHER_COMMAND_CLASS_PREFIX))
				count += c.getIDs().length;
		}
		return count;
	}

	/**
	 * {@link DatabaseContentDump#dumpAll(WebOfTrust)} plus the edition of the trustee which each
	 * truster has seen, without the lines which mention a seed identity, see the class JavaDoc. */
	static String dump(WebOfTrust wot) throws Exception {
		Set<String> seeds = getSeedIDs();

		StringBuilder out = new StringBuilder();
		String title = null;
		List<String> lines = new ArrayList<String>();
		String all = DatabaseContentDump.dumpAll(wot) + dumpTrusteeEditions(wot) + "# End (0)\n";
		for(String line : all.split("\n")) {
			if(line.startsWith("# ")) {
				if(title != null) {
					out.append("# ").append(title).append(" (").append(lines.size()).append(")\n");
					for(String l : lines)
						out.append(l).append('\n');
				}
				title = line.substring(2, line.lastIndexOf(" ("));
				lines.clear();
				continue;
			}
			boolean isAboutSeed = false;
			for(String seed : seeds)
				isAboutSeed |= line.contains(seed);
			if(!isAboutSeed)
				lines.add(line);
		}
		return out.toString();
	}

	static Set<String> getSeedIDs() throws Exception {
		Set<String> seeds = new HashSet<String>();
		for(String seed : SeedIdentitiesTest.getSeeds())
			seeds.add(IdentityID.constructAndValidateFromURI(new FreenetURI(seed)).toString());
		return seeds;
	}

	/** Trust.getTrusteeEdition() does not exist on branch "next": Returns "" there. */
	private static String dumpTrusteeEditions(WebOfTrust wot) throws Exception {
		List<String> lines = new ArrayList<String>();
		synchronized(wot) {
			for(Trust t : wot.getAllTrusts()) {
				Long edition = getTrusteeEdition(t);
				if(edition == null)
					return "";
				lines.add(t.getTruster().getID() + " -> " + t.getTrustee().getID()
					+ " trusteeEdition=" + edition);
			}
		}
		Collections.sort(lines);
		StringBuilder out = new StringBuilder();
		out.append("# TrusteeEditions (").append(lines.size()).append(")\n");
		for(String line : lines)
			out.append(line).append('\n');
		return out.toString();
	}

	/** @return Trust.getTrusteeEdition(), or null on branch "next" where it does not exist. */
	private static Long getTrusteeEdition(Trust t) throws Exception {
		Method m;
		try {
			m = Trust.class.getMethod("getTrusteeEdition");
		} catch(NoSuchMethodException e) {
			return null;
		}
		return (Long) m.invoke(t);
	}

	/** Configuration.getConstantRandomPad() was added by format 8, the upgrade generates it. */
	private static void assertConstantRandomPadInitialized(WebOfTrust wot) throws Exception {
		Method m;
		try {
			m = wot.getConfig().getClass().getMethod("getConstantRandomPad");
		} catch(NoSuchMethodException e) {
			return; // Branch "next"
		}
		byte[] pad = (byte[]) m.invoke(wot.getConfig());
		assertEquals(32, pad.length);
		boolean allZero = true;
		for(byte b : pad)
			allZero &= (b == 0);
		assertFalse(allZero);
	}

	/** The opened database is usable: The usual operations work, and the database survives a
	 *  restart. */
	@Test public void testMutationsAfterOpen() throws Exception {
		WebOfTrust wot = loadWoTWithFixture(FIXTURE_BUILD0021);

		mutate(wot);
		assertNoErrorLogged();
		assertTrue(wot.verifyDatabaseIntegrity());
		assertTrue(wot.verifyAndCorrectStoredScores());
		GoldenFiles.assertMatches(GOLDEN_DUMP_AFTER_MUTATIONS, dump(wot));
		assertNoErrorLogged();

		assertReopenedDatabase();
	}

	/**
	 * A was a non-own identity whose trust list was imported from edition 2, then it was restored
	 * as OwnIdentity at edition 4 by the fixture generator. */
	@Test public void testTrusterEditionOfRestoredIdentity() throws Exception {
		WebOfTrust wot = loadWoTWithFixture(FIXTURE_BUILD0021);
		Identity a = wot.getIdentityByURI(Keys.REQUEST_A);
		Identity s = wot.getIdentityByURI(Keys.REQUEST_S);
		Identity c = wot.getIdentityByURI(Keys.REQUEST_C);
		assertTrue(a instanceof OwnIdentity);
		assertEquals(4, Compat.getRawEdition(a));

		// CURRENT BEHAVIOUR, looks like a bug: restoreOwnIdentity() re-creates the given trusts
		// of the formerly non-own identity with the edition of the restore as truster edition,
		// although they were imported from trust list edition 2.
		assertEquals(4, wot.getTrust(a, s).getTrusterEdition());
		assertEquals(4, wot.getTrust(a, c).getTrusterEdition());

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
		wot.getXMLTransformer().importIdentity(a.getRequestURI().setSuggestedEdition(4),
			new ByteArrayInputStream(xml.getBytes("UTF-8")));
		assertEquals(2, wot.getTrust(a, s).getValue());
		// CURRENT BEHAVIOUR, looks like a bug: The trust to C should have been removed.
		assertEquals(15, wot.getTrust(a, c).getValue());
		assertEquals(4, wot.getTrust(a, c).getTrusterEdition());
		assertTrue(wot.verifyDatabaseIntegrity());
		assertTrue(wot.verifyAndCorrectStoredScores());
		assertNoErrorLogged();

		unloadWoTAndReopenDatabase().terminate();
	}

	/**
	 * Edition 2 of M1 failed parsing. The upgrade calls Identity.markForRefetch() upon M1 without
	 * notifying the IdentityDownloaders, see WebOfTrust.upgradeDatabaseFormatVersion7(): They
	 * are not started yet and build their state from the database at start(). So they must
	 * download it again from the decreased edition nevertheless:
	 * - M1 is trusted directly by the OwnIdentity O, so the IdentityDownloaderFast downloads it
	 *   from its {@link Identity#getNextEditionToFetch()} on. selfTest() checks that.
	 * - The IdentityDownloaderSlow accepts the EditionHints of trust lists downloaded after the
	 *   upgrade for every edition above the decreased {@link Identity#getLastFetchedEdition()}.
	 *   Without markForRefetch() the hint for edition 1 would be ignored as edition 2 was
	 *   fetched already. */
	@Test public void testParsingFailedIdentityIsRefetched() throws Exception {
		WebOfTrust wot = loadWoTWithFixture(FIXTURE_BUILD0021);
		IdentityDownloaderController downloaders = wot.getIdentityDownloaderController();
		synchronized(wot) {
		synchronized(downloaders) {
			Identity m1 = wot.getIdentityByURI(Keys.REQUEST_M1);
			assertEquals(FetchState.NotFetched, m1.getCurrentEditionFetchState());
			assertEquals(0, m1.getLastFetchedEdition());
			assertEquals(1, m1.getNextEditionToFetch());
			assertTrue(downloaders.selfTest(m1));
		}}
		
		// S has a capacity of 40, so it may give hints. The hint for edition 0 is not stored as
		// that edition was fetched, the one for edition 1 is.
		int stored = storedHints(wot);
		new IdentityXml("S", true).trust(Keys.REQUEST_M1, 0, 100, "").importAs(wot,
			Keys.REQUEST_S, 4);
		assertEquals(stored, storedHints(wot));
		new IdentityXml("S", true).trust(Keys.REQUEST_M1, 1, 100, "").importAs(wot,
			Keys.REQUEST_S, 5);
		// Counts the stored hints, not the queued ones: The IdentityDownloaderSlow may already
		// have tried to download it, which fails in this network of a single node.
		assertEquals(stored + 1, storedHints(wot));
		
		assertTrue(wot.verifyDatabaseIntegrity());
		assertTrue(wot.verifyAndCorrectStoredScores());
		assertNoErrorLogged();
	}

	/** @return The number of {@link EditionHint}s which the IdentityDownloaderSlow has stored
	 *  in this session. */
	private static int storedHints(WebOfTrust wot) {
		IdentityDownloaderController downloaders = wot.getIdentityDownloaderController();
		synchronized(wot) {
		synchronized(downloaders) {
			return downloaders.getIdentityDownloaderSlow().new IdentityDownloaderSlowStatistics()
				.mTotalQueuedDownloadsInSession;
		}}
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
