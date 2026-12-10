/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr.dbfixture;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.TimeZone;

import freenet.keys.FreenetURI;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.Identity.FetchState;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.introduction.IntroductionPuzzle;
import plugins.WebOfTrust.introduction.IntroductionPuzzle.PuzzleType;
import plugins.WebOfTrust.introduction.IntroductionPuzzleStore;
import plugins.WebOfTrust.introduction.OwnIntroductionPuzzle;
import plugins.WebOfTrust.tnr.Compat;
import plugins.WebOfTrust.tnr.Keys;

/**
 * Creates the database fixtures of the database upgrade non-regression test
 * DatabaseUpgradeFromFormat7Test: A WoT database of format version 7 with deterministic content
 * covering all persistent classes.
 *
 * ATTENTION: This must only use APIs which exist in the release build0021 (git tag "build0021"):
 * The fixture test/fixtures/db/wot-format7-build0021.db4o was created by compiling this class
 * together with the source code of build0021, see test/fixtures/db/README.txt for how.
 * Do not use any other class of the test code except {@link Keys}, and only use public APIs as
 * this class is not in package plugins.WebOfTrust.
 * The name of this class intentionally does not contain "Test" so it is not run as a test.
 *
 * Usage: java -Dis_WOT_unit_test=true -ea -cp ... Format7FixtureGenerator OUTPUT.db4o
 *
 * Content of the database (see also the README):
 * - OwnIdentity O: fresh, publishes its trust list, context "TNR", property "TNR.Property",
 *   owns two puzzles (one unsolved, one solved by S and inserted).
 * - OwnIdentity E: fresh, does not publish its trust list.
 * - OwnIdentity A: was a non-own identity fetched at edition 2 with a trust list, then restored
 *   from its insert URI at edition 4: OwnIdentity, edition 4, not fetched yet.
 * - OwnIdentity F: restored from insert URI at edition 3 without being known before.
 * - Identity B: was an OwnIdentity trusted by O and trusting M2, then deleted, i.e. converted to
 *   a non-own Identity.
 * - Identity S: fetched at edition 3, publishes a trust list, has the Introduction context and
 *   two remote puzzles (one unsolved, one solved by O and inserted). Its identity file also
 *   contains an invalid context name which is not imported.
 * - Identity C: not fetched, distrusted by O, edition hint from S's trust list.
 * - Identity M1: fetched at edition 1, then edition 2 failed parsing: ParsingFailed.
 * - Identity M2: fetched at edition 5, does not publish a trust list, edition hint 7 from S.
 * - Identity M3: added manually and trusted by nobody: no Score.
 * - Identity H: discovered through the trust list of S, not fetched, edition hint 2.
 * - Pending commands of the IdentityFetcher: In unit test mode it never processes them.
 * - Configuration: one string, one int and one boolean entry. */
public final class Format7FixtureGenerator {

	public static final String INSERT_F = "USK@AJY6g8FXl9n7gp9Zi7-PgD5Ma4Ks9ULUIEFit81rF2yv,xBpBJAZjUMJSYVFhyvx5Li657VRyiM0hI8HBzayZY20,AQECAAE/WebOfTrust/0";
	public static final String REQUEST_F = "USK@oeqSjU~TnrnuEm2vzRtSCxMQ5Bg98QVMjhTidJAbT3I,xBpBJAZjUMJSYVFhyvx5Li657VRyiM0hI8HBzayZY20,AQACAAE/WebOfTrust/0";

	/** Not used by the generator, for tests which modify the fixture. */
	public static final String INSERT_G = "USK@AIHvFNtHrPHR9I73xjU8mNsLT9sS27-lFe2rJl9JHgB0,wLz4ZTJtgtJVdhQjlp4qEFfuCOzigFxhyNZqApH2VTE,AQECAAE/WebOfTrust/0";
	public static final String REQUEST_G = "USK@i1Tcp-iFLcQCnPFA8lRQiWVAAqbwl-zH40VtTRX-Xy8,wLz4ZTJtgtJVdhQjlp4qEFfuCOzigFxhyNZqApH2VTE,AQACAAE/WebOfTrust/0";

