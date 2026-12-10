/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.Before;
import org.junit.Test;

import freenet.keys.FreenetURI;
import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.Identity.FetchState;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.Score;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.exceptions.NotInTrustTreeException;

/**
 * Non-regression test T7.1, extends WoTTest.testRefetchDueToCapacityChange(): When the Score of
 * an identity changes so that WoT starts fetching it, or so that its capacity changes from 0 to
 * &gt; 0 (it may then introduce its trustees, so its current trust list must be imported again),
 * the Score computation calls Identity.markForRefetch(), which changes the edition and the
 * {@link FetchState}.
 *
 * Pins the resulting (FetchState, raw edition, next edition to fetch) for a table of
 * initial fetch states x trust changes x Score computation modes (incremental and full) in
 * test/fixtures/scores/refetch-semantics.txt.
 *
 * Observations on "next" (golden file refetch-semantics.txt):
 * - markForRefetch() is called whenever WoT starts fetching an identity, also if its capacity
 *   stays 0 (e.g. "O: none -> 0"), and then decreases a NotFetched edition: NotFetched@7 becomes
 *   NotFetched@6, edition 6 is downloaded again. (Known, see the TODO "Figure out if this is
 *   necessary" in WebOfTrust.updateScoresAfterDistrustWithoutCommit().)
 * - markForRefetch() on a ParsingFailed edition only decreases the edition and keeps
 *   ParsingFailed: ParsingFailed@3 becomes ParsingFailed@2, so the edition 2 which was imported
 *   is now marked as unparseable, and the fetcher downloads the unparseable edition 3 again
 *   instead of edition 2 whose trust list should be imported.
 * - Row "H: 100, O: 0 -> removed": the capacity changes from 0 to 16, the full computation marks
 *   the edition for refetch, the incremental computation (updateScoresAfterDistrustWithoutCommit(),
 *   used for all removed trusts) does not.
 *
 * Behavior of the IdentityFetcher rewrite branch, pinned in refetch-semantics.rewrite.txt, see
 * test/fixtures/scores/EXPECTED-DIFFERENCES-rewrite.md:
 * - markForRefetch() of a ParsingFailed edition decreases the edition and sets NotFetched:
 *   ParsingFailed@3 becomes NotFetched@2, next edition to fetch 2.
 *   See {@link #testRefetchOfParsingFailedEdition()}.
 * - An identity is refetched only if its best capacity, i.e. its highest capacity in the trust
 *   trees of all OwnIdentitys, changes from 0 to &gt; 0 (Mantis 6471): no refetch if the capacity
 *   stays 0 ("O: none -> 0") or if another tree gave it capacity already ("O2: 100, O: 0 -> 100").
 * - Both the incremental and the full computation refetch upon "H: 100, O: 0 -> removed".
 *   See {@link #testCapacityIncreaseByRemovedTrustRefetches()}. */
public final class RefetchSemanticsTest extends AbstractJUnit4BaseTest {

	private WebOfTrust mWoT;

	/** The tree owner whose trust values change. */
	private OwnIdentity mO;

	/** A second tree owner, for the case where the trustee is fetched due to its trust tree. */
	private OwnIdentity mO2;

	/** Rank 1 in mO's tree (capacity 40), to give the trustee a rank 2 (capacity 16). */
	private Identity mH;

	@Before public void setUp() throws Exception {
		mWoT = constructEmptyWebOfTrust();
		mO = mWoT.createOwnIdentity(new FreenetURI(ScoreGraph.OWN.get("O1")), "O", true, null);
		mO2 = mWoT.createOwnIdentity(new FreenetURI(ScoreGraph.OWN.get("O2")), "O2", true, null);
		mH = mWoT.addIdentity(ScoreGraph.OTHERS.get("A"));
		mWoT.setTrust(mO.getID(), mH.getID(), (byte)100, "");
	}

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	/** Initial fetch states of the trustee. */
	static final Object[][] STATES = {
		{ FetchState.NotFetched, 0L },    // Never fetched
		{ FetchState.NotFetched, 7L },    // Edition 6 fetched, 7 not yet
		{ FetchState.Fetched, 5L },
		{ FetchState.ParsingFailed, 3L },
	};

