/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Arrays;
import java.util.List;

import org.junit.Before;
import org.junit.Test;

import freenet.keys.FreenetURI;
import plugins.WebOfTrust.TrustGraph.Node;
import plugins.WebOfTrust.TrustGraph.Tree;
import plugins.WebOfTrust.database.DatabaseListener;

/** Tests that a {@link TrustGraph} always has the same content as the database. What is computed with
 *  it is tested by {@link RankComputationTest} and {@link ScoreUpdateEquivalenceTest}. */
public final class TrustGraphTest extends AbstractJUnit4BaseTest {

	private WebOfTrust mWoT;

	private TrustGraph mGraph;

	private OwnIdentity mOwn;

	private List<Identity> mIdentities;

	@Before public void setUp() throws Exception {
		mWoT = constructEmptyWebOfTrust();
		mGraph = mWoT.getTrustGraph();
		mOwn = addRandomOwnIdentities(1).get(0);
		mIdentities = addRandomIdentities(5);
		mWoT.setTrust(mOwn, identity(0), (byte)100, "");
		mWoT.setTrust(identity(0), identity(1), (byte)50, "");
		mWoT.setTrust(identity(0), identity(2), (byte)-50, "");
	}

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	private Identity identity(int i) {
		return mIdentities.get(i);
	}

	/** @param trusts Pairs of the number of the trustee in {@link #mIdentities} and the value. */
	private void assertTrusts(int truster, int... trusts) {
		final String[] expected = new String[trusts.length / 2];
		for(int i = 0; i < expected.length; ++i)
			expected[i] = identity(trusts[2 * i]).getID() + ' ' + trusts[2 * i + 1];
		Arrays.sort(expected);
		assertArrayEquals(expected, mGraph.getGivenTrusts(identity(truster)));
	}

	/** @param rank -1 if there is no Score. */
	private void assertScore(int trustee, int value, int rank, int capacity) {
		final Tree tree = mGraph.getTree(mOwn);
		final Node node = mGraph.getNode(identity(trustee));
		assertEquals(rank != -1, tree.hasScore(node));
		assertEquals(value, tree.getValue(node));
		assertEquals(rank, tree.getRank(node));
		assertEquals(capacity, tree.getCapacity(node));
	}

	@Test public void testContent() throws Exception {
		assertTrusts(0, 1, 50, 2, -50);
		assertScore(0, 100, 1, 40);
		assertScore(1, 20, 2, 16);
		assertScore(2, -20, Integer.MAX_VALUE, 0);
		assertScore(3, 0, -1, 0);

		mWoT.setTrust(identity(0), identity(3), (byte)10, "");
		mWoT.setTrust(identity(0), identity(1), (byte)100, "");
		mWoT.removeTrustIncludingNonOwn(identity(0).getID(), identity(2).getID());
		mWoT.setTrust(identity(0), identity(4), (byte)10, "");
		mWoT.setTrust(identity(0), identity(2), (byte)10, "");
		for(int i = 0; i < 2; ++i) {
			assertTrusts(0, 1, 100, 2, 10, 3, 10, 4, 10);
			assertScore(1, 40, 2, 16);
			assertScore(2, 4, 2, 16);
			assertTrue(mGraph.isSameAsDatabase());
			mGraph.clear(); // So it is read from the database the second time
		}
	}

	private interface Change {
		void apply() throws Exception;
	}

	/** Does the change, then rolls it back. */
	private void changeAndRollBack(Change change) throws Exception {
		synchronized(mWoT) {
		synchronized(mWoT.getIdentityDownloaderController()) {
		synchronized(mWoT.getSubscriptionManager()) {
		synchronized(Persistent.transactionLock(mWoT.getDatabase())) {
			change.apply();
			assertTrue(mGraph.isSameAsDatabase()); // Including the uncommitted changes
			Persistent.checkedRollback(mWoT.getDatabase(), this, null);
		}
		}
		}
		}
	}

	@Test public void testRollback() throws Exception {
		final Change[] changes = {
			() -> mWoT.setTrustWithoutCommit(identity(0), identity(1), (byte)-1, ""),
			() -> mWoT.setTrustWithoutCommit(identity(1), identity(3), (byte)10, ""),
			() -> mWoT.removeTrustWithoutCommit(mOwn, identity(0)) };
		for(Change change : changes) {
			for(boolean loadedBefore : new boolean[] { true, false }) {
				if(loadedBefore)
					mGraph.getNode(mOwn);
				else
					mGraph.clear();
				changeAndRollBack(change);
				assertTrusts(0, 1, 50, 2, -50);
				assertTrusts(1);
				assertScore(0, 100, 1, 40);
				assertScore(1, 20, 2, 16);
				assertScore(3, 0, -1, 0);
			}
		}
		mWoT.setTrust(identity(1), identity(3), (byte)100, "");
		assertScore(3, 16, 3, 6);
	}

