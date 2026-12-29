/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static org.junit.Assert.assertTrue;

import java.io.File;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import plugins.WebOfTrust.tnr.IdentityXml;

/**
 * This is NOT an actual unit test: It measures how long the import of a trust list holds the lock of
 * WebOfTrust, for different kinds of changes of the trust list, with the {@link DatabaseGraph},
 * which is as large as the one of a real node. See GitHub issue #40.
 *
 * It is excluded from the test suite by build.gradle (class name contains "Benchmark"). Run it like
 * the {@link SnapshotReadBenchmark}.
 *
 * System properties:
 * - wot.bench.trusters: How many trust lists are imported per kind of change, default 5. */
public final class TrustListImportBenchmark {

	private static final int TRUSTERS = Integer.getInteger("wot.bench.trusters", 5);

	private static final ThreadMXBean THREADS = ManagementFactory.getThreadMXBean();

	/** Only identities which give many trusts, but not more than an XML file can contain, are used. */
	private static final int MIN_GIVEN_TRUSTS = 300;

	@Rule public final TemporaryFolder mFolder = new TemporaryFolder();

	private WebOfTrust mWoT;

	private DatabaseGraph mGraph;

	private int mEdition = 5000;

	/** A change of the trust list which is imported. */
	private interface Change {
		/** @param trusts Trustees and values of the current trust list, to be changed. */
		void apply(List<Object[]> trusts, Random random);
	}

	@Test public void benchmark() throws Exception {
		mWoT = new WebOfTrust(new File(mFolder.getRoot(), "WebOfTrust.db4o").toString());
		mGraph = new DatabaseGraph(DatabaseGraph.REAL_IDENTITIES);
		mGraph.store(mWoT.getDatabase());
		mWoT.verifyAndCorrectStoredScores(); // The ones of the graph are random.

		final List<Identity> trusters = new ArrayList<Identity>();
		int minTrusts = Integer.MAX_VALUE;
		int maxTrusts = 0;
		for(int i = 0; trusters.size() < TRUSTERS; ++i) {
			final Identity identity = mGraph.identities.get(i);
			final int trusts = mWoT.getGivenTrusts(identity).size();
			if(trusts < MIN_GIVEN_TRUSTS || trusts > XMLTransformer.MAX_IDENTITY_XML_TRUSTEE_AMOUNT
					|| mWoT.getBestCapacity(identity) == 0)
				continue;
			trusters.add(identity);
			minTrusts = Math.min(minTrusts, trusts);
			maxTrusts = Math.max(maxTrusts, trusts);
		}
		System.out.println(mWoT.getDatabase().getClass().getSimpleName() + ", assertions: "
			+ WebOfTrust.class.desiredAssertionStatus() + ", " + mWoT.getAllIdentities().size()
			+ " identities, " + mWoT.getAllTrusts().size() + " trusts, "
			+ mWoT.getAllScores().size() + " Scores, trust lists of " + minTrusts + " to "
			+ maxTrusts);

		final Change nothing = (trusts, random) -> { };
		importAll("Warming up", trusters, nothing);
		importAll("Nothing changed", trusters, nothing);
		importAll("5 values changed", trusters, (trusts, random) -> {
			for(Object[] trust : trusts.subList(0, 5))
				trust[1] = 1 + random.nextInt(100);
		});
		importAll("1 trust removed", trusters, (trusts, random) -> trusts.remove(0));
		importAll("5 trusts changed to distrust", trusters, (trusts, random) -> {
			for(Object[] trust : trusts.subList(0, 5))
				trust[1] = -100;
		});
		importAll("100 trusts removed", trusters,
			(trusts, random) -> trusts.subList(0, 100).clear());
		importAll("100 trusts added", trusters, (trusts, random) -> {
			while(trusts.size() < XMLTransformer.MAX_IDENTITY_XML_TRUSTEE_AMOUNT) {
				final Identity trustee
					= mGraph.identities.get(random.nextInt(mGraph.identities.size()));
				boolean exists = false;
				for(Object[] trust : trusts)
					exists |= trust[0] == trustee;
				if(!exists)
					trusts.add(new Object[] { trustee, 75 });
			}
		});
		importAll("Trust list not published anymore", trusters, null);

		final OwnIdentity own = mWoT.getOwnIdentityByID(mGraph.own.getID());
		measureOwnTrust("OwnIdentity distrusts", own, trusters, -100);
		measureOwnTrust("OwnIdentity trusts", own, trusters, 100);

		assertTrue(mWoT.verifyAndCorrectStoredScores());
		mWoT.terminate();
	}

	private void importAll(String title, List<Identity> trusters, Change change) throws Exception {
		final List<Long> nanos = new ArrayList<Long>();
		final List<Long> cpuNanos = new ArrayList<Long>();
		for(Identity truster : trusters) {
			++mEdition;
			final IdentityXml xml = new IdentityXml("nickname", change != null);
			if(change != null) {
				final List<Object[]> trusts = new ArrayList<Object[]>();
				for(Trust trust : mWoT.getGivenTrusts(truster))
					trusts.add(new Object[] { trust.getTrustee(), (int)trust.getValue() });
				final Random random = new Random(mEdition);
				Collections.shuffle(trusts, random);
				change.apply(trusts, random);
				for(Object[] trust : trusts) {
					xml.trust(((Identity)trust[0]).getRequestURI().toString(), 0, (Integer)trust[1],
						"");
				}
			}
			final String uri = truster.getRequestURI().toString();
			final long startCPU = THREADS.getCurrentThreadCpuTime();
			final long start = System.nanoTime();
			xml.importAs(mWoT, uri, mEdition);
			nanos.add(System.nanoTime() - start);
			cpuNanos.add(THREADS.getCurrentThreadCpuTime() - startCPU);
			assertTrue(mWoT.getIdentityByID(truster.getID()).getLastFetchedEdition() == mEdition);
		}
		print(title, nanos, cpuNanos);
	}

	private void measureOwnTrust(String title, OwnIdentity own, List<Identity> trustees, int value)
			throws Exception {

		final List<Long> nanos = new ArrayList<Long>();
		final List<Long> cpuNanos = new ArrayList<Long>();
		for(Identity trustee : trustees) {
			final long startCPU = THREADS.getCurrentThreadCpuTime();
			final long start = System.nanoTime();
			mWoT.setTrust(own, trustee, (byte)value, "");
			nanos.add(System.nanoTime() - start);
			cpuNanos.add(THREADS.getCurrentThreadCpuTime() - startCPU);
		}
		print(title, nanos, cpuNanos);
	}

	private static void print(String title, List<Long> nanos, List<Long> cpuNanos) {
		System.out.println("RESULT " + String.format("%-34s", title) + format(nanos)
			+ ", without waiting for the disk" + format(cpuNanos));
	}

	private static String format(List<Long> nanos) {
		Collections.sort(nanos);
		return String.format(" median %9.1f ms, max. %9.1f ms", nanos.get(nanos.size() / 2) / 1e6,
			nanos.get(nanos.size() - 1) / 1e6);
	}

}
