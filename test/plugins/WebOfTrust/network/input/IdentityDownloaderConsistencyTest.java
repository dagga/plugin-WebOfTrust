/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.network.input;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Method;
import java.util.Date;

import org.junit.Before;
import org.junit.Test;

import plugins.WebOfTrust.database.Query;

import freenet.keys.FreenetURI;
import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.Persistent;
import plugins.WebOfTrust.Persistent.InitializingObjectSet;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.tnr.IdentityXml;
import plugins.WebOfTrust.tnr.Keys;

/**
 * Tests whether the {@link IdentityDownloader}s download what the {@link plugins.WebOfTrust.Score}
 * database says they should download, and whether
 * {@link WebOfTrust#verifyAndCorrectStoredScores()} detects and repairs it if they don't, by
 * {@link IdentityDownloader#selfTest(Identity)}.
 *
 * The identities: OwnIdentity O trusts T (rank 1, capacity 40) and Z with 0 (rank
 * Integer.MAX_VALUE, capacity 0), T trusts I (rank 2, capacity 16). U is not trusted by anyone. */
public final class IdentityDownloaderConsistencyTest extends AbstractJUnit4BaseTest {

	private WebOfTrust mWoT;

	private IdentityDownloaderController mController;

	private IdentityDownloaderFast mFast;

	private OwnIdentity mO;

	private Identity mT;

	private Identity mZ;

	private Identity mI;

	private Identity mU;


	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	@Before public void setUp() throws Exception {
		mWoT = constructEmptyWebOfTrust();
		mController = mWoT.getIdentityDownloaderController();
		mFast = mController.getIdentityDownloaderFast();

		mO = mWoT.createOwnIdentity(new FreenetURI(Keys.INSERT_O), "O", true, null);
		mT = mWoT.addIdentity(Keys.REQUEST_S);
		mZ = mWoT.addIdentity(Keys.REQUEST_M1);
		mI = mWoT.addIdentity(Keys.REQUEST_C);
		mU = mWoT.addIdentity(Keys.REQUEST_M2);
		mWoT.setTrust(mO.getID(), mT.getID(), (byte)100, "");
		mWoT.setTrust(mO.getID(), mZ.getID(), (byte)0, "");
		new IdentityXml("T", true).trust(Keys.REQUEST_C, -1, 100, "")
			.importAs(mWoT, Keys.REQUEST_S, 1);

		assertTrue(mWoT.shouldFetchIdentity(mT));
		assertTrue(mWoT.shouldFetchIdentity(mZ));
		assertTrue(mWoT.shouldFetchIdentity(mI));
		assertFalse(mWoT.shouldFetchIdentity(mU));
		assertFastDownloads(true, true, true, false, false);
		assertTrue(mWoT.verifyAndCorrectStoredScores());
	}

	/** @return The state of {@link IdentityDownloaderFast} about the given Identity, considering
	 *     queued commands as processed. */
	private boolean fastDownloads(Identity i) throws Exception {
		synchronized(mWoT) {
		synchronized(mController) {
		synchronized(Persistent.transactionLock(mWoT.getDatabase())) {
			return mFast.getShouldFetchState(mWoT.getIdentityByID(i.getID()));
		}}}
	}

	private void assertFastDownloads(boolean o, boolean t, boolean z, boolean i, boolean u)
			throws Exception {

		assertEquals(o, fastDownloads(mO));
		assertEquals(t, fastDownloads(mT));
		assertEquals(z, fastDownloads(mZ));
		assertEquals(i, fastDownloads(mI));
		assertEquals(u, fastDownloads(mU));
	}

	/** Runs the given code like WebOfTrust runs the IdentityDownloader callbacks: under its
	 *  locks, in a transaction which is committed afterwards. */
	private void inTransaction(Runnable r) {
		synchronized(mWoT) {
		synchronized(mController) {
		synchronized(Persistent.transactionLock(mWoT.getDatabase())) {
			try {
				r.run();
				Persistent.checkedCommit(mWoT.getDatabase(), this);
			} catch(RuntimeException | Error e) {
				Persistent.checkedRollback(mWoT.getDatabase(), this, e);
				throw e;
			}
		}}}
	}

