/* This code is part of WoT, a plugin for Freenet. It is distributed 
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static org.junit.Assert.*;

import java.net.MalformedURLException;
import java.util.ArrayList;
import java.util.concurrent.TimeUnit;

import org.junit.Before;
import org.junit.Test;

import plugins.WebOfTrust.exceptions.InvalidParameterException;
import plugins.WebOfTrust.exceptions.NotInTrustTreeException;
import plugins.WebOfTrust.exceptions.NotTrustedException;
import plugins.WebOfTrust.util.StopWatch;
import freenet.support.TimeUtil;

/**
 * Tests whether the 5 implementations of rank computation yield the same results:
 * - {@link TrustGraph#computeAllRanks(TrustGraph.Tree)}
 * - {@link TrustGraph#computeRank(TrustGraph.Tree, TrustGraph.Node)}
 * - {@link WebOfTrust#computeRankFromScratch(OwnIdentity, Identity)}
 * - {@link WebOfTrust#computeRankFromScratch_Forward(OwnIdentity, Identity)}
 * - {@link WebOfTrust#computeAllScoresWithoutCommit()}
 * 
 * Also measures the execution time per rank, except for computeRank() and for the last one. The last
 * one only receives measurement of the total time for a Score, which includes more computation than a
 * rank.
 * TODO: Performance: Measure rank computation time of
 * {@link WebOfTrust#computeAllScoresWithoutCommit()}. This requires extracting a function
 * from it which only computes ranks, not Scores. Also the assert()s in it which compare
 * its results against {@link WebOfTrust#computeRankFromScratch(OwnIdentity, Identity)}) need to
 * be removed. */
public final class RankComputationTest extends AbstractJUnit4BaseTest {

	private WebOfTrust mWebOfTrust = null;


	@Before public void setUp() {
		mWebOfTrust = constructEmptyWebOfTrust();
	}

	@Test public void testAndBenchmarkRankComputationImplementations()
			throws MalformedURLException, InvalidParameterException, NotTrustedException {
		
		int ownIdentityCount = 2;
		int identityCount = 100;
		int trustCount = (identityCount*identityCount) / 10;
		// OwnIdentities do assign a Score to themselves, we must include that.
		int scoreCount = ownIdentityCount * (identityCount + ownIdentityCount);
		int rankCount = scoreCount;
		
		ArrayList<OwnIdentity> ownIdentitys = addRandomOwnIdentities(ownIdentityCount);
		ArrayList<Identity> identitys = addRandomIdentities(identityCount);
		identitys.addAll(ownIdentitys);
		assertEquals(identitys.size(), mWebOfTrust.getAllIdentities().size());
		addRandomTrustValues(identitys, trustCount);
		
		System.out.println("Ranks: " + rankCount);
		
		StopWatch computeAllScoresTime = new StopWatch();
		mWebOfTrust.verifyAndCorrectStoredScores(); // Calls computeAllScoresWithoutCommit()
		computeAllScoresTime.stop();
		computeAllScoresTime.divideNanosBy(scoreCount);
		// Cannot measure computeAllScoresWithoutCommit() per-rank time, see function JavaDoc
		System.out.println("computeAllScores() avg. time per SCORE: " + computeAllScoresTime);
		
		long time_rank_TrustGraph = 0;
		long time_rank_computeRankFromScratch = 0;
		long time_rank_computeRankFromScratch_Forward = 0;
		
		for(OwnIdentity source : ownIdentitys) {
			final TrustGraph.Tree tree = mWebOfTrust.getTrustGraph().getTree(source);
			StopWatch t0 = new StopWatch();
			final TrustGraph.Ranks ranks = mWebOfTrust.getTrustGraph().computeAllRanks(tree);
			time_rank_TrustGraph += t0.getNanos();
			
			for(Identity target : identitys) {
				int rank_computeAllScores;
				try {
					rank_computeAllScores = mWebOfTrust.getScore(source, target).getRank();
				} catch(NotInTrustTreeException e) {
					rank_computeAllScores = -1;
				}
				
				final TrustGraph.Node node = mWebOfTrust.getTrustGraph().getNode(target);
				
				StopWatch t1 = new StopWatch();
				int rank_computeRankFromScratch
					= mWebOfTrust.computeRankFromScratch(source, target);
				time_rank_computeRankFromScratch += t1.getNanos();
				
				// System.out.println("computeRankFromScratch() time: " + t1);
				
				StopWatch t2 = new StopWatch();
				int rank_computeRankFromScratch_Forward
					= mWebOfTrust.computeRankFromScratch_Forward(source, target);
				time_rank_computeRankFromScratch_Forward += t2.getNanos();
				
				// System.out.println("computeRankFromScratch_Forward() time: " + t2);
				
				assertEquals(rank_computeAllScores, ranks.get(node));
				assertEquals(rank_computeAllScores, TrustGraph.computeRank(tree, node));
				assertEquals(rank_computeAllScores, rank_computeRankFromScratch);
				assertEquals(rank_computeAllScores, rank_computeRankFromScratch_Forward);
			}
		}
		
		time_rank_TrustGraph /= rankCount;
		time_rank_computeRankFromScratch /= rankCount;
		time_rank_computeRankFromScratch_Forward /= rankCount;
		
		// TimeUtil wants millis, not nanos
		time_rank_TrustGraph
			= TimeUnit.NANOSECONDS.toMillis(time_rank_TrustGraph);

		time_rank_computeRankFromScratch
			= TimeUnit.NANOSECONDS.toMillis(time_rank_computeRankFromScratch);

		time_rank_computeRankFromScratch_Forward
			= TimeUnit.NANOSECONDS.toMillis(time_rank_computeRankFromScratch_Forward);
		
		System.out.println("TrustGraph.computeAllRanks() avg. time per rank: "
			+ TimeUtil.formatTime(time_rank_TrustGraph, 3, true));
		
		System.out.println("computeRankFromScratch() avg. time per rank: "
			+ TimeUtil.formatTime(time_rank_computeRankFromScratch, 3, true));
		
		System.out.println("computeRankFromScratch_Forward() avg. time per rank: "
			+ TimeUtil.formatTime(time_rank_computeRankFromScratch_Forward, 3, true));
	}

