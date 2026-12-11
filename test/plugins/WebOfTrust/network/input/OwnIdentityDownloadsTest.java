/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.network.input;

import static java.util.Collections.emptyList;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static plugins.WebOfTrust.network.input.IdentityDownloaderFast.DOWNLOAD_PRIORITY_POLLING;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import freenet.client.ClientMetadata;
import freenet.client.FetchContext;
import freenet.client.FetchResult;
import freenet.client.HighLevelSimpleClient;
import freenet.client.async.ClientGetCallback;
import freenet.client.async.USKRetriever;
import freenet.client.async.USKRetrieverCallback;
import freenet.keys.FreenetURI;
import freenet.keys.USK;
import freenet.node.RequestClient;
import freenet.support.io.ArrayBucket;
import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.Identity.FetchState;
import plugins.WebOfTrust.Identity.IdentityID;
import plugins.WebOfTrust.IdentityFileQueue;
import plugins.WebOfTrust.IdentityFileQueue.IdentityFileStreamWrapper;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.Persistent;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.WebOfTrustInterface;
import plugins.WebOfTrust.network.input.IdentityDownloaderSlowTest.FakeGetter;
import plugins.WebOfTrust.network.input.IdentityDownloaderSlowTest.RecordingJob;
import plugins.WebOfTrust.tnr.ErrorLogRecorder;
import plugins.WebOfTrust.tnr.IdentityXml;
import plugins.WebOfTrust.util.jobs.DelayedBackgroundJob;

/**
 * Tests what having more than one {@link OwnIdentity} does to the downloads of
 * {@link IdentityDownloaderFast} (USK subscriptions) and {@link IdentityDownloaderSlow}
 * ({@link EditionHint} queue and its downloads), with fakes of fred for both, and with assertions
 * enabled as the test suite runs:
 *
 * - GitHub issue #3 (Mantis 6471): Creating a second OwnIdentity which trusts the same seed
 *   identities as the first one caused the IdentityFetcher of build0021 to restart the USK
 *   subscriptions of probably all identities. Creating further OwnIdentitys must start only the
 *   download of the new OwnIdentity itself.
 * - GitHub issue #11 (Mantis 6475): When a second OwnIdentity set a trust, build0021 logged the
 *   ERROR "markForRefetch() should not be used upon OwnIdentity", and identities which were
 *   imported already went back to {@link FetchState#NotFetched}, i.e. were downloaded again.
 * - GitHub issue #19 (Mantis 6468): An assert() of the IdentityFetcher of build0021 failed when
 *   deleting an OwnIdentity. Its successors must stay consistent when deleting an OwnIdentity in
 *   any state.
 *
 * The identities of {@link #setUp()}, "an existing user": OwnIdentity O1 trusts the seed
 * identities, as every created OwnIdentity does. Their trust lists were downloaded, each seed trusts
 * A and B. A's trust list was downloaded, it trusts C. B and C were not downloaded yet, so the
 * IdentityDownloaderSlow downloads them from the hints of the seeds and of A.
 * {@link IdentityDownloaderFast} downloads O1 and the seeds, as they have rank 0 or 1. */
public final class OwnIdentityDownloadsTest extends AbstractJUnit4BaseTest {

	private static final long SEED_HINT_A = 2;

	private static final long SEED_HINT_B = 3;

	private static final long A_HINT_C = 4;

	private WebOfTrust mWoT;

	private IdentityDownloaderController mController;

	private IdentityDownloaderFast mFast;

	private IdentityDownloaderSlow mSlow;

	private FakeUSKSubscriber mUSKSubscriber;

	/** The downloads started by {@link #mSlow} at the fake network, in order. */
	private final List<FakeGetter> mSlowFetches = new ArrayList<FakeGetter>();

	private ErrorLogRecorder mErrors;

	private List<String> mSeedURIs;

	private String mO1;

	private String mA;

	private String mB;

	private String mC;

	private String mURIA;

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	@Before public void setUp() throws Exception {
		mErrors = new ErrorLogRecorder().install();

		mWoT = constructEmptyWebOfTrust();
		mController = mWoT.getIdentityDownloaderController();
		mFast = mController.getIdentityDownloaderFast();
		mSlow = mController.getIdentityDownloaderSlow();

		mUSKSubscriber = new FakeUSKSubscriber();
		mFast.setUSKSubscriber(mUSKSubscriber);
		setField(mSlow, "mHighLevelSimpleClient", fakeClient());
		if(mSlow.getRequestClient() == null)
			setField(mSlow, "mRequestClient", fakeRequestClient());
		setField(mSlow, "mDownloadSchedulerThread",
			new RecordingJob((DelayedBackgroundJob)getField(mSlow, "mDownloadSchedulerThread")));

		Method createSeeds = WebOfTrust.class.getDeclaredMethod("createSeedIdentities");
		createSeeds.setAccessible(true);
		createSeeds.invoke(mWoT);
		Field seeds = WebOfTrustInterface.class.getDeclaredField("SEED_IDENTITIES");
		seeds.setAccessible(true);
		mSeedURIs = Arrays.asList((String[])seeds.get(null));

		mO1 = mWoT.createOwnIdentity(getRandomInsertURI(), "O1", true, null).getID();

		mURIA = getRandomRequestURI().toString();
		String uriB = getRandomRequestURI().toString();
		String uriC = getRandomRequestURI().toString();
		for(String seed : mSeedURIs) {
			new IdentityXml("Seed", true).trust(mURIA, SEED_HINT_A, 100, "")
				.trust(uriB, SEED_HINT_B, 100, "")
				.importAs(mWoT, seed, new FreenetURI(seed).getEdition());
		}
		new IdentityXml("A", true).trust(uriC, A_HINT_C, 100, "")
			.importAs(mWoT, mURIA, SEED_HINT_A);
		mA = id(mURIA);
		mB = id(uriB);
		mC = id(uriC);

		runSchedulers();
		assertEquals(set(mO1, seedIDs()), mUSKSubscriber.mRunning.keySet());
		assertEquals(set("B@" + SEED_HINT_B, "C@" + A_HINT_C), runningSlowFetches());
		assertEquals(emptyList(), mErrors.takeMessages());
		assertTrue(mWoT.verifyAndCorrectStoredScores());
	}

