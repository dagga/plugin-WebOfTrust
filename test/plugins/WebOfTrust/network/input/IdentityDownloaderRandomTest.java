/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.network.input;

import static java.util.concurrent.TimeUnit.DAYS;
import static org.junit.Assert.*;
import static plugins.WebOfTrust.network.input.IdentityDownloaderFast.DOWNLOAD_PRIORITY_POLLING;
import static java.util.concurrent.TimeUnit.MINUTES;
import static plugins.WebOfTrust.network.input.IdentityDownloaderRandom.MAX_ROUNDS_PER_TURN;
import static plugins.WebOfTrust.network.input.IdentityDownloaderRandom.MAX_SUBSCRIPTIONS;
import static plugins.WebOfTrust.network.input.IdentityDownloaderRandom.MIN_RANDOM_SUBSCRIPTIONS;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.Before;
import org.junit.Test;

import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.Identity.FetchState;
import plugins.WebOfTrust.Identity.IdentityID;
import plugins.WebOfTrust.IdentityFileQueue;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.Persistent;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.network.input.IdentityDownloaderFast.USKSubscriber;
import plugins.WebOfTrust.network.input.IdentityDownloaderFastTest.FreeRecordingBucket;
import plugins.WebOfTrust.network.input.IdentityDownloaderRandom.IdentityDownloaderRandomStatistics;
import freenet.client.ClientMetadata;
import freenet.client.FetchResult;
import freenet.client.async.USKRetriever;
import freenet.client.async.USKRetrieverCallback;
import freenet.keys.USK;
import freenet.node.RequestClient;
import freenet.node.RequestStarter;

/** Tests {@link IdentityDownloaderRandom} without a Freenet node. */
public final class IdentityDownloaderRandomTest extends AbstractJUnit4BaseTest {

	private WebOfTrust mWebOfTrust;

	private IdentityDownloaderRandom mDownloader;

	private FakeUSKSubscriber mFake;

	/** ID of an {@link OwnIdentity}. */
	private String mOwn;

	/** ID of an {@link Identity} trusted by {@link #mOwn}. It gives Trust to the others. */
	private String mTrusted;

	private static final long EDITION = 5;


	@Before public void setUp() throws Exception {
		mWebOfTrust = constructEmptyWebOfTrust();
		mDownloader = mWebOfTrust.getIdentityDownloaderController().getIdentityDownloaderRandom();
		mFake = new FakeUSKSubscriber();
		mDownloader.setUSKSubscriber(mFake);

		mOwn = addRandomOwnIdentities(1).get(0).getID();
		mTrusted = addRandomIdentities(1).get(0).getID();
		mWebOfTrust.setTrust(mOwn, mTrusted, (byte)100, "");
		setFetched(mTrusted, 0);

		// See IdentityDownloaderFastTest.setUp()
		mWebOfTrust.getIdentityDownloaderController().getIdentityDownloaderSlow()
			.deleteAllCommands();
	}

	private static final class FakeUSKSubscriber implements USKSubscriber {
		private final RequestClient mRequestClient = new RequestClient() {
			@Override public boolean persistent() { return false; }
			@Override public boolean realTimeFlag() { return false; }
		};

		/** Key = {@link Identity#getID()}. */
		final HashMap<String, USKRetriever> mRunning = new HashMap<>();

		int mSubscribeCalls = 0;

		/** ID of an Identity for which both functions throw. */
		String mFailing = null;

		@Override public USKRetriever subscribe(USK usk, USKRetrieverCallback callback) {
			String id = getID(usk);
			assertFalse(mRunning.containsKey(id));
			if(id.equals(mFailing))
				throw new RuntimeException("Test");
			USKRetriever r = new USKRetriever(
				null, DOWNLOAD_PRIORITY_POLLING, mRequestClient, callback, usk);
			mRunning.put(id, r);
			++mSubscribeCalls;
			return r;
		}

		@Override public void unsubscribe(USKRetriever retriever) {
			String id = getID(retriever.getOriginalUSK());
			if(id.equals(mFailing))
				throw new RuntimeException("Test");
			assertSame(retriever, mRunning.remove(id));
			retriever.cancel(null);
		}