	/** @return The number of {@link EditionHint}s stored with the given source and target. */
	private int hintCount(Identity source, Identity target) {
		synchronized(mWoT) {
		synchronized(mController) {
			Query q = mWoT.getDatabase().query();
			q.constrain(EditionHint.class);
			int count = 0;
			for(EditionHint h : new InitializingObjectSet<EditionHint>(mWoT, q)) {
				if(h.getSourceIdentity().getID().equals(source.getID())
						&& h.getTargetIdentity().getID().equals(target.getID()))
					++count;
			}
			return count;
		}}
	}

	/** Stores an {@link EditionHint} behind the back of the {@link IdentityDownloaderSlow}, i.e.
	 *  without checking whether it should be stored. */
	private void storeHint(final Identity source, final Identity target, final long edition) {
		inTransaction(new Runnable() { @Override public void run() {
			EditionHint.constructInsecure(mWoT, source, target, new Date(), 40, 100, edition)
				.storeWithoutCommit();
		}});
	}

	/**
	 * An {@link OwnIdentity} whose trust tree was not initialized, i.e. which has no Score for
	 * itself, does not give Scores to its trustees, so they must not be downloaded:
	 * {@link IdentityDownloaderFast} must decide on the Scores, not on the Trusts alone.
	 * (WoTTest.testSetTrust1() failed because of that: Fast's state did not match the Scores
	 * when the database was reopened.) */
	@Test public void testTrusteeOfOwnIdentityWithoutTrustTree() throws Exception {
		OwnIdentity a = new OwnIdentity(mWoT, Keys.INSERT_A, "A", true);
		// storeAndCommit() is protected.
		Method storeAndCommit = Identity.class.getDeclaredMethod("storeAndCommit");
		storeAndCommit.setAccessible(true);
		storeAndCommit.invoke(a);

		mWoT.setTrust(a.getID(), mU.getID(), (byte)10, "");
		assertFalse(mWoT.shouldFetchIdentity(mU));
		assertFalse(fastDownloads(mU));
		assertFalse(fastDownloads(a));
		assertTrue(mWoT.verifyAndCorrectStoredScores());
		// testDatabaseIntegrityAfterTermination() reopens the database, i.e. tests
		// IdentityDownloaderFast.start().
	}

	/**
	 * An OwnIdentity which is created by {@link WebOfTrust#createOwnIdentity(FreenetURI, String,
	 * boolean, String)} trusts the seed identities. The Scores are only computed once all of
	 * those Trusts are stored, so the {@link IdentityDownloader} is told about the Trusts before
	 * the Scores are computed.
	 * If a seed was eligible for download already, i.e. {@link WebOfTrust#shouldFetchIdentity(
	 * Identity)} does not change, the {@link IdentityDownloaderFast} must nevertheless start
	 * downloading it as it is now trusted directly by an OwnIdentity. */
	@Test public void testOwnIdentityTrustsEligibleSeed() throws Exception {
		// The first of WebOfTrustInterface.SEED_IDENTITIES, which is not visible here.
		String seedURI = "USK@QeTBVWTwBldfI-lrF~xf0nqFVDdQoSUghT~PvhyJ1NE,"
			+ "OjEywGD063La2H-IihD7iYtZm3rC0BP6UTvvwyF5Zh4,AQACAAE/WebOfTrust/1615";
		Identity seed = mWoT.addIdentity(seedURI);
		new IdentityXml("T", true).trust(Keys.REQUEST_C, -1, 100, "").trust(seedURI, -1, 100, "")
			.importAs(mWoT, Keys.REQUEST_S, 2);
		assertTrue(mWoT.shouldFetchIdentity(seed));
		assertFalse(fastDownloads(seed));

		mWoT.createOwnIdentity(new FreenetURI(Keys.INSERT_B), "O2", true, null);
		assertTrue(fastDownloads(seed));
		assertTrue(mWoT.verifyAndCorrectStoredScores());
	}

	/** Trusting an Identity which is eligible for download already, i.e. without a change of
	 *  {@link WebOfTrust#shouldFetchIdentity(Identity)}, starts its download at
	 *  {@link IdentityDownloaderFast}, removing the Trust stops it. */
	@Test public void testOwnTrustOfEligibleIdentity() throws Exception {
		mWoT.setTrust(mO.getID(), mI.getID(), (byte)5, "");
		assertTrue(fastDownloads(mI));
		assertTrue(mWoT.verifyAndCorrectStoredScores());

		mWoT.removeTrust(mO.getID(), mI.getID());
		assertTrue(mWoT.shouldFetchIdentity(mI));
		assertFalse(fastDownloads(mI));
		assertTrue(mWoT.verifyAndCorrectStoredScores());
	}

