/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr;

import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.util.List;

import org.junit.Test;

import freenet.keys.FreenetURI;
import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.Score;
import plugins.WebOfTrust.Trust;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.exceptions.NotInTrustTreeException;
import plugins.WebOfTrust.exceptions.NotTrustedException;
import plugins.WebOfTrust.exceptions.UnknownIdentityException;

/**
 * Non-regression test (TNR) T6: Characterizes which edition hints are accepted when importing a
 * trust list with XMLTransformer.importIdentity(), and when importing the solution of an
 * introduction puzzle with XMLTransformer.importIntroduction().
 * Related Mantis issues: 6470 (edition hints stored when they shouldn't), 6930 (edition hints of
 * puzzle solvers not used).
 *
 * A truster T, whose (bestScore, bestCapacity) is set up to be in one of several classes,
 * publishes a trust list with an edition hint in {-1, 0, lower, equal, higher} than the current
 * hint 5 of a known trustee K, and with the same hint for an unknown trustee U.
 * Pinned per case: Is the import done at all, is U created, the hints, editions and FetchStates
 * of K and U, the trusts given by T, the IdentityFetcher commands.
 *
 * Rules on branch "next" (XMLTransformer.importIdentity()): The import only happens if
 * shouldFetchIdentity(T), i.e. bestScore >= 0 or bestCapacity > 0. Hints of known trustees are
 * accepted only if bestScore > 0 (or T is an OwnIdentity) and only if they increase the hint
 * (Identity.setNewEditionHint()). Unknown trustees are only created if bestCapacity > 0, with the
 * hint max(hint, 0) by the Identity constructor - regardless of bestScore.
 * The rewrite branch has different rules, see
 * test/fixtures/hints/EXPECTED-DIFFERENCES-rewrite.md. Its output is pinned in the
 * hints/*.rewrite.txt files: the import does not change Identity.getLatestEditionHint() and
 * stores no IdentityFetcher commands there, it passes the hints as EditionHint objects to the
 * IdentityDownloaders, which these golden files do not show. XMLTransformerTrustListImportTest
 * and IdentityDownloaderSlowTest test some of the rewrite's rules (hints of -1, hints about
 * OwnIdentitys, sources losing their capacity); the acceptance of hints of a truster with
 * bestScore &lt;= 0 and bestCapacity &gt; 0 is not tested there.
 *
 * Each case uses a fresh database. */
public final class EditionHintImportTest extends AbstractJUnit4BaseTest {

	private static final long KNOWN_HINT = 5;

	private static final long[] HINTS = { -1, 0, 3, KNOWN_HINT, 8 };

	private static final String[] HINT_NAMES = { "-1", "0", "lower(3)", "equal(5)", "higher(8)" };

	/** The truster T. */
	private static final String URI_T = Keys.REQUEST_S;
	/** Known trustee K. */
	private static final String URI_K = Keys.REQUEST_C;
	/** Unknown trustee U. */
	private static final String URI_U = Keys.REQUEST_M3;
	/** Helpers of rank 1, used to give T a Score of 0 or < 0 with a capacity > 0. */
	private static final String URI_H1 = Keys.REQUEST_M1;
	private static final String URI_H2 = Keys.REQUEST_M2;

	private enum TrusterClass {
		/** (bestScore > 0, bestCapacity > 0): O -> T 100. */
		POSITIVE_SCORE_WITH_CAPACITY,
		/** (bestScore == 0, bestCapacity > 0): H1 -> T 50, H2 -> T -50, rank 2. */
		ZERO_SCORE_WITH_CAPACITY,
		/** (bestScore < 0, bestCapacity > 0): H1 -> T 10, H2 -> T -100, rank 2. */
		NEGATIVE_SCORE_WITH_CAPACITY,
		/** (bestScore == 0, bestCapacity == 0): O -> T 0, like a solver of a puzzle of O. */
		ZERO_SCORE_ZERO_CAPACITY,
		/** (bestScore < 0, bestCapacity == 0): O -> T -10. */
		NEGATIVE_SCORE_ZERO_CAPACITY,
		/** No Score at all: Nobody trusts T. */
		NOT_IN_TRUST_TREE,
		/** T is an OwnIdentity, its own trust list is imported (e.g. after restoring it). */
		OWN_IDENTITY
		// (bestScore > 0, bestCapacity == 0) cannot be produced with correct Scores: A Score > 0
		// requires a positive Trust from an identity with capacity > 0, which gives a rank and
		// thus a capacity > 0. testPositiveScoreImpliesCapacity() pins that.
	}

