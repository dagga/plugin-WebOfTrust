/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.Before;
import org.junit.Test;

import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.Score;
import plugins.WebOfTrust.Trust;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.tnr.ScoreGraph.Edge;

/**
 * Non-regression test T2.2 (Mantis 7047, "stability" of the Score computation): The {@link Score}s
 * must only depend on the final set of {@link Trust}s, not on the order in which the trust values
 * arrive, nor on intermediate values which are later overwritten or removed, nor on whether the
 * Score computation was incremental or a full recomputation.
 *
 * Each test applies the final trust set of {@link ScoreGraph} in {@link #PERMUTATIONS} random
 * orders (reproducible with -Ptest.seed=N) to fresh databases and compares the result with
 * {@link ScoreGraph#build(WebOfTrust)}, whose result is pinned by {@link ScoreGoldenGraphTest}. */
public final class ScoreOrderIndependenceTest extends AbstractJUnit4BaseTest {

	static final int PERMUTATIONS = 8;

	/** Trust values which hit the boundaries of the Score computation. Random values are added. */
	static final int[] INTERESTING_VALUES = { -100, -50, -1, 0, 1, 2, 4, 50, 100 };

	private WebOfTrust mWoT;

	/** {@link ScoreGraph#dump(WebOfTrust, Map)} of the canonical build. */
	private String mExpected;

	@Before public void setUp() throws Exception {
		mWoT = constructEmptyWebOfTrust();
		ScoreGraph.Identities ids = ScoreGraph.build(mWoT);
		mExpected = ScoreGraph.dump(mWoT, ids.getLabelsByID());
	}

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	/**
	 * (i) Incremental: Each trust is set in its own transaction, in random order. Identities are
	 * created when they first appear, so the OwnIdentitys may be created after other trusts.
	 * Some trusts first receive other values or are removed and set again, and some trusts which
	 * are not in the final set are created and removed again. */
	@Test public void testIncrementalInRandomOrder() throws Exception {
		for(int k = 0; k < PERMUTATIONS; ++k) {
			WebOfTrust wot = constructEmptyWebOfTrust();
			try {
				ScoreGraph.Identities ids = new ScoreGraph.Identities(wot);
				for(Event e : randomEvents()) {
					Identity truster = ids.get(e.truster);
					Identity trustee = ids.get(e.trustee);
					if(e.remove) {
						if(isOwnDistrust(wot, truster, trustee))
							TrustAccess.setTrust(wot, truster, trustee, (byte)1, "Avoid bug");
						TrustAccess.removeTrust(wot, truster, trustee);
					} else
						TrustAccess.setTrust(wot, truster, trustee, e.value, "TNR " + e.value);
				}
				ids.createMissing();
				assertSameScores("Incremental permutation " + k, wot, ids);
			} finally {
				wot.terminate();
			}
		}
	}

	/**
	 * (ii) Trust list imports, as WoT does when importing identity XML files: Each truster first
	 * imports an "old" trust list (a random part of its final trusts with random values, plus
	 * trusts which are not in the final set), then all trusters import their final trust list,
	 * which removes the trusts which are not in it. The order of the trusters and of the trusts
	 * within each list is random. */
	@Test public void testTrustListImportsInRandomOrder() throws Exception {
		for(int k = 0; k < PERMUTATIONS; ++k) {
			final WebOfTrust wot = constructEmptyWebOfTrust();
			try {
				final ScoreGraph.Identities ids = new ScoreGraph.Identities(wot);
				Map<String, List<Edge>> finalLists = finalTrustLists();
				List<String> labels = allLabels();

				// Old trust lists
				List<String> trusters = new ArrayList<String>(finalLists.keySet());
				Collections.shuffle(trusters, mRandom);
				for(String truster : trusters) {
					final List<Edge> oldList = new ArrayList<Edge>();
					for(Edge e : finalLists.get(truster)) {
						if(mRandom.nextInt(10) < 6)
							oldList.add(new Edge(e.truster, e.trustee, randomValue()));
					}
					int extra = mRandom.nextInt(3);
					while(extra > 0) {
						String trustee = labels.get(mRandom.nextInt(labels.size()));
						if(trustee.equals(truster) || isFinalEdge(truster, trustee))
							continue;
						oldList.add(new Edge(truster, trustee, randomValue()));
						--extra;
					}
					importTrustList(wot, ids, truster, oldList);
				}

				// Final trust lists
				Collections.shuffle(trusters, mRandom);
				for(String truster : trusters)
					importTrustList(wot, ids, truster, finalLists.get(truster));

				ids.createMissing();
				assertSameScores("Trust list import permutation " + k, wot, ids);
			} finally {
				wot.terminate();
			}
		}
	}

