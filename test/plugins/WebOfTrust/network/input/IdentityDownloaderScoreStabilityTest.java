/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.network.input;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static plugins.WebOfTrust.network.input.IdentityDownloaderFast.DOWNLOAD_PRIORITY_POLLING;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.MalformedURLException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.junit.Test;

import freenet.client.ClientMetadata;
import freenet.client.FetchContext;
import freenet.client.FetchException;
import freenet.client.FetchException.FetchExceptionMode;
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
import plugins.WebOfTrust.Identity.IdentityID;
import plugins.WebOfTrust.IdentityFileQueue;
import plugins.WebOfTrust.IdentityFileQueue.IdentityFileStreamWrapper;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.Score;
import plugins.WebOfTrust.Trust;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.exceptions.NotInTrustTreeException;
import plugins.WebOfTrust.exceptions.UnknownIdentityException;
import plugins.WebOfTrust.network.input.IdentityDownloaderFast.USKSubscriber;
import plugins.WebOfTrust.network.input.IdentityDownloaderSlowTest.FakeGetter;
import plugins.WebOfTrust.tnr.IdentityXml;

/**
 * Mantis 7047 / GitHub issue #9: Stability of the Score computation with the
 * {@link IdentityDownloaderFast} and {@link IdentityDownloaderSlow}.
 *
 * The new downloaders only subscribe to the USKs of the Identitys of rank <= 1, all others are
 * only downloaded by the {@link EditionHint}s in the trust lists of the downloaded ones. So an
 * unfortunate order of downloads might hide important trust values from the Score computation.
 * This test checks that it does not: Whatever order the network delivers the editions in, once
 * the network has converged, the Scores must be the same as:
 * - a full recomputation of the Scores of the same database
 *   ({@link WebOfTrust#verifyAndCorrectStoredScores()}; besides each import checks this by an
 *   assert() of {@link WebOfTrust#finishTrustListImport()}),
 * - and the Scores of a reference database which imported the latest edition of every Identity
 *   which is eligible for download in a fixpoint loop, which is what the legacy
 *   {@link plugins.WebOfTrust.IdentityFetcher} of build0021 converges to, as it subscribes to the
 *   USKs of all eligible Identitys. The same holds for the given Trusts of the Identitys which
 *   can vote, i.e. which have a capacity > 0: Those are what the Scores are computed from.
 *
 * Unlike {@link IdentityDownloaderMultiNodeTest}, which tests the same with a few real Freenet
 * nodes, this test simulates the network to be fast and deterministic (reproducible with
 * -Ptest.seed=N) and to try many random orders of events:
 * - Remote Identitys R0, R1, ... publish editions with random trust lists. The edition hints of a
 *   trust list are the latest edition of the trustee, a random older one, or a bogus edition
 *   which does not exist.
 * - The USK subscriptions of the IdentityDownloaderFast are simulated by a fake
 *   {@link USKSubscriber} which delivers the latest or a random newer edition at random times.
 * - The downloads of the IdentityDownloaderSlow are simulated by a fake
 *   {@link HighLevelSimpleClient}. They complete at random times, with DataNotFound if the
 *   edition does not exist, and sometimes with a temporary failure.
 * - The download schedulers of both downloaders, the processing of the finished downloads of the
 *   IdentityDownloaderSlow and the import of the IdentityFileQueue run at random times.
 * - The OwnIdentity changes its own Trusts at random times, e.g. distrusts an Identity.
 * Then the network converges: Every remote Identity publishes a new edition with the hints of
 * the latest editions of its trustees, as many times as there are remote Identitys so the hints
 * propagate along every trust path, and all downloads complete.
 * In reality an Identity re-inserts its trust list every few days at most, also if only its
 * hints changed, see {@link plugins.WebOfTrust.IdentityInserter}. */
public final class IdentityDownloaderScoreStabilityTest extends AbstractJUnit4BaseTest {

	private static final Charset UTF8 = Charset.forName("UTF-8");

	/** Trust values which hit the boundaries of the Score computation. Random values are added. */
	private static final int[] INTERESTING_VALUES = { -100, -50, -1, 0, 1, 2, 4, 50, 100 };

	/** The WoT which downloads by the IdentityDownloaders. */
	private WebOfTrust mWoT;

	private IdentityDownloaderFast mFast;

	private IdentityDownloaderSlow mSlow;

