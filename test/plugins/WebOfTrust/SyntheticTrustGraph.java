/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Random;

import freenet.crypt.DummyRandomSource;
import freenet.keys.InsertableClientSSK;
import freenet.support.Base64;

/**
 * A deterministic synthetic trust graph which resembles the real network of Web of Trust, for
 * the tests and benchmarks of the incremental {@link Score} computation, see
 * {@link ScoreIncrementalEventsTest} and {@link IncrementalScoreComputationBenchmark}:
 * - The number of trusts which an identity gives is heavy-tailed (Pareto): about a third of the
 *   identities give none, most give a few, some give hundreds.
 * - The number of trusts which an identity receives follows a power law: the identities with a
 *   low index are the popular ones, like the seed identities.
 * - Most trust values are positive, some are 0 (like the trust given to the solvers of
 *   introduction puzzles) and some are negative.
 *
 * The graph only depends on its parameters: It is generated with {@link Random}, whose algorithm
 * is specified, and the keys of the identities are derived from it, so the identity IDs and thus
 * the order of the database queries are the same in every run. The {@link OwnIdentity}s are
 * not part of the generated graph, {@link #create(WebOfTrust, int)} adds them. */
final class SyntheticTrustGraph {

	/** Number of non-own identities. */
	final int identityCount;

	/** Request URIs of the non-own identities, index = number of the identity. */
	final List<String> requestURIs;

	/** The trusts between the non-own identities: index of the truster, index of the trustee,
	 *  value. */
	final List<int[]> trusts = new ArrayList<int[]>();

	/** The identity which gives the most trusts, the lowest index if several do. */
	final int hub;

	/**
	 * @param identityCount Number of non-own identities.
	 * @param maxGivenTrusts Maximum number of trusts which an identity gives.
	 * @param seed Seed of the {@link Random} which generates the graph. */
	SyntheticTrustGraph(int identityCount, int maxGivenTrusts, long seed) {
		this.identityCount = identityCount;
		final Random random = new Random(seed);

		requestURIs = new ArrayList<String>(identityCount);
		final HashSet<String> uris = new HashSet<String>();
		while(requestURIs.size() < identityCount) {
			byte[] routingKey = new byte[32];
			byte[] cryptoKey = new byte[32];
			random.nextBytes(routingKey);
			random.nextBytes(cryptoKey);
			String uri = "USK@" + Base64.encode(routingKey) + "," + Base64.encode(cryptoKey)
				+ ",AQACAAE/WebOfTrust/0";
			if(uris.add(uri))
				requestURIs.add(uri);
		}

		final int maxTrustees = Math.min(maxGivenTrusts, identityCount / 2);
		int hubIndex = 0;
		int hubTrustees = -1;
		for(int truster = 0; truster < identityCount; ++truster) {
			// Pareto distribution: P(trusteeCount >= k) = (3 / (k + 3))^1.2
			double u = random.nextDouble();
			int trusteeCount = (int)(3 / Math.pow(1 - u, 1 / 1.2)) - 3;
			trusteeCount = Math.max(0, Math.min(trusteeCount, maxTrustees));

			if(trusteeCount > hubTrustees) {
				hubIndex = truster;
				hubTrustees = trusteeCount;
			}

			HashSet<Integer> trustees = new HashSet<Integer>();
			while(trustees.size() < trusteeCount) {
				// Power law of the received trusts: P(trustee < k) = (k / identityCount)^0.4
				int trustee = (int)(identityCount * Math.pow(random.nextDouble(), 2.5));
				if(trustee == truster || !trustees.add(trustee))
					continue;

				trusts.add(new int[] { truster, trustee, randomTrustValue(random) });
			}
		}
		hub = hubIndex;
	}

	private static int randomTrustValue(Random random) {
		int kind = random.nextInt(100);
		if(kind < 4)
			return -100;
		if(kind < 8)
			return -1 - random.nextInt(100);
		if(kind < 12)
			return 0;
		if(kind < 56)
			return 100;
		return 1 + random.nextInt(100);
	}

	/** The identities of the graph after {@link SyntheticTrustGraph#create(WebOfTrust, int)}. */
	static final class Identities {
		final List<OwnIdentity> own = new ArrayList<OwnIdentity>();
		final List<Identity> others = new ArrayList<Identity>();
		
		/** Key = {@link Identity#getID()}, value = "O1", "O2", ... for the OwnIdentitys,
		 *  "X0", "X1", ... for the others. */
		final HashMap<String, String> labelsByID = new HashMap<String, String>();
		
		String label(Identity identity) {
			String label = labelsByID.get(identity.getID());
			if(label == null)
				throw new IllegalArgumentException("Unknown identity: " + identity);
			return label;
		}
	}

	/**
	 * Stores the given number of {@link OwnIdentity}s, the non-own identities and the trusts of
	 * the graph in the database, and computes the Scores with a single full computation.
	 * The OwnIdentitys give no trust: The caller decides which identities they trust. */
	Identities create(WebOfTrust wot, int ownIdentityCount) throws Exception {
		return create(wot, ownIdentityCount, new int[0][]);
	}

	/**
	 * Same as {@link #create(WebOfTrust, int)}, but the OwnIdentitys also give the given trusts,
	 * which are computed by the same full computation.
	 * 
	 * @param ownTrusts Number of the OwnIdentity (1 for the first one), index of the trustee
	 *     among the non-own identities, value. */
	Identities create(WebOfTrust wot, int ownIdentityCount, int[][] ownTrusts) throws Exception {
		final Identities result = new Identities();
		final DummyRandomSource keyRandom = new DummyRandomSource(identityCount);
		for(int i = 0; i < ownIdentityCount; ++i) {
			result.own.add(wot.createOwnIdentity(
				InsertableClientSSK.createRandom(keyRandom, "").getInsertURI(),
				"O" + (i + 1), true, null));
			result.labelsByID.put(result.own.get(i).getID(), "O" + (i + 1));
		}
		for(String uri : requestURIs) {
			Identity identity = wot.addIdentity(uri);
			result.labelsByID.put(identity.getID(), "X" + result.others.size());
			result.others.add(identity);
		}

		synchronized(wot) {
		synchronized(wot.getIdentityDownloaderController()) {
		synchronized(wot.getSubscriptionManager()) {
		synchronized(Persistent.transactionLock(wot.getDatabase())) {
			try {
				wot.beginTrustListImport();
				for(int[] t : trusts) {
					wot.setTrustWithoutCommit(result.others.get(t[0]), result.others.get(t[1]),
						(byte)t[2], "");
				}
				for(int[] t : ownTrusts) {
					wot.setTrustWithoutCommit(result.own.get(t[0] - 1), result.others.get(t[1]),
						(byte)t[2], "");
				}
				wot.finishTrustListImport();
				Persistent.checkedCommit(wot.getDatabase(), this);
			} catch(RuntimeException e) {
				wot.abortTrustListImport(e);
				throw e;
			}
		}
		}
		}
		}
		return result;
	}
}