	/**
	 * (ii) Full recomputation: All trusts are set in random order in a single trust list import
	 * which skips the incremental computation and does a full computation at its end. Some trusts
	 * first receive other values. */
	@Test public void testFullComputationInRandomOrder() throws Exception {
		for(int k = 0; k < PERMUTATIONS; ++k) {
			final WebOfTrust wot = constructEmptyWebOfTrust();
			try {
				final ScoreGraph.Identities ids = new ScoreGraph.Identities(wot);
				List<String> labels = allLabels();
				Collections.shuffle(labels, mRandom);
				for(String label : labels)
					ids.create(label);

				final List<Edge> edges = new ArrayList<Edge>();
				for(Edge e : ScoreGraph.EDGES) {
					if(mRandom.nextBoolean())
						edges.add(new Edge(e.truster, e.trustee, randomValue()));
					edges.add(e);
				}
				shuffleKeepingOrderPerPair(edges);

				TrustAccess.importTrustList(wot, new TrustAccess.TrustListImport() {
					@Override public void run(TrustAccess.Batch batch) throws Exception {
						batch.scheduleFullScoreComputation();
						for(Edge e : edges)
							batch.setTrust(ids.get(e.truster), ids.get(e.trustee), e.value, "TNR");
					}
				});
				assertSameScores("Full computation permutation " + k, wot, ids);
			} finally {
				wot.terminate();
			}
		}
	}

	/**
	 * The OwnIdentitys are created after all trusts between non-own identities exist: Creating an
	 * OwnIdentity computes its trust tree with a full computation, then the trusts of the
	 * OwnIdentitys are added incrementally. */
	@Test public void testOwnIdentitiesCreatedLast() throws Exception {
		for(int k = 0; k < PERMUTATIONS; ++k) {
			final WebOfTrust wot = constructEmptyWebOfTrust();
			try {
				final ScoreGraph.Identities ids = new ScoreGraph.Identities(wot);
				List<String> others = new ArrayList<String>(ScoreGraph.OTHERS.keySet());
				Collections.shuffle(others, mRandom);
				for(String label : others)
					ids.create(label);

				List<Edge> nonOwnEdges = new ArrayList<Edge>();
				List<Edge> ownEdges = new ArrayList<Edge>();
				for(Edge e : ScoreGraph.EDGES) {
					if(ScoreGraph.OWN.containsKey(e.truster) || ScoreGraph.OWN.containsKey(e.trustee))
						ownEdges.add(e);
					else
						nonOwnEdges.add(e);
				}
				Collections.shuffle(nonOwnEdges, mRandom);
				for(Edge e : nonOwnEdges)
					TrustAccess.setTrust(wot, ids.get(e.truster), ids.get(e.trustee), e.value, "TNR");

				List<String> own = new ArrayList<String>(ScoreGraph.OWN.keySet());
				Collections.shuffle(own, mRandom);
				for(String label : own)
					ids.create(label);

				Collections.shuffle(ownEdges, mRandom);
				for(Edge e : ownEdges)
					TrustAccess.setTrust(wot, ids.get(e.truster), ids.get(e.trustee), e.value, "TNR");

				assertSameScores("Own identities created last, permutation " + k, wot, ids);
			} finally {
				wot.terminate();
			}
		}
	}