	private WebOfTrust mWoT;

	@Override protected WebOfTrust getWebOfTrust() {
		// Each case constructs and checks its own database, see checkAndTerminate().
		return null;
	}

	private static String idOf(String requestURI) throws Exception {
		return Identity.IdentityID.constructAndValidateFromURI(new FreenetURI(requestURI))
			.toString();
	}

	/** Creates a database where T is in the given class, K is known with hint {@link
	 *  #KNOWN_HINT} and not trusted by anyone, U is unknown. */
	private void setUpTruster(TrusterClass trusterClass) throws Exception {
		mWoT = constructEmptyWebOfTrust();
		String o = mWoT.createOwnIdentity(new FreenetURI(Keys.INSERT_O), "O", true, "TNR").getID();
		mWoT.addIdentity(IdentityXml.uriWithEdition(URI_K, KNOWN_HINT));
		String t;
		if(trusterClass == TrusterClass.OWN_IDENTITY) {
			// Restored, so the own trust list is fetched and imported.
			t = mWoT.restoreOwnIdentity(new FreenetURI(Keys.INSERT_A)).getID();
		} else {
			t = mWoT.addIdentity(URI_T).getID();
		}
		switch(trusterClass) {
			case POSITIVE_SCORE_WITH_CAPACITY:
				mWoT.setTrust(o, t, (byte)100, "T is good");
				break;
			case ZERO_SCORE_WITH_CAPACITY:
				trustViaHelpers(o, 50, -50);
				break;
			case NEGATIVE_SCORE_WITH_CAPACITY:
				trustViaHelpers(o, 10, -100);
				break;
			case ZERO_SCORE_ZERO_CAPACITY:
				mWoT.setTrust(o, t, (byte)0, "T solved a puzzle");
				break;
			case NEGATIVE_SCORE_ZERO_CAPACITY:
				mWoT.setTrust(o, t, (byte)-10, "T is bad");
				break;
			case NOT_IN_TRUST_TREE:
			case OWN_IDENTITY:
				break;
			default:
				throw new UnsupportedOperationException();
		}
	}

	private void trustViaHelpers(String o, int h1Value, int h2Value) throws Exception {
		String h1 = mWoT.addIdentity(URI_H1).getID();
		String h2 = mWoT.addIdentity(URI_H2).getID();
		mWoT.setTrust(o, h1, (byte)100, "H1 is good");
		mWoT.setTrust(o, h2, (byte)100, "H2 is good");
		new IdentityXml("H1", true).trust(URI_T, 0, h1Value, "H1 about T")
			.importAs(mWoT, URI_H1, 1);
		new IdentityXml("H2", true).trust(URI_T, 0, h2Value, "H2 about T")
			.importAs(mWoT, URI_H2, 1);
	}

	private String trusterURI(TrusterClass trusterClass) {
		return trusterClass == TrusterClass.OWN_IDENTITY ? Keys.REQUEST_A : URI_T;
	}

	/**
	 * CURRENT BEHAVIOUR, looks like a bug (Mantis 6470): If T has bestScore <= 0 but
	 * bestCapacity > 0, the hint for the known trustee K is ignored, but the unknown trustee U is
	 * created with the same untrusted hint as its latestEditionHint, because the Identity
	 * constructor uses the edition of the URI as hint (XMLTransformer.importIdentity(), "if(
	 * hasCapacity)" branch). So the "bestScore > 0" rule only applies to known trustees. */
	@Test public void testTrustListImport() throws Exception {
		StringBuilder out = new StringBuilder();
		out.append("# Known trustee K has hint ").append(KNOWN_HINT)
		   .append(" before the import, unknown trustee U does not exist.\n");
		out.append("# T publishes edition 1 of its trust list: T -> K 50, T -> U 50, both with the"
			+ " given edition hint in the URI.\n\n");
		for(TrusterClass trusterClass : TrusterClass.values()) {
			for(int h = 0; h < HINTS.length; ++h) {
				setUpTruster(trusterClass);
				String t = idOf(trusterURI(trusterClass));
				out.append("== T=").append(trusterClass).append(" hint=").append(HINT_NAMES[h])
				   .append('\n');
				out.append("T before: ").append(describeTruster(t)).append('\n');
				new IdentityXml("T", true)
					.trust(URI_K, HINTS[h], 50, "T about K")
					.trust(URI_U, HINTS[h], 50, "T about U")
					.importAs(mWoT, trusterURI(trusterClass), 1);
				out.append("T after:  ").append(describeTruster(t)).append('\n');
				out.append("K: ").append(describeTrustee(t, URI_K)).append('\n');
				out.append("U: ").append(describeTrustee(t, URI_U)).append('\n');
				checkAndTerminate();
			}
			out.append('\n');
		}
		GoldenFiles.assertMatches("hints/trust-list-import.txt", alias(out.toString()));
	}

