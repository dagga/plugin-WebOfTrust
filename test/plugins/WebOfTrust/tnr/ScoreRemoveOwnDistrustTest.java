/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Before;
import org.junit.Test;

import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.Persistent;
import plugins.WebOfTrust.Score;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.exceptions.NotInTrustTreeException;

/**
 * Pins a defect of the incremental {@link Score} computation found by
 * {@link ScoreOrderIndependenceTest}:
 *
 * O1 trusts A (100), A trusts Z (100), Z trusts T (100), and O1 gives 0 to Z. The tree owner's
 * own trust overrides the others, so Z has an infinite rank and capacity 0, and T is not in O1's
 * trust tree. When O1 removes its trust of Z, Z gets rank 2 from A, so T should get rank 3 and a
 * Score of 100 * 16% = 16.
 *
 * CURRENT BEHAVIOUR, looks like a bug: WebOfTrust.updateScoresWithoutCommit() handles every removed
 * trust as a distrust and calls updateScoresAfterDistrustWithoutCommit(), whose
 * updateRanksAfterDistrustWithoutCommit() only creates a Score for the "distrusted" identity Z,
 * never for its trustees ("No need to create a Score: This function is only called upon
 * distrust."). Removing a trust <= 0 given by an OwnIdentity is not a distrust though: it can
 * improve the rank of the trustee. So T stays without Score until the next full recomputation
 * (verifyAndCorrectStoredScores() at startup, at most once per
 * Configuration.DEFAULT_VERIFY_SCORES_INTERVAL). With assertions enabled, as in the unit tests,
 * the check assert(computeAllScoresWithoutCommit()) at the end of updateScoresWithoutCommit()
 * fails.
 *
 * If this test fails because the removal works now, the defect was fixed: replace the test with
 * one which asserts the correct Scores, and remove the workaround isOwnDistrust() in
 * {@link ScoreOrderIndependenceTest}. */
public final class ScoreRemoveOwnDistrustTest extends AbstractJUnit4BaseTest {

	private WebOfTrust mWoT;

	private OwnIdentity mO1;
	private Identity mA, mZ, mT;

	@Before public void setUp() throws Exception {
		mWoT = constructEmptyWebOfTrust();
		ScoreGraph.Identities ids = new ScoreGraph.Identities(mWoT);
		mO1 = (OwnIdentity)ids.create("O1");
		mA = ids.create("A");
		mZ = ids.create("Z0");
		mT = ids.create("T");
		mWoT.setTrust(mO1.getID(), mA.getID(), (byte)100, "");
		TrustAccess.setTrust(mWoT, mA, mZ, (byte)100, "");
		TrustAccess.setTrust(mWoT, mZ, mT, (byte)100, "");
	}

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	/** Reference: Without O1's trust to Z, Z and T have the Scores which the removal should
	 *  produce. */
	@Test public void testScoresWithoutOwnTrust() throws Exception {
		assertScore(mZ, 40, 2, 16);
		assertScore(mT, 16, 3, 6);
	}

	/** Setting the trust <= 0 works: Z gets infinite rank, T loses its Score. */
	@Test public void testSetOwnZeroTrust() throws Exception {
		mWoT.setTrust(mO1.getID(), mZ.getID(), (byte)0, "");
		assertScore(mZ, 0, Integer.MAX_VALUE, 0);
		assertNoScore(mT);
		assertTrue(mWoT.verifyAndCorrectStoredScores());
	}

	/** Changing the trust from <= 0 to > 0 works: it is handled as a trust, not as a distrust. */
	@Test public void testChangeOwnZeroTrustToPositive() throws Exception {
		mWoT.setTrust(mO1.getID(), mZ.getID(), (byte)0, "");
		mWoT.setTrust(mO1.getID(), mZ.getID(), (byte)1, "");
		assertScore(mZ, 1, 1, 40);
		assertScore(mT, 40, 2, 16);
		assertTrue(mWoT.verifyAndCorrectStoredScores());
	}

	@Test public void testRemoveOwnZeroTrust() throws Exception {
		testRemoveOwnTrust((byte)0);
	}

	@Test public void testRemoveOwnNegativeTrust() throws Exception {
		testRemoveOwnTrust((byte)-100);
	}

	private void testRemoveOwnTrust(byte value) throws Exception {
		mWoT.setTrust(mO1.getID(), mZ.getID(), value, "");
		assertNoScore(mT);

		AssertionError assertionError = null;
		try {
			mWoT.removeTrust(mO1.getID(), mZ.getID());
		} catch(AssertionError e) {
			assertionError = e;
		}

		if(assertionError != null) {
			// CURRENT BEHAVIOUR, looks like a bug: see class JavaDoc. Happens with assertions
			// enabled on "next". (On the rewrite branch the assert is also disabled by
			// DebugConfiguration.DEBUG_INCREMENTAL_SCORE_COMPUTATION == false.)
			assertEquals("updateScoresWithoutCommit",
				assertionError.getStackTrace()[0].getMethodName());
			// The failed assert() has already corrected the Scores but the transaction was
			// neither committed nor rolled back.
			synchronized(mWoT) {
				Persistent.checkedRollback(mWoT.getDatabase(), this, assertionError);
			}
			flushCaches();
			// Back to the state before the removal
			assertScore(mZ, value, Integer.MAX_VALUE, 0);
			assertNoScore(mT);
			assertTrue(mWoT.verifyAndCorrectStoredScores());
		} else {
			assertScore(mZ, 40, 2, 16);
			// CURRENT BEHAVIOUR, looks like a bug: see class JavaDoc.
			// If the defect is fixed, this fails: Then replace the following with
			// assertScore(mT, 16, 3, 6); assertTrue(mWoT.verifyAndCorrectStoredScores());
			assertNoScore(mT);
			assertFalse(mWoT.verifyAndCorrectStoredScores());
			assertScore(mT, 16, 3, 6);
		}
	}

	private void assertScore(Identity trustee, int value, int rank, int capacity)
			throws Exception {
		synchronized(mWoT) {
			// Query the objects again: flushCaches() may have purged them
			Score s = mWoT.getScore(mWoT.getOwnIdentityByID(mO1.getID()),
				mWoT.getIdentityByID(trustee.getID()));
			assertEquals("value of " + s, value, s.getValue());
			assertEquals("rank of " + s, rank, s.getRank());
			assertEquals("capacity of " + s, capacity, s.getCapacity());
		}
	}

	private void assertNoScore(Identity trustee) throws Exception {
		synchronized(mWoT) {
			try {
				fail("Unexpected Score: " + mWoT.getScore(mWoT.getOwnIdentityByID(mO1.getID()),
					mWoT.getIdentityByID(trustee.getID())));
			} catch(NotInTrustTreeException e) {
				// Expected
			}
		}
	}

}