	/** Only the request URI is used by the generator. */
	public static final String INSERT_H = "USK@ODPdi3keT5hHhgmHGPUQF--BZalSVgGHJ0V5Kv-QGeU,scsryEy1J3A-UcjkJmYkqffZ~1jHIltp2eQ1pp3mZNo,AQECAAE/WebOfTrust/0";
	public static final String REQUEST_H = "USK@FsPRHZHDKRjk6Sc9uXCLcDr1euvjdtW9qqNHWvB~wm4,scsryEy1J3A-UcjkJmYkqffZ~1jHIltp2eQ1pp3mZNo,AQACAAE/WebOfTrust/0";

	/** Not used by the generator, for tests which modify the fixture. */
	public static final String INSERT_N = "USK@WGB52sSQFi7i0YMGaT~uipQLMdPDXVC6orud1pwjeAI,lH85ZwtgVD-VyorkXJ156NoWXA5qhYznaGtrwcHQ3Vs,AQECAAE/WebOfTrust/0";
	public static final String REQUEST_N = "USK@2Mz6qgEZiU~KEzAXDk7V2qg7zYJ3xBJNseGSM2gpZDg,lH85ZwtgVD-VyorkXJ156NoWXA5qhYznaGtrwcHQ3Vs,AQACAAE/WebOfTrust/0";

	/** IDs of the remote puzzles of S, the part before "@" + the ID of S. */
	public static final String PUZZLE_S_UNSOLVED_UUID = "00000000-0000-4000-8000-000000000001";
	public static final String PUZZLE_S_SOLVED_UUID = "00000000-0000-4000-8000-000000000002";

	public static final String CONFIG_STRING_KEY = "TNR.String";
	public static final String CONFIG_STRING_VALUE = "TNR string value";
	public static final String CONFIG_INT_KEY = "TNR.Int";
	public static final int CONFIG_INT_VALUE = 4711;
	public static final String CONFIG_BOOLEAN_KEY = "TNR.Boolean";
	public static final boolean CONFIG_BOOLEAN_VALUE = true;

	private final WebOfTrust mWoT;

	private Format7FixtureGenerator(WebOfTrust wot) {
		mWoT = wot;
	}

	public static void main(String[] args) throws Exception {
		if(args.length != 1) {
			System.err.println("Usage: Format7FixtureGenerator OUTPUT.db4o");
			System.exit(1);
		}
		File output = new File(args[0]);
		if(output.exists())
			throw new IllegalStateException("Output exists already: " + output);

		WebOfTrust wot = new WebOfTrust(output.getAbsolutePath());
		try {
			new Format7FixtureGenerator(wot).populate();
			check(wot.verifyDatabaseIntegrity(), "verifyDatabaseIntegrity()");
			check(wot.verifyAndCorrectStoredScores(), "verifyAndCorrectStoredScores()");
			System.out.println("Format7FixtureGenerator: Database format version: "
				+ wot.getConfig().getDatabaseFormatVersion());
		} finally {
			wot.terminate();
		}
		check(wot.isTerminated(), "isTerminated()");
		System.out.println("Format7FixtureGenerator: Created " + output);
		// The IdentityFetcher's ticker of the unit test mode may not use daemon threads.
		System.exit(0);
	}