	@After public void uninstallErrorLogRecorder() {
		if(mErrors != null)
			mErrors.uninstall();
	}

	// Issue #3 ///////////////////////////////////////////////////////////////////////////////////

	/**
	 * GitHub issue #3 (Mantis 6471): Creating a second and a third OwnIdentity, which trust the same
	 * seeds as the first one, only starts the USK subscription of the new OwnIdentity:
	 * - No running USK subscription is stopped or restarted.
	 * - The queue of the IdentityDownloaderSlow and its running downloads stay as they are.
	 * - No identity is marked for downloading its current edition again. */
	@Test public void testCreatingFurtherOwnIdentitiesKeepsDownloads() throws Exception {
		Snapshot before = new Snapshot();

		String o2 = mWoT.createOwnIdentity(getRandomInsertURI(), "O2", true, null).getID();
		runSchedulers();
		before.assertUnchangedExceptNewSubscriptions(o2);

		String o3 = mWoT.createOwnIdentity(getRandomInsertURI(), "O3", false, null).getID();
		runSchedulers();
		before.assertUnchangedExceptNewSubscriptions(o2, o3);

		assertEquals(emptyList(), mErrors.takeMessages());
		assertTrue(mWoT.verifyAndCorrectStoredScores());
	}

	/**
	 * Same as {@link #testCreatingFurtherOwnIdentitiesKeepsDownloads()} with a restored
	 * OwnIdentity: Besides its own download, which {@link #testDeleteRestoredOwnIdentity()} covers,
	 * restoring must not disturb the existing downloads either. */
	@Test public void testRestoringFurtherOwnIdentityKeepsDownloads() throws Exception {
		Snapshot before = new Snapshot();

		String o2 = mWoT.restoreOwnIdentity(usk(getRandomInsertURI(), 10)).getID();
		runSchedulers();
		before.assertUnchangedExceptNewSubscriptions(o2);

		assertEquals(emptyList(), mErrors.takeMessages());
		assertTrue(mWoT.verifyAndCorrectStoredScores());
	}

	// Issue #11 //////////////////////////////////////////////////////////////////////////////////

	/**
	 * GitHub issue #11 (Mantis 6475): A second OwnIdentity sets, changes and removes trusts to
	 * identities which are trusted and downloaded thanks to the first one, and trusts the first
	 * OwnIdentity, which trusts it in return.
	 * - No ERROR is logged, in particular not "markForRefetch() should not be used upon
	 *   OwnIdentity".
	 * - No identity goes back to {@link FetchState#NotFetched}: All of them had capacity &gt; 0
	 *   already thanks to O1, so their trust lists were imported fully already.
	 * - Only the USK subscriptions of identities which start / stop being directly trusted by an
	 *   OwnIdentity are started / stopped, no running one is restarted. */
	@Test public void testSecondOwnIdentityChangesTrustsOfKnownIdentities() throws Exception {
		final String o2 = mWoT.createOwnIdentity(getRandomInsertURI(), "O2", true, null).getID();
		runSchedulers();
		final TreeMap<String, String> fetchStates = getFetchStates();
		final Map<String, USKRetriever> subscriptions
			= new HashMap<String, USKRetriever>(mUSKSubscriber.mRunning);
		final String seed0 = seedIDs().get(0);
		final String seed1 = seedIDs().get(1);
		final String seed2 = seedIDs().get(2);

		// Each step: the change and the Identitys which IdentityDownloaderFast must download
		// afterwards in addition to O1, O2 and the seeds.
		Runnable[] steps = {
			setTrust(o2, seed0, 100), // Unchanged value
			setTrust(o2, seed1, 50),
			setTrust(o2, mA, 100),    // A: rank 2 in O1's tree, rank 1 in O2's
			setTrust(o2, mB, 0),
			setTrust(o2, mO1, 100),
			setTrust(mO1, o2, 100),
			setTrust(o2, mO1, 50),
			setTrust(o2, seed2, -100), // Stays rank 1 in O1's tree
			setTrust(o2, mA, -1),
			removeTrust(o2, seed1),
			removeTrust(o2, mA),
			setTrust(o2, mC, 10),
			removeTrust(o2, mB),
			removeTrust(o2, mO1),
			removeTrust(mO1, o2),
		};
		@SuppressWarnings("unchecked")
		Set<String>[] expectedFurtherDownloads = new Set[] {
			set(),
			set(),
			set(mA),
			set(mA, mB),
			set(mA, mB),
			set(mA, mB),
			set(mA, mB),
			set(mA, mB),
			set(mB),
			set(mB),
			set(mB),
			set(mB, mC),
			set(mC),
			set(mC),
			set(mC),
		};

		for(int i = 0; i < steps.length; ++i) {
			steps[i].run();
			runSchedulers();
			assertEquals("Step " + i, emptyList(), mErrors.takeMessages());
			assertEquals("Step " + i, fetchStates, getFetchStates());

			Set<String> expected = set(mO1, o2, seedIDs());
			expected.addAll(expectedFurtherDownloads[i]);
			assertEquals("Step " + i, expected, mUSKSubscriber.mRunning.keySet());
			// The running subscriptions of O1, O2 and the seeds are kept.
			for(String id : subscriptions.keySet()) {
				assertSame("Step " + i, subscriptions.get(id), mUSKSubscriber.mRunning.get(id));
				assertFalse("Step " + i, subscriptions.get(id).isCancelled());
			}
			assertTrue("Step " + i, mWoT.verifyAndCorrectStoredScores());
		}

		// A was subscribed and unsubscribed once, B and C too.
		assertEquals(subscriptions.size() + 3, mUSKSubscriber.mSubscribeCalls);
		assertEquals(2, mUSKSubscriber.mUnsubscribeCalls);
		// The downloads of B and C by the IdentityDownloaderSlow were kept.
		assertEquals(set("B@" + SEED_HINT_B, "C@" + A_HINT_C), runningSlowFetches());
		assertEquals(2, mSlowFetches.size());
	}

