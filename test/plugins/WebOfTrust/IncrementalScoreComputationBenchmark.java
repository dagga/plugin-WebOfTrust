/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static org.junit.Assert.assertTrue;

import org.junit.Before;
import org.junit.Test;

import com.db4o.events.Event4;
import com.db4o.events.EventArgs;
import com.db4o.events.EventListener4;
import com.db4o.events.EventRegistryFactory;

import plugins.WebOfTrust.util.StopWatch;

/**
 * This is NOT an actual unit test: It benchmarks the incremental {@link Score} computation of
 * {@link WebOfTrust#updateScoresWithoutCommit(Trust, Trust)} upon a {@link SyntheticTrustGraph},
 * for GitHub issue #35: On a real node, a single SetTrust from an {@link OwnIdentity} to an
 * identity which trusts many others kept WoT busy for more than 40 minutes.
 *
 * It measures the time and the number of database queries of trust changes which cause large
 * incremental computations, and compares the time with the one of a full computation
 * ({@link WebOfTrust#verifyAndCorrectStoredScores()}, which also checks that the incremental
 * computation was correct).
 *
 * It is excluded from the test suite by build.gradle (class name contains "Benchmark"). Run it
 * with assertions disabled (WoT has expensive assertions) on the test classpath, e.g.:
 * <code>java -da -Xmx4g -cp ... -Dwot.bench.identities=10000 org.junit.runner.JUnitCore
 * plugins.WebOfTrust.IncrementalScoreComputationBenchmark</code>
 *
 * System properties:
 * - wot.bench.identities: number of non-own identities, default 5000.
 * - wot.bench.maxGivenTrusts: maximum number of trusts an identity gives, default 1000.
 * - wot.bench.seed: seed of the graph, default 35.
 * - wot.bench.verify: false to skip the full computations, default true. */
public final class IncrementalScoreComputationBenchmark extends AbstractJUnit4BaseTest {

	private WebOfTrust mWoT;

	/** Number of database queries since the creation of {@link #mWoT}. */
	private long mQueries = 0;

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	@Before public void checkThatAssertionsAreDisabled() {
		boolean assertionsEnabled = false;
		assert(assertionsEnabled = true);
		if(assertionsEnabled) {
			System.out.println("WARNING: Assertions are enabled, WoT has expensive assertions, "
				+ "the results are not representative. Use java -da.");
		}
	}

	@Test public void benchmark() throws Exception {
		final int identities = Integer.getInteger("wot.bench.identities", 5000);
		final int maxGivenTrusts = Integer.getInteger("wot.bench.maxGivenTrusts", 1000);
		final long seed = Long.getLong("wot.bench.seed", 35);
		final boolean verify
			= Boolean.parseBoolean(System.getProperty("wot.bench.verify", "true"));

		mWoT = constructEmptyWebOfTrust();
		EventRegistryFactory.forObjectContainer(
				((Db4oDatabase)mWoT.getDatabase()).getContainer()).queryStarted().addListener(
			new EventListener4() {
				@Override public void onEvent(Event4 e, EventArgs args) {
					++mQueries;
				}
			});

		StopWatch setup = new StopWatch();
		SyntheticTrustGraph graph = new SyntheticTrustGraph(identities, maxGivenTrusts, seed);
		// Like the seed identities: The OwnIdentitys trust some of the most popular identities.
		SyntheticTrustGraph.Identities ids = graph.create(mWoT, 2, new int[][] {
			{ 1, 0, 100 }, { 1, 1, 100 }, { 1, 2, 75 }, { 2, 0, 100 }, { 2, 3, 50 } });
		setup.stop();

		final OwnIdentity o1 = ids.own.get(0);
		final OwnIdentity o2 = ids.own.get(1);
		final Identity hub = ids.others.get(graph.hub);

		System.out.println("Graph: " + identities + " identities, " + graph.trusts.size()
			+ " trusts, seed " + seed + ", hub X" + graph.hub + " gives "
			+ mWoT.getGivenTrusts(hub).size() + " trusts and receives "
			+ mWoT.getReceivedTrusts(hub).size() + ", Scores: "
			+ mWoT.getAllScores().size() + ", setup " + setup);

		if(verify)
			fullComputation();

		measure("O1 trusts the hub with 100 (issue #35)", o1, hub, 100, verify);
		measure("O1 changes its trust to the hub to 50", o1, hub, 50, verify);
		measure("O2 trusts the hub with 100", o2, hub, 100, verify);
		measure("X1 trusts the hub with 100", ids.others.get(1), hub, 100, verify);
		measure("O1 distrusts the hub with -100", o1, hub, -100, verify);
		measure("O1 trusts the hub again with 100", o1, hub, 100, verify);
		measureRemoval("O1 removes its trust to the hub", o1, hub, verify);
	}

	private void measure(String title, Identity truster, Identity trustee, int value,
			boolean verify) throws Exception {

		flushCaches();
		long queries = mQueries;
		StopWatch time = new StopWatch();
		mWoT.setTrust(truster, trustee, (byte)value, "");
		time.stop();
		report(title, time, mQueries - queries, verify);
	}

	private void measureRemoval(String title, Identity truster, Identity trustee,
			boolean verify) throws Exception {

		flushCaches();
		long queries = mQueries;
		StopWatch time = new StopWatch();
		mWoT.removeTrustIncludingNonOwn(truster.getID(), trustee.getID());
		time.stop();
		report(title, time, mQueries - queries, verify);
	}

	private void report(String title, StopWatch time, long queries, boolean verify) {
		System.out.println("RESULT " + title + ": " + time + ", " + queries + " queries, Scores: "
			+ mWoT.getAllScores().size());
		if(verify)
			fullComputation();
	}

	/** Checks that the incremental computation was correct, and measures a full computation for
	 *  comparison. */
	private void fullComputation() {
		flushCaches();
		long queries = mQueries;
		StopWatch time = new StopWatch();
		assertTrue(mWoT.verifyAndCorrectStoredScores());
		time.stop();
		System.out.println("  full computation: " + time + ", " + (mQueries - queries)
			+ " queries");
	}
}
