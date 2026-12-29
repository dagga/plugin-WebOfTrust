/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.network.input;

import static org.junit.Assert.*;

import static plugins.WebOfTrust.network.input.IdentityDownloaderFast.DOWNLOAD_PRIORITY_POLLING;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.net.MalformedURLException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;

import org.junit.Before;
import org.junit.Test;

import plugins.WebOfTrust.database.Query;

import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.Identity.FetchState;
import plugins.WebOfTrust.Identity.IdentityID;
import plugins.WebOfTrust.IdentityFileQueue;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.Persistent;
import plugins.WebOfTrust.Persistent.InitializingObjectSet;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.exceptions.InvalidParameterException;
import plugins.WebOfTrust.exceptions.UnknownIdentityException;
import plugins.WebOfTrust.network.input.IdentityDownloaderFast.IdentityDownloaderFastStatistics;
import plugins.WebOfTrust.network.input.IdentityDownloaderFast.USKSubscriber;
import freenet.client.ClientMetadata;
import freenet.client.FetchResult;
import freenet.client.async.USKRetriever;
import freenet.client.async.USKRetrieverCallback;
import freenet.keys.FreenetURI;
import freenet.keys.USK;
import freenet.node.RequestClient;
import freenet.support.io.ArrayBucket;

/**
 * Tests {@link IdentityDownloaderFast} without a Freenet node, i.e. with
 * {@link WebOfTrust#getPluginRespirator()} == null. */
public final class IdentityDownloaderFastTest extends AbstractJUnit4BaseTest {

	private WebOfTrust mWebOfTrust;

	private IdentityDownloaderFast mDownloader;

	/** ID of an {@link OwnIdentity}. */
	private String mOwn;

	/** ID of an {@link Identity} trusted with 100 by {@link #mOwn}. */
	private String mTrusted;

	/** ID of an {@link Identity} trusted with 0 by {@link #mOwn}, e.g. due to having solved an
	 *  introduction puzzle. */
	private String mZeroTrusted;

	/** ID of an {@link Identity} distrusted by {@link #mOwn}. */
	private String mDistrusted;

	/** ID of an {@link Identity} not trusted by anyone. */
	private String mUnknown;


	@Before public void setUp() throws MalformedURLException, InvalidParameterException,
			UnknownIdentityException {

		mWebOfTrust = constructEmptyWebOfTrust();
		mDownloader = mWebOfTrust.getIdentityDownloaderController().getIdentityDownloaderFast();

		mOwn = addRandomOwnIdentities(1).get(0).getID();
		mTrusted = addRandomIdentities(1).get(0).getID();
		mZeroTrusted = addRandomIdentities(1).get(0).getID();
		mDistrusted = addRandomIdentities(1).get(0).getID();
		mUnknown = addRandomIdentities(1).get(0).getID();

		mWebOfTrust.setTrust(mOwn, mTrusted, (byte)100, "");
		mWebOfTrust.setTrust(mOwn, mZeroTrusted, (byte)0, "");
		mWebOfTrust.setTrust(mOwn, mDistrusted, (byte)-1, "");
		
		// IdentityDownloaderSlow stores an EditionHint for each new OwnIdentity which fails
		// EditionHint.startupDatabaseIntegrityTest() ("Legacy getLatestEditionHint() too low"),
		// so testDatabaseIntegrityAfterTermination() would fail. This test is about
		// IdentityDownloaderFast, which doesn't use EditionHints, so delete them.
		// TODO: Remove once IdentityDownloaderSlow / EditionHint are fixed.
		mWebOfTrust.getIdentityDownloaderController().getIdentityDownloaderSlow()
			.deleteAllCommands();
	}

	private IdentityDownloaderFastStatistics statistics() {
		return mDownloader.new IdentityDownloaderFastStatistics();
	}

	/** @param identityID We use the ID instead of the Identity object because the WebOfTrust may
	 *      have been restarted, which invalidates the objects. */
	private boolean getShouldFetchState(String identityID) throws UnknownIdentityException {
		synchronized(mWebOfTrust) {
		synchronized(mWebOfTrust.getIdentityDownloaderController()) {
		synchronized(Persistent.transactionLock(mWebOfTrust.getDatabase())) {
			return mDownloader.getShouldFetchState(mWebOfTrust.getIdentityByID(identityID));
		}}}
	}

