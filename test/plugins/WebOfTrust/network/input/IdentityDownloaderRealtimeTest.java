/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.network.input;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

import org.junit.Before;
import org.junit.Test;

import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.Identity.FetchState;
import plugins.WebOfTrust.Identity.IdentityID;
import plugins.WebOfTrust.IdentityFileQueue.IdentityFileStreamWrapper;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.Persistent;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.network.input.IdentityDownloaderFastTest.FreeRecordingBucket;
import plugins.WebOfTrust.util.jobs.DelayedBackgroundJob;

import freenet.client.ClientMetadata;
import freenet.client.FetchException;
import freenet.client.FetchException.FetchExceptionMode;
import freenet.client.FetchResult;
import freenet.client.async.ClientContext;
import freenet.client.async.ClientGetCallback;
import freenet.client.async.ClientGetter;
import freenet.keys.FreenetURI;

/** Tests {@link IdentityDownloaderRealtime} without a Freenet node. */
public final class IdentityDownloaderRealtimeTest extends AbstractJUnit4BaseTest {

	private WebOfTrust mWoT;

	private IdentityDownloaderController mController;

	private IdentityDownloaderRealtime mDownloader;

	private final FakeFetcher mFred = new FakeFetcher();

	private final FakeJob mJob = new FakeJob();

	private Runnable mScheduler;

	private OwnIdentity mOwn;

	private OwnIdentity mOwn2;

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	private static final class FakeFetcher implements IdentityDownloaderRealtime.Fetcher {
		/** All requests which were ever started. */
		final List<FreenetURI> mURIs = new ArrayList<>();

		final List<ClientGetCallback> mCallbacks = new ArrayList<>();

		final List<ClientGetter> mGetters = new ArrayList<>();

		final List<ClientGetter> mCancelled = new ArrayList<>();

		boolean mFailToStart = false;

		@Override public ClientGetter fetch(FreenetURI uri, ClientGetCallback callback)
				throws FetchException {
			assertTrue(callback.getRequestClient().realTimeFlag());
			assertFalse(callback.getRequestClient().persistent());
			if(mFailToStart)
				throw new FetchException(FetchExceptionMode.INVALID_URI);
			mURIs.add(uri);
			mCallbacks.add(callback);
			@SuppressWarnings("serial")
			ClientGetter getter = new ClientGetter() {
				@Override public void cancel(ClientContext context) {
					throw new AssertionError("Must be done by Fetcher.cancel()");
				}
			};
			mGetters.add(getter);
			return getter;
		}

		@Override public void cancel(ClientGetter getter) {
			mCancelled.add(getter);
			// Same as fred does
			mCallbacks.get(mGetters.indexOf(getter)).onFailure(
				new FetchException(FetchExceptionMode.CANCELLED), getter);
		}

		void fail(int request, FetchExceptionMode mode) {
			mCallbacks.get(request).onFailure(new FetchException(mode), mGetters.get(request));
		}

		/** Finishes the search for the latest edition. */
		void found(int request, long edition) {
			mCallbacks.get(request).onFailure(new FetchException(
				FetchExceptionMode.PERMANENT_REDIRECT,
				mURIs.get(request).setSuggestedEdition(edition)), mGetters.get(request));
		}

		FreeRecordingBucket succeed(int request) {
			FreeRecordingBucket bucket = new FreeRecordingBucket("Test");
			mCallbacks.get(request).onSuccess(
				new FetchResult(new ClientMetadata(), bucket), mGetters.get(request));
			return bucket;
		}
	}

	/** Only remembers that it was triggered, see {@link #run()}. */
	private static final class FakeJob implements DelayedBackgroundJob {
		volatile boolean mTriggered = false;

		private boolean mTerminated = false;

		@Override public void triggerExecution() {
			throw new AssertionError("Must be triggered without a delay");
		}

		@Override public void triggerExecution(long delayMillis) {
			assertEquals(0, delayMillis);
			mTriggered = true;
		}

		@Override public void terminate() {
			mTerminated = true;
		}

		@Override public boolean isTerminated() {
			return mTerminated;
		}

		@Override public void waitForTermination(long timeoutMillis) {
			assertTrue(mTerminated);
		}
	}