	/** Mantis 6470: Hints only increase: A known trustee which receives a lower hint after a
	 *  higher one keeps the higher one. Hints of an older edition of the trust list are ignored.
	 *  CURRENT BEHAVIOUR, looks like a bug: An edition hint about an OwnIdentity is accepted from
	 *  a remote identity, the OwnIdentity's latestEditionHint becomes higher than its edition
	 *  and an UpdateEditionHintCommand is stored for the OwnIdentity, although we are the
	 *  authority about its editions. */
	@Test public void testHintsOnlyIncreaseAndHintsAboutOwnIdentities() throws Exception {
		StringBuilder out = new StringBuilder();
		setUpTruster(TrusterClass.POSITIVE_SCORE_WITH_CAPACITY);
		String t = idOf(URI_T);
		String[][] steps = {
			// edition of T's trust list, hint for K, hint for O
			{ "1", "9", "4" },
			{ "2", "6", "2" },
			{ "3", "12", "-1" },
		};
		for(String[] step : steps) {
			new IdentityXml("T", true)
				.trust(URI_K, Long.parseLong(step[1]), 50, "T about K")
				.trust(Keys.REQUEST_O, Long.parseLong(step[2]), 50, "T about O")
				.importAs(mWoT, URI_T, Long.parseLong(step[0]));
			out.append("== T edition ").append(step[0]).append(": hint for K ").append(step[1])
			   .append(", hint for OwnIdentity O ").append(step[2]).append('\n');
			out.append("T: ").append(describeTruster(t)).append('\n');
			out.append("K: ").append(describeTrustee(t, URI_K)).append('\n');
			out.append("O: ").append(describeTrustee(t, Keys.REQUEST_O)).append('\n');
		}
		// An older edition of T's trust list is ignored, including its hints.
		new IdentityXml("T", true)
			.trust(URI_K, 20, 50, "T about K")
			.trust(Keys.REQUEST_O, 20, 50, "T about O")
			.importAs(mWoT, URI_T, 2);
		out.append("== T edition 2 again (older than the current 3): hints 20\n");
		out.append("T: ").append(describeTruster(t)).append('\n');
		out.append("K: ").append(describeTrustee(t, URI_K)).append('\n');
		out.append("O: ").append(describeTrustee(t, Keys.REQUEST_O)).append('\n');
		checkAndTerminate();
		GoldenFiles.assertMatches("hints/hints-only-increase.txt", alias(out.toString()));
	}

	/**
	 * Mantis 6930: The solver of an introduction puzzle of OwnIdentity O publishes its URI with an
	 * edition, which can only be used as hint. Cases: unknown solver, known solver with a lower
	 * and a higher hint, edition -1.
	 * On "next" an unknown solver is created with the edition as hint (Identity constructor) and
	 * the Trust of 0 stores a StartFetchCommand. The edition published by a known solver is
	 * ignored, even if it is higher than its current hint. */
	@Test public void testIntroductionPuzzleSolution() throws Exception {
		StringBuilder out = new StringBuilder();
		long[][] cases = {
			// known hint of the solver (-2 = solver unknown), edition in the solution
			{ -2, 4 },
			{ -2, -1 },
			{ 2, 7 },
			{ 9, 7 },
		};
		for(long[] c : cases) {
			mWoT = constructEmptyWebOfTrust();
			OwnIdentity o
				= mWoT.createOwnIdentity(new FreenetURI(Keys.INSERT_O), "O", true, "TNR");
			if(c[0] != -2)
				mWoT.addIdentity(IdentityXml.uriWithEdition(URI_U, c[0]));
			out.append("== Solver ").append(c[0] == -2 ? "unknown" : "known with hint " + c[0])
			   .append(", edition in the solution ").append(c[1]).append('\n');
			String xml = "<?xml version=\"1.1\" encoding=\"UTF-8\" standalone=\"no\"?>\n"
				+ "<WebOfTrust Version=\"1\">\n<IdentityIntroduction Version=\"1\">\n"
				+ "<Identity URI=\"" + IdentityXml.uriWithEdition(URI_U, c[1]) + "\"/>\n"
				+ "</IdentityIntroduction>\n</WebOfTrust>\n";
			synchronized(mWoT) {
				mWoT.getXMLTransformer().importIntroduction(o,
					new ByteArrayInputStream(xml.getBytes("UTF-8")));
			}
			out.append("U: ").append(describeTrustee(o.getID(), URI_U)).append('\n');
			checkAndTerminate();
		}
		GoldenFiles.assertMatches("hints/introduction-puzzle-solution.txt",
			alias(out.toString()));
	}