	/** GitHub issue #11 (Mantis 6475), with the steps to reproduce of the issue: Create two
	 *  OwnIdentitys and use one to trust the other. Also covers the Score computation after
	 *  distrust. */
	@Test public void testOwnIdentityTrustsOtherOwnIdentity() throws Exception {
		String o2 = mWoT.createOwnIdentity(getRandomInsertURI(), "O2", true, null).getID();
		TreeMap<String, String> fetchStates = getFetchStates();

		mWoT.setTrust(mO1, o2, (byte)100, "");
		mWoT.setTrust(o2, mO1, (byte)100, "");
		mWoT.setTrust(o2, mO1, (byte)-100, "");
		mWoT.setTrust(mO1, o2, (byte)-100, "");
		mWoT.removeTrust(o2, mO1);
		mWoT.setTrust(mO1, o2, (byte)100, "");
		runSchedulers();

		assertEquals(emptyList(), mErrors.takeMessages());
		assertEquals(fetchStates, getFetchStates());
		assertEquals(set(mO1, o2, seedIDs()), mUSKSubscriber.mRunning.keySet());
		assertTrue(mWoT.verifyAndCorrectStoredScores());
	}

	// Issue #19 //////////////////////////////////////////////////////////////////////////////////

	/** GitHub issue #19 (Mantis 6468): Deleting an OwnIdentity which neither gives nor receives
	 *  any trust. */
	@Test public void testDeleteOwnIdentityWithoutTrusts() throws Exception {
		String o2 = mWoT.createOwnIdentity(getRandomInsertURI(), "O2", true, null).getID();
		for(String seed : seedIDs())
			mWoT.removeTrust(o2, seed);
		runSchedulers();
		Snapshot before = new Snapshot();

		mWoT.deleteOwnIdentity(o2);
		assertConsistent();

		assertFalse(mWoT.shouldFetchIdentity(mWoT.getIdentityByID(o2)));
		before.assertUnchangedExceptStoppedSubscriptions(o2);
	}

	/**
	 * GitHub issue #19 (Mantis 6468): Deleting an OwnIdentity which gives trusts of all kinds, and
	 * receives trusts from another OwnIdentity and from a non-own identity.
	 * The deleted OwnIdentity stays downloaded as the other OwnIdentity trusts it, the identities
	 * which only it trusted directly are not downloaded by the IdentityDownloaderFast anymore. */
	@Test public void testDeleteOwnIdentityWithTrusts() throws Exception {
		OwnIdentity o2Identity = mWoT.createOwnIdentity(getRandomInsertURI(), "O2", true, null);
		String o2 = o2Identity.getID();
		String uriO2 = o2Identity.getRequestURI().toString();
		mWoT.setTrust(o2, mA, (byte)100, "");
		mWoT.setTrust(o2, mB, (byte)0, "");
		mWoT.setTrust(o2, mC, (byte)-5, "");
		mWoT.setTrust(o2, mO1, (byte)100, "");
		mWoT.setTrust(mO1, o2, (byte)100, "");
		new IdentityXml("A", true).trust(mWoT.getIdentityByID(mC).getRequestURI().toString(),
				A_HINT_C, 100, "")
			.trust(uriO2, 5, 100, "").importAs(mWoT, mURIA, SEED_HINT_A + 1);
		runSchedulers();
		assertEquals(set(mO1, o2, mA, mB, seedIDs()), mUSKSubscriber.mRunning.keySet());
		Snapshot before = new Snapshot();

		mWoT.deleteOwnIdentity(o2);
		assertConsistent();

		Identity deleted = mWoT.getIdentityByID(o2);
		assertFalse(deleted instanceof OwnIdentity);
		assertTrue(mWoT.shouldFetchIdentity(deleted));
		// As a non-own identity it is downloaded by the IdentityDownloaderSlow as well: The hint
		// which A gave about it is not ignored anymore.
		assertTrue(slowQueue().contains("A->" + o2 + "@5"));
		assertTrue(runningSlowFetches().contains(o2 + "@5"));
		before.assertUnchangedExceptStoppedSubscriptions(new String[] { mA, mB }, o2);
		// The subscription of the replaced OwnIdentity is kept.
		assertSame(before.mSubscriptions.get(o2), mUSKSubscriber.mRunning.get(o2));

		// Deleting the last OwnIdentity stops all downloads.
		mWoT.deleteOwnIdentity(mO1);
		assertConsistent();
		assertEquals(set(), mUSKSubscriber.mRunning.keySet());
		assertEquals(set(), runningSlowFetches());
	}