	@Before public void setUp() throws Exception {
		mWoT = constructEmptyWebOfTrust();
		mController = mWoT.getIdentityDownloaderController();
		mDownloader = mController.getIdentityDownloaderRealtime();
		mScheduler = mDownloader.startForUnitTests(mFred, mJob);
		mOwn = addRandomOwnIdentities(1).get(0);
		mOwn2 = addRandomOwnIdentities(1).get(0);
		// See IdentityDownloaderFastTest.setUp()
		mController.getIdentityDownloaderSlow().deleteAllCommands();
	}

	/** Runs the scheduler of the downloader if it was triggered. */
	private void run() {
		if(mJob.mTriggered) {
			mJob.mTriggered = false;
			mScheduler.run();
		}
	}

	private Identity addIdentity() throws Exception {
		return addIdentity(0);
	}

	private Identity addIdentity(long edition) throws Exception {
		return mWoT.addIdentity(getRandomRequestURI().setKeyType("USK").setDocName("WebOfTrust")
			.setSuggestedEdition(edition).toString());
	}

	private void trust(OwnIdentity truster, Identity trustee, int value) throws Exception {
		mWoT.setTrust(truster.getID(), trustee.getID(), (byte)value, "");
	}

	private Identity addTrusted() throws Exception {
		Identity i = addIdentity();
		trust(mOwn, i, 100);
		return i;
	}

	private void inTransaction(Runnable r) {
		synchronized(mWoT) {
		synchronized(mController) {
		synchronized(mWoT.getSubscriptionManager()) {
		synchronized(Persistent.transactionLock(mWoT.getDatabase())) {
			r.run();
			Persistent.checkedCommit(mWoT.getDatabase(), this);
		}}}}
	}

	private void setEdition(final Identity i, final long edition, final FetchState state) {
		inTransaction(() -> {
			i.forceSetEdition(edition);
			i.forceSetCurrentEditionFetchState(state);
			mWoT.getDatabase().store(i);
		});
	}

	private void assertSearch(int request, Identity i, long edition) {
		FreenetURI uri = mFred.mURIs.get(request);
		assertTrue(uri.isUSK());
		assertTrue(uri.equalsKeypair(i.getRequestURI()));
		assertEquals(-edition, uri.getSuggestedEdition());
	}

	private void assertSSK(int request, Identity i, long edition) {
		assertEquals(i.getRequestURI().setSuggestedEdition(edition).sskForUSK(),
			mFred.mURIs.get(request));
	}

	/** Checks how many requests were ever started, and how many downloads have not finished. */
	private void assertCounts(int requests, int downloads) {
		assertEquals(requests, mFred.mURIs.size());
		assertEquals(downloads, mDownloader.getDownloadCount());
	}

	/** Which changes of Trusts cause exactly one download, and which ones cause none. */
	@Test public void testWhichTrustsCauseDownload() throws Exception {
		Identity i = addIdentity();
		run();
		assertCounts(0, 0);

		trust(mOwn, i, -1);
		run();
		assertCounts(0, 0);

		int requests = 0;
		for(int value : new int[] { 0, 100 }) {
			// Negative or none -> positive
			trust(mOwn, i, value);
			run();
			assertCounts(++requests, 1);
			// Running twice does not start it twice.
			run();
			assertCounts(requests, 1);
			mFred.fail(requests - 1, FetchExceptionMode.DATA_NOT_FOUND);
			assertCounts(requests, 0);

			// Changes which stay >= 0
			trust(mOwn, i, 50);
			trust(mOwn, i, 0);
			mWoT.setTrust(mOwn.getID(), i.getID(), (byte)0, "Different comment");
			run();
			assertCounts(requests, 0);

			mWoT.removeTrust(mOwn.getID(), i.getID());
			run();
			assertCounts(requests, 0);
		}

		// Each OwnIdentity counts on its own, as said by its JavaDoc.
		trust(mOwn, i, 1);
		run();
		assertCounts(++requests, 1);
		trust(mOwn2, i, 1); // Already running
		run();
		assertCounts(requests, 1);
		mFred.fail(requests - 1, FetchExceptionMode.DATA_NOT_FOUND);
		mWoT.removeTrust(mOwn2.getID(), i.getID());
		trust(mOwn2, i, 1);
		run();
		assertCounts(++requests, 1);
		mFred.fail(requests - 1, FetchExceptionMode.DATA_NOT_FOUND);

		// We create the files of our OwnIdentitys.
		trust(mOwn, mOwn2, 100);
		run();
		assertCounts(requests, 0);
	}