	@Test public void testDeletingAndRestoringOwnIdentity() throws Exception {
		final FreenetURI insertURI = mOwn.getInsertURI();
		mWoT.setTrust(identity(0), mOwn, (byte)30, "");
		assertTrue(mGraph.getTree(mOwn).hasScore(mGraph.getNode(identity(1))));

		mWoT.deleteOwnIdentity(mOwn.getID());
		assertTrue(mGraph.isSameAsDatabase());
		assertFalse(mGraph.getTree(mOwn).hasScore(mGraph.getNode(identity(1))));

		mOwn = mWoT.restoreOwnIdentity(insertURI);
		assertTrue(mGraph.isSameAsDatabase());
		mWoT.setTrust(mOwn, identity(0), (byte)100, "");
		assertScore(1, 20, 2, 16);
		assertTrue(mGraph.isSameAsDatabase());
	}

	/** As {@link WebOfTrust#deleteOrphanObjects()}, if a damaged database contains such objects. */
	@Test public void testDeletingOrphans() throws Exception {
		assertTrusts(0, 1, 50, 2, -50);
		final Trust trust = mWoT.getTrust(identity(0), identity(1));
		final Score score = mWoT.getScore(mOwn, identity(1));
		PersistentObjects.set(trust, "mTrustee", null);
		PersistentObjects.set(score, "mTrustee", null);
		// The second time as if the graph had been read without the orphans.
		for(int i = 0; i < 2; ++i) {
			mGraph.beforeDelete(trust);
			mGraph.beforeDelete(score);
			assertTrusts(0, 2, -50);
			assertScore(1, 0, -1, 0);
		}

		mWoT.getDatabase().refresh(trust);
		mWoT.getDatabase().refresh(score);
		mGraph.clear();
	}

	/** An exception while a changed object is stored must not leave the change in the graph. */
	@Test public void testFailureOfDatabase() throws Exception {
		mGraph.getNode(mOwn); // Reads the database
		final boolean[] fail = { true };
		mWoT.getDatabase().addListener(new DatabaseListener() {
			@Override public void beforeStore(Object object) {
				if(fail[0] && object instanceof Score)
					throw new IllegalStateException();
			}
		});
		try {
			mWoT.setTrust(identity(1), identity(3), (byte)100, "");
			fail();
		} catch(IllegalStateException e) { }
		fail[0] = false;
		assertTrue(mWoT.verifyAndCorrectStoredScores());
		assertTrusts(1);
		mWoT.setTrust(identity(1), identity(3), (byte)100, "");
		assertScore(3, 16, 3, 6);
	}

	/** {@link WebOfTrust#computeAllScoresWithoutCommit()} relies on it. */
	@Test public void testIsSameAsDatabaseFindsDifferences() throws Exception {
		final Trust trust = mWoT.getTrust(identity(0), identity(1));
		final Score score = mWoT.getScore(mOwn, identity(1));
		for(Persistent object : new Persistent[] { trust, score }) {
			mGraph.getNode(mOwn); // Reads the database
			assertTrue(mGraph.isSameAsDatabase());
			mGraph.beforeDelete(object); // Not deleted from the database
			assertFalse(mGraph.isSameAsDatabase());
			mGraph.clear();
		}
	}

	/** Many identities: The arrays have to grow. */
	@Test public void testLargeGraph() throws Exception {
		final Node before = mGraph.getNode(identity(0));
		assertSame(before, mGraph.getNode(identity(0)));
		mIdentities.addAll(addRandomIdentities(100));
		for(int i = 5; i < mIdentities.size(); ++i) {
			mWoT.setTrust(identity(0), identity(i), (byte)100, "");
			mWoT.setTrust(identity(i), identity(4), (byte)1, "");
		}
		assertEquals(102, mGraph.getGivenTrusts(identity(0)).length);
		assertScore(104, 40, 2, 16);
		assertTrue(mGraph.isSameAsDatabase());
		mGraph.clear();
		assertNotSame(before, mGraph.getNode(identity(0)));
		assertEquals(102, mGraph.getGivenTrusts(identity(0)).length);
		assertScore(104, 40, 2, 16);
	}

}