	/** A trust change of the trustee X. Before the change, the trust values of setup() exist and
	 *  the trustee is put into the initial fetch state. */
	abstract static class Transition {
		final String name;
		Transition(String name) {
			this.name = name;
		}
		/** Trusts which exist before the change, in their own transactions. */
		abstract void setup(RefetchSemanticsTest t, Identity x) throws Exception;
		/** The change, applied through the given operations. */
		abstract void change(Operations ops, Identity x) throws Exception;
	}

	/** Trust changes, either incremental or as one batch with a full Score computation. */
	interface Operations {
		void setTrust(Identity truster, Identity trustee, int value) throws Exception;
		void removeTrust(Identity truster, Identity trustee) throws Exception;
	}

	final Operations mIncremental = new Operations() {
		@Override public void setTrust(Identity truster, Identity trustee, int value) {
			TrustAccess.setTrust(mWoT, truster, trustee, (byte)value, "");
		}
		@Override public void removeTrust(Identity truster, Identity trustee) throws Exception {
			TrustAccess.removeTrust(mWoT, truster, trustee);
		}
	};

	static final List<Transition> TRANSITIONS = new ArrayList<Transition>();

	static {
		// Not in the trust tree before
		TRANSITIONS.add(ownChange(null, 100));
		TRANSITIONS.add(ownChange(null, 0));
		TRANSITIONS.add(ownChange(null, -50));
		// Capacity 0 to > 0
		TRANSITIONS.add(ownChange(0, 100));
		TRANSITIONS.add(ownChange(-50, 100));
		// Capacity > 0 to 0
		TRANSITIONS.add(ownChange(100, 0));
		TRANSITIONS.add(ownChange(100, -50));
		// Capacity stays 0
		TRANSITIONS.add(ownChange(0, -50));
		TRANSITIONS.add(ownChange(-50, 0));
		// Removed from the trust tree
		TRANSITIONS.add(ownChange(100, null));
		TRANSITIONS.add(ownChange(0, null));
		TRANSITIONS.add(ownChange(-50, null));

		// H (rank 1) trusts X with 100: capacity 16 if O has no trust
		TRANSITIONS.add(new Transition("H: 100, O: 0 -> removed (capacity 0 -> 16)") {
			@Override void setup(RefetchSemanticsTest t, Identity x) throws Exception {
				t.mIncremental.setTrust(t.mH, x, 100);
				t.mIncremental.setTrust(t.mO, x, 0);
			}
			@Override void change(Operations ops, Identity x) throws Exception {
				ops.removeTrust(sCurrent.mO, x);
			}
		});
		TRANSITIONS.add(new Transition("H: 100, O: 100 -> removed (capacity 40 -> 16)") {
			@Override void setup(RefetchSemanticsTest t, Identity x) throws Exception {
				t.mIncremental.setTrust(t.mH, x, 100);
				t.mIncremental.setTrust(t.mO, x, 100);
			}
			@Override void change(Operations ops, Identity x) throws Exception {
				ops.removeTrust(sCurrent.mO, x);
			}
		});
		TRANSITIONS.add(new Transition("O: none, H: none -> 100 (capacity none -> 16)") {
			@Override void setup(RefetchSemanticsTest t, Identity x) throws Exception {}
			@Override void change(Operations ops, Identity x) throws Exception {
				ops.setTrust(sCurrent.mH, x, 100);
			}
		});
		TRANSITIONS.add(new Transition("O: 0, H: none -> 100 (capacity stays 0)") {
			@Override void setup(RefetchSemanticsTest t, Identity x) throws Exception {
				t.mIncremental.setTrust(t.mO, x, 0);
			}
			@Override void change(Operations ops, Identity x) throws Exception {
				ops.setTrust(sCurrent.mH, x, 100);
			}
		});
		// Another tree owner already fetches X with capacity 40
		TRANSITIONS.add(new Transition("O2: 100, O: 0 -> 100 (capacity in O's tree 0 -> 40)") {
			@Override void setup(RefetchSemanticsTest t, Identity x) throws Exception {
				t.mIncremental.setTrust(t.mO2, x, 100);
				t.mIncremental.setTrust(t.mO, x, 0);
			}
			@Override void change(Operations ops, Identity x) throws Exception {
				ops.setTrust(sCurrent.mO, x, 100);
			}
		});
	}

	/** The test instance which runs a transition, for the anonymous classes above. */
	private static RefetchSemanticsTest sCurrent;