	private void populate() throws Exception {
		// Own identities
		OwnIdentity o = mWoT.createOwnIdentity(new FreenetURI(Keys.INSERT_O), "O", true, "TNR");
		mWoT.setProperty(o.getID(), "TNR.Property", "Value of O");
		OwnIdentity e = mWoT.createOwnIdentity(new FreenetURI(Keys.INSERT_E), "E", false, null);
		OwnIdentity b = mWoT.createOwnIdentity(new FreenetURI(Keys.INSERT_B), "B", true, "TNR");

		// Non-own identities
		Identity s = mWoT.addIdentity(Keys.REQUEST_S);
		Identity c = mWoT.addIdentity(Keys.REQUEST_C);
		Identity a = mWoT.addIdentity(Keys.REQUEST_A);
		Identity m1 = mWoT.addIdentity(Keys.REQUEST_M1);
		Identity m2 = mWoT.addIdentity(Keys.REQUEST_M2);
		Identity m3 = mWoT.addIdentity(Keys.REQUEST_M3);

		// Trusts of the own identities. Distinct values and comments.
		mWoT.setTrust(o.getID(), s.getID(), (byte)100, "S is good");
		mWoT.setTrust(o.getID(), c.getID(), (byte)-5, "C is \"bad\"");
		mWoT.setTrust(o.getID(), a.getID(), (byte)75, "A, later restored");
		mWoT.setTrust(o.getID(), m1.getID(), (byte)20, "M1 fails parsing");
		mWoT.setTrust(o.getID(), b.getID(), (byte)90, "B, later deleted");
		mWoT.setTrust(e.getID(), s.getID(), (byte)0, "");
		mWoT.setTrust(e.getID(), o.getID(), (byte)55, "E trusts O");
		mWoT.setTrust(b.getID(), m2.getID(), (byte)30, "M2 trusted by B");

		// Fetched identity files. They set the edition, the fetch state, the trust lists with
		// their truster edition, and the edition hints.
		importXML(s, 3, xml("S", true,
			new String[] { "Introduction", "Freetalk", "TNR.Invalid" },
			new String[][] { { "TNR.S.Property", "Value of S" } },
			new Object[][] {
				{ Keys.REQUEST_C, 4L, (byte)-50, "C spams" },
				{ Keys.REQUEST_M2, 7L, (byte)40, "M2 from S" },
				{ REQUEST_H, 2L, (byte)10, "H is new" } }));
		importXML(a, 2, xml("A", true,
			new String[] { "TNRA" },
			new String[0][],
			new Object[][] {
				{ Keys.REQUEST_S, 3L, (byte)-1, "S from A" },
				{ Keys.REQUEST_C, 6L, (byte)15, "C from A" } }));
		importXML(m1, 1, xml("M1", false, new String[0], new String[0][], null));
		importXML(m1, 2, "<?xml version=\"1.0\" encoding=\"UTF-8\"?><WebOfTrust><Broken");
		importXML(m2, 5, xml("M2", false,
			new String[] { "TNRM2a", "TNRM2b" },
			new String[][] { { "TNR.M2.Property1", "1" }, { "TNR.M2.Property2", "2" } },
			null));

		// Puzzles. Created before the conversions of A and B so their dependencies on identities
		// are also tested.
		createPuzzles(o, s);

		// Restored identities: A was known as non-own identity, F was not known.
		mWoT.restoreOwnIdentity(new FreenetURI(Keys.INSERT_A).setSuggestedEdition(4));
		mWoT.restoreOwnIdentity(new FreenetURI(INSERT_F).setSuggestedEdition(3));

		// Deleted OwnIdentity: Is converted to a non-own Identity.
		mWoT.deleteOwnIdentity(b.getID());

		// Configuration
		synchronized(mWoT) {
			mWoT.getConfig().set(CONFIG_STRING_KEY, CONFIG_STRING_VALUE);
			mWoT.getConfig().set(CONFIG_INT_KEY, CONFIG_INT_VALUE);
			mWoT.getConfig().set(CONFIG_BOOLEAN_KEY, CONFIG_BOOLEAN_VALUE);
			mWoT.getConfig().storeAndCommit();
		}

		// Verify that the generator did what was intended.
		check(mWoT.getIdentityByID(s.getID()).getCurrentEditionFetchState() == FetchState.Fetched,
			"S is Fetched");
		check(mWoT.getIdentityByID(m1.getID()).getCurrentEditionFetchState()
			== FetchState.ParsingFailed, "M1 is ParsingFailed");
		check(mWoT.getIdentityByID(m2.getID()).getCurrentEditionFetchState() == FetchState.Fetched,
			"M2 is Fetched");
		check(mWoT.getIdentityByID(a.getID()) instanceof OwnIdentity, "A is an OwnIdentity");
		check(!(mWoT.getIdentityByID(b.getID()) instanceof OwnIdentity), "B is non-own");
		check(mWoT.getIdentityByURI(REQUEST_H) != null, "H was created from the trust list");
		check(mWoT.getIdentityByID(m3.getID()).getCurrentEditionFetchState()
			== FetchState.NotFetched, "M3 is NotFetched");
	}