	/**
	 * The Trust of an OwnIdentity to an identity overrides the rank paths of the other Trusts
	 * which the identity has received, see {@link WebOfTrust#computeAllScoresWithoutCommit()}:
	 * A positive one gives it rank 1, a zero or negative one rank Integer.MAX_VALUE.
	 * Tests this for the rank computation functions, and for the incremental Score computation
	 * after a distrust, which uses the functions of {@link TrustGraph}. */
	@Test public void testTrustOfSourceOverridesOtherRankPaths() throws Exception {
		final OwnIdentity o = addRandomOwnIdentities(1).get(0);
		final ArrayList<Identity> ids = addRandomIdentities(6);
		final Identity a = ids.get(0), b = ids.get(1), c = ids.get(2), d = ids.get(3),
			e = ids.get(4), f = ids.get(5);
		
		mWebOfTrust.setTrust(o, a, (byte)100, "");
		mWebOfTrust.setTrust(o, b, (byte)0, "");
		mWebOfTrust.setTrust(o, c, (byte)-20, "");
		mWebOfTrust.setTrust(o, d, (byte)50, "");
		// b and c receive positive Trusts from identities with rank and capacity, d receives a
		// negative one: The Trusts of o must override them all.
		mWebOfTrust.setTrust(a, b, (byte)100, "");
		mWebOfTrust.setTrust(a, c, (byte)100, "");
		mWebOfTrust.setTrust(a, e, (byte)100, "");
		mWebOfTrust.setTrust(d, e, (byte)100, "");
		mWebOfTrust.setTrust(e, b, (byte)100, "");
		mWebOfTrust.setTrust(e, c, (byte)100, "");
		mWebOfTrust.setTrust(e, d, (byte)-100, "");
		// f is only trusted by identities with rank Integer.MAX_VALUE, so it gets no rank.
		mWebOfTrust.setTrust(b, f, (byte)100, "");
		mWebOfTrust.setTrust(c, f, (byte)100, "");
		assertTrue(mWebOfTrust.verifyAndCorrectStoredScores());
		
		final int inf = Integer.MAX_VALUE;
		final Identity[] all = new Identity[] { o, a, b, c, d, e, f };
		assertRanks(o, all, new int[] { 0, 1, inf, inf, 1, 2, -1 });
		
		// Distrust: o changes its positive Trust of a to a negative one. a must not keep the rank
		// which it would get from others, and e keeps rank 2 via d.
		final int distrusts = mWebOfTrust.getNumberOfIncrementalScoreRecomputationDueToDistrust();
		mWebOfTrust.setTrust(o, a, (byte)-10, "");
		assertEquals(distrusts + 1,
			mWebOfTrust.getNumberOfIncrementalScoreRecomputationDueToDistrust());
		assertRanks(o, all, new int[] { 0, inf, inf, inf, 1, 2, -1 });
		assertTrue(mWebOfTrust.verifyAndCorrectStoredScores());
		
		// o removes its zero Trust of b: b now gets its rank from e, and gives one to f.
		mWebOfTrust.removeTrust(o.getID(), b.getID());
		assertEquals(distrusts + 2,
			mWebOfTrust.getNumberOfIncrementalScoreRecomputationDueToDistrust());
		assertRanks(o, all, new int[] { 0, inf, 3, inf, 1, 2, 4 });
		assertTrue(mWebOfTrust.verifyAndCorrectStoredScores());
	}
	
	/** Asserts that the stored Scores and all rank computation functions yield the given ranks,
	 *  -1 = no Score. */
	private void assertRanks(OwnIdentity source, Identity[] targets, int[] expectedRanks)
			throws Exception {
		
		final TrustGraph graph = mWebOfTrust.getTrustGraph();
		final TrustGraph.Tree tree = graph.getTree(source);
		for(int i = 0; i < targets.length; ++i) {
			final Identity target = targets[i];
			final int expected = expectedRanks[i];
			final String message = "Rank of target " + i;
			
			int stored;
			try {
				stored = mWebOfTrust.getScore(source, target).getRank();
			} catch(NotInTrustTreeException e) {
				stored = -1;
			}
			assertEquals(message, expected, stored);
			assertEquals(message, expected, mWebOfTrust.computeRankFromScratch(source, target));
			assertEquals(message, expected,
				mWebOfTrust.computeRankFromScratch_Forward(source, target));
			assertEquals(message, expected, graph.computeAllRanks(tree).get(graph.getNode(target)));
			assertEquals(message, expected, TrustGraph.computeRank(tree, graph.getNode(target)));
		}
	}

	@Override protected WebOfTrust getWebOfTrust() {
		return mWebOfTrust;
	}

}