	/** O sets trust "from" (null = none), then changes it to "to" (null = removed). */
	static Transition ownChange(final Integer from, final Integer to) {
		return new Transition("O: " + (from != null ? from : "none") + " -> "
				+ (to != null ? to : "removed")) {
			@Override void setup(RefetchSemanticsTest t, Identity x) throws Exception {
				if(from != null)
					t.mIncremental.setTrust(t.mO, x, from);
			}
			@Override void change(Operations ops, Identity x) throws Exception {
				if(to != null)
					ops.setTrust(sCurrent.mO, x, to);
				else
					ops.removeTrust(sCurrent.mO, x);
			}
		};
	}

	@Test public void testRefetchTable() throws Exception {
		sCurrent = this;
		StringBuilder out = new StringBuilder();
		out.append("# initial state of X | trust change | Score computation"
			+ " => capacity of X in O's tree before -> after | state of X after\n");
		for(Transition transition : TRANSITIONS) {
			for(Object[] state : STATES) {
				for(boolean full : new boolean[] { false, true }) {
					out.append(state[0]).append('@').append(state[1]);
					out.append(" | ").append(transition.name);
					out.append(" | ").append(full ? "full" : "incremental");
					out.append(" => ").append(run(transition, (FetchState)state[0],
						(Long)state[1], full));
					out.append('\n');
				}
			}
		}
		GoldenFiles.assertMatches("scores/refetch-semantics.txt", out.toString());
		assertTrue(mWoT.verifyAndCorrectStoredScores());
	}

	/** See the class JavaDoc. */
	@Test public void testRefetchOfParsingFailedEdition() throws Exception {
		sCurrent = this;
		String result = run(ownChange(0, 100), FetchState.ParsingFailed, 3, false);
		// Branch "next" yields "0 -> 40 | fetchState=ParsingFailed rawEdition=2
		// nextEditionToFetch=3", which marks the imported edition 2 as unparseable.
		assertEquals(
			"0 -> 40 | fetchState=NotFetched rawEdition=2 nextEditionToFetch=2", result);
	}

	/** See the class JavaDoc. */
	@Test public void testCapacityIncreaseByRemovedTrustRefetches() throws Exception {
		sCurrent = this;
		Transition t = TRANSITIONS.get(12);
		assertEquals("H: 100, O: 0 -> removed (capacity 0 -> 16)", t.name);
		String incremental = run(t, FetchState.Fetched, 5, false);
		String full = run(t, FetchState.Fetched, 5, true);
		// On branch "next" the incremental computation does not refetch: "0 -> 16 |
		// fetchState=Fetched rawEdition=5 nextEditionToFetch=6".
		assertEquals("0 -> 16 | fetchState=NotFetched rawEdition=5 nextEditionToFetch=5",
			incremental);
		assertEquals("0 -> 16 | fetchState=NotFetched rawEdition=5 nextEditionToFetch=5", full);
	}

	private String run(final Transition transition, FetchState state, long edition,
			boolean full) throws Exception {
		final Identity x = mWoT.addIdentity(getRandomRequestURI().toString());
		transition.setup(this, x);

		x.forceSetEdition(edition);
		x.forceSetCurrentEditionFetchState(state);
		TrustAccess.storeAndCommit(mWoT, x);

		String capacityBefore = capacity(x);
		if(!full) {
			transition.change(mIncremental, x);
		} else {
			TrustAccess.importTrustList(mWoT, new TrustAccess.TrustListImport() {
				@Override public void run(final TrustAccess.Batch batch) throws Exception {
					batch.scheduleFullScoreComputation();
					transition.change(new Operations() {
						@Override public void setTrust(Identity truster, Identity trustee,
								int value) {
							batch.setTrust(truster, trustee, (byte)value, "");
						}
						@Override public void removeTrust(Identity truster, Identity trustee)
								throws Exception {
							batch.removeTrust(truster, trustee);
						}
					}, x);
				}
			});
		}

		synchronized(mWoT) {
			Identity after = mWoT.getIdentityByID(x.getID());
			return capacityBefore + " -> " + capacity(after)
				+ " | fetchState=" + after.getCurrentEditionFetchState()
				+ " rawEdition=" + Compat.getRawEdition(after)
				+ " nextEditionToFetch=" + Compat.getNextEditionToFetch(after);
		}
	}

	private String capacity(Identity x) {
		synchronized(mWoT) {
			try {
				Score s = mWoT.getScore(mO, x);
				return Integer.toString(s.getCapacity());
			} catch(NotInTrustTreeException e) {
				return "none";
			}
		}
	}

}