		private static String getID(USK usk) {
			return IdentityID.constructAndValidateFromURI(usk.getURI()).toString();
		}
	}

	private interface Change {
		void apply() throws Exception;
	}

	private void transaction(Change change) throws Exception {
		synchronized(mWebOfTrust) {
		synchronized(mWebOfTrust.getIntroductionPuzzleStore()) {
		synchronized(mWebOfTrust.getIdentityDownloaderController()) {
		synchronized(mWebOfTrust.getSubscriptionManager()) {
		synchronized(Persistent.transactionLock(mWebOfTrust.getDatabase())) {
			change.apply();
			Persistent.checkedCommit(mWebOfTrust.getDatabase(), this);
		}}}}}
	}

	/** Makes the Identity look like the given edition was downloaded the given number of days ago. */
	private void setFetched(final String id, final int daysAgo) throws Exception {
		final Method setDate = Identity.class.getDeclaredMethod("forceSetLastFetchedDate", Date.class);
		setDate.setAccessible(true);
		final Field creationDate = Persistent.class.getDeclaredField("mCreationDate");
		creationDate.setAccessible(true);
		transaction(new Change() { @Override public void apply() throws Exception {
			Identity i = mWebOfTrust.getIdentityByID(id);
			Date date = new Date(System.currentTimeMillis() - DAYS.toMillis(daysAgo) - 1000);
			i.forceSetEdition(EDITION);
			i.forceSetCurrentEditionFetchState(FetchState.Fetched);
			creationDate.set(i, date);
			setDate.invoke(i, date);
			i.forceSetLastChangeDate(date);
			mWebOfTrust.getDatabase().store(i);
		}});
	}

	/** Trust of a non-own Identity, like it is imported from its trust list. */
	private void setRemoteTrust(final String truster, final String trustee, final int value)
			throws Exception {
		
		final Method begin = WebOfTrust.class.getDeclaredMethod("beginTrustListImport");
		final Method finish = WebOfTrust.class.getDeclaredMethod("finishTrustListImport");
		final Method set = WebOfTrust.class.getDeclaredMethod("setTrustWithoutCommit",
			Identity.class, Identity.class, byte.class, String.class);
		for(Method m : new Method[] { begin, finish, set })
			m.setAccessible(true);
		transaction(new Change() { @Override public void apply() throws Exception {
			begin.invoke(mWebOfTrust);
			set.invoke(mWebOfTrust, mWebOfTrust.getIdentityByID(truster),
				mWebOfTrust.getIdentityByID(trustee), (byte)value, "");
			finish.invoke(mWebOfTrust);
		}});
	}

	/** Adds Identitys which are trusted by {@link #mTrusted} but not by {@link #mOwn}. A trust value
	 *  of 0 gives them a capacity of 0. */
	private List<String> addIndirect(int count, int trust, int daysAgo) throws Exception {
		List<String> ids = new ArrayList<>();
		for(Identity i : addRandomIdentities(count)) {
			setRemoteTrust(mTrusted, i.getID(), trust);
			setFetched(i.getID(), daysAgo);
			ids.add(i.getID());
		}
		return ids;
	}

	private IdentityDownloaderRandomStatistics statistics() {
		return mDownloader.new IdentityDownloaderRandomStatistics();
	}

	private static Set<String> set(String... ids) {
		return new HashSet<>(Arrays.asList(ids));
	}