	/**
	 * GitHub issue #19 (Mantis 6468): Deleting an OwnIdentity while the commands which its trusts
	 * caused have not been processed by the download schedulers yet:
	 * - The start of the download of itself and of a newly trusted identity.
	 * - The stop of the download of an identity which it does not trust anymore.
	 * - The restart of a running download due to {@link Identity#getCurrentEditionFetchState()}
	 *   having been set to NotFetched as its capacity changed from 0 to &gt; 0. That is what the
	 *   failing assert() of build0021 is believed to have been caused by. */
	@Test public void testDeleteOwnIdentityWithPendingCommands() throws Exception {
		String o2 = mWoT.createOwnIdentity(getRandomInsertURI(), "O2", true, null).getID();
		Identity d = mWoT.addIdentity(getRandomRequestURI().toString());
		mWoT.setTrust(o2, d.getID(), (byte)0, "");
		mWoT.setTrust(o2, mA, (byte)100, "");
		runSchedulers();
		assertEquals(set(mO1, o2, d.getID(), mA, seedIDs()), mUSKSubscriber.mRunning.keySet());
		new IdentityXml("D", true).importAs(mWoT, d.getRequestURI().toString(), 3);

		// D's capacity changes from 0 to > 0: It must be downloaded again.
		mWoT.setTrust(o2, d.getID(), (byte)100, "");
		assertEquals(FetchState.NotFetched,
			mWoT.getIdentityByID(d.getID()).getCurrentEditionFetchState());
		mWoT.removeTrust(o2, mA);
		mWoT.setTrust(o2, mB, (byte)100, "");
		String o3 = mWoT.createOwnIdentity(getRandomInsertURI(), "O3", true, null).getID();
		mWoT.setTrust(o3, mC, (byte)100, "");
		IdentityDownloaderFast.IdentityDownloaderFastStatistics s
			= mFast.new IdentityDownloaderFastStatistics();
		assertEquals(4, s.mScheduledForStartingDownloads); // D (refetch), B, O3, C
		assertEquals(1, s.mScheduledForStoppingDownloads); // A

		mWoT.deleteOwnIdentity(o3);
		mWoT.deleteOwnIdentity(o2);
		assertConsistent();
		assertEquals(set(mO1, seedIDs()), mUSKSubscriber.mRunning.keySet());

		// D is not eligible for download anymore. If it was, the start of its download would
		// have to be at the edition which was marked for downloading again.
		assertFalse(mWoT.shouldFetchIdentity(mWoT.getIdentityByID(d.getID())));
	}

	/** Like {@link #testDeleteOwnIdentityWithPendingCommands()} but the refetch which is pending
	 *  at deletion is of an identity which stays eligible for download by the
	 *  IdentityDownloaderFast thanks to another OwnIdentity. */
	@Test public void testDeleteOwnIdentityWithPendingRefetch() throws Exception {
		String o2 = mWoT.createOwnIdentity(getRandomInsertURI(), "O2", true, null).getID();
		Identity d = mWoT.addIdentity(getRandomRequestURI().toString());
		mWoT.setTrust(o2, d.getID(), (byte)0, "");
		mWoT.setTrust(mO1, d.getID(), (byte)0, "");
		runSchedulers();
		USKRetriever original = mUSKSubscriber.mRunning.get(d.getID());
		assertNotNull(original);
		assertEquals(0, original.getOriginalUSK().suggestedEdition);
		new IdentityXml("D", true).importAs(mWoT, d.getRequestURI().toString(), 3);

		mWoT.setTrust(o2, d.getID(), (byte)100, "");
		assertEquals(FetchState.NotFetched,
			mWoT.getIdentityByID(d.getID()).getCurrentEditionFetchState());

		mWoT.deleteOwnIdentity(o2);
		assertConsistent();

		// O1 trusts D with 0, so it stays downloaded by the IdentityDownloaderFast, and the
		// pending refetch restarts its subscription at the edition to download again.
		USKRetriever now = mUSKSubscriber.mRunning.get(d.getID());
		assertNotNull(now);
		assertNotSame(original, now);
		assertTrue(original.isCancelled());
		assertEquals(3, mWoT.getIdentityByID(d.getID()).getNextEditionToFetch());
		assertEquals(3, now.getOriginalUSK().suggestedEdition);
	}