	private void assertSameScores(String message, WebOfTrust wot, ScoreGraph.Identities ids) {
		Map<String, String> labels = ids.getLabelsByID();
		assertEquals(message, mExpected, ScoreGraph.dump(wot, labels));
		// The stored Scores must equal a full recomputation, and the database must be intact.
		assertTrue(message, wot.verifyAndCorrectStoredScores());
		assertTrue(message, wot.verifyDatabaseIntegrity());
		assertEquals(message, mExpected, ScoreGraph.dump(wot, labels));
	}

	/** Sets the given trusts of the truster and removes its other trusts, in one import. */
	private void importTrustList(WebOfTrust wot, final ScoreGraph.Identities ids,
			final String trusterLabel, List<Edge> list) throws Exception {
		// Create the identities before the import: Creating them commits.
		final Identity truster = ids.get(trusterLabel);
		final List<Edge> shuffled = new ArrayList<Edge>(list);
		Collections.shuffle(shuffled, mRandom);
		final Set<String> newTrustees = new HashSet<String>();
		for(Edge e : shuffled) {
			ids.get(e.trustee);
			newTrustees.add(ids.get(e.trustee).getID());
		}

		final List<Identity> obsolete = new ArrayList<Identity>();
		final List<Identity> obsoleteOwnDistrust = new ArrayList<Identity>();
		synchronized(wot) {
			for(Trust t : wot.getGivenTrusts(truster)) {
				if(!newTrustees.contains(t.getTrustee().getID())) {
					obsolete.add(t.getTrustee());
					if(isOwnDistrust(wot, truster, t.getTrustee()))
						obsoleteOwnDistrust.add(t.getTrustee());
				}
			}
		}
		Collections.shuffle(obsolete, mRandom);
		final boolean removeFirst = mRandom.nextBoolean();

		TrustAccess.importTrustList(wot, new TrustAccess.TrustListImport() {
			@Override public void run(TrustAccess.Batch batch) throws Exception {
				for(Identity trustee : obsoleteOwnDistrust)
					batch.setTrust(truster, trustee, (byte)1, "Avoid bug");
				if(removeFirst) {
					for(Identity trustee : obsolete)
						batch.removeTrust(truster, trustee);
				}
				for(Edge e : shuffled)
					batch.setTrust(truster, ids.get(e.trustee), e.value, "TNR");
				if(!removeFirst) {
					for(Identity trustee : obsolete)
						batch.removeTrust(truster, trustee);
				}
			}
		});
	}

	/**
	 * CURRENT BEHAVIOUR, looks like a bug: Removing a trust <= 0 given by an OwnIdentity to an
	 * identity which also receives positive trust from others gives that identity a rank, but its
	 * trustees don't get Scores until the next full recomputation, see
	 * {@link ScoreRemoveOwnDistrustTest}. With assertions enabled the removal throws an
	 * AssertionError. To test the order independence of everything else, the tests first change
	 * such a trust to 1, then remove it.
	 * @return True if the truster is an OwnIdentity and gave a trust <= 0 to the trustee. */
	static boolean isOwnDistrust(WebOfTrust wot, Identity truster, Identity trustee)
			throws Exception {
		synchronized(wot) {
			return truster instanceof OwnIdentity
			    && wot.getTrust(truster, trustee).getValue() <= 0;
		}
	}

	static final class Event {
		final String truster;
		final String trustee;
		final boolean remove;
		final byte value;

		Event(String truster, String trustee, boolean remove, int value) {
			this.truster = truster;
			this.trustee = trustee;
			this.remove = remove;
			this.value = (byte)value;
		}
	}