	/** The self-test detects and repairs a download which {@link IdentityDownloaderFast} is
	 *  missing. Not detected by the former getShouldFetchState() as
	 *  {@link IdentityDownloaderSlow} claimed to download every eligible Identity. */
	@Test public void testSelfTestDetectsMissingDownload() throws Exception {
		mFast.deleteAllCommands();
		assertFastDownloads(false, false, false, false, false);

		assertFalse(mWoT.verifyAndCorrectStoredScores());
		assertFastDownloads(true, true, true, false, false);
		assertTrue(mWoT.verifyAndCorrectStoredScores());
	}

	/** The self-test detects and repairs a download which {@link IdentityDownloaderFast} should
	 *  not do: The Identity is eligible for download, but not directly trusted. */
	@Test public void testSelfTestDetectsDownloadOfIndirectlyTrustedIdentity() throws Exception {
		inTransaction(new Runnable() { @Override public void run() {
			new IdentityDownloaderFast.StartDownloadCommand(mWoT, mI).storeWithoutCommit();
		}});
		assertTrue(fastDownloads(mI));

		assertFalse(mWoT.verifyAndCorrectStoredScores());
		assertFalse(fastDownloads(mI));
		assertTrue(mWoT.verifyAndCorrectStoredScores());
	}

	/** The self-test detects and repairs a download of an Identity which is not eligible. */
	@Test public void testSelfTestDetectsDownloadOfIneligibleIdentity() throws Exception {
		inTransaction(new Runnable() { @Override public void run() {
			new IdentityDownloaderFast.StartDownloadCommand(mWoT, mU).storeWithoutCommit();
		}});
		assertTrue(fastDownloads(mU));

		assertFalse(mWoT.verifyAndCorrectStoredScores());
		assertFalse(fastDownloads(mU));
		assertTrue(mWoT.verifyAndCorrectStoredScores());
	}

	/** The self-test detects and repairs an {@link EditionHint} about an Identity which is not
	 *  eligible for download. */
	@Test public void testSelfTestDetectsHintAboutIneligibleIdentity() throws Exception {
		storeHint(mT, mU, 1);
		assertEquals(1, hintCount(mT, mU));

		assertFalse(mWoT.verifyAndCorrectStoredScores());
		assertEquals(0, hintCount(mT, mU));
		assertTrue(mWoT.verifyAndCorrectStoredScores());
	}

	/** The self-test detects and repairs an {@link EditionHint} of a source which is eligible for
	 *  download but not allowed to give hints as it has no capacity. */
	@Test public void testSelfTestDetectsHintOfSourceWithoutCapacity() throws Exception {
		storeHint(mZ, mI, 1);
		assertEquals(1, hintCount(mZ, mI));

		assertFalse(mWoT.verifyAndCorrectStoredScores());
		assertEquals(0, hintCount(mZ, mI));
		assertTrue(mWoT.verifyAndCorrectStoredScores());
	}

	/** If the source of a hint loses its capacity while it stays eligible for download its
	 *  hints are deleted right away, not only by the next run of the download scheduler. */
	@Test public void testSourceLosesCapacity() throws Exception {
		// Z stays eligible thanks to the Trust of O.
		new IdentityXml("T", true).trust(Keys.REQUEST_C, -1, 100, "")
			.trust(Keys.REQUEST_M1, 3, 100, "").importAs(mWoT, Keys.REQUEST_S, 2);
		assertEquals(1, hintCount(mT, mZ));

		// T keeps a Score of 0 and thus stays eligible, but has no capacity anymore.
		mWoT.setTrust(mO.getID(), mT.getID(), (byte)0, "");
		assertTrue(mWoT.shouldFetchIdentity(mT));
		assertTrue(mWoT.shouldFetchIdentity(mZ));
		assertEquals(0, hintCount(mT, mZ));
		assertTrue(mWoT.verifyAndCorrectStoredScores());
	}
}