	/** Only those are subscribed to which are wanted, recently active and which the
	 *  {@link IdentityDownloaderFast} does not subscribe to. */
	@Test public void testWhichIdentitiesAreChosen() throws Exception {
		String indirect = addIndirect(1, 50, 0).get(0);
		String zeroTrusted = addIndirect(1, 0, 0).get(0);
		String stillActive = addIndirect(1, 50, 13).get(0);
		addIndirect(1, 50, 15); // Inactive
		addIndirect(1, -100, 0); // Distrusted
		addRandomIdentities(1); // Without Trust
		// Never downloaded
		setRemoteTrust(mTrusted, addRandomIdentities(1).get(0).getID(), 50);
		String directZeroTrusted = addRandomIdentities(1).get(0).getID();
		setFetched(directZeroTrusted, 0);
		mWebOfTrust.setTrust(mOwn, directZeroTrusted, (byte)0, "");

		assertEquals(0, mFake.mRunning.size());
		mDownloader.startRoundForUnitTests();

		assertEquals(set(indirect, zeroTrusted, stillActive), mFake.mRunning.keySet());
		for(String id : mFake.mRunning.keySet()) {
			USK usk = mFake.mRunning.get(id).getOriginalUSK();
			assertTrue(usk.getURI().equalsKeypair(
				mWebOfTrust.getIdentityByID(id).getRequestURI()));
			assertEquals(EDITION + 1, usk.suggestedEdition);
		}
		IdentityDownloaderRandomStatistics s = statistics();
		assertEquals(3, s.mRunningDownloads);
		assertEquals(3, s.mCandidates);
		assertEquals(1, s.mRounds);
	}

	/** The scheduler must not start a new round before its time. */
	@Test public void testRunBeforeNextRound() throws Exception {
		addIndirect(2, 50, 0);
		mDownloader.getScheduler().run();
		assertEquals(0, statistics().mRounds);
		assertEquals(0, mFake.mSubscribeCalls);

		mDownloader.startRoundForUnitTests();
		assertEquals(2, mFake.mSubscribeCalls);
		mDownloader.getScheduler().run();
		assertEquals(1, statistics().mRounds);
		assertEquals(2, mFake.mSubscribeCalls);
		assertEquals(2, mFake.mRunning.size());
	}

	/** A new round starts new subscriptions even for the same Identitys: fred only searches often
	 *  for new editions at the beginning of a subscription. The edition is the current one. */
	@Test public void testNewRoundSubscribesAgain() throws Exception {
		final String id = addIndirect(1, 50, 0).get(0);
		mDownloader.startRoundForUnitTests();
		USKRetriever first = mFake.mRunning.get(id);

		transaction(new Change() { @Override public void apply() throws Exception {
			Identity i = mWebOfTrust.getIdentityByID(id);
			i.forceSetEdition(EDITION + 3);
			mWebOfTrust.getDatabase().store(i);
		}});
		mDownloader.startRoundForUnitTests();
		USKRetriever second = mFake.mRunning.get(id);
		assertNotSame(first, second);
		assertTrue(first.isCancelled());
		assertFalse(second.isCancelled());
		assertEquals(EDITION + 4, second.getOriginalUSK().suggestedEdition);
	}

	/** All candidates get their turn before one gets its second one. The amount of subscriptions is
	 *  limited, including the ones of the {@link IdentityDownloaderFast}. */
	@Test public void testTurnsAndLimit() throws Exception {
		final int direct = 2; // mOwn and mTrusted
		final int perRound = MAX_SUBSCRIPTIONS - direct;
		List<String> all = addIndirect(2 * perRound, 50, 0);

		Set<String> seen = new HashSet<>();
		for(int round = 1; round <= 2; ++round) {
			mDownloader.startRoundForUnitTests();
			assertEquals(perRound, mFake.mRunning.size());
			assertTrue(Collections.disjoint(seen, mFake.mRunning.keySet()));
			seen.addAll(mFake.mRunning.keySet());
		}
		assertEquals(new HashSet<>(all), seen);

		// The third round is chosen among those which had their turn in the first one.
		Set<String> second = new HashSet<>(mFake.mRunning.keySet());
		mDownloader.startRoundForUnitTests();
		assertTrue(Collections.disjoint(second, mFake.mRunning.keySet()));
		assertEquals(perRound, mFake.mRunning.size());
	}

	/** Identitys with a capacity of 0 can be created by everyone who solves puzzles. They must not
	 *  displace the others. */
	@Test public void testIdentitiesWithoutCapacityGetAtMostHalf() throws Exception {
		final int perRound = MAX_SUBSCRIPTIONS - 2;
		// More than the maximal amount of candidates, and more recent than the others.
		List<String> normal = addIndirect(perRound, 50, 1);
		addIndirect(perRound * MAX_ROUNDS_PER_TURN / 2 + 10, 0, 0);

		mDownloader.startRoundForUnitTests();
		assertEquals(perRound, mFake.mRunning.size());
		Set<String> running = new HashSet<>(mFake.mRunning.keySet());
		running.retainAll(normal);
		assertEquals(perRound - perRound / 2, running.size());
		assertEquals(perRound + perRound * MAX_ROUNDS_PER_TURN / 2, statistics().mCandidates);
	}