	/**
	 * Random sequence of trust changes whose result is the final trust set of
	 * {@link ScoreGraph#EDGES}:
	 * - Each final trust is set to its final value by its last event. Before that it may be set to
	 *   a random value, or set to a random value, removed and set again.
	 * - Some trusts which are not in the final set are set to random values and removed again. */
	private List<Event> randomEvents() {
		// Occurrences of each pair in the shuffled list, the roles are assigned afterwards.
		List<String> pairs = new ArrayList<String>();
		Map<String, List<Event>> roles = new HashMap<String, List<Event>>();

		for(Edge e : ScoreGraph.EDGES) {
			List<Event> r = new ArrayList<Event>();
			int variant = mRandom.nextInt(10);
			if(variant >= 5) // Overwritten value
				r.add(new Event(e.truster, e.trustee, false, randomValue()));
			if(variant >= 8) // Removed and set again
				r.add(new Event(e.truster, e.trustee, true, 0));
			r.add(new Event(e.truster, e.trustee, false, e.value));
			addPair(pairs, roles, e.truster + " " + e.trustee, r);
		}

		List<String> labels = allLabels();
		int temporary = 15;
		while(temporary > 0) {
			String truster = labels.get(mRandom.nextInt(labels.size()));
			String trustee = labels.get(mRandom.nextInt(labels.size()));
			String pair = truster + " " + trustee;
			if(truster.equals(trustee) || isFinalEdge(truster, trustee) || roles.containsKey(pair))
				continue;
			List<Event> r = new ArrayList<Event>();
			r.add(new Event(truster, trustee, false, randomValue()));
			if(mRandom.nextBoolean())
				r.add(new Event(truster, trustee, false, randomValue()));
			r.add(new Event(truster, trustee, true, 0));
			addPair(pairs, roles, pair, r);
			--temporary;
		}

		Collections.shuffle(pairs, mRandom);
		List<Event> result = new ArrayList<Event>(pairs.size());
		Map<String, Integer> next = new HashMap<String, Integer>();
		for(String pair : pairs) {
			Integer i = next.get(pair);
			if(i == null)
				i = 0;
			result.add(roles.get(pair).get(i));
			next.put(pair, i + 1);
		}
		return result;
	}

	private static void addPair(List<String> pairs, Map<String, List<Event>> roles, String pair,
			List<Event> events) {
		roles.put(pair, events);
		for(int i = 0; i < events.size(); ++i)
			pairs.add(pair);
	}

	/** Shuffles the list but keeps the relative order of the edges between the same pair of
	 *  identities, so the last one stays the final value. */
	private void shuffleKeepingOrderPerPair(List<Edge> edges) {
		Map<String, List<Edge>> byPair = new LinkedHashMap<String, List<Edge>>();
		List<String> pairs = new ArrayList<String>();
		for(Edge e : edges) {
			String pair = e.truster + " " + e.trustee;
			if(!byPair.containsKey(pair))
				byPair.put(pair, new ArrayList<Edge>());
			byPair.get(pair).add(e);
			pairs.add(pair);
		}
		Collections.shuffle(pairs, mRandom);
		edges.clear();
		Map<String, Integer> next = new HashMap<String, Integer>();
		for(String pair : pairs) {
			Integer i = next.get(pair);
			if(i == null)
				i = 0;
			edges.add(byPair.get(pair).get(i));
			next.put(pair, i + 1);
		}
	}

	private int randomValue() {
		if(mRandom.nextBoolean())
			return INTERESTING_VALUES[mRandom.nextInt(INTERESTING_VALUES.length)];
		return mRandom.nextInt(201) - 100;
	}

	private static boolean isFinalEdge(String truster, String trustee) {
		for(Edge e : ScoreGraph.EDGES) {
			if(e.truster.equals(truster) && e.trustee.equals(trustee))
				return true;
		}
		return false;
	}

	private static Map<String, List<Edge>> finalTrustLists() {
		Map<String, List<Edge>> result = new LinkedHashMap<String, List<Edge>>();
		for(Edge e : ScoreGraph.EDGES) {
			if(!result.containsKey(e.truster))
				result.put(e.truster, new ArrayList<Edge>());
			result.get(e.truster).add(e);
		}
		return result;
	}

	private static List<String> allLabels() {
		List<String> result = new ArrayList<String>(ScoreGraph.OWN.keySet());
		result.addAll(ScoreGraph.OTHERS.keySet());
		return result;
	}


}