	private OwnIdentity mOwn;

	private FreenetURI mOwnInsertURI;

	/** Label of each Identity by ID, for the dumps. */
	private final Map<String, String> mLabels = new HashMap<String, String>();

	/** The remote Identitys of the simulated network. */
	private final List<Remote> mRemotes = new ArrayList<Remote>();

	/** Remote by {@link Remote#mID} */
	private final Map<String, Remote> mRemotesByID = new HashMap<String, Remote>();

	/** The downloads of the IdentityDownloaderSlow at the fake network, see {@link #fakeClient()}.
	 *  Completed or cancelled ones are removed by {@link #pendingSlowDownloads()}. */
	private final List<FakeGetter> mSlowDownloads = new ArrayList<FakeGetter>();

	private final FakeUSKSubscriber mSubscriber = new FakeUSKSubscriber();

	/** Statistics of the events, for the output of the test. */
	private final TreeMap<String, Integer> mEventCounts = new TreeMap<String, Integer>();


	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	/** An Identity of the simulated network which publishes editions of its trust list. */
	private final class Remote {
		final String mLabel;

		final String mRequestURI;

		final String mID;

		/** The XML of each published edition. */
		final List<String> mEditions = new ArrayList<String>();

		/** The current trust list, key = index of the trustee in {@link #mRemotes}. */
		final TreeMap<Integer, Integer> mTrusts = new TreeMap<Integer, Integer>();

		Remote(int index) throws MalformedURLException {
			mLabel = "R" + index;
			mRequestURI = IdentityXml.uriWithEdition(getRandomRequestURI().toString(), 0);
			mID = IdentityID.constructAndValidateFromURI(new FreenetURI(mRequestURI)).toString();
		}

		long latestEdition() {
			return mEditions.size() - 1;
		}

		/**
		 * Publishes a new edition with the current {@link #mTrusts}.
		 * @param upToDateHints If true, the hints are the latest edition of each trustee, else they
		 *     are random: The latest, an older one, or a bogus one which doesn't exist. */
		void publish(boolean upToDateHints) {
			IdentityXml xml = new IdentityXml(mLabel, true);
			for(Map.Entry<Integer, Integer> t : mTrusts.entrySet()) {
				Remote trustee = mRemotes.get(t.getKey());
				long latest = trustee.latestEdition();
				long hint;
				if(upToDateHints || mRandom.nextInt(3) == 0)
					hint = latest;
				else if(mRandom.nextInt(4) == 0)
					hint = latest + 1 + mRandom.nextInt(2); // Bogus
				else
					hint = latest < 0 ? -1 : mRandom.nextInt((int)latest + 1);
				// Old WoT versions publish edition 0 for trustees which they never downloaded.
				xml.trust(trustee.mRequestURI, Math.max(hint, upToDateHints ? 0 : -1),
					t.getValue(), "");
			}
			mEditions.add(xml.toXml());
		}
	}

	// Simulated network ///////////////////////////////////////////////////////////////////////

	/** Fake of fred's USKManager: Records the USK subscriptions of the IdentityDownloaderFast,
	 *  {@link #deliver(boolean)} delivers editions to them. */
	private final class FakeUSKSubscriber implements USKSubscriber {
		private final RequestClient mRequestClient = new RequestClient() {
			@Override public boolean persistent() { return false; }
			@Override public boolean realTimeFlag() { return false; }
		};

		/** Key = ID of the Identity. */
		final Map<String, USKRetriever> mRunning = new HashMap<String, USKRetriever>();

		/** The last delivered edition of each subscription. Key = ID of the Identity. */
		final Map<String, Long> mDelivered = new HashMap<String, Long>();

		@Override public USKRetriever subscribe(USK usk, USKRetrieverCallback callback) {
			String id = IdentityID.constructAndValidateFromURI(usk.getURI()).toString();
			assertTrue("Subscribed twice: " + usk, !mRunning.containsKey(id));
			USKRetriever r = new USKRetriever(
				null, DOWNLOAD_PRIORITY_POLLING, mRequestClient, callback, usk);
			mRunning.put(id, r);
			mDelivered.put(id, usk.suggestedEdition - 1);
			return r;
		}

		@Override public void unsubscribe(USKRetriever retriever) {
			String id = IdentityID.constructAndValidateFromURI(
				retriever.getOriginalUSK().getURI()).toString();
			assertTrue(mRunning.remove(id) == retriever);
			mDelivered.remove(id);
			retriever.cancel(null);
		}