	/** Shows that the class (bestScore > 0, bestCapacity == 0) is unreachable: In all databases
	 *  of {@link #testTrustListImport()}, every Score > 0 has a capacity > 0. */
	@Test public void testPositiveScoreImpliesCapacity() throws Exception {
		for(TrusterClass trusterClass : TrusterClass.values()) {
			setUpTruster(trusterClass);
			new IdentityXml("T", true)
				.trust(URI_K, 8, 50, "T about K")
				.trust(URI_U, 8, 50, "T about U")
				.importAs(mWoT, trusterURI(trusterClass), 1);
			synchronized(mWoT) {
				for(Score s : mWoT.getAllScores()) {
					if(s.getScore() > 0)
						assertTrue(s.toString(), s.getCapacity() > 0);
				}
			}
			checkAndTerminate();
		}
	}

	private String describeTruster(String id) throws Exception {
		synchronized(mWoT) {
			Identity t = mWoT.getIdentityByID(id);
			StringBuilder s = new StringBuilder();
			s.append(t instanceof OwnIdentity ? "OwnIdentity" : "Identity");
			s.append(describeBest(t));
			s.append(" rawEdition=").append(Compat.getRawEdition(t))
			 .append(" fetchState=").append(t.getCurrentEditionFetchState())
			 .append(" givenTrusts=").append(mWoT.getGivenTrusts(t).size());
			return s.toString();
		}
	}

	private String describeTrustee(String trusterID, String trusteeURI) throws Exception {
		synchronized(mWoT) {
			Identity trustee;
			try {
				trustee = mWoT.getIdentityByURI(trusteeURI);
			} catch(UnknownIdentityException e) {
				return "does not exist";
			}
			StringBuilder s = new StringBuilder();
			s.append("exists latestEditionHint=").append(trustee.getLatestEditionHint())
			 .append(" rawEdition=").append(Compat.getRawEdition(trustee))
			 .append(" fetchState=").append(trustee.getCurrentEditionFetchState());
			try {
				Trust trust = mWoT.getTrust(mWoT.getIdentityByID(trusterID), trustee);
				s.append(" trust=").append(trust.getValue())
				 .append(" trusterEdition=").append(trust.getTrusterEdition());
			} catch(NotTrustedException e) {
				s.append(" trust=none");
			}
			s.append(describeBest(trustee));
			List<String> commands = Compat.getIdentityFetcherCommands(mWoT, trustee.getID());
			s.append(" fetcherCommands=")
			 .append(commands != null ? commands.toString() : "unavailable");
			return s.toString();
		}
	}

	private String describeBest(Identity i) {
		try {
			return " bestScore=" + mWoT.getBestScore(i) + " bestCapacity="
				+ mWoT.getBestCapacity(i);
		} catch(NotInTrustTreeException e) {
			return " notInTrustTree";
		}
	}

	/** Checks the integrity of the current database like the base class does after a test,
	 *  and terminates it. */
	private void checkAndTerminate() {
		assertTrue(mWoT.verifyDatabaseIntegrity());
		assertTrue(mWoT.verifyAndCorrectStoredScores());
		mWoT.terminate();
		assertTrue(mWoT.isTerminated());
		mWoT = null;
	}

	private static String alias(String text) throws Exception {
		String[][] aliases = {
			{ idOf(Keys.REQUEST_O), "{O}" }, { idOf(Keys.REQUEST_A), "{A}" },
			{ idOf(URI_T), "{T}" }, { idOf(URI_K), "{K}" }, { idOf(URI_U), "{U}" },
			{ idOf(URI_H1), "{H1}" }, { idOf(URI_H2), "{H2}" } };
		for(String[] a : aliases)
			text = text.replace(a[0], a[1]);
		return text;
	}

}