	/** Asserts which Identitys the downloader wants to download as specified by its JavaDoc:
	 *  OwnIdentitys and Identitys with a Trust >= 0 from an OwnIdentity. */
	private void assertShouldFetchStates(boolean own, boolean trusted, boolean zeroTrusted,
			boolean distrusted, boolean unknown) throws UnknownIdentityException {

		assertEquals(own,         getShouldFetchState(mOwn));
		assertEquals(trusted,     getShouldFetchState(mTrusted));
		assertEquals(zeroTrusted, getShouldFetchState(mZeroTrusted));
		assertEquals(distrusted,  getShouldFetchState(mDistrusted));
		assertEquals(unknown,     getShouldFetchState(mUnknown));
	}

	/**
	 * Fake of fred's USKManager: Creates {@link USKRetriever}s which don't do anything and
	 * tracks which ones are running. */
	private static final class FakeUSKSubscriber implements USKSubscriber {
		private final RequestClient mRequestClient = new RequestClient() {
			@Override public boolean persistent() { return false; }
			@Override public boolean realTimeFlag() { return false; }
		};

		/** The running subscriptions. Key = {@link Identity#getID()}. */
		final HashMap<String, USKRetriever> mRunning = new HashMap<>();

		int mSubscribeCalls = 0;

		int mUnsubscribeCalls = 0;

		/** If true the next call to {@link #unsubscribe(USKRetriever)} throws. */
		boolean mFailNextUnsubscribe = false;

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
			if(mFailNextUnsubscribe) {
				mFailNextUnsubscribe = false;
				throw new RuntimeException("Test");
			}
			assertSame(retriever, mRunning.remove(getID(retriever.getOriginalUSK())));
			retriever.cancel(null);
		}

		private static String getID(USK usk) {
			return IdentityID.constructAndValidateFromURI(usk.getURI()).toString();
		}