		/**
		 * Delivers a new edition to a random subscription, or to all if all is true, like fred's
		 * USKManager: The latest edition or, if not all, sometimes a random newer one than the last
		 * delivered, as fred may notice intermediate editions.
		 * Calls {@link IdentityDownloaderFast#onFound(USK, long, FetchResult)} on this thread,
		 * which doesn't hold any locks of WoT, like fred does.
		 * @return The number of delivered editions. */
		int deliver(boolean all) {
			ArrayList<String> ids = new ArrayList<String>(mRunning.keySet());
			Collections.sort(ids);
			Collections.shuffle(ids, mRandom);
			int delivered = 0;
			for(String id : ids) {
				Remote r = mRemotesByID.get(id);
				if(r == null) // An OwnIdentity, the simulated network doesn't publish it.
					continue;
				long last = mDelivered.get(id);
				long latest = r.latestEdition();
				if(latest <= last)
					continue;
				long edition = (all || mRandom.nextInt(3) != 0)
					? latest : last + 1 + mRandom.nextInt((int)(latest - last));
				mDelivered.put(id, edition);
				USKRetriever retriever = mRunning.get(id);
				mFast.onFound(retriever.getOriginalUSK(), edition,
					fetchResult(r.mEditions.get((int)edition)));
				++delivered;
				if(!all)
					break;
			}
			return delivered;
		}
	}

	private static FetchResult fetchResult(String xml) {
		return new FetchResult(new ClientMetadata(), new ArrayBucket(xml.getBytes(UTF8)));
	}

