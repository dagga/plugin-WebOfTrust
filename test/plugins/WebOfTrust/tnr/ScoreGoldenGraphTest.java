/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Before;
import org.junit.Test;

import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.Score;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.exceptions.NotInTrustTreeException;

/**
 * Non-regression test T2.1: Pins all {@link Score}s (value, rank, capacity) of the fixed trust
 * graph {@link ScoreGraph} in the golden file test/fixtures/scores/golden-graph.txt.
 *
 * The Score values must be identical on the IdentityFetcher rewrite branch. */
public final class ScoreGoldenGraphTest extends AbstractJUnit4BaseTest {

	static final String GOLDEN = "scores/golden-graph.txt";

	private WebOfTrust mWoT;

	@Before public void setUp() {
		mWoT = constructEmptyWebOfTrust();
	}

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	@Test public void testGoldenScores() throws Exception {
		ScoreGraph.Identities ids = ScoreGraph.build(mWoT);
		String dump = ScoreGraph.dump(mWoT, ids.getLabelsByID());
		GoldenFiles.assertMatches(GOLDEN, dump);
		checkKeyScores(ids);
	}

	/** The full recomputation must agree with the incrementally computed Scores. */
	@Test public void testFullRecomputationIsIdentical() throws Exception {
		ScoreGraph.Identities ids = ScoreGraph.build(mWoT);
		String before = ScoreGraph.dump(mWoT, ids.getLabelsByID());
		assertTrue("Stored Scores were wrong", mWoT.verifyAndCorrectStoredScores());
		assertEquals(before, ScoreGraph.dump(mWoT, ids.getLabelsByID()));
	}

	/** Restarting WoT must not change the Scores. */
	@Test public void testRestart() throws Exception {
		ScoreGraph.Identities ids = ScoreGraph.build(mWoT);
		String before = ScoreGraph.dump(mWoT, ids.getLabelsByID());
		String file = TrustAccess.getDatabaseFile(mWoT).toString();
		mWoT.terminate();
		mWoT = new WebOfTrust(file);
		assertEquals(before, ScoreGraph.dump(mWoT, ids.getLabelsByID()));
	}

	/**
	 * Distrusting the seed S cuts most of O1's tree, which exercises the incremental computation
	 * after distrust (updateScoresAfterDistrustWithoutCommit()). Trusting it again must restore
	 * exactly the golden Scores. */
	@Test public void testDistrustSeedAndTrustAgain() throws Exception {
		ScoreGraph.Identities ids = ScoreGraph.build(mWoT);
		Identity o1 = ids.get("O1");
		Identity s = ids.get("S");
		String original = ScoreGraph.dump(mWoT, ids.getLabelsByID());

		mWoT.setTrust(o1.getID(), s.getID(), (byte)-100, "TNR");
		GoldenFiles.assertMatches("scores/golden-graph-seed-distrusted.txt",
			ScoreGraph.dump(mWoT, ids.getLabelsByID()));

		mWoT.removeTrust(o1.getID(), s.getID());
		GoldenFiles.assertMatches("scores/golden-graph-seed-removed.txt",
			ScoreGraph.dump(mWoT, ids.getLabelsByID()));

		mWoT.setTrust(o1.getID(), s.getID(), (byte)100, "TNR");
		assertEquals(original, ScoreGraph.dump(mWoT, ids.getLabelsByID()));
	}

	/** Hand-computed values of some Scores, to document the golden file and to make sure it is
	 *  not accidentally updated with nonsense. */
	private void checkKeyScores(ScoreGraph.Identities ids) throws Exception {
		OwnIdentity o1 = (OwnIdentity)ids.get("O1");

		// The rank chain: every capacity step
		assertScore(o1, ids.get("O1"), Integer.MAX_VALUE, 0, 100);
		assertScore(o1, ids.get("S"), 100, 1, 40);
		// R2 receives 100 from S (capacity 40) and -100 from R6 (rank 5, capacity 1)
		assertScore(o1, ids.get("R2"), 39, 2, 16);
		assertScore(o1, ids.get("R3"), 16, 3, 6);
		// R4 receives 100 from R3 (capacity 6)
		assertScore(o1, ids.get("R4"), 6, 4, 2);
		// R5 receives 100 from R4 (capacity 2) and 2 from Q (rank 3, capacity 6, 2*6/100 = 0)
		assertScore(o1, ids.get("R5"), 2, 4, 2);
		assertScore(o1, ids.get("R6"), 2, 5, 1);
		assertScore(o1, ids.get("R7"), 1, 6, 1);

		// The tree owner's trust overrides everything
		assertScore(o1, ids.get("A"), 75, 1, 40);
		assertScore(o1, ids.get("N"), -50, Integer.MAX_VALUE, 0);
		assertScore(o1, ids.get("Z0"), 0, Integer.MAX_VALUE, 0);

		// Malicious identities: distrusted by S only
		assertScore(o1, ids.get("M1"), -40, Integer.MAX_VALUE, 0);
		// B: 100 from S (40%) = 40, the -100 of M1, M2, M3 count 0
		assertScore(o1, ids.get("B"), 40, 2, 16);

		// W: S 3*40/100 = 1, A 100*40/100 = 40, B -50*16/100 = -8, M3 0 (capacity 0),
		// R7 100*1/100 = 1
		assertScore(o1, ids.get("W"), 34, 2, 16);
		// Loop: L1 receives 100 from A (40) and from L3 (rank 4, capacity 2)
		assertScore(o1, ids.get("L1"), 42, 2, 16);
		// L2: +16 from L1, -16 from D
		assertScore(o1, ids.get("L2"), 0, 3, 6);
		// D has a negative Score but keeps the capacity of its rank: The rank only depends on
		// whether an identity received a positive trust from an identity with a finite rank.
		// (A -> D 1*40/100 = 0, B -> D -10*16/100 = -1)
		assertScore(o1, ids.get("D"), -1, 2, 16);

		// The other own identity's tree: O2 distrusts O1, so O1's trusts don't count there.
		OwnIdentity o2 = (OwnIdentity)ids.get("O2");
		assertScore(o2, ids.get("O1"), -1, Integer.MAX_VALUE, 0);
		assertScore(o2, ids.get("F"), 80, 1, 40);
		assertScore(o2, ids.get("C"), 40, 2, 16);
		// Q only receives a negative trust (from C) in O2's tree: infinite rank, value -4*16/100
		assertScore(o2, ids.get("Q"), 0, Integer.MAX_VALUE, 0);
		assertNoScore(o2, ids.get("S"));

		// No rank: only trusted by identities with infinite rank
		assertNoScore(o1, ids.get("H"));
		assertNoScore(o1, ids.get("T"));
		assertNoScore(o1, ids.get("I"));
	}

	private void assertScore(OwnIdentity truster, Identity trustee, int value, int rank,
			int capacity) throws NotInTrustTreeException {
		Score s = mWoT.getScore(truster, trustee);
		assertEquals("value of " + s, value, s.getValue());
		assertEquals("rank of " + s, rank, s.getRank());
		assertEquals("capacity of " + s, capacity, s.getCapacity());
	}

	private void assertNoScore(OwnIdentity truster, Identity trustee) {
		try {
			fail("Unexpected Score: " + mWoT.getScore(truster, trustee));
		} catch(NotInTrustTreeException e) {
			// Expected
		}
	}

}