		/** The {@link USK#suggestedEdition} with which the subscription for the given Identity
		 *  was started. */
		synchronized long getOriginalEdition(String identityID) {
			return mRunning.get(identityID).getOriginalUSK().suggestedEdition;
		}
	}

	private FakeUSKSubscriber installFakeUSKSubscriber() {
		FakeUSKSubscriber fake = new FakeUSKSubscriber();
		mDownloader.setUSKSubscriber(fake);
		return fake;
	}

	/** Runs the {@link IdentityDownloaderFast.DownloadScheduler}, which is not run automatically
	 *  in unit tests, see {@link IdentityDownloaderFast#start()}. */
	private void runDownloadScheduler() {
		mDownloader.getDownloadScheduler().run();
	}

	private void assertStatistics(int scheduledForStarting, int scheduledForStopping,
			int running) {
		
		IdentityDownloaderFastStatistics s = statistics();
		assertEquals(scheduledForStarting, s.mScheduledForStartingDownloads);
		assertEquals(scheduledForStopping, s.mScheduledForStoppingDownloads);
		assertEquals(running, s.mRunningDownloads);
	}

	private Identity getIdentity(String identityID) throws UnknownIdentityException {
		synchronized(mWebOfTrust) {
			return mWebOfTrust.getIdentityByID(identityID);
		}
	}

	/**
	 * Simulates that the IdentityFileProcessor has imported the given edition of the
	 * Identity, which normally happens after {@link IdentityDownloaderFast#onFound(USK, long,
	 * FetchResult)}. */
	private void setFetched(String identityID, long edition, FetchState state)
			throws UnknownIdentityException {
		
		synchronized(mWebOfTrust) {
		synchronized(mWebOfTrust.getIdentityDownloaderController()) {
		synchronized(Persistent.transactionLock(mWebOfTrust.getDatabase())) {
			Identity i = mWebOfTrust.getIdentityByID(identityID);
			i.forceSetEdition(edition);
			i.forceSetCurrentEditionFetchState(state);
			mWebOfTrust.getDatabase().store(i);
			Persistent.checkedCommit(mWebOfTrust.getDatabase(), this);
		}}}
	}

	/**
	 * Simulates what WoT's Score computation does when an Identity's trust list becomes eligible
	 * for import: Identity.markForRefetch() followed by the callback
	 * {@link IdentityDownloader#storeRefetchCommandWithoutCommit(Identity)}.
	 * Only for Identitys with {@link FetchState#Fetched}, see Identity.markForRefetch(). */
	private void markForRefetch(String identityID) throws UnknownIdentityException {
		synchronized(mWebOfTrust) {
		synchronized(mWebOfTrust.getIdentityDownloaderController()) {
		synchronized(Persistent.transactionLock(mWebOfTrust.getDatabase())) {
			Identity i = mWebOfTrust.getIdentityByID(identityID);
			assertEquals(FetchState.Fetched, i.getCurrentEditionFetchState());
			i.forceSetCurrentEditionFetchState(FetchState.NotFetched);
			mWebOfTrust.getDatabase().store(i);
			mDownloader.storeRefetchCommandWithoutCommit(i);
			Persistent.checkedCommit(mWebOfTrust.getDatabase(), this);
		}}}
	}

	private static FetchResult fetchResult(String data) {
		return fetchResult(new FreeRecordingBucket(data));
	}

	private static FetchResult fetchResult(ArrayBucket data) {
		return new FetchResult(new ClientMetadata(), data);
	}

	/** Records whether {@link #free()} was called: onFound() must free the Bucket of the
	 *  FetchResult in any case (GitHub issue #10). */
	@SuppressWarnings("serial")
	static class FreeRecordingBucket extends ArrayBucket {
		volatile boolean mFreed = false;

		FreeRecordingBucket(String data) {
			super(data.getBytes());
		}

		@Override public void free() {
			mFreed = true;
			super.free();
		}
	}

	/** Tests whether the {@link IdentityDownloaderFast.DownloadScheduler} starts and stops USK
	 *  subscriptions as requested by the callbacks. */
	@Test public void testDownloadScheduler() throws UnknownIdentityException,
			InvalidParameterException {
		
		FakeUSKSubscriber fake = installFakeUSKSubscriber();
		
		assertStatistics(3, 0, 0);
		runDownloadScheduler();
		// If the scheduler's self-test had failed it would have rolled back the transaction, so
		// the commands would not be deleted.
		assertStatistics(0, 0, 3);
		assertEquals(new HashSet<>(Arrays.asList(mOwn, mTrusted, mZeroTrusted)),
			fake.mRunning.keySet());
		for(String id : fake.mRunning.keySet()) {
			Identity i = getIdentity(id);
			assertTrue(fake.mRunning.get(id).getOriginalUSK().getURI()
				.equalsKeypair(i.getRequestURI()));
			assertEquals(i.getNextEditionToFetch(), fake.getOriginalEdition(id));
		}
		assertShouldFetchStates(true, true, true, false, false);
		
		// Without commands the scheduler does nothing.
		runDownloadScheduler();
		assertStatistics(0, 0, 3);
		assertEquals(3, fake.mSubscribeCalls);
		assertEquals(0, fake.mUnsubscribeCalls);
		
		// Removing the Trust stops the download.
		USKRetriever trusted = fake.mRunning.get(mTrusted);
		mWebOfTrust.removeTrust(mOwn, mTrusted);
		assertStatistics(0, 1, 3);
		assertShouldFetchStates(true, false, true, false, false);
		assertFalse(trusted.isCancelled());
		runDownloadScheduler();
		assertStatistics(0, 0, 2);
		assertTrue(trusted.isCancelled());
		assertFalse(fake.mRunning.containsKey(mTrusted));
		assertEquals(1, fake.mUnsubscribeCalls);
		
		// Trusting starts a download.
		mWebOfTrust.setTrust(mOwn, mDistrusted, (byte)1, "");
		assertStatistics(1, 0, 2);
		runDownloadScheduler();
		assertStatistics(0, 0, 3);
		assertTrue(fake.mRunning.containsKey(mDistrusted));
		assertShouldFetchStates(true, false, true, true, false);
		assertEquals(4, fake.mSubscribeCalls);
		assertEquals(1, fake.mUnsubscribeCalls);
	}

	/**
	 * Distrusting and then trusting again before the scheduler has run keeps the running
	 * download. (It used to restart it at the same edition: The second StartDownloadCommand was
	 * mistaken for Identity.markForRefetch(), which used the same callback.) */
	@Test public void testDistrustAndRetrustBeforeSchedulerRuns() throws UnknownIdentityException,
			InvalidParameterException {
		
		FakeUSKSubscriber fake = installFakeUSKSubscriber();
		runDownloadScheduler();
		USKRetriever original = fake.mRunning.get(mTrusted);
		
		mWebOfTrust.setTrust(mOwn, mTrusted, (byte)-1, "");
		assertStatistics(0, 1, 3);
		mWebOfTrust.setTrust(mOwn, mTrusted, (byte)100, "");
		assertStatistics(0, 0, 3);
		assertShouldFetchStates(true, true, true, false, false);
		
		runDownloadScheduler();
		assertStatistics(0, 0, 3);
		assertFalse(original.isCancelled());
		assertSame(original, fake.mRunning.get(mTrusted));
		assertEquals(3, fake.mSubscribeCalls);
		assertEquals(0, fake.mUnsubscribeCalls);
	}

	/**
	 * If the capacity of an Identity changes from 0 to > 0 WoT's Score computation calls
	 * Identity.markForRefetch() and {@link IdentityDownloader#storeRefetchCommandWithoutCommit(
	 * Identity)}: The running subscription must be restarted at the edition which shall be
	 * downloaded again. */
	@Test public void testRefetchDueToCapacityChange() throws UnknownIdentityException,
			InvalidParameterException {
		
		FakeUSKSubscriber fake = installFakeUSKSubscriber();
		runDownloadScheduler();
		USKRetriever original = fake.mRunning.get(mZeroTrusted);
		assertEquals(0, fake.getOriginalEdition(mZeroTrusted));
		setFetched(mZeroTrusted, 5, FetchState.Fetched);
		
		// Trust 0 gives capacity 0, trust 100 gives capacity > 0.
		mWebOfTrust.setTrust(mOwn, mZeroTrusted, (byte)100, "");
		assertEquals(FetchState.NotFetched, getIdentity(mZeroTrusted).getCurrentEditionFetchState());
		assertEquals(5, getIdentity(mZeroTrusted).getNextEditionToFetch());
		assertStatistics(1, 0, 3);
		
		runDownloadScheduler();
		assertStatistics(0, 0, 3);
		assertTrue(original.isCancelled());
		assertEquals(5, fake.getOriginalEdition(mZeroTrusted));
		assertEquals(4, fake.mSubscribeCalls);
		assertEquals(1, fake.mUnsubscribeCalls);
		
		// Increasing the capacity further doesn't refetch.
		mWebOfTrust.setTrust(mOwn, mZeroTrusted, (byte)50, "");
		mWebOfTrust.setTrust(mOwn, mZeroTrusted, (byte)100, "");
		assertStatistics(0, 0, 3);
	}

	/** A direct Trust of 0 makes us download an Identity, but its Score can be the same with and
	 *  without the Trust. */
	@Test public void testZeroTrustWhichDoesNotChangeTheScore() throws Exception {
		FakeUSKSubscriber fake = installFakeUSKSubscriber();
		final Method set = WebOfTrust.class.getDeclaredMethod("setTrust", Identity.class,
			Identity.class, byte.class, String.class);
		set.setAccessible(true);
		set.invoke(mWebOfTrust, getIdentity(mTrusted), getIdentity(mUnknown), (byte)0, "");
		set.invoke(mWebOfTrust, getIdentity(mTrusted), getIdentity(mZeroTrusted), (byte)0, "");
		runDownloadScheduler();
		assertFalse(fake.mRunning.containsKey(mUnknown));
		assertTrue(fake.mRunning.containsKey(mZeroTrusted));
		
		for(int i = 0; i < 2; ++i) {
			mWebOfTrust.setTrust(mOwn, mUnknown, (byte)0, "");
			assertStatistics(1, 0, fake.mRunning.size());
			runDownloadScheduler();
			assertTrue(fake.mRunning.containsKey(mUnknown));
			
			mWebOfTrust.removeTrust(mOwn, mUnknown);
			assertStatistics(0, 1, fake.mRunning.size());
			runDownloadScheduler();
			assertFalse(fake.mRunning.containsKey(mUnknown));
		}
		
		mWebOfTrust.removeTrust(mOwn, mZeroTrusted);
		runDownloadScheduler();
		assertFalse(fake.mRunning.containsKey(mZeroTrusted));
	}

	/**
	 * Tests the handling of Identity.markForRefetch() in startDownload(): The subscription must
	 * be restarted at the edition which shall be downloaded again because the running one has
	 * already passed that edition. */
	@Test public void testMarkForRefetch() throws UnknownIdentityException {
		FakeUSKSubscriber fake = installFakeUSKSubscriber();
		runDownloadScheduler();
		USKRetriever original = fake.mRunning.get(mTrusted);
		assertEquals(0, fake.getOriginalEdition(mTrusted));
		
		setFetched(mTrusted, 5, FetchState.Fetched);
		markForRefetch(mTrusted);
		assertEquals(5, getIdentity(mTrusted).getNextEditionToFetch());
		assertStatistics(1, 0, 3);
		assertTrue(getShouldFetchState(mTrusted));
		
		runDownloadScheduler();
		assertStatistics(0, 0, 3);
		assertTrue(original.isCancelled());
		assertNotSame(original, fake.mRunning.get(mTrusted));
		assertEquals(5, fake.getOriginalEdition(mTrusted));
		assertEquals(4, fake.mSubscribeCalls);
		assertEquals(1, fake.mUnsubscribeCalls);
	}

	/**
	 * If the running subscription has found a new edition after Identity.markForRefetch() but
	 * before the scheduler ran, the subscription is kept: The purpose of markForRefetch() is to
	 * import the latest trust list, which the new edition provides. */
	@Test public void testMarkForRefetchWhenNewEditionWasFetched() throws UnknownIdentityException {
		FakeUSKSubscriber fake = installFakeUSKSubscriber();
		runDownloadScheduler();
		USKRetriever original = fake.mRunning.get(mTrusted);
		
		setFetched(mTrusted, 5, FetchState.Fetched);
		markForRefetch(mTrusted);
		setFetched(mTrusted, 6, FetchState.Fetched);
		assertStatistics(1, 0, 3);
		
		runDownloadScheduler();
		assertStatistics(0, 0, 3);
		assertFalse(original.isCancelled());
		assertSame(original, fake.mRunning.get(mTrusted));
		assertEquals(3, fake.mSubscribeCalls);
		assertEquals(0, fake.mUnsubscribeCalls);
		
		// Same if parsing failed for the new edition.
		setFetched(mTrusted, 7, FetchState.Fetched);
		markForRefetch(mTrusted);
		setFetched(mTrusted, 8, FetchState.ParsingFailed);
		runDownloadScheduler();
		assertStatistics(0, 0, 3);
		assertSame(original, fake.mRunning.get(mTrusted));
		assertEquals(3, fake.mSubscribeCalls);
	}

	/** terminate() must cancel all USK subscriptions. */
	@Test public void testTerminateCancelsDownloads() {
		FakeUSKSubscriber fake = installFakeUSKSubscriber();
		runDownloadScheduler();
		USKRetriever[] running = fake.mRunning.values().toArray(new USKRetriever[0]);
		assertEquals(3, running.length);
		
		mWebOfTrust.terminate();
		assertTrue(mWebOfTrust.isTerminated());
		assertEquals(0, fake.mRunning.size());
		assertEquals(3, fake.mUnsubscribeCalls);
		for(USKRetriever r : running)
			assertTrue(r.isCancelled());
		
		// Already terminated, prevent testDatabaseIntegrityAfterTermination() from failing.
		mWebOfTrust = null;
	}

	/** If stopping one subscription fails, terminate() must nevertheless stop the others. */
	@Test public void testTerminateWithFailingUnsubscribe() {
		FakeUSKSubscriber fake = installFakeUSKSubscriber();
		runDownloadScheduler();
		assertEquals(3, fake.mRunning.size());
		
		fake.mFailNextUnsubscribe = true;
		mWebOfTrust.terminate();
		assertTrue(mWebOfTrust.isTerminated());
		assertEquals(3, fake.mUnsubscribeCalls);
		assertEquals(1, fake.mRunning.size());
		
		mWebOfTrust = null;
	}

	/** Without a USKSubscriber, i.e. without a Freenet node, the scheduler cannot start
	 *  downloads and terminate() has nothing to stop. */
	@Test public void testTerminateWithoutUSKSubscriber() {
		runDownloadScheduler();
		assertEquals(0, statistics().mRunningDownloads);
		
		mWebOfTrust.terminate();
		assertTrue(mWebOfTrust.isTerminated());
		mWebOfTrust = null;
	}

	/**
	 * Tests {@link IdentityDownloaderFast#storePreRestoreOwnIdentityCommand(Identity)} and
	 * {@link IdentityDownloaderFast#storePostRestoreOwnIdentityCommand(OwnIdentity)}:
	 * - If no download is running the restored OwnIdentity is downloaded from the edition the
	 *   user gave.
	 * - A running download of the replaced non-own Identity is kept. The higher edition given by
	 *   the user is passed on by IdentityDownloaderSlow as an {@link EditionHint}. */
	@Test public void testRestoreOwnIdentity() throws MalformedURLException,
			InvalidParameterException, UnknownIdentityException {
		
		FakeUSKSubscriber fake = installFakeUSKSubscriber();
		runDownloadScheduler();
		
		// Restore an OwnIdentity which didn't exist yet.
		FreenetURI insertURI = getRandomInsertURI();
		String restoredID = mWebOfTrust.restoreOwnIdentity(insertURI.setKeyType("USK")
			.setDocName(WebOfTrust.WOT_NAME).setSuggestedEdition(10)).getID();
		assertTrue(getShouldFetchState(restoredID));
		runDownloadScheduler();
		assertStatistics(0, 0, 4);
		assertEquals(getIdentity(restoredID).getNextEditionToFetch(),
			fake.getOriginalEdition(restoredID));
		
		// Restore an OwnIdentity which exists as a trusted non-own Identity whose download is
		// running already.
		FreenetURI trustedInsertURI = getRandomInsertURI();
		String trustedID = mWebOfTrust.addIdentity(
			trustedInsertURI.deriveRequestURIFromInsertURI().toString()).getID();
		mWebOfTrust.setTrust(mOwn, trustedID, (byte)100, "");
		runDownloadScheduler();
		USKRetriever running = fake.mRunning.get(trustedID);
		assertNotNull(running);
		
		mWebOfTrust.restoreOwnIdentity(trustedInsertURI.setKeyType("USK")
			.setDocName(WebOfTrust.WOT_NAME).setSuggestedEdition(10));
		assertTrue(getShouldFetchState(trustedID));
		runDownloadScheduler();
		assertStatistics(0, 0, 5);
		assertSame(running, fake.mRunning.get(trustedID));
		assertFalse(running.isCancelled());
		
		boolean hintFound = false;
		synchronized(mWebOfTrust) {
			Query q = mWebOfTrust.getDatabase().query();
			q.constrain(EditionHint.class);
			for(EditionHint h : new InitializingObjectSet<EditionHint>(mWebOfTrust, q)) {
				if(h.getTargetIdentity().getID().equals(trustedID)
						&& h.getEdition() == getIdentity(trustedID).getNextEditionToFetch())
					hintFound = true;
			}
		}
		assertTrue(hintFound);
		
		// Slow's EditionHints for OwnIdentitys fail the integrity test, see setUp().
		mWebOfTrust.getIdentityDownloaderController().getIdentityDownloaderSlow()
			.deleteAllCommands();
	}

	/**
	 * Tests {@link IdentityDownloaderFast#storePreDeleteOwnIdentityCommand(OwnIdentity)} and
	 * {@link IdentityDownloaderFast#storePostDeleteOwnIdentityCommand(Identity)}:
	 * Deleting an OwnIdentity must stop the downloads of it and of its trustees unless another
	 * OwnIdentity trusts them. */
	@Test public void testDeleteOwnIdentity() throws MalformedURLException,
			InvalidParameterException, UnknownIdentityException {
		
		FakeUSKSubscriber fake = installFakeUSKSubscriber();
		String own2 = addRandomOwnIdentities(1).get(0).getID();
		mWebOfTrust.setTrust(own2, mTrusted, (byte)50, "");
		// Slow's EditionHints for OwnIdentitys fail the integrity test, see setUp().
		mWebOfTrust.getIdentityDownloaderController().getIdentityDownloaderSlow()
			.deleteAllCommands();
		runDownloadScheduler();
		assertEquals(new HashSet<>(Arrays.asList(mOwn, own2, mTrusted, mZeroTrusted)),
			fake.mRunning.keySet());
		
		mWebOfTrust.deleteOwnIdentity(mOwn);
		runDownloadScheduler();
		// mOwn and mZeroTrusted aren't trusted by an OwnIdentity anymore, mTrusted still is.
		assertEquals(new HashSet<>(Arrays.asList(own2, mTrusted)), fake.mRunning.keySet());
		assertStatistics(0, 0, 2);
		assertShouldFetchStates(false, true, false, false, false);
		
		// Deleting the last OwnIdentity stops all downloads.
		mWebOfTrust.deleteOwnIdentity(own2);
		runDownloadScheduler();
		assertEquals(0, fake.mRunning.size());
		assertStatistics(0, 0, 0);
	}

	@Test public void testSetUSKSubscriberAfterDownloadsStarted() {
		installFakeUSKSubscriber();
		runDownloadScheduler();
		try {
			installFakeUSKSubscriber();
			fail("Replacing the USKSubscriber would leak the running downloads");
		} catch(IllegalStateException e) {}
	}

	/** Tests passing of downloaded editions to the {@link IdentityFileQueue} and the related
	 *  statistics. */
	@Test public void testOnFound() throws MalformedURLException, UnknownIdentityException {
		IdentityFileQueue queue = mWebOfTrust.getIdentityFileQueue();
		int queued = queue.getStatistics().mTotalQueuedFiles;
		USK usk = USK.create(getIdentity(mTrusted).getRequestURI());
		
		FreeRecordingBucket data = new FreeRecordingBucket("<WoT/>");
		mDownloader.onFound(usk, 1, fetchResult(data));
		assertTrue(data.mFreed);
		assertEquals(queued + 1, queue.getStatistics().mTotalQueuedFiles);
		IdentityDownloaderFastStatistics s = statistics();
		assertEquals(1, s.mDownloadedEditions);
		assertEquals(0, s.mDownloadProcessingFailures);
		
		// Failure to read the data must not throw at fred, it is counted instead.
		@SuppressWarnings("serial")
		FreeRecordingBucket unreadable = new FreeRecordingBucket("") {
			@Override public InputStream getInputStream() throws IOException {
				throw new IOException("Test");
			}
		};
		mDownloader.onFound(usk, 2, fetchResult(unreadable));
		assertTrue(unreadable.mFreed);
		assertEquals(queued + 1, queue.getStatistics().mTotalQueuedFiles);
		s = statistics();
		assertEquals(1, s.mDownloadedEditions);
		assertEquals(1, s.mDownloadProcessingFailures);
	}

	/** fred calls onFound() on its own threads. It must not wait for the WebOfTrust lock nor for
	 *  the IdentityDownloaderController lock, which WoT holds during a whole trust list import or
	 *  Score computation, i.e. for minutes on a real node (GitHub issue #5): It only stores the
	 *  edition to the {@link IdentityFileQueue}. */
	@Test public void testOnFoundDoesNotWaitForWoTLocks() throws Exception {
		IdentityFileQueue queue = mWebOfTrust.getIdentityFileQueue();
		int queued = queue.getStatistics().mTotalQueuedFiles;
		final USK usk = USK.create(getIdentity(mTrusted).getRequestURI());

		LockHolder locks = new LockHolder(mWebOfTrust);
		try {
			locks.assertCompletesWhileLocked("onFound()", new Runnable() {
				@Override public void run() {
					mDownloader.onFound(usk, 1, fetchResult("<WoT/>"));
				}});
		} finally {
			locks.release();
		}
		assertEquals(queued + 1, queue.getStatistics().mTotalQueuedFiles);
		assertEquals(1, statistics().mDownloadedEditions);
	}

	/** Without a Freenet node the {@link IdentityDownloaderFast.DownloadScheduler} is never run
	 *  automatically, so the callbacks' {@link IdentityDownloaderFast.StartDownloadCommand}s stay
	 *  queued. */
	@Test public void testCallbacksQueueCommands() throws UnknownIdentityException,
			InvalidParameterException {

		assertShouldFetchStates(true, true, true, false, false);
		IdentityDownloaderFastStatistics s = statistics();
		assertEquals(3, s.mScheduledForStartingDownloads);
		assertEquals(0, s.mScheduledForStoppingDownloads);
		assertEquals(0, s.mRunningDownloads);
		assertEquals(0, s.mDownloadedEditions);
		assertEquals(0, s.mDownloadProcessingFailures);

		// Removing the Trust deletes the queued command.
		mWebOfTrust.removeTrust(mOwn, mTrusted);
		assertShouldFetchStates(true, false, true, false, false);
		// Distrusting deletes the queued command.
		mWebOfTrust.setTrust(mOwn, mZeroTrusted, (byte)-1, "");
		assertShouldFetchStates(true, false, false, false, false);
		// Trusting queues a command.
		mWebOfTrust.setTrust(mOwn, mDistrusted, (byte)1, "");
		assertShouldFetchStates(true, false, false, true, false);

		s = statistics();
		assertEquals(2, s.mScheduledForStartingDownloads);
		assertEquals(0, s.mScheduledForStoppingDownloads);
		assertEquals(0, s.mRunningDownloads);
	}

	/** start() deletes the commands of the previous session and queues a command for each
	 *  Identity which should be downloaded. */
	@Test public void testStartAfterRestart() throws UnknownIdentityException {
		File database = mWebOfTrust.getDatabaseFile();
		mWebOfTrust.terminate();
		assertTrue(mWebOfTrust.isTerminated());

		mWebOfTrust = new WebOfTrust(database.toString());
		mDownloader = mWebOfTrust.getIdentityDownloaderController().getIdentityDownloaderFast();

		assertShouldFetchStates(true, true, true, false, false);
		IdentityDownloaderFastStatistics s = statistics();
		assertEquals(3, s.mScheduledForStartingDownloads);
		assertEquals(0, s.mScheduledForStoppingDownloads);
		assertEquals(0, s.mRunningDownloads);
	}

	@Test public void testStartTwice() {
		try {
			mDownloader.start();
			fail("start() must not be allowed twice");
		} catch(IllegalStateException e) {}
	}

	/**
	 * fred may call {@link IdentityDownloaderFast#onFound(USK, long, FetchResult)} after
	 * {@link IdentityDownloaderFast#terminate()}: Cancelling a USK subscription does not cancel
	 * the download of an edition which it had already found.
	 * The edition must not be passed to the {@link IdentityFileQueue} anymore: WoT may already
	 * have stopped it (issue #6). */
	@Test public void testOnFoundAfterTerminate() throws MalformedURLException,
			UnknownIdentityException {
		
		IdentityFileQueue queue = mWebOfTrust.getIdentityFileQueue();
		USK usk = USK.create(mWebOfTrust.getIdentityByID(mTrusted).getRequestURI());

		mWebOfTrust.terminate();
		assertTrue(mWebOfTrust.isTerminated());
		int queued = queue.getStatistics().mTotalQueuedFiles;

		FreeRecordingBucket data = new FreeRecordingBucket("<WoT/>");
		mDownloader.onFound(usk, 1, fetchResult(data));
		assertEquals(queued, queue.getStatistics().mTotalQueuedFiles);
		// The ignored data must be freed nevertheless (GitHub issue #10).
		assertTrue(data.mFreed);

		// Already terminated, prevent testDatabaseIntegrityAfterTermination() from failing.
		mWebOfTrust = null;
	}

	@Override protected WebOfTrust getWebOfTrust() {
		return mWebOfTrust;
	}
}