	/**
	 * GitHub issue #19 (Mantis 6468): Deleting an OwnIdentity whose restore is in progress, i.e.
	 * whose edition which the user gave has not been downloaded yet, while both downloaders are
	 * downloading it. Then restoring and deleting it again. */
	@Test public void testDeleteRestoredOwnIdentity() throws Exception {
		FreenetURI insertURI = getRandomInsertURI();
		String o2 = mWoT.restoreOwnIdentity(usk(insertURI, 10)).getID();
		runSchedulers();
		assertTrue(mUSKSubscriber.mRunning.containsKey(o2));
		assertEquals(10, mUSKSubscriber.mRunning.get(o2).getOriginalUSK().suggestedEdition);
		FakeGetter selfHintDownload = mSlowFetches.get(mSlowFetches.size() - 1);
		assertEquals(10, selfHintDownload.getURI().getEdition());
		assertTrue(((OwnIdentity)mWoT.getIdentityByID(o2)).isRestoreInProgress());

		mWoT.deleteOwnIdentity(o2);
		assertConsistent();
		assertFalse(mUSKSubscriber.mRunning.containsKey(o2));
		assertTrue(selfHintDownload.mCancelled);
		// The edition the user gave is kept as a hint only, so restoring with a lower edition
		// stays possible.
		Identity deleted = mWoT.getIdentityByID(o2);
		assertEquals(0, deleted.getNextEditionToFetch());
		assertEquals(10, deleted.getLatestEditionHint());

		mWoT.restoreOwnIdentity(usk(insertURI, 5));
		runSchedulers();
		assertEquals(5, mUSKSubscriber.mRunning.get(o2).getOriginalUSK().suggestedEdition);
		mWoT.deleteOwnIdentity(o2);
		assertConsistent();
		assertFalse(mUSKSubscriber.mRunning.containsKey(o2));
	}

	/**
	 * GitHub issue #19 (Mantis 6468): Deleting an OwnIdentity whose restore is in progress while
	 * another OwnIdentity trusts it failed the assert(computeAllScoresWithoutCommit()) at the end of
	 * WebOfTrust.deleteOwnIdentity():
	 * The IdentityDownloaderFast kept the USK subscription which was started at the edition the
	 * user gave when restoring, but deleteOwnIdentity() keeps that edition as a hint only, the
	 * replacing non-own Identity is downloaded from edition 0. A USK subscription cannot find
	 * editions below the one it was started at, so if the edition the user gave does not exist
	 * the identity would not be found until WoT is restarted. */
	@Test public void testDeleteRestoredOwnIdentityTrustedByOtherOwnIdentity() throws Exception {
		FreenetURI insertURI = getRandomInsertURI();
		String o2 = mWoT.restoreOwnIdentity(usk(insertURI, 10)).getID();
		mWoT.setTrust(mO1, o2, (byte)100, "");
		runSchedulers();
		USKRetriever restoring = mUSKSubscriber.mRunning.get(o2);
		assertEquals(10, restoring.getOriginalUSK().suggestedEdition);
		Snapshot before = new Snapshot();

		mWoT.deleteOwnIdentity(o2);
		assertConsistent();

		Identity deleted = mWoT.getIdentityByID(o2);
		assertEquals(FetchState.NotFetched, deleted.getCurrentEditionFetchState());
		assertEquals(0, deleted.getNextEditionToFetch());
		assertEquals(10, deleted.getLatestEditionHint());
		USKRetriever now = mUSKSubscriber.mRunning.get(o2);
		assertNotNull(now);
		assertTrue(restoring.isCancelled());
		assertEquals(0, now.getOriginalUSK().suggestedEdition);
		// Nothing else changed.
		assertEquals(before.mSubscribeCalls + 1, mUSKSubscriber.mSubscribeCalls);
		assertEquals(before.mUnsubscribeCalls + 1, mUSKSubscriber.mUnsubscribeCalls);
		for(String id : before.mSubscriptions.keySet()) {
			if(!id.equals(o2))
				assertSame(before.mSubscriptions.get(id), mUSKSubscriber.mRunning.get(id));
		}

		// Restoring it again keeps the download, also when it is restored with a lower edition:
		// The subscription was started at an edition which is not higher.
		mWoT.restoreOwnIdentity(usk(insertURI, 5));
		runSchedulers();
		assertSame(now, mUSKSubscriber.mRunning.get(o2));
		mWoT.deleteOwnIdentity(o2);
		assertConsistent();
		assertSame(now, mUSKSubscriber.mRunning.get(o2));
		assertFalse(now.isCancelled());
	}

	/**
	 * GitHub issue #19 (Mantis 6468): Deleting an OwnIdentity whose restore is in progress while
	 * an edition of it which the IdentityDownloaderFast has downloaded is waiting in the
	 * IdentityFileQueue for being imported. The edition is imported into the replacing non-own
	 * Identity afterwards. */
	@Test public void testDeleteRestoredOwnIdentityWithQueuedDownload() throws Exception {
		FreenetURI insertURI = getRandomInsertURI();
		OwnIdentity restored = mWoT.restoreOwnIdentity(usk(insertURI, 10));
		String o2 = restored.getID();
		String requestURI = restored.getRequestURI().toString();
		mWoT.setTrust(mO1, o2, (byte)100, "");
		runSchedulers();
		mFast.onFound(USK.create(new FreenetURI(requestURI)), 10, new FetchResult(
			new ClientMetadata(),
			new ArrayBucket(new IdentityXml("O2", true).toXml().getBytes("UTF-8"))));

		mWoT.deleteOwnIdentity(o2);
		assertConsistent();
		assertEquals(1, processIdentityFileQueue());
		assertConsistent();

		Identity deleted = mWoT.getIdentityByID(o2);
		assertFalse(deleted instanceof OwnIdentity);
		assertEquals(FetchState.Fetched, deleted.getCurrentEditionFetchState());
		assertEquals(10, deleted.getLastFetchedEdition());
		assertEquals("O2", deleted.getNickname());
	}