	/** The work must not grow with the amount of active Identitys: Only the most recent are
	 *  examined. */
	@Test public void testAmountOfExaminedIdentitiesIsLimited() throws Exception {
		addIndirect(10, 50, 2);
		List<String> recent = addIndirect(9, 50, 1);
		// mOwn and mTrusted are examined as well as they are more recent, but are no candidates.
		mDownloader.mMaxExamined = 11;
		mDownloader.startRoundForUnitTests();
		assertEquals(new HashSet<>(recent), mFake.mRunning.keySet());
		assertEquals(9, statistics().mCandidates);
	}

	/** If there are few with capacity then the others get their subscriptions. */
	@Test public void testUnusedSubscriptionsAreGivenToOthers() throws Exception {
		final int perRound = MAX_SUBSCRIPTIONS - 2;
		addIndirect(3, 50, 0);
		addIndirect(perRound, 0, 0);
		mDownloader.startRoundForUnitTests();
		assertEquals(perRound, mFake.mRunning.size());
	}

	/** Some random subscriptions are left if the user trusts many Identitys directly. */
	@Test public void testMinimumIfManyAreTrustedDirectly() throws Exception {
		addIndirect(MIN_RANDOM_SUBSCRIPTIONS + 5, 50, 0);
		for(Identity i : addRandomIdentities(MAX_SUBSCRIPTIONS))
			mWebOfTrust.setTrust(mOwn, i.getID(), (byte)10, "");
		mDownloader.startRoundForUnitTests();
		assertEquals(MIN_RANDOM_SUBSCRIPTIONS, mFake.mRunning.size());
	}

	/** Subscriptions are stopped before the end of the round if the Identity is distrusted, trusted
	 *  directly or deleted. */
	@Test public void testUnwantedDownloadsAreStopped() throws Exception {
		List<String> ids = addIndirect(4, 50, 0);
		mDownloader.startRoundForUnitTests();
		assertEquals(4, mFake.mRunning.size());

		mWebOfTrust.setTrust(mOwn, ids.get(0), (byte)-100, "");
		mWebOfTrust.setTrust(mOwn, ids.get(1), (byte)100, "");
		final Identity deleted = mWebOfTrust.getIdentityByID(ids.get(2));
		final Method delete
			= WebOfTrust.class.getDeclaredMethod("deleteWithoutCommit", Identity.class);
		delete.setAccessible(true);
		transaction(new Change() { @Override public void apply() throws Exception {
			delete.invoke(mWebOfTrust, deleted);
		}});
		assertEquals(4, mFake.mRunning.size());
		mDownloader.getScheduler().run();
		assertEquals(set(ids.get(3)), mFake.mRunning.keySet());
		assertEquals(1, statistics().mRunningDownloads);
	}

	/** One subscription which cannot be started or stopped does not affect the others. */
	@Test public void testFailures() throws Exception {
		List<String> ids = addIndirect(3, 50, 0);
		mFake.mFailing = ids.get(0);
		mDownloader.startRoundForUnitTests();
		assertEquals(set(ids.get(1), ids.get(2)), mFake.mRunning.keySet());

		mFake.mFailing = ids.get(1);
		USKRetriever kept = mFake.mRunning.get(ids.get(1));
		mDownloader.startRoundForUnitTests();
		assertEquals(new HashSet<>(ids), mFake.mRunning.keySet());
		assertSame(kept, mFake.mRunning.get(ids.get(1)));

		mFake.mFailing = null;
		mDownloader.startRoundForUnitTests();
		assertEquals(3, mFake.mRunning.size());
		assertTrue(kept.isCancelled());
	}