	/** Trusts which are not chosen by the user of this WoT. */
	@Test public void testTrustsNotChosenByUser() throws Exception {
		Identity remote = addTrusted();
		Identity trustee = addIdentity();
		run();
		mFred.fail(0, FetchExceptionMode.DATA_NOT_FOUND);
		assertCounts(1, 0);

		// Trust of a remote Identity.
		Method set = WebOfTrust.class.getDeclaredMethod("setTrust", Identity.class,
			Identity.class, byte.class, String.class);
		set.setAccessible(true);
		set.invoke(mWoT, remote, trustee, (byte)100, "");
		assertTrue(mWoT.shouldFetchIdentity(trustee));
		run();
		assertCounts(1, 0);

		// Someone has solved a puzzle of us.
		mWoT.setPublishTrustList(mOwn.getID(), true);
		mWoT.setPublishIntroductionPuzzles(mOwn.getID(), true);
		WebOfTrust other = constructEmptyWebOfTrust();
		OwnIdentity solver = other.createOwnIdentity(getRandomInsertURI(), "Solver", false, null);
		ByteArrayOutputStream introduction = new ByteArrayOutputStream();
		other.getXMLTransformer().exportIntroduction(solver, introduction);
		other.terminate();
		Identity introduced = mWoT.getXMLTransformer().importIntroduction(mOwn,
			new ByteArrayInputStream(introduction.toByteArray()));
		assertEquals(0, mWoT.getTrust(mOwn, introduced).getValue());
		run();
		assertCounts(1, 0);

		// Restoring an OwnIdentity turns the Trusts we know from its trust list into its own ones.
		FreenetURI insertURI = getRandomInsertURI();
		Identity toRestore = mWoT.addIdentity(insertURI.deriveRequestURIFromInsertURI()
			.setKeyType("USK").setDocName("WebOfTrust").setSuggestedEdition(0).toString());
		set.invoke(mWoT, toRestore, trustee, (byte)100, "");
		mWoT.restoreOwnIdentity(insertURI.setKeyType("USK").setDocName("WebOfTrust"));
		assertEquals(100, mWoT.getTrust(toRestore.getID(), trustee.getID()).getValue());
		run();
		assertCounts(1, 0);
		// It has a hint about itself which fails, see IdentityDownloaderFastTest.setUp()
		mController.getIdentityDownloaderSlow().deleteAllCommands();
	}

	@Test public void testSeedIdentities() throws Exception {
		Method createSeeds = WebOfTrust.class.getDeclaredMethod("createSeedIdentities");
		createSeeds.setAccessible(true);
		createSeeds.invoke(mWoT);
		run();
		assertCounts(0, 0);

		mWoT.createOwnIdentity(getRandomInsertURI(), "Newbie", false, null);
		run();
		int seeds = mWoT.getAllNonOwnIdentities().size();
		assertTrue(seeds > 0);
		assertTrue(seeds <= IdentityDownloaderRealtime.MAX_DOWNLOADS);
		assertCounts(seeds, seeds);
		// Their editions are known.
		for(FreenetURI uri : mFred.mURIs)
			assertTrue(uri.isSSK());
		mController.getIdentityDownloaderSlow().deleteAllCommands();
	}

	/** Nothing is known about the edition: Searches for it, and then downloads it. */
	@Test public void testSearch() throws Exception {
		Identity i = addTrusted();
		run();
		assertSearch(0, i, 1);
		mFred.found(0, 7);
		assertCounts(1, 1);
		run();
		assertCounts(2, 1);
		assertSSK(1, i, 7);

		assertEquals(0, mWoT.getIdentityFileQueue().getSize());
		assertTrue(mFred.succeed(1).mFreed);
		assertCounts(2, 0);
		IdentityFileStreamWrapper file = mWoT.getIdentityFileQueue().poll();
		assertEquals(7, file.getIdentityFileStream().mURI.getEdition());
		assertEquals(i.getID(), IdentityID.constructAndValidateFromURI(
			file.getIdentityFileStream().mURI).toString());
		file.close();
		run();
		assertCounts(2, 0);
	}