	/** GitHub issue #19 (Mantis 6468): Restoring an OwnIdentity which exists as a downloaded
	 *  non-own identity, then deleting it, keeps its download as another OwnIdentity trusts it. */
	@Test public void testDeleteRestoredOwnIdentityWhichWasNonOwn() throws Exception {
		FreenetURI insertURI = getRandomInsertURI();
		String id = mWoT.addIdentity(insertURI.deriveRequestURIFromInsertURI().toString()).getID();
		mWoT.setTrust(mO1, id, (byte)100, "");
		runSchedulers();
		USKRetriever running = mUSKSubscriber.mRunning.get(id);
		assertNotNull(running);

		mWoT.restoreOwnIdentity(usk(insertURI, 10));
		runSchedulers();
		assertSame(running, mUSKSubscriber.mRunning.get(id));

		mWoT.deleteOwnIdentity(id);
		assertConsistent();
		assertSame(running, mUSKSubscriber.mRunning.get(id));
		assertFalse(running.isCancelled());
	}

	/** GitHub issue #19 (Mantis 6468): Deleting an OwnIdentity which is downloaded by the
	 *  IdentityDownloaderFast while the DownloadScheduler has not run at all yet, i.e. the
	 *  deletion happens right after creation. */
	@Test public void testDeleteOwnIdentityRightAfterCreation() throws Exception {
		String o2 = mWoT.createOwnIdentity(getRandomInsertURI(), "O2", true, null).getID();
		mWoT.deleteOwnIdentity(o2);
		assertConsistent();
		assertFalse(mUSKSubscriber.mRunning.containsKey(o2));
		assertEquals(set(mO1, seedIDs()), mUSKSubscriber.mRunning.keySet());
	}

	// Test infrastructure ////////////////////////////////////////////////////////////////////////

	/**
	 * Runs both download schedulers and checks that the downloads are consistent with the Score
	 * database, that no ERROR was logged, and that the IdentityDownloaderFast downloads exactly
	 * what it says it should download. As assertions are enabled, the assert()s of the
	 * downloaders and of WebOfTrust.deleteOwnIdentity() are checked as well. */
	private void assertConsistent() throws Exception {
		runSchedulers();
		assertEquals(emptyList(), mErrors.takeMessages());
		assertTrue(mWoT.verifyAndCorrectStoredScores());
		assertEquals(emptyList(), mErrors.takeMessages());

		Set<String> shouldDownload = new TreeSet<String>();
		synchronized(mWoT) {
		synchronized(mController) {
		synchronized(Persistent.transactionLock(mWoT.getDatabase())) {
			for(Identity i : mWoT.getAllIdentities()) {
				if(mFast.getShouldFetchState(i))
					shouldDownload.add(i.getID());
			}
		}}}
		assertEquals(shouldDownload, new TreeSet<String>(mUSKSubscriber.mRunning.keySet()));
		for(USKRetriever r : mUSKSubscriber.mRunning.values())
			assertFalse(r.isCancelled());
		IdentityDownloaderFast.IdentityDownloaderFastStatistics s
			= mFast.new IdentityDownloaderFastStatistics();
		assertEquals(0, s.mScheduledForStartingDownloads);
		assertEquals(0, s.mScheduledForStoppingDownloads);
	}

	/** The state of the downloads, to compare with a later one. */
	private final class Snapshot {
		final Map<String, USKRetriever> mSubscriptions;
		final int mSubscribeCalls;
		final int mUnsubscribeCalls;
		final List<String> mSlowQueue;
		final Set<String> mRunningSlowFetches;
		final int mSlowFetchCount;
		final TreeMap<String, String> mFetchStates;

		Snapshot() {
			mSubscriptions = new HashMap<String, USKRetriever>(mUSKSubscriber.mRunning);
			mSubscribeCalls = mUSKSubscriber.mSubscribeCalls;
			mUnsubscribeCalls = mUSKSubscriber.mUnsubscribeCalls;
			mSlowQueue = slowQueue();
			mRunningSlowFetches = runningSlowFetches();
			mSlowFetchCount = mSlowFetches.size();
			mFetchStates = getFetchStates();
		}

		/** Asserts that only the USK subscriptions of the given new OwnIdentitys were started,
		 *  and nothing else changed. */
		void assertUnchangedExceptNewSubscriptions(String... newOwnIdentities) throws Exception {
			Set<String> expected = new HashSet<String>(mSubscriptions.keySet());
			for(String id : newOwnIdentities) {
				assertTrue(mWoT.getIdentityByID(id) instanceof OwnIdentity);
				assertTrue(expected.add(id));
			}
			assertEquals(expected, mUSKSubscriber.mRunning.keySet());
			assertEquals(mSubscribeCalls + newOwnIdentities.length, mUSKSubscriber.mSubscribeCalls);
			assertEquals(mUnsubscribeCalls, mUSKSubscriber.mUnsubscribeCalls);
			for(String id : mSubscriptions.keySet()) {
				assertSame(mSubscriptions.get(id), mUSKSubscriber.mRunning.get(id));
				assertFalse(mSubscriptions.get(id).isCancelled());
			}

			assertSlowUnchanged(newOwnIdentities);

			TreeMap<String, String> fetchStates = getFetchStates();
			for(String id : newOwnIdentities)
				assertNotNull(fetchStates.remove(id));
			assertEquals(mFetchStates, fetchStates);
		}