	@Test public void testOnFoundAndTerminate() throws Exception {
		String id = addIndirect(1, 50, 0).get(0);
		mDownloader.startRoundForUnitTests();
		USKRetriever running = mFake.mRunning.get(id);
		USK usk = running.getOriginalUSK();
		final IdentityFileQueue queue = mWebOfTrust.getIdentityFileQueue();
		int queued = queue.getStatistics().mTotalQueuedFiles;

		FreeRecordingBucket data = new FreeRecordingBucket("<WoT/>");
		mDownloader.onFound(usk, EDITION + 1, new FetchResult(new ClientMetadata(), data));
		assertTrue(data.mFreed);
		assertEquals(queued + 1, queue.getStatistics().mTotalQueuedFiles);
		assertEquals(1, statistics().mDownloadedEditions);

		@SuppressWarnings("serial")
		FreeRecordingBucket unreadable = new FreeRecordingBucket("") {
			@Override public InputStream getInputStream() throws IOException {
				throw new IOException("Test");
			}
		};
		mDownloader.onFound(usk, EDITION + 2, new FetchResult(new ClientMetadata(), unreadable));
		assertTrue(unreadable.mFreed);
		assertEquals(1, statistics().mDownloadedEditions);
		assertEquals(1, statistics().mDownloadProcessingFailures);

		mWebOfTrust.terminate();
		assertTrue(running.isCancelled());
		assertEquals(0, mFake.mRunning.size());

		// fred can still deliver what it had found before.
		FreeRecordingBucket late = new FreeRecordingBucket("<WoT/>");
		mDownloader.onFound(usk, EDITION + 3, new FetchResult(new ClientMetadata(), late));
		assertTrue(late.mFreed);
		assertEquals(queued + 1, queue.getStatistics().mTotalQueuedFiles);
		mWebOfTrust = null; // Already terminated
	}

	/** onFound() must not wait while WoT imports a trust list, see
	 *  {@link IdentityDownloaderFastTest#testOnFoundDoesNotWaitForWoTLocks()}. */
	@Test public void testOnFoundDoesNotWaitForWoTLocks() throws Exception {
		final USK usk = USK.create(mWebOfTrust.getIdentityByID(mTrusted).getRequestURI());
		LockHolder locks = new LockHolder(mWebOfTrust);
		try {
			locks.assertCompletesWhileLocked("onFound()", new Runnable() {
				@Override public void run() {
					mDownloader.onFound(usk, 1, new FetchResult(
						new ClientMetadata(), new FreeRecordingBucket("<WoT/>")));
				}});
		} finally {
			locks.release();
		}
		assertEquals(1, statistics().mDownloadedEditions);
	}

	@Override protected WebOfTrust getWebOfTrust() {
		return mWebOfTrust;
	}

	/**
	 * On a real node almost all files arrived in the first 8 minutes of a round, so with rounds of
	 * an hour WoT did nothing most of the time and an edition could be noticed 4 hours late. */
	@Test public void testDurationUntilNextTurn() {
		assertTrue(IdentityDownloaderRandom.ROUND_DURATION_MS >= MINUTES.toMillis(15));
		assertTrue(IdentityDownloaderRandom.ROUND_DURATION_MS * MAX_ROUNDS_PER_TURN
			<= MINUTES.toMillis(90));
	}

	/**
	 * With a higher priority the searches of the random subscriptions occupied all SSK requests of a
	 * new node, and the downloads of its 33 000 {@link EditionHint}s almost stopped.
	 * In RequestStarter of fred a higher number is a lower priority. */
	@Test public void testPriorityIsLowerThanOfEditionHints() {
		// fred uses the progress priority for the first search of each subscription.
		assertTrue(mDownloader.getPollingPriorityProgress() > IdentityDownloaderSlow.DOWNLOAD_PRIORITY);
		assertTrue(mDownloader.getPollingPriorityNormal() > IdentityDownloaderSlow.DOWNLOAD_PRIORITY);
		// Would never be downloaded otherwise.
		assertTrue(mDownloader.getPollingPriorityProgress()
			<= RequestStarter.MINIMUM_FETCHABLE_PRIORITY_CLASS);
		assertTrue(mDownloader.getPollingPriorityNormal()
			<= RequestStarter.MINIMUM_FETCHABLE_PRIORITY_CLASS);
	}
}
