/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

import org.junit.Test;

import freenet.crypt.DummyRandomSource;
import freenet.keys.FreenetURI;
import freenet.keys.InsertableClientSSK;

import plugins.WebOfTrust.util.StopWatch;

/**
 * This is NOT an actual unit test: It measures how long
 * {@link WebOfTrust#createOwnIdentity(FreenetURI, String, boolean, String)} takes upon a graph of
 * the size of the real network, see GitHub issue #44. It holds the lock of the {@link WebOfTrust}
 * during all of that time.
 *
 * It is excluded from the test suite by build.gradle (class name contains "Benchmark"). Run it
 * with assertions disabled (WoT has expensive assertions) on the test classpath, e.g.:
 * <code>java -da -Xmx1g -Dis_WOT_unit_test=true -Djava.io.tmpdir=... -cp ...
 * org.junit.runner.JUnitCore plugins.WebOfTrust.OwnIdentityCreationBenchmark</code>
 *
 * System properties:
 * - wot.bench.identities: default {@link DatabaseGraph#REAL_IDENTITIES}.
 * - wot.bench.subscribe: true to subscribe a client to the Scores, default false. */
public final class OwnIdentityCreationBenchmark extends AbstractJUnit4BaseTest {

	private static final int OWN_IDENTITIES = 3;

	private WebOfTrust mWoT;

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	@Test public void benchmark() throws Exception {
		final int identityCount
			= Integer.getInteger("wot.bench.identities", DatabaseGraph.REAL_IDENTITIES);
		mWoT = constructEmptyWebOfTrust();
		createGraph(identityCount);
		if(Boolean.getBoolean("wot.bench.subscribe"))
			mWoT.getSubscriptionManager().subscribeToScores(new UUID(44, 44));

		final DummyRandomSource random = new DummyRandomSource(44);
		for(int i = 0; i < OWN_IDENTITIES; ++i) {
			final FreenetURI uri = InsertableClientSSK.createRandom(random, "").getInsertURI();
			flushCaches();
			final StopWatch time = new StopWatch();
			final OwnIdentity identity = mWoT.createOwnIdentity(uri, "O" + i, true, null);
			time.stop();
			System.out.println("RESULT existing OwnIdentitys: " + i + ", creation: " + time
				+ ", Scores: " + mWoT.getGivenScores(identity).size());
		}

		final StopWatch time = new StopWatch();
		System.out.println("Scores are correct: " + mWoT.verifyAndCorrectStoredScores()
			+ ", full computation: " + time);
	}

	/** The amount and distribution of the trusts are the same as in {@link DatabaseGraph}. */
	private void createGraph(int identityCount) throws Exception {
		final StopWatch time = new StopWatch();
		final Random random = new Random(44);
		final int trustCount
			= (int)((long)DatabaseGraph.REAL_TRUSTS * identityCount / DatabaseGraph.REAL_IDENTITIES);
		// WebOfTrust only creates them itself if it runs in a node.
		final Method createSeedIdentities
			= WebOfTrust.class.getDeclaredMethod("createSeedIdentities");
		createSeedIdentities.setAccessible(true);
		createSeedIdentities.invoke(mWoT);

		synchronized(mWoT) {
		synchronized(mWoT.getIdentityDownloaderController()) {
		synchronized(mWoT.getSubscriptionManager()) {
		synchronized(Persistent.transactionLock(mWoT.getDatabase())) {
			// The first ones are the popular ones, so these are the seed identities.
			final List<Identity> identities
				= new ArrayList<Identity>(mWoT.getAllNonOwnIdentities().toList());
			while(identities.size() < identityCount) {
				final Identity identity = new Identity(mWoT, new SyntheticTrustGraph(1, 0,
					identities.size()).requestURIs.get(0), "i" + identities.size(), true);
				if(random.nextInt(10) != 0)
					identity.onFetched(1 + random.nextInt(1000), true, null);
				identity.storeWithoutCommit();
				identities.add(identity);
			}

			final Set<Long> existing = new HashSet<Long>();
			while(existing.size() < trustCount) {
				final int truster = (int)(identityCount * Math.pow(random.nextDouble(), 2));
				final int trustee = (int)(identityCount * Math.pow(random.nextDouble(), 2.5));
				if(truster == trustee || !existing.add((long)truster * identityCount + trustee))
					continue;
				final int kind = random.nextInt(100);
				final int value = kind < 8 ? -1 - random.nextInt(100)
					: kind < 12 ? 0 : 1 + random.nextInt(100);
				new Trust(mWoT, identities.get(truster), identities.get(trustee), (byte)value, "")
					.storeWithoutCommit();
			}
			Persistent.checkedCommit(mWoT.getDatabase(), this);
		}
		}
		}
		}
		System.out.println("Identities: " + identityCount + ", trusts: " + trustCount
			+ ", created in " + time);
	}
}