	private void createPuzzles(OwnIdentity o, Identity s) throws Exception {
		IntroductionPuzzleStore store = mWoT.getIntroductionPuzzleStore();
		byte[] data = new byte[] { 1, 2, 3, 4 };

		// Own puzzles: Their expiration date is computed from the date of insertion and must not
		// be in the past, so they must use the current date. Their ID is random.
		Date now = new Date();
		OwnIntroductionPuzzle ownUnsolved = new OwnIntroductionPuzzle(mWoT, o, PuzzleType.Captcha,
			"image/jpeg", data, "unsolved", now, 0);
		store.storeAndCommit(ownUnsolved);

		OwnIntroductionPuzzle ownSolved = new OwnIntroductionPuzzle(mWoT, o, PuzzleType.Captcha,
			"image/jpeg", data, "solvedbys", now, 1);
		ownSolved.setInserted();
		ownSolved.setSolved(s);
		store.storeAndCommit(ownSolved);

		// Remote puzzles of S: Fixed IDs and dates.
		Date insertion = utc("2020-03-01");
		Date expiration = utc("2099-12-31");
		IntroductionPuzzle remoteUnsolved = new IntroductionPuzzle(mWoT, s,
			PUZZLE_S_UNSOLVED_UUID + "@" + s.getID(), PuzzleType.Captcha, "image/jpeg", data,
			insertion, expiration, 0);
		store.storeAndCommit(remoteUnsolved);

		IntroductionPuzzle remoteSolved = new IntroductionPuzzle(mWoT, s,
			PUZZLE_S_SOLVED_UUID + "@" + s.getID(), PuzzleType.Captcha, "image/jpeg", data,
			insertion, expiration, 1);
		remoteSolved.setSolved(o, "solvedbyo");
		remoteSolved.setInserted();
		store.storeAndCommit(remoteSolved);
	}

	private void importXML(Identity identity, long edition, String xml) throws Exception {
		FreenetURI uri = identity.getRequestURI().setSuggestedEdition(edition);
		mWoT.getXMLTransformer().importIdentity(uri, new ByteArrayInputStream(xml.getBytes("UTF-8")));
		check(Compat.getRawEdition(mWoT.getIdentityByID(identity.getID())) == edition,
			"Edition of " + identity.getNickname() + " is " + edition);
	}

	/** @param trustList Entries of { request URI, edition hint, value, comment }, null if the
	 *      identity does not publish a trust list. */
	private static String xml(String nickname, boolean publishesTrustList, String[] contexts,
			String[][] properties, Object[][] trustList) throws Exception {
		StringBuilder x = new StringBuilder();
		x.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"no\"?>\n");
		x.append("<WebOfTrust Version=\"1\">\n");
		x.append("<Identity Name=\"").append(nickname).append("\" PublishesTrustList=\"")
			.append(publishesTrustList).append("\" Version=\"1\">\n");
		for(String context : contexts)
			x.append("<Context Name=\"").append(context).append("\"/>\n");
		for(String[] property : properties) {
			x.append("<Property Name=\"").append(property[0]).append("\" Value=\"")
				.append(property[1]).append("\"/>\n");
		}
		if(trustList != null) {
			x.append("<TrustList>\n");
			for(Object[] trust : trustList) {
				FreenetURI uri = new FreenetURI((String)trust[0]).setSuggestedEdition((Long)trust[1]);
				x.append("<Trust Comment=\"").append(trust[3]).append("\" Identity=\"")
					.append(uri).append("\" Value=\"").append(trust[2]).append("\"/>\n");
			}
			x.append("</TrustList>\n");
		}
		x.append("</Identity>\n");
		x.append("</WebOfTrust>\n");
		return x.toString();
	}

	private static Date utc(String day) throws ParseException {
		SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd");
		f.setTimeZone(TimeZone.getTimeZone("UTC"));
		return f.parse(day);
	}

	private static void check(boolean condition, String what) {
		if(!condition)
			throw new IllegalStateException("Fixture generation failed: " + what);
	}

}
