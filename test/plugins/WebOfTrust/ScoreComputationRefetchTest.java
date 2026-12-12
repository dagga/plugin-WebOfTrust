/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static java.util.Collections.emptyList;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import freenet.keys.FreenetURI;
import plugins.WebOfTrust.Identity.FetchState;
import plugins.WebOfTrust.tnr.ErrorLogRecorder;
import plugins.WebOfTrust.tnr.TrustAccess;

/**
 * Tests when the Score computation calls {@link Identity#markForRefetch()}: Only if the best
 * capacity of the identity among all {@link OwnIdentity}s changes from 0 to &gt; 0, as that is
 * when {@link XMLTransformer} starts to import the trustees of its trust list, and never upon an
 * {@link OwnIdentity}.
 *
 * Mantis 6471 (GitHub issue #3): Creating a second OwnIdentity which trusts the same seeds caused
 * the Score computation to re-download every identity of its trust tree, because their capacity
 * changed from 0 to &gt; 0 in the tree of the new OwnIdentity.
 * Mantis 6475 (GitHub issue #11): markForRefetch() was called upon OwnIdentitys, which logs an
 * error.
 *
 * Each test covers the three Score computation implementations: The full one
 * (computeAllScoresWithoutCommit(), used e.g. by createOwnIdentity()), the incremental one for
 * new / increased trust (updateScoresWithoutCommit()) and the one for distrust
 * (updateScoresAfterDistrustWithoutCommit()). */
public final class ScoreComputationRefetchTest extends AbstractJUnit4BaseTest {

	private WebOfTrust mWoT;

	private ErrorLogRecorder mErrors;

	/** Trusted by all seeds. */
	private Identity mX;

	/** Trusted by {@link #mX}. */
	private Identity mY;

	/** Trusts all seeds, as every OwnIdentity does. */
	private OwnIdentity mO1;

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	/** An existing user: OwnIdentity O1 trusts the seeds, they and their trustees were fetched. */
	@Before public void setUp() throws Exception {
		mWoT = constructEmptyWebOfTrust();
		createSeedIdentities();
		// Set the fetch states before the trusts to keep the Trusts and EditionHints consistent
		// with them, as the integrity test checks that.
		mX = mWoT.addIdentity(getRandomRequestURI().toString());
		mY = mWoT.addIdentity(getRandomRequestURI().toString());
		setFetched(mX, 3);
		setFetched(mY, 5);
		mO1 = mWoT.createOwnIdentity(getRandomInsertURI(), "O1", true, null);
		for(Identity seed : getSeeds())
			setTrust(seed, mX, 100);
		setTrust(mX, mY, 100);
		
		assertTrue(mWoT.getBestCapacity(mY) > 0);

		mErrors = new ErrorLogRecorder()
			// createOwnIdentity() with a random URI
			.ignore("SHOULD NOT HAPPEN: Seed identity not known")
			.install();
	}

	@After public void uninstallErrorLogRecorder() {
		if(mErrors != null)
			mErrors.uninstall();
	}

	/** Mantis 6471 / GitHub issue #3, full Score computation. */
	@Test public void testSecondOwnIdentityTrustingSameSeeds() throws Exception {
		TreeMap<String, String> before = getFetchStates();

		OwnIdentity o2 = mWoT.createOwnIdentity(getRandomInsertURI(), "O2", true, null);

		// The new OwnIdentity gives the same capacities to everyone as O1 does.
		assertEquals(mWoT.getScore(mO1, mY).getCapacity(), mWoT.getScore(o2, mY).getCapacity());
		TreeMap<String, String> after = getFetchStates();
		after.remove(o2.getID());
		assertEquals(before, after);
		assertEquals(emptyList(), mErrors.takeMessages());
	}

	/** Mantis 6475 / GitHub issue #11 and Mantis 6471 / GitHub issue #3, incremental Score
	 *  computation: An OwnIdentity trusts another OwnIdentity, and an identity which another
	 *  OwnIdentity already gives capacity. */
	@Test public void testOwnIdentityTrustsKnownIdentities() throws Exception {
		OwnIdentity o2 = mWoT.createOwnIdentity(getRandomInsertURI(), "O2", true, null);
		TreeMap<String, String> before = getFetchStates();

		mWoT.setTrust(o2.getID(), mO1.getID(), (byte)100, "");
		mWoT.setTrust(mO1.getID(), o2.getID(), (byte)100, "");
		mWoT.setTrust(o2.getID(), mY.getID(), (byte)100, "");

		assertEquals(before, getFetchStates());
		assertEquals(emptyList(), mErrors.takeMessages());
	}