		/** Asserts that only the USK subscriptions of the given Identitys were stopped, and
		 *  nothing else changed. */
		void assertUnchangedExceptStoppedSubscriptions(String... stopped) {
			assertUnchangedExceptStoppedSubscriptions(stopped, new String[0]);
		}

		/** @param ignoredInSlow See {@link #assertSlowUnchanged(String...)}. */
		void assertUnchangedExceptStoppedSubscriptions(String[] stopped, String... ignoredInSlow) {
			Set<String> expected = new HashSet<String>(mSubscriptions.keySet());
			for(String id : stopped) {
				assertTrue(expected.remove(id));
				assertTrue(mSubscriptions.get(id).isCancelled());
			}
			assertEquals(expected, mUSKSubscriber.mRunning.keySet());
			assertEquals(mSubscribeCalls, mUSKSubscriber.mSubscribeCalls);
			assertEquals(mUnsubscribeCalls + stopped.length, mUSKSubscriber.mUnsubscribeCalls);
			for(String id : expected) {
				assertSame(mSubscriptions.get(id), mUSKSubscriber.mRunning.get(id));
				assertFalse(mSubscriptions.get(id).isCancelled());
			}

			assertSlowUnchanged(ignoredInSlow);
			assertEquals(mFetchStates, getFetchStates());
		}

		/** The hints about and downloads of the given Identitys are ignored, e.g. of OwnIdentitys:
		 *  A restored one is downloaded by the IdentityDownloaderSlow from the edition the user
		 *  gave. */
		private void assertSlowUnchanged(String... ignoredIdentities) {
			List<String> queue = slowQueue();
			Set<String> running = runningSlowFetches();
			int fetchCount = mSlowFetches.size();
			for(String id : ignoredIdentities) {
				Iterator<String> it;
				for(it = queue.iterator(); it.hasNext(); ) {
					if(it.next().contains(id))
						it.remove();
				}
				for(it = running.iterator(); it.hasNext(); ) {
					if(it.next().startsWith(id + "@")) {
						it.remove();
						--fetchCount;
					}
				}
			}
			assertEquals(mSlowQueue, queue);
			assertEquals(mRunningSlowFetches, running);
			assertEquals(mSlowFetchCount, fetchCount);
			for(FakeGetter g : mSlowFetches) {
				if(mRunningSlowFetches.contains(name(g.getURI())))
					assertFalse(g.mCancelled);
			}
		}
	}

	/** Imports the files of the IdentityFileQueue like the IdentityFileProcessor does.
	 *  @return The number of imported files. */
	private int processIdentityFileQueue() throws Exception {
		IdentityFileQueue q = mWoT.getIdentityFileQueue();
		int count = 0;
		IdentityFileStreamWrapper w;
		while((w = q.poll()) != null) {
			try {
				mWoT.getXMLTransformer().importIdentity(
					w.getIdentityFileStream().mURI, w.getIdentityFileStream().mXMLInputStream);
				++count;
			} finally {
				w.close();
			}
		}
		return count;
	}

	private void runSchedulers() {
		mFast.getDownloadScheduler().run();
		mSlow.run();
	}

	private List<String> seedIDs() throws Exception {
		List<String> result = new ArrayList<String>();
		for(String uri : mSeedURIs)
			result.add(id(uri));
		return result;
	}

	private String id(String uri) throws Exception {
		synchronized(mWoT) {
			return mWoT.getIdentityByURI(new FreenetURI(uri)).getID();
		}
	}

	private Runnable setTrust(final String truster, final String trustee, final int value) {
		return new Runnable() { @Override public void run() {
			try {
				mWoT.setTrust(truster, trustee, (byte)value, "");
			} catch(Exception e) {
				throw new RuntimeException(e);
			}
		}};
	}

	private Runnable removeTrust(final String truster, final String trustee) {
		return new Runnable() { @Override public void run() {
			try {
				mWoT.removeTrust(truster, trustee);
			} catch(Exception e) {
				throw new RuntimeException(e);
			}
		}};
	}

	private static FreenetURI usk(FreenetURI insertURI, long edition) {
		return insertURI.setKeyType("USK").setDocName(WebOfTrust.WOT_NAME)
			.setSuggestedEdition(edition);
	}

	/** Key = Identity ID, value = fetch state, next edition to fetch and last fetched edition. */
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

	private String name(Identity i) {
		String id = i.getID();
		if(id.equals(mA)) return "A";
		if(id.equals(mB)) return "B";
		if(id.equals(mC)) return "C";
		return id;
	}

	private String name(FreenetURI uri) {
		try {
			synchronized(mWoT) {
				return name(mWoT.getIdentityByURI(uri)) + "@" + uri.getEdition();
			}
		} catch(Exception e) {
			throw new RuntimeException(e);
		}
	}