	/** Fake of fred's HighLevelSimpleClient for the IdentityDownloaderSlow: Records the downloads
	 *  in {@link #mSlowDownloads}, {@link #completeSlowDownload(FakeGetter, boolean)} completes
	 *  them. */
	private HighLevelSimpleClient fakeClient() {
		InvocationHandler h = new InvocationHandler() {
			@Override public Object invoke(Object proxy, Method m, Object[] args)
					throws Throwable {

				if(m.getName().equals("getFetchContext") && args == null)
					return new FetchContext(1024 * 1024, 1024 * 1024, 1024, 1, 0, 0, false, 0, 0,
						0, false, false, false, false, 0, 0, null, null, false, false, null, null,
						null);

				if(m.getName().equals("fetch") && args.length == 5) {
					FakeGetter g = new FakeGetter((ClientGetCallback)args[2],
						(FreenetURI)args[0], (FetchContext)args[3], (Short)args[4]);
					mSlowDownloads.add(g);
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

	/** The downloads of the IdentityDownloaderSlow which have neither been completed nor
	 *  cancelled. */
	private List<FakeGetter> pendingSlowDownloads() {
		ArrayList<FakeGetter> result = new ArrayList<FakeGetter>();
		for(FakeGetter g : mSlowDownloads) {
			if(!g.mCancelled && !g.mFinished)
				result.add(g);
		}
		mSlowDownloads.retainAll(result);
		return result;
	}

	/**
	 * Completes the given download of the IdentityDownloaderSlow like fred does, on this thread,
	 * which doesn't hold any locks of WoT: Succeeds if the edition exists, fails with DataNotFound
	 * otherwise, and with a temporary failure if allowFailure is true and the random generator
	 * says so. */
	private void completeSlowDownload(FakeGetter g, boolean allowFailure) {
		mSlowDownloads.remove(g);
		g.mFinished = true;
		FreenetURI uri = g.getURI();
		String id = IdentityID.constructAndValidateFromURI(uri).toString();
		Remote r = mRemotesByID.get(id);
		long edition = uri.getEdition();
		if(r == null) {
			// The IdentityDownloaderSlow stores a hint about each new OwnIdentity. The simulated
			// network doesn't insert it.
			assertEquals("Download of an Identity which the network doesn't know: " + uri,
				mOwn.getID(), id);
			count("Slow download of OwnIdentity: DataNotFound");
			mSlow.onFailure(new FetchException(FetchExceptionMode.DATA_NOT_FOUND), g);
		} else if(allowFailure && mRandom.nextInt(10) == 0) {
			count("Slow download failed temporarily");
			mSlow.onFailure(new FetchException(FetchExceptionMode.ROUTE_NOT_FOUND), g);
		} else if(edition > r.latestEdition()) {
			count("Slow download: DataNotFound");
			mSlow.onFailure(new FetchException(FetchExceptionMode.DATA_NOT_FOUND), g);
		} else {
			count("Slow download succeeded");
			mSlow.onSuccess(fetchResult(r.mEditions.get((int)edition)), g);
		}
	}

	/** Imports the files of the IdentityFileQueue like the IdentityFileProcessor does.
	 *  @return The number of imported files. */
	private int processOutputQueue() throws IOException {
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

	private void count(String event) {
		Integer c = mEventCounts.get(event);
		mEventCounts.put(event, c == null ? 1 : c + 1);
	}

	private int randomTrustValue() {
		return mRandom.nextBoolean()
			? INTERESTING_VALUES[mRandom.nextInt(INTERESTING_VALUES.length)]
			: mRandom.nextInt(201) - 100;
	}

	// Setup ///////////////////////////////////////////////////////////////////////////////////

	private static void setField(Object o, String name, Object value) throws Exception {
		Field f = o.getClass().getDeclaredField(name);
		f.setAccessible(true);
		f.set(o, value);
	}

	private static Object getField(Object o, String name) throws Exception {
		Field f = o.getClass().getDeclaredField(name);
		f.setAccessible(true);
		return f.get(o);
	}

	/**
	 * Creates the WoT which downloads, with the fake network, and the remote Identitys, which
	 * publish edition 0 of their random trust lists. The OwnIdentity trusts ownTrustees of them.
	 */
	private void setUp(int remoteCount, int ownTrustees) throws Exception {
		mWoT = constructEmptyWebOfTrust();
		IdentityDownloaderController controller = mWoT.getIdentityDownloaderController();
		mFast = controller.getIdentityDownloaderFast();
		mSlow = controller.getIdentityDownloaderSlow();
		mFast.setUSKSubscriber(mSubscriber);
		setField(mSlow, "mHighLevelSimpleClient", fakeClient());
		if(mSlow.getRequestClient() == null)
			setField(mSlow, "mRequestClient", fakeRequestClient());

		mOwnInsertURI = getRandomInsertURI();
		mOwn = mWoT.createOwnIdentity(mOwnInsertURI, "O", true, null);
		mLabels.put(mOwn.getID(), "O");

		for(int i = 0; i < remoteCount; ++i) {
			Remote r = new Remote(i);
			mRemotes.add(r);
			mRemotesByID.put(r.mID, r);
			mLabels.put(r.mID, r.mLabel);
		}
		// Each remote trusts 1 to 4 others. The graph has cycles.
		for(int i = 0; i < remoteCount; ++i) {
			int trustees = 1 + mRandom.nextInt(4);
			for(int t = 0; t < trustees; ++t) {
				int trustee = mRandom.nextInt(remoteCount);
				if(trustee != i)
					mRemotes.get(i).mTrusts.put(trustee, randomTrustValue());
			}
		}
		for(Remote r : shuffledRemotes())
			r.publish(false);

		// The OwnIdentity trusts a few remotes positively, so they are rank 1 and downloaded
		// by the IdentityDownloaderFast. All others can only be downloaded by hints.
		for(int i = 0; i < ownTrustees; ++i) {
			Remote r = mRemotes.get(i);
			mWoT.addIdentity(r.mRequestURI);
			mWoT.setTrust(mOwn.getID(), r.mID, (byte)(50 + mRandom.nextInt(51)), "");
		}
	}

	private List<Remote> shuffledRemotes() {
		ArrayList<Remote> result = new ArrayList<Remote>(mRemotes);
		Collections.shuffle(result, mRandom);
		return result;
	}

	// Test ////////////////////////////////////////////////////////////////////////////////////

	/** One OwnIdentity trustee, so almost everything is downloaded by the
	 *  IdentityDownloaderSlow. */
	@Test public void testSlowDownloaderOnly() throws Exception {
		runScenario(12, 1, 400);
	}

	/** Several OwnIdentity trustees, so the IdentityDownloaderFast and the IdentityDownloaderSlow
	 *  both download many of the identities. */
	@Test public void testFastAndSlowDownloader() throws Exception {
		runScenario(12, 4, 400);
	}

	/** A larger network with fewer events per Identity. */
	@Test public void testLargerNetwork() throws Exception {
		runScenario(25, 2, 600);
	}

	private void runScenario(int remoteCount, int ownTrustees, int eventCount) throws Exception {
		setUp(remoteCount, ownTrustees);

		for(int e = 0; e < eventCount; ++e)
			doRandomEvent();

		converge();

		System.out.println("IdentityDownloaderScoreStabilityTest: Events: " + mEventCounts);
		IdentityDownloaderSlow.IdentityDownloaderSlowStatistics s
			= mSlow.new IdentityDownloaderSlowStatistics();
		System.out.println("IdentityDownloaderScoreStabilityTest: IdentityDownloaderSlow: "
			+ "succeeded " + s.mSucceededDownloads + ", data not found "
			+ s.mDataNotFoundDownloads + ", failed temporarily " + s.mFailedTemporarilyDownloads
			+ ", skipped " + s.mSkippedDownloads + ", still queued " + s.mQueuedDownloads);
		assertTrue("The IdentityDownloaderSlow must have downloaded something",
			s.mSucceededDownloads > 0);

		assertTrue("Stored Scores must equal a full recomputation",
			mWoT.verifyAndCorrectStoredScores());
		assertEqualsReferenceDatabase();
	}

	private void doRandomEvent() throws Exception {
		int event = mRandom.nextInt(100);
		if(event < 15) {
			Remote r = mRemotes.get(mRandom.nextInt(mRemotes.size()));
			// Change, add or remove a trust
			int trustee = mRandom.nextInt(mRemotes.size());
			if(trustee != mRemotes.indexOf(r)) {
				if(r.mTrusts.containsKey(trustee) && mRandom.nextInt(3) == 0)
					r.mTrusts.remove(trustee);
				else
					r.mTrusts.put(trustee, randomTrustValue());
			}
			r.publish(false);
			count("Remote published");
		} else if(event < 30) {
			if(mSubscriber.deliver(false) > 0)
				count("Fast download delivered");
		} else if(event < 50) {
			List<FakeGetter> pending = pendingSlowDownloads();
			if(!pending.isEmpty())
				completeSlowDownload(pending.get(mRandom.nextInt(pending.size())), true);
		} else if(event < 58) {
			mFast.getDownloadScheduler().run();
		} else if(event < 66) {
			mSlow.run();
		} else if(event < 76) {
			mSlow.processFinishedDownloads();
		} else if(event < 92) {
			count("Imported files", processOutputQueue());
		} else {
			// The OwnIdentity changes or removes a trust, e.g. distrusts an Identity, which
			// changes which Identitys are eligible for download and which may give hints.
			Remote r = mRemotes.get(mRandom.nextInt(mRemotes.size()));
			Identity i = getIdentityOrNull(mWoT, r.mID);
			if(i == null) {
				mWoT.addIdentity(r.mRequestURI);
				i = mWoT.getIdentityByID(r.mID);
			}
			boolean trusted;
			try {
				mWoT.getTrust(mOwn, i);
				trusted = true;
			} catch(Exception e) {
				trusted = false;
			}
			if(trusted && mRandom.nextInt(3) == 0) {
				mWoT.removeTrust(mOwn.getID(), r.mID);
				count("Own trust removed");
			} else {
				mWoT.setTrust(mOwn.getID(), r.mID, (byte)randomTrustValue(), "");
				count("Own trust set");
			}
		}
	}

	private void count(String event, int amount) {
		for(int i = 0; i < amount; ++i)
			count(event);
	}

	/**
	 * Lets the simulated network converge: Each remote Identity publishes a new edition with the
	 * hints of the latest editions of its trustees, as many times as there are remotes, which is
	 * the longest possible trust path, and all downloads and imports are completed. */
	private void converge() throws Exception {
		for(int round = 0; round < mRemotes.size(); ++round) {
			for(Remote r : shuffledRemotes())
				r.publish(true);
			downloadEverything();
		}
	}

	/** Completes all downloads until nothing is left to download. */
	private void downloadEverything() throws Exception {
		for(int iteration = 0; ; ++iteration) {
			assertTrue("Downloads must finish", iteration < 1000);

			// Pretend that TEMPORARY_FAILURE_RETRY_DELAY_MS has passed.
			synchronized(mWoT) {
			synchronized(mWoT.getIdentityDownloaderController()) {
				((Map<?, ?>)getField(mSlow, "mTemporarilyFailedDownloads")).clear();
			}}

			mFast.getDownloadScheduler().run();
			int work = mSubscriber.deliver(true);
			mSlow.run();
			List<FakeGetter> pending = pendingSlowDownloads();
			Collections.shuffle(pending, mRandom);
			for(FakeGetter g : pending)
				completeSlowDownload(g, false);
			work += pending.size();
			mSlow.processFinishedDownloads();
			work += processOutputQueue();
			if(work == 0)
				return;
		}
	}

	// Reference database //////////////////////////////////////////////////////////////////////

	private static Identity getIdentityOrNull(WebOfTrust wot, String id) {
		try {
			return wot.getIdentityByID(id);
		} catch(UnknownIdentityException e) {
			return null;
		}
	}

	/**
	 * Builds the reference database as described at the class-level JavaDoc and compares its
	 * Scores, and the Trusts given by the Identitys which can vote, with those of {@link #mWoT}.
	 */
	private void assertEqualsReferenceDatabase() throws Exception {
		WebOfTrust reference = constructEmptyWebOfTrust();
		try {
			reference.createOwnIdentity(mOwnInsertURI, "O", true, null);
			synchronized(mWoT) {
				for(Trust t : mWoT.getGivenTrusts(mOwn)) {
					reference.addIdentity(t.getTrustee().getRequestURI().toString());
					reference.setTrust(mOwn.getID(), t.getTrustee().getID(), t.getValue(), "");
				}
			}

			int imports = 0;
			boolean progress;
			do {
				progress = false;
				for(Remote r : shuffledRemotes()) {
					Identity i = getIdentityOrNull(reference, r.mID);
					if(i == null || !reference.shouldFetchIdentity(i))
						continue;
					long latest = r.latestEdition();
					// Also imports the same edition again after Identity.markForRefetch(), which
					// the Score computation calls if the trust list of an Identity was not
					// imported because it couldn't vote, and now it can.
					if(latest < 0 || i.getNextEditionToFetch() > latest)
						continue;
					reference.getXMLTransformer().importIdentity(
						new FreenetURI(IdentityXml.uriWithEdition(r.mRequestURI, latest)),
						new ByteArrayInputStream(r.mEditions.get((int)latest).getBytes(UTF8)));
					++imports;
					progress = true;
				}
			} while(progress);
			System.out.println("IdentityDownloaderScoreStabilityTest: Reference database: "
				+ imports + " imports");

			String expectedScores = dumpScores(reference);
			String expectedTrusts = dumpTrustsOfVoters(reference);
			System.out.println("IdentityDownloaderScoreStabilityTest: Scores:\n" + expectedScores);
			assertEquals("Scores must not depend on the order of download",
				expectedScores, dumpScores(mWoT));
			assertEquals("The trust lists of all Identitys which can vote must be downloaded",
				expectedTrusts, dumpTrustsOfVoters(mWoT));
		} finally {
			reference.terminate();
		}
	}

	private String label(Identity i) {
		String label = mLabels.get(i.getID());
		return label != null ? label : ("unknown " + i.getID());
	}

	private String dumpScores(WebOfTrust wot) {
		ArrayList<String> lines = new ArrayList<String>();
		synchronized(wot) {
			for(Score s : wot.getAllScores()) {
				lines.add(label(s.getTruster()) + " -> " + label(s.getTrustee()) + ": value "
					+ s.getScore() + ", rank " + s.getRank() + ", capacity " + s.getCapacity());
			}
		}
		return join(lines);
	}

	/** The Trusts given by the Identitys with a capacity > 0, i.e. those which the Scores are
	 *  computed from. */
	private String dumpTrustsOfVoters(WebOfTrust wot) {
		ArrayList<String> lines = new ArrayList<String>();
		synchronized(wot) {
			for(Trust t : wot.getAllTrusts()) {
				int capacity;
				try {
					capacity = wot.getBestCapacity(t.getTruster());
				} catch(NotInTrustTreeException e) {
					capacity = 0;
				}
				if(capacity > 0) {
					lines.add(label(t.getTruster()) + " -> " + label(t.getTrustee()) + ": "
						+ t.getValue());
				}
			}
		}
		return join(lines);
	}

	private static String join(List<String> lines) {
		Collections.sort(lines);
		StringBuilder sb = new StringBuilder();
		for(String line : lines)
			sb.append(line).append('\n');
		return sb.toString();
	}
}