	/** Mantis 6475 / GitHub issue #11, Score computation after distrust: Removing a trust of an
	 *  OwnIdentity to another OwnIdentity. */
	@Test public void testOwnIdentityRemovesTrustOfOwnIdentity() throws Exception {
		OwnIdentity o2 = mWoT.createOwnIdentity(getRandomInsertURI(), "O2", true, null);
		mWoT.setTrust(o2.getID(), mO1.getID(), (byte)100, "");
		TreeMap<String, String> before = getFetchStates();

		mWoT.removeTrust(o2.getID(), mO1.getID());
		mWoT.setTrust(o2.getID(), mO1.getID(), (byte)-100, "");

		assertEquals(before, getFetchStates());
		assertEquals(emptyList(), mErrors.takeMessages());
	}

	/** The capacity of an identity changes from 0 to &gt; 0 in the tree of every OwnIdentity:
	 *  Its trust list must be downloaded again to import its trustees. Covers the full and the
	 *  incremental Score computation. */
	@Test public void testBestCapacityIncreaseRefetches() throws Exception {
		Identity z = mWoT.addIdentity(getRandomRequestURI().toString());
		mWoT.setTrust(mO1.getID(), z.getID(), (byte)0, "");
		setFetched(z, 4);
		assertEquals(0, mWoT.getBestCapacity(z));

		mWoT.setTrust(mO1.getID(), z.getID(), (byte)100, "");

		z = mWoT.getIdentityByID(z.getID());
		assertEquals(FetchState.NotFetched, z.getCurrentEditionFetchState());
		assertEquals(4, z.getNextEditionToFetch());

		// Same with the full Score computation, which e.g. createOwnIdentity() uses.
		final Identity z2 = mWoT.addIdentity(getRandomRequestURI().toString());
		mWoT.setTrust(mO1.getID(), z2.getID(), (byte)0, "");
		setFetched(z2, 6);
		assertEquals(0, mWoT.getBestCapacity(z2));
		
		TrustAccess.importTrustList(mWoT, new TrustAccess.TrustListImport() {
			@Override public void run(TrustAccess.Batch batch) throws Exception {
				batch.scheduleFullScoreComputation();
				batch.setTrust(mO1, z2, (byte)100, "");
			}
		});
		
		Identity z2After = mWoT.getIdentityByID(z2.getID());
		assertEquals(FetchState.NotFetched, z2After.getCurrentEditionFetchState());
		assertEquals(6, z2After.getNextEditionToFetch());
		assertEquals(emptyList(), mErrors.takeMessages());
	}

	/** The capacity of an identity changes from 0 to &gt; 0 because a distrust is removed: The
	 *  Score computation after distrust must refetch it as well. */
	@Test public void testBestCapacityIncreaseByRemovedDistrustRefetches() throws Exception {
		Identity h = mWoT.addIdentity(getRandomRequestURI().toString());
		mWoT.setTrust(mO1.getID(), h.getID(), (byte)100, "");
		Identity z = mWoT.addIdentity(getRandomRequestURI().toString());
		setTrust(h, z, 100);
		mWoT.setTrust(mO1.getID(), z.getID(), (byte)0, "");
		setFetched(z, 4);
		assertEquals(0, mWoT.getBestCapacity(z));

		mWoT.removeTrust(mO1.getID(), z.getID());

		assertTrue(mWoT.getBestCapacity(z) > 0);
		z = mWoT.getIdentityByID(z.getID());
		assertEquals(FetchState.NotFetched, z.getCurrentEditionFetchState());
		assertEquals(4, z.getNextEditionToFetch());
		assertEquals(emptyList(), mErrors.takeMessages());
	}

	private void createSeedIdentities() throws Exception {
		Method m = WebOfTrust.class.getDeclaredMethod("createSeedIdentities");
		m.setAccessible(true);
		m.invoke(mWoT);
	}

	private List<Identity> getSeeds() throws Exception {
		List<Identity> result = new ArrayList<Identity>();
		for(String uri : WebOfTrustInterface.SEED_IDENTITIES)
			result.add(mWoT.getIdentityByURI(uri));
		return result;
	}

	/** Sets a trust of any identity, with the incremental Score computation. */
	private void setTrust(Identity truster, Identity trustee, int value) throws Exception {
		synchronized(mWoT) {
			mWoT.setTrust(mWoT.getIdentityByID(truster.getID()),
				mWoT.getIdentityByID(trustee.getID()), (byte)value, "");
		}
	}

	/** Pretends the given edition was downloaded and imported. */
	private void setFetched(Identity identity, long edition) throws Exception {
		synchronized(mWoT) {
			Identity i = mWoT.getIdentityByID(identity.getID());
			i.forceSetEdition(edition);
			i.forceSetCurrentEditionFetchState(FetchState.Fetched);
			i.storeAndCommit();
		}
	}

	/** Key = Identity ID, value = fetch state and edition. */
	private TreeMap<String, String> getFetchStates() {
		TreeMap<String, String> result = new TreeMap<String, String>();
		synchronized(mWoT) {
			for(Identity i : mWoT.getAllIdentities()) {
				result.put(i.getID(), i.getCurrentEditionFetchState() + "@"
					+ i.getNextEditionToFetch() + " " + i.getLastFetchedEdition());
			}
		}
		return result;
	}
}