	/** Only edition 0 exists, so the search finds an edition below the one it was started with. */
	@Test public void testSearchFindsEditionZero() throws Exception {
		Identity i = addTrusted();
		run();
		mFred.found(0, 0);
		run();
		assertSSK(1, i, 0);
		mFred.succeed(1);
		assertCounts(2, 0);
	}

	/** An edition was downloaded already, e.g. as others trust the Identity. */
	@Test public void testSearchFindsNothingNew() throws Exception {
		Identity i = addIdentity();
		setEdition(i, 5, FetchState.Fetched);
		trust(mOwn, i, 0); // > 0 would cause Identity.markForRefetch().
		run();
		assertSearch(0, i, 6);
		mFred.found(0, 5);
		run();
		assertCounts(1, 0);
	}

	/** The regular downloaders are faster than the search. */
	@Test public void testStopsIfDownloadedOtherwise() throws Exception {
		Identity i = addTrusted();
		run();
		assertSearch(0, i, 1);
		setEdition(i, 7, FetchState.Fetched);
		mFred.found(0, 7);
		run();
		assertCounts(1, 0);
	}

	/** The URI which the user has entered tells an edition. */
	@Test public void testKnownEdition() throws Exception {
		Identity i = addIdentity(5);
		trust(mOwn, i, 100);
		// addIdentity() only stores the edition as hint.
		assertEquals(0, i.getNextEditionToFetch());
		assertEquals(5, i.getLatestEditionHint());
		run();
		assertSSK(0, i, 5);
		mFred.succeed(0);
		run();
		assertCounts(1, 0);
	}

	/** Goes back to searching exactly once if the known edition cannot be downloaded. */
	@Test public void testWrongHint() throws Exception {
		Identity source = addTrusted();
		run();
		mFred.fail(0, FetchExceptionMode.DATA_NOT_FOUND);

		Identity i = addIdentity(5);
		trust(mOwn, i, 100);
		inTransaction(() -> mController.storeNewEditionHintCommandWithoutCommit(
			EditionHint.constructSecure(mWoT, source, i, new Date(), 40, 100, 1000)));
		run();
		assertSSK(1, i, 1000);
		mFred.fail(1, FetchExceptionMode.DATA_NOT_FOUND);
		run();
		assertSearch(2, i, 1);
		mFred.found(2, 6);
		run();
		assertSSK(3, i, 6);
		mFred.fail(3, FetchExceptionMode.DATA_NOT_FOUND);
		run();
		assertCounts(4, 0);
		assertTrue(mFred.mCancelled.isEmpty());
	}

	/** Something else may trigger the scheduler at any time, also while fred's thread is still busy
	 *  with telling us that a request has failed. */
	@Test public void testSchedulerRunsDuringOnFailure() throws Exception {
		Identity i = addTrusted();
		run();
		final boolean[] ran = { false };
		@SuppressWarnings("serial")
		FetchException found = new FetchException(FetchExceptionMode.PERMANENT_REDIRECT,
				mFred.mURIs.get(0).setSuggestedEdition(7)) {
			@Override public String getMessage() {
				if(!ran[0]) {
					ran[0] = true;
					mScheduler.run();
				}
				return super.getMessage();
			}
		};
		mFred.mCallbacks.get(0).onFailure(found, mFred.mGetters.get(0));
		assertTrue(ran[0]);
		run();
		assertCounts(2, 1);
		assertSSK(1, i, 7);
		// The result must not be ignored, and the download must not stay in the list forever.
		mFred.succeed(1);
		assertCounts(2, 0);
		assertEquals(1, mWoT.getIdentityFileQueue().getSize());
		mWoT.getIdentityFileQueue().poll().close();
	}

