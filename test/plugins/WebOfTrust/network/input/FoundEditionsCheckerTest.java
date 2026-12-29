/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.network.input;

import static java.util.Arrays.asList;
import static org.junit.Assert.*;
import static plugins.WebOfTrust.network.input.IdentityDownloaderFast.DOWNLOAD_PRIORITY_POLLING;
import static plugins.WebOfTrust.network.input.IdentityDownloaderFast.DOWNLOAD_PRIORITY_PROGRESS;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.network.input.FoundEditionsChecker.Subscription;
import plugins.WebOfTrust.network.input.FoundEditionsChecker.USKTracker;
import freenet.client.FetchResult;
import freenet.client.async.USKRetriever;
import freenet.client.async.USKRetrieverCallback;
import freenet.keys.USK;
import freenet.node.RequestClient;

/** Tests {@link FoundEditionsChecker} without a Freenet node. */
public final class FoundEditionsCheckerTest extends AbstractJUnit4BaseTest {

	private final RequestClient mRequestClient = new RequestClient() {
		@Override public boolean persistent() { return false; }
		@Override public boolean realTimeFlag() { return false; }
	};

	private final FakeTracker mTracker = new FakeTracker();

	private final FoundEditionsChecker mChecker = new FoundEditionsChecker(mTracker);

	/** The editions which the callback of the subscriptions has received. */
	private final List<Long> mReceived = new ArrayList<>();

	private final USKRetrieverCallback mCallback = new USKRetrieverCallback() {
		@Override public void onFound(USK origUSK, long edition, FetchResult data) {
			mReceived.add(edition);
		}

		@Override public short getPollingPriorityNormal() {
			return DOWNLOAD_PRIORITY_POLLING;
		}

		@Override public short getPollingPriorityProgress() {
			return DOWNLOAD_PRIORITY_PROGRESS;
		}
	};

	private static final class FakeTracker implements USKTracker {
		final Map<USK, Long> mFound = new HashMap<>();
		final List<String> mDownloads = new ArrayList<>();
		USK mFailing = null;

		@Override public long getLatestFoundEdition(USK usk) {
			if(usk.equals(mFailing))
				throw new RuntimeException("Test");
			Long found = mFound.get(usk);
			return found != null ? found : -1;
		}

		@Override public void download(USKRetriever retriever, USK usk, long edition) {
			assertSame(usk, retriever.getOriginalUSK());
			mDownloads.add(usk.siteName + "@" + edition);
		}
	}

	private USK usk(String name, long edition) throws Exception {
		return USK.create(getRandomRequestURI().setKeyType("USK").setDocName(name)
			.setSuggestedEdition(edition));
	}

	private Subscription subscribe(USK usk) {
		Subscription s = new Subscription(usk, mCallback);
		mChecker.add(retriever(usk, s), s);
		return s;
	}

	private USKRetriever retriever(USK usk, Subscription s) {
		return new USKRetriever(null, DOWNLOAD_PRIORITY_POLLING, mRequestClient, s, usk);
	}

	private void assertDownloads(String... expected) {
		assertEquals(asList(expected), mTracker.mDownloads);
	}

	@Test public void testMissingEditionIsDownloadedOnce() throws Exception {
		USK usk = usk("a", 5);
		subscribe(usk);
		mChecker.run();
		mChecker.run();
		assertDownloads();
		
		mTracker.mFound.put(usk, 7L);
		mChecker.run();
		assertDownloads(); // fred gets the time to deliver it.
		mChecker.run();
		assertDownloads("a@7");
		mChecker.run();
		mChecker.run();
		assertDownloads("a@7");
		
		mTracker.mFound.put(usk, 8L);
		mChecker.run();
		mChecker.run();
		assertDownloads("a@7", "a@8");
	}

	/** fred doesn't tell a new subscription about the requested edition if it knows it already. */
	@Test public void testRequestedEditionIsKnownAlready() throws Exception {
		for(long edition : new long[] { 0, 5 }) {
			USK usk = usk("a", edition);
			mTracker.mFound.put(usk, edition);
			subscribe(usk);
			mTracker.mDownloads.clear();
			mChecker.run();
			mChecker.run();
			mChecker.run();
			assertDownloads("a@" + edition);
		}
	}

	@Test public void testOlderEditionIsNotDownloaded() throws Exception {
		USK usk = usk("a", 5);
		subscribe(usk);
		mTracker.mFound.put(usk, 4L);
		mChecker.run();
		mChecker.run();
		assertDownloads();
	}

	@Test public void testDeliveredEditionIsNotDownloaded() throws Exception {
		USK usk = usk("a", 5);
		Subscription s = subscribe(usk);
		mTracker.mFound.put(usk, 6L);
		mChecker.run();
		s.onFound(usk, 6, null);
		assertEquals(asList(6L), mReceived);
		mChecker.run();
		mChecker.run();
		assertDownloads();
		
		// An older one afterwards doesn't cause the newer one to be downloaded again.
		s.onFound(usk, 5, null);
		assertEquals(asList(6L, 5L), mReceived);
		mChecker.run();
		mChecker.run();
		assertDownloads();
	}

	/** Each new edition gives fred the time to deliver it. */
	@Test public void testEditionChangesBetweenChecks() throws Exception {
		USK usk = usk("a", 5);
		subscribe(usk);
		for(long edition = 5; edition < 9; ++edition) {
			mTracker.mFound.put(usk, edition);
			mChecker.run();
			assertDownloads();
		}
		mChecker.run();
		assertDownloads("a@8");
	}

	@Test public void testRemovedSubscriptionIsNotChecked() throws Exception {
		USK usk = usk("a", 5);
		Subscription s = new Subscription(usk, mCallback);
		USKRetriever r = retriever(usk, s);
		mChecker.add(r, s);
		mTracker.mFound.put(usk, 5L);
		mChecker.run();
		mChecker.remove(r);
		mChecker.run();
		mChecker.run();
		assertDownloads();
	}

	@Test public void testFailureDoesNotPreventOthers() throws Exception {
		USK failing = usk("failing", 5);
		mTracker.mFailing = failing;
		mTracker.mFound.put(failing, 5L);
		subscribe(failing);
		for(String name : new String[] { "a", "b" }) {
			USK usk = usk(name, 5);
			mTracker.mFound.put(usk, 5L);
			subscribe(usk);
		}
		mChecker.run();
		mChecker.run();
		mTracker.mDownloads.sort(null);
		assertDownloads("a@5", "b@5");
		
		mTracker.mFailing = null;
		mChecker.run();
		mChecker.run();
		mTracker.mDownloads.sort(null);
		assertDownloads("a@5", "b@5", "failing@5");
	}

	@Test public void testPrioritiesArePassedOn() throws Exception {
		Subscription s = new Subscription(usk("a", 5), mCallback);
		assertEquals(DOWNLOAD_PRIORITY_POLLING, s.getPollingPriorityNormal());
		assertEquals(DOWNLOAD_PRIORITY_PROGRESS, s.getPollingPriorityProgress());
	}

	/** {@link AbstractJUnit4BaseTest} wants to check the database of a WoT. There is none. */
	@Override protected WebOfTrust getWebOfTrust() {
		return null;
	}
}