	/** @return The download queue of the IdentityDownloaderSlow as sorted list of
	 *  "source-&gt;target@edition". */
	private List<String> slowQueue() {
		ArrayList<String> result = new ArrayList<String>();
		synchronized(mWoT) {
		synchronized(mController) {
			for(EditionHint h : mSlow.getQueue()) {
				result.add(name(h.getSourceIdentity()) + "->" + name(h.getTargetIdentity())
					+ "@" + h.getEdition());
			}
		}}
		Collections.sort(result);
		return result;
	}

	/** @return The downloads of the IdentityDownloaderSlow which have not been completed or
	 *  cancelled, as "target@edition". */
	private Set<String> runningSlowFetches() {
		TreeSet<String> result = new TreeSet<String>();
		synchronized(mWoT) {
		synchronized(mController) {
			Map<?, ?> downloads;
			try {
				downloads = (Map<?, ?>)getField(mSlow, "mDownloads");
			} catch(Exception e) {
				throw new RuntimeException(e);
			}
			for(FakeGetter g : mSlowFetches) {
				if(downloads.get(g.getURI()) == g) {
					assertFalse(g.mCancelled);
					result.add(name(g.getURI()));
				}
			}
		}}
		return result;
	}

	private static Set<String> set(Object... idsOrCollectionsOfIDs) {
		Set<String> result = new HashSet<String>();
		for(Object o : idsOrCollectionsOfIDs) {
			if(o instanceof String)
				result.add((String)o);
			else {
				for(Object id : (Iterable<?>)o)
					result.add((String)id);
			}
		}
		return result;
	}

	private static Object getField(Object o, String name) throws Exception {
		Field f = o.getClass().getDeclaredField(name);
		f.setAccessible(true);
		return f.get(o);
	}

	private static void setField(Object o, String name, Object value) throws Exception {
		Field f = o.getClass().getDeclaredField(name);
		f.setAccessible(true);
		f.set(o, value);
	}

	/** Fake of fred's network for the IdentityDownloaderSlow: Records the downloads. */
	private HighLevelSimpleClient fakeClient() {
		InvocationHandler h = new InvocationHandler() {
			@Override public Object invoke(Object proxy, Method m, Object[] args)
					throws Throwable {

				if(m.getName().equals("getFetchContext") && args == null) {
					return new FetchContext(1024 * 1024, 1024 * 1024, 1024, 1, 0, 0, false, 0, 0,
						0, false, false, false, false, 0, 0, null, null, false, false, null, null,
						null);
				}

				if(m.getName().equals("fetch") && args.length == 5) {
					FakeGetter g = new FakeGetter((ClientGetCallback)args[2],
						(FreenetURI)args[0], (FetchContext)args[3], (Short)args[4]);
					mSlowFetches.add(g);
					return g;
				}

				throw new UnsupportedOperationException(m.toString());
			}
		};
		return (HighLevelSimpleClient)Proxy.newProxyInstance(
			HighLevelSimpleClient.class.getClassLoader(),
			new Class<?>[] { HighLevelSimpleClient.class }, h);
	}

	private static RequestClient fakeRequestClient() {
		return (RequestClient)Proxy.newProxyInstance(RequestClient.class.getClassLoader(),
			new Class<?>[] { RequestClient.class }, new InvocationHandler() {
				@Override public Object invoke(Object proxy, Method m, Object[] args) {
					if(m.getReturnType() == boolean.class)
						return false;
					if(m.getName().equals("hashCode"))
						return System.identityHashCode(proxy);
					if(m.getName().equals("equals"))
						return proxy == args[0];
					if(m.getName().equals("toString"))
						return "FakeRequestClient";
					throw new UnsupportedOperationException(m.toString());
				}
			});
	}

	/** Fake of fred's USKManager for the IdentityDownloaderFast: Creates {@link USKRetriever}s
	 *  which don't do anything and tracks which ones are running. */
	private static final class FakeUSKSubscriber implements IdentityDownloaderFast.USKSubscriber {
		private final RequestClient mRequestClient = new RequestClient() {
			@Override public boolean persistent() { return false; }
			@Override public boolean realTimeFlag() { return false; }
		};

		/** The running subscriptions. Key = {@link Identity#getID()}. */
		final HashMap<String, USKRetriever> mRunning = new HashMap<String, USKRetriever>();

		int mSubscribeCalls = 0;

		int mUnsubscribeCalls = 0;

		@Override public synchronized USKRetriever subscribe(USK usk,
				USKRetrieverCallback callback) {

			String id = getID(usk);
			assertFalse("Subscribed twice: " + usk, mRunning.containsKey(id));
			USKRetriever r = new USKRetriever(
				null, DOWNLOAD_PRIORITY_POLLING, mRequestClient, callback, usk);
			mRunning.put(id, r);
			++mSubscribeCalls;
			return r;
		}

		@Override public synchronized void unsubscribe(USKRetriever retriever) {
			++mUnsubscribeCalls;
			USKRetriever removed = mRunning.remove(getID(retriever.getOriginalUSK()));
			assertSame(retriever, removed);
			assertNotSame(null, removed);
			retriever.cancel(null);
		}

		private static String getID(USK usk) {
			return IdentityID.constructAndValidateFromURI(usk.getURI()).toString();
		}
	}
}