	/** Whatever ends the Trust also ends the download. */
	@Test public void testStopsIfNotTrustedAnymore() throws Exception {
		List<Identity> ids = new ArrayList<>();
		for(int n = 0; n < 3; ++n)
			ids.add(addTrusted());
		Identity byOther = addIdentity();
		trust(mOwn2, byOther, 100);
		run();
		assertCounts(4, 4);

		mWoT.removeTrust(mOwn.getID(), ids.get(0).getID());
		assertTrue(mFred.mCancelled.isEmpty()); // The transaction might have been rolled back.
		run();
		assertEquals(1, mFred.mCancelled.size());
		assertCounts(4, 3);
		// Results of cancelled requests are ignored.
		assertTrue(mFred.succeed(mFred.mGetters.indexOf(mFred.mCancelled.get(0))).mFreed);
		assertEquals(0, mWoT.getIdentityFileQueue().getSize());

		trust(mOwn, ids.get(1), -1);
		run();
		assertEquals(2, mFred.mCancelled.size());
		assertCounts(4, 2);

		Method delete = WebOfTrust.class.getDeclaredMethod("deleteWithoutCommit", Identity.class);
		delete.setAccessible(true);
		synchronized(mWoT.getIntroductionPuzzleStore()) {
			inTransaction(() -> {
				try {
					delete.invoke(mWoT, ids.get(2));
				} catch(ReflectiveOperationException e) {
					throw new RuntimeException(e);
				}
			});
		}
		run();
		assertEquals(3, mFred.mCancelled.size());
		assertCounts(4, 1);

		mWoT.deleteOwnIdentity(mOwn2.getID());
		run();
		assertEquals(4, mFred.mCancelled.size());
		assertCounts(4, 0);
	}

	@Test public void testDistrustedBeforeStart() throws Exception {
		Identity i = addTrusted();
		assertCounts(0, 1);
		trust(mOwn, i, -1);
		run();
		assertCounts(0, 0);

		// Changes which cancel each other keep the download.
		trust(mOwn, i, 1);
		run();
		assertCounts(1, 1);
		trust(mOwn, i, -1);
		trust(mOwn, i, 1);
		run();
		assertCounts(1, 1);
		assertTrue(mFred.mCancelled.isEmpty());
	}

	@Test public void testRollback() throws Exception {
		Identity i = addIdentity();
		// The Trust is not stored, as after a rollback.
		inTransaction(() -> mController.onTrustedByUser(i));
		run();
		assertCounts(0, 0);
	}

	@Test public void testLimit() throws Exception {
		List<Identity> ids = new ArrayList<>();
		for(int n = 0; n < IdentityDownloaderRealtime.MAX_DOWNLOADS + 5; ++n)
			ids.add(addTrusted());
		run();
		int max = IdentityDownloaderRealtime.MAX_DOWNLOADS;
		assertCounts(max, max);
		// The others are downloaded by the regular subscriptions, not later.
		mFred.fail(0, FetchExceptionMode.DATA_NOT_FOUND);
		run();
		assertCounts(max, max - 1);
		synchronized(mWoT) {
		synchronized(mController) {
			for(Identity i : ids)
				assertTrue(mController.getIdentityDownloaderFast().getShouldFetchState(i));
		}}
		// There is space again.
		addTrusted();
		run();
		assertCounts(max + 1, max);
	}

	@Test public void testFailureToStart() throws Exception {
		mFred.mFailToStart = true;
		addTrusted();
		run();
		assertCounts(0, 0);
	}

	@Test public void testTerminate() throws Exception {
		addTrusted();
		run();
		addTrusted(); // Not started yet
		assertCounts(1, 2);

		mWoT.terminate();
		assertTrue(mWoT.isTerminated());
		assertEquals(1, mFred.mCancelled.size());
		assertSame(mFred.mGetters.get(0), mFred.mCancelled.get(0));
		assertCounts(1, 0);
		assertTrue(mFred.succeed(0).mFreed);
		assertEquals(0, mWoT.getIdentityFileQueue().getSize());

		// Already terminated, prevent testDatabaseIntegrityAfterTermination() from failing.
		mWoT = null;
	}

	/** fred's threads must not wait for WoT, which holds its locks for long while importing. */
	@Test(timeout = 60 * 1000) public void testCallbacksDoNotWaitForWoTLocks() throws Exception {
		addTrusted();
		addTrusted();
		run();
		synchronized(mWoT) {
		synchronized(mController) {
			Thread t = new Thread(() -> {
				mFred.found(0, 1);
				mFred.succeed(1);
			});
			t.start();
			t.join();
		}}
		assertEquals(1, mWoT.getIdentityFileQueue().getSize());
		assertCounts(2, 1);
		IdentityFileStreamWrapper file = mWoT.getIdentityFileQueue().poll();
		file.close();
		assertNull(mWoT.getIdentityFileQueue().poll());
	}
}
