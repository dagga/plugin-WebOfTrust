/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.network.input;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.MalformedURLException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import freenet.client.ClientMetadata;
import freenet.client.FetchContext;
import freenet.client.FetchException;
import freenet.client.FetchException.FetchExceptionMode;
import freenet.client.FetchResult;
import freenet.client.HighLevelSimpleClient;
import freenet.client.async.ClientContext;
import freenet.client.async.ClientGetCallback;
import freenet.client.async.ClientGetter;
import freenet.keys.FreenetURI;
import freenet.node.RequestClient;
import freenet.support.Logger;
import freenet.support.Logger.LogLevel;
import freenet.support.LoggerHook;
import freenet.support.io.ArrayBucket;
import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.IdentityFileQueue;
import plugins.WebOfTrust.IdentityFileQueue.IdentityFileStreamWrapper;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.Persistent;
import plugins.WebOfTrust.Trust;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.tnr.IdentityXml;
import plugins.WebOfTrust.tnr.Keys;
import plugins.WebOfTrust.ui.web.StatisticsPage.StatisticsPlotType;
import plugins.WebOfTrust.util.Pair;
import plugins.WebOfTrust.util.RingBuffer;
import plugins.WebOfTrust.util.jobs.DelayedBackgroundJob;

/**
 * Single-node tests of {@link IdentityDownloaderSlow}, without a Freenet node:
 * - The network is replaced by a fake {@link HighLevelSimpleClient} which records the requested
 *   downloads. Each download is a {@link FakeGetter} which the test completes by calling
 *   {@link IdentityDownloaderSlow#onSuccess(FetchResult, ClientGetter)} or
 *   {@link IdentityDownloaderSlow#onFailure(FetchException, ClientGetter)} on its own.
 * - The download scheduler thread is not executed on its own, the test calls
 *   {@link IdentityDownloaderSlow#run()} by hand. Its scheduling requests are recorded by
 *   {@link RecordingJob}.
 * - Edition hints come from trust lists imported with {@link IdentityXml}, as the
 *   IdentityFileProcessor would do after a download.
 *
 * The identities: OwnIdentity O trusts A and A2 (rank 1). A and A2 give hints for B, C, D
 * (rank 2, capacity 16, so they can give hints as well). */
public final class IdentityDownloaderSlowTest extends AbstractJUnit4BaseTest {

	private static final Charset UTF8 = Charset.forName("UTF-8");

	static final String URI_A = Keys.REQUEST_S;
	static final String URI_A2 = Keys.REQUEST_M1;
	static final String URI_B = Keys.REQUEST_C;
	static final String URI_C = Keys.REQUEST_M2;
	static final String URI_D = Keys.REQUEST_M3;

	private WebOfTrust mWoT;

	private IdentityDownloaderController mController;

	private IdentityDownloaderSlow mSlow;

	private OwnIdentity mO;

	private Identity mA;

	private Identity mA2;

	/** The downloads started by {@link #mSlow} at the fake network, in order. */
	private final List<FakeGetter> mFetches = new ArrayList<FakeGetter>();

	private RecordingJob mJob;

	/** Messages logged at {@link LogLevel#ERROR}, with the stack trace of their Throwable. */
	private final List<String> mErrors = Collections.synchronizedList(new ArrayList<String>());

	private final LoggerHook mErrorHook = new LoggerHook(LogLevel.ERROR) {
		@Override public void log(Object o, Class<?> source, String message, Throwable e,
				LogLevel priority) {
			if(priority != LogLevel.ERROR)
				return;
			java.io.StringWriter w = new java.io.StringWriter();
			if(e != null)
				e.printStackTrace(new java.io.PrintWriter(w));
			mErrors.add(message + "\n" + w);
			System.out.println("ERROR logged: " + message + "\n" + w);
		}
	};


	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	@Before public void setUp() throws Exception {
		Logger.globalAddHook(mErrorHook);
		
		mWoT = constructEmptyWebOfTrust();
		mController = mWoT.getIdentityDownloaderController();
		mSlow = mController.getIdentityDownloaderSlow();
		assertNotNull(mSlow);

		setField(mSlow, "mHighLevelSimpleClient", fakeClient());
		// WebOfTrust only creates its RequestClient when connected to a node, but fred's
		// ClientGetter requires one.
		if(mSlow.getRequestClient() == null)
			setField(mSlow, "mRequestClient", fakeRequestClient());
		mJob = new RecordingJob((DelayedBackgroundJob)getField(mSlow, "mDownloadSchedulerThread"));
		setField(mSlow, "mDownloadSchedulerThread", mJob);

		mO = mWoT.createOwnIdentity(new FreenetURI(Keys.INSERT_O), "O", true, null);
		mA = mWoT.addIdentity(URI_A);
		mA2 = mWoT.addIdentity(URI_A2);
		mWoT.setTrust(mO.getID(), mA.getID(), (byte)100, "");
		mWoT.setTrust(mO.getID(), mA2.getID(), (byte)100, "");
	}

	@After public void uninstallErrorHook() {
		Logger.globalRemoveHook(mErrorHook);
	}

	// Test infrastructure ////////////////////////////////////////////////////////////////////////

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

	private HighLevelSimpleClient fakeClient() {
		InvocationHandler h = new InvocationHandler() {
			@Override public Object invoke(Object proxy, Method m, Object[] args)
					throws Throwable {

				if(m.getName().equals("getFetchContext") && args == null)
					return newFetchContext();

				if(m.getName().equals("fetch") && args.length == 5) {
					FakeGetter g = new FakeGetter((ClientGetCallback)args[2],
						(FreenetURI)args[0], (FetchContext)args[3], (Short)args[4]);
					mFetches.add(g);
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

	private static FetchContext newFetchContext() {
		return new FetchContext(1024 * 1024, 1024 * 1024, 1024, 1, 0, 0, false, 0, 0, 0, false,
			false, false, false, 0, 0, null, null, false, false, null, null, null);
	}

	/** A download at the fake network. Cancelling it calls onFailure() on the same thread like
	 *  fred does, unless it was finished or cancelled already: Then fred's ClientGetter does
	 *  nothing. */
	static final class FakeGetter extends ClientGetter {
		private final ClientGetCallback mCallback;

		boolean mCancelled = false;

		/** Must be set by the test when it calls onSuccess() / onFailure() of the callback. */
		boolean mFinished = false;

		FakeGetter(ClientGetCallback cb, FreenetURI uri, FetchContext ctx, short prio) {
			super(cb, uri, ctx, prio);
			mCallback = cb;
		}

		@Override public void cancel(ClientContext context) {
			if(mFinished || mCancelled)
				return;
			mCancelled = true;
			mCallback.onFailure(new FetchException(FetchExceptionMode.CANCELLED), this);
		}
	}

	/** Wraps the real job of the IdentityDownloaderSlow to record the delays it is triggered
	 *  with, without executing anything. */
	static final class RecordingJob implements DelayedBackgroundJob {
		private final DelayedBackgroundJob mReal;

		final List<Long> mDelays = Collections.synchronizedList(new ArrayList<Long>());

		RecordingJob(DelayedBackgroundJob real) {
			mReal = real;
		}

		@Override public void triggerExecution(long delayMillis) {
			mDelays.add(delayMillis);
		}

		@Override public void triggerExecution() {
			mDelays.add(-1L);
		}

		@Override public void terminate() {
			mReal.terminate();
		}

		@Override public boolean isTerminated() {
			return mReal.isTerminated();
		}

		@Override public void waitForTermination(long timeoutMillis)
				throws InterruptedException {
			mReal.waitForTermination(timeoutMillis);
		}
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

	private String nameOf(Identity i) {
		String id = i.getID();
		if(id.equals(mO.getID())) return "O";
		String[] names = { "A", "A2", "B", "C", "D" };
		String[] uris = { URI_A, URI_A2, URI_B, URI_C, URI_D };
		for(int n = 0; n < names.length; ++n) {
			try {
				if(id.equals(Identity.IdentityID.constructAndValidateFromURI(
						new FreenetURI(uris[n])).toString()))
					return names[n];
			} catch(MalformedURLException e) {
				throw new RuntimeException(e);
			}
		}
		return id;
	}

	private String nameOf(FreenetURI uri) {
		try {
			return nameOf(mWoT.getIdentityByURI(uri)) + "@" + uri.getEdition();
		} catch(Exception e) {
			throw new RuntimeException(e);
		}
	}

	/** @return The download queue as sorted list of "source->target@edition". */
	private List<String> queue() {
		ArrayList<String> result = new ArrayList<String>();
		synchronized(mWoT) {
		synchronized(mController) {
			for(EditionHint h : mSlow.getQueue()) {
				// Hints about OwnIdentitys are checked by testOwnIdentityHint()
				if(h.getTargetIdentity() instanceof OwnIdentity)
					continue;
				result.add(nameOf(h.getSourceIdentity()) + "->" + nameOf(h.getTargetIdentity())
					+ "@" + h.getEdition());
			}
		}}
		Collections.sort(result);
		return result;
	}

	/** @return The fetches which have not been completed yet as sorted list of
	 *  "target@edition". */
	private List<String> runningFetches() {
		ArrayList<String> result = new ArrayList<String>();
		synchronized(mController) {
			for(FakeGetter g : mFetches) {
				// Downloads of OwnIdentitys are checked by testOwnIdentityHint()
				if(identityUnchecked(g.getURI()) instanceof OwnIdentity)
					continue;
				if(((java.util.Map<?, ?>)getFieldUnchecked(mSlow, "mDownloads"))
						.get(g.getURI()) == g)
					result.add(nameOf(g.getURI()));
			}
		}
		Collections.sort(result);
		return result;
	}

	private static Object getFieldUnchecked(Object o, String name) {
		try {
			return getField(o, name);
		} catch(Exception e) {
			throw new RuntimeException(e);
		}
	}

	private Identity identityUnchecked(FreenetURI uri) {
		try {
			return mWoT.getIdentityByURI(uri);
		} catch(Exception e) {
			throw new RuntimeException(e);
		}
	}

	private Identity identity(String uri) throws Exception {
		return mWoT.getIdentityByURI(uri);
	}

	private FakeGetter fetchOf(String uri, long edition) throws Exception {
		Identity i = identity(uri);
		FakeGetter result = null;
		for(FakeGetter g : mFetches) {
			if(g.getURI().equalsKeypair(i.getRequestURI()) && g.getURI().getEdition() == edition)
				result = g;
		}
		assertNotNull("No fetch of " + uri + "@" + edition, result);
		return result;
	}

	/** Completes the download like fred does: Calls onSuccess() on a thread which doesn't hold
	 *  WoT's locks. Then applies the result like the IdentityDownloaderSlow does afterwards on a
	 *  thread of its own, see {@link #callOnSuccess(FakeGetter, IdentityXml)}. */
	private void succeed(FakeGetter g, IdentityXml xml) {
		callOnSuccess(g, xml);
		mSlow.processFinishedDownloads();
	}

	/** Only calls onSuccess(), whose result is not applied until
	 *  {@link IdentityDownloaderSlow#processFinishedDownloads()}, and checks that onSuccess() freed
	 *  the Bucket of the FetchResult (GitHub issue #10). */
	private void callOnSuccess(FakeGetter g, IdentityXml xml) {
		g.mFinished = true;
		byte[] data = xml.toXml().getBytes(UTF8);
		final boolean[] freed = { false };
		@SuppressWarnings("serial")
		ArrayBucket bucket = new ArrayBucket(data) {
			@Override public void free() {
				freed[0] = true;
				super.free();
			}
		};
		mSlow.onSuccess(new FetchResult(new ClientMetadata(), bucket), g);
		assertTrue(freed[0]);
	}

	/** Like {@link #succeed(FakeGetter, IdentityXml)} for onFailure(). */
	private void fail(FakeGetter g, FetchExceptionMode mode) {
		callOnFailure(g, mode);
		mSlow.processFinishedDownloads();
	}

	/** Like {@link #callOnSuccess(FakeGetter, IdentityXml)} for onFailure(). */
	private void callOnFailure(FakeGetter g, FetchExceptionMode mode) {
		g.mFinished = true;
		mSlow.onFailure(new FetchException(mode), g);
	}

	/** Imports the files of the IdentityFileQueue like the IdentityFileProcessor does.
	 *  @return The number of imported files. */
	private int processOutputQueue() throws Exception {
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

	/** A publishes edition 1 of its trust list: A -> B with hint 3. */
	private void setUpChain() {
		new IdentityXml("A", true).trust(URI_B, 3, 100, "").importAs(mWoT, URI_A, 1);
	}

	private static List<Long> delays(Long... l) {
		ArrayList<Long> result = new ArrayList<Long>();
		Collections.addAll(result, l);
		return result;
	}

	private static List<String> list(String... s) {
		ArrayList<String> result = new ArrayList<String>();
		Collections.addAll(result, s);
		Collections.sort(result);
		return result;
	}

	/** @return The number of fetches started at the fake network, excluding those of
	 *  OwnIdentitys. */
	private int fetchCount() {
		int count = 0;
		for(FakeGetter g : mFetches) {
			try {
				if(!(mWoT.getIdentityByURI(g.getURI()) instanceof OwnIdentity))
					++count;
			} catch(Exception e) {
				throw new RuntimeException(e);
			}
		}
		return count;
	}

	private void startFetchCommand(final Identity i) {
		inTransaction(new Runnable() { @Override public void run() {
			mSlow.storeStartFetchCommandWithoutCommit(i);
		}});
	}

	private void assertNoErrorsLogged() {
		synchronized(mErrors) {
			ArrayList<String> errors = new ArrayList<String>();
			for(String e : mErrors) {
				// createOwnIdentity() logs these in unit tests as the seeds don't exist there.
				if(e.startsWith("SHOULD NOT HAPPEN: Seed identity not known"))
					continue;
				// Mantis 6475 / GitHub issue #11, a bug of the Score computation.
				if(e.startsWith("markForRefetch() should not be used upon OwnIdentity"))
					continue;
				errors.add(e);
			}
			assertEquals(new ArrayList<String>(), errors);
		}
	}

	private IdentityDownloaderSlow.IdentityDownloaderSlowStatistics statistics() {
		return mSlow.new IdentityDownloaderSlowStatistics();
	}

	// Hint storage ///////////////////////////////////////////////////////////////////////////////

	/** Hints of an eligible source about eligible targets are stored. A newer trust list of the
	 *  source replaces its hint if it is higher. Once the target is imported its hints are
	 *  deleted. */
	@Test public void testHintsFromImportedTrustList() throws Exception {
		assertEquals(list(), queue());
		setUpChain();
		assertEquals(list("A->B@3"), queue());
		
		// A newer trust list of A replaces the hint of A about B by the higher one.
		new IdentityXml("A", true).trust(URI_B, 5, 100, "").importAs(mWoT, URI_A, 2);
		assertEquals(list("A->B@5"), queue());
		
		// A lower hint is ignored.
		new IdentityXml("A", true).trust(URI_B, 4, 100, "").importAs(mWoT, URI_A, 3);
		assertEquals(list("A->B@5"), queue());
		
		// A hint <= the last fetched edition is ignored, and importing an edition deletes the
		// hints for it and lower ones.
		new IdentityXml("B", true).importAs(mWoT, URI_B, 5);
		assertEquals(list(), queue());
		new IdentityXml("A", true).trust(URI_B, 5, 100, "").importAs(mWoT, URI_A, 4);
		assertEquals(list(), queue());
		
		// Hints about non-eligible targets are not stored: A distrusts D.
		new IdentityXml("A", true).trust(URI_B, 5, 100, "").trust(URI_D, 2, -100, "")
			.importAs(mWoT, URI_A, 5);
		assertEquals(list(), queue());
		assertNoErrorsLogged();
	}

	/** getHighestEditionHint(), which the web interface shows, returns the highest hint about an
	 *  Identity which was not downloaded yet, -1 if there is none. */
	@Test public void testGetHighestEditionHint() throws Exception {
		setUpChain();
		new IdentityXml("A2", true).trust(URI_B, 5, 100, "").importAs(mWoT, URI_A2, 1);
		assertEquals(list("A->B@3", "A2->B@5"), queue());
		synchronized(mWoT) {
			assertEquals(5, mSlow.getHighestEditionHint(getWebOfTrust(), identity(URI_B)));
			assertEquals(-1, mSlow.getHighestEditionHint(getWebOfTrust(), mA));
		}
		
		new IdentityXml("B", true).importAs(mWoT, URI_B, 4);
		synchronized(mWoT) {
			assertEquals(5, mSlow.getHighestEditionHint(getWebOfTrust(), identity(URI_B)));
		}
		
		new IdentityXml("B", true).importAs(mWoT, URI_B, 5);
		synchronized(mWoT) {
			assertEquals(-1, mSlow.getHighestEditionHint(getWebOfTrust(), identity(URI_B)));
		}
		assertNoErrorsLogged();
	}

	/** Importing an edition for which no hint exists, e.g. one downloaded by the
	 *  IdentityDownloaderFast, must not fail: That used to fail an assert() in
	 *  deleteEditionHints() and thus every such import if assertions were enabled. */
	@Test public void testImportWithoutHint() throws Exception {
		new IdentityXml("A", true).trust(URI_B, 3, 100, "").importAs(mWoT, URI_A, 1);
		assertEquals(1, mA.getLastFetchedEdition());
		assertEquals(list("A->B@3"), queue());
		assertNoErrorsLogged();
	}

	/** A created OwnIdentity is not downloaded by the IdentityDownloaderSlow: We are the
	 *  authority about its editions. A restored one is, from the edition of its URI. */
	@Test public void testOwnIdentityHint() throws Exception {
		synchronized(mWoT) {
		synchronized(mController) {
			for(EditionHint h : mSlow.getQueue())
				assertFalse(h.toString(), h.getTargetIdentity() == mO);
		}}
		// A hint for its next edition used to make EditionHint.startupDatabaseIntegrityTest()
		// fail for every database with a created OwnIdentity: the hint is higher than
		// Identity.getLatestEditionHint().
		assertTrue(mWoT.verifyDatabaseIntegrity());
		mSlow.run();
		assertEquals(0, mFetches.size());
		
		// (Returns a clone)
		OwnIdentity restored = mWoT.restoreOwnIdentity(
			new FreenetURI(IdentityXml.uriWithEdition(Keys.INSERT_A, 4)));
		long expected = restored.getNextEditionToFetch();
		int found = 0;
		synchronized(mWoT) {
		synchronized(mController) {
			for(EditionHint h : mSlow.getQueue()) {
				if(h.getTargetIdentityID().equals(restored.getID())) {
					assertEquals(restored.getID(), h.getSourceIdentityID());
					assertEquals(expected, h.getEdition());
					++found;
				}
			}
		}}
		assertEquals(1, found);
		
		// Restoring calls storeStartFetchCommandWithoutCommit() for it, calling it again changes
		// nothing.
		startFetchCommand(identity(Keys.REQUEST_A));
		mSlow.run();
		assertEquals(1, mFetches.size());
		assertEquals(expected, mFetches.get(0).getURI().getEdition());
		assertNoErrorsLogged();
	}

	/** A remote trust list can carry a hint about one of our OwnIdentitys. It is ignored as we
	 *  insert its editions ourselves, unless the OwnIdentity is being restored. */
	@Test public void testHintsAboutOwnIdentities() throws Exception {
		// Restored with edition 2, not downloaded yet.
		// (A hint for a higher edition of R would be stored as well. It used to make
		// EditionHint.startupDatabaseIntegrityTest() fail as the import of trust lists doesn't
		// update Identity.getLatestEditionHint() anymore, but that test doesn't compare the hints
		// with it anymore.)
		mWoT.restoreOwnIdentity(new FreenetURI(IdentityXml.uriWithEdition(Keys.INSERT_A, 2)));
		new IdentityXml("A", true).trust(Keys.REQUEST_O, 5, 100, "")
			.trust(Keys.REQUEST_A, 2, 100, "").importAs(mWoT, URI_A, 1);
		
		ArrayList<String> hints = new ArrayList<String>();
		synchronized(mWoT) {
		synchronized(mController) {
			for(EditionHint h : mSlow.getQueue()) {
				hints.add((h.getSourceIdentity() == mA ? "A" : "self") + "->"
					+ (h.getTargetIdentityID().equals(mO.getID()) ? "O" : "R") + "@"
					+ h.getEdition());
			}
		}}
		Collections.sort(hints);
		// No hint about the created OwnIdentity O, the hint about the restored R is kept.
		assertEquals(list("A->R@2", "self->R@2"), hints);
		assertNoErrorsLogged();
	}

	// storeStartFetchCommandWithoutCommit() //////////////////////////////////////////////////////

	/** storeStartFetchCommandWithoutCommit() is called again for an Identity which is already
	 *  eligible for download, e.g. by the Score computation for markForRefetch(): The valid
	 *  hints it has received and given must be kept, a running download not be disturbed. */
	@Test public void testStartFetchCommandIsIdempotent() throws Exception {
		new IdentityXml("A", true).trust(URI_B, 4, 100, "").importAs(mWoT, URI_A, 1);
		// Edition 3 of B was downloaded by the IdentityDownloaderFast, for example.
		new IdentityXml("B", true).trust(URI_C, 7, 100, "").importAs(mWoT, URI_B, 3);
		assertEquals(list("A->B@4", "B->C@7"), queue());
		mSlow.run();
		assertEquals(list("B@4", "C@7"), runningFetches());
		
		Identity b = identity(URI_B);
		EditionHint hint;
		synchronized(mWoT) {
		synchronized(mController) {
			hint = mSlow.getEditionHintByID(new Trust.TrustID(mA, b).toString());
		}}
		int queued = statistics().mTotalQueuedDownloadsInSession;
		
		startFetchCommand(b);
		startFetchCommand(b);
		startFetchCommand(identity(URI_C));
		
		assertEquals(list("A->B@4", "B->C@7"), queue());
		synchronized(mWoT) {
		synchronized(mController) {
			assertTrue(hint == mSlow.getEditionHintByID(hint.getID()));
		}}
		assertEquals(queued, statistics().mTotalQueuedDownloadsInSession);
		assertEquals(list("B@4", "C@7"), runningFetches());
		for(FakeGetter g : mFetches)
			assertFalse(g.mCancelled);
		assertEquals(2, fetchCount());
		assertNoErrorsLogged();
	}

	/** Mantis 6471 / GitHub issue #3: A second OwnIdentity which trusts the same identities makes
	 *  the Score computation call storeStartFetchCommandWithoutCommit() for identities which are
	 *  already eligible for download, because their capacity in the tree of the new OwnIdentity
	 *  goes from 0 to > 0. That used to fail an assert(false) ("Hint found for previously
	 *  untrusted Identity") and delete the hints B has given.
	 *  This test works with both the current Score computation, which then calls
	 *  markForRefetch() on B, and one which only requests a refetch if the best capacity of B
	 *  goes from 0 to > 0. */
	@Test public void testSecondOwnIdentity() throws Exception {
		setUpChain();
		mSlow.run();
		succeed(fetchOf(URI_B, 3), new IdentityXml("B", true).trust(URI_C, 7, 100, ""));
		processOutputQueue();
		assertEquals(list("B->C@7"), queue());
		
		OwnIdentity o2 = mWoT.createOwnIdentity(new FreenetURI(Keys.INSERT_B), "O2", true, null);
		mWoT.setTrust(o2.getID(), mA.getID(), (byte)100, "");
		
		Identity b = identity(URI_B);
		// The hint B has given about C is kept.
		// If B was marked for refetch its edition 3 is downloaded again thanks to the hint of A.
		if(b.getLastFetchedEdition() < 3)
			assertEquals(list("A->B@3", "B->C@7"), queue());
		else
			assertEquals(list("B->C@7"), queue());
		assertNoErrorsLogged();
	}

	/** When the capacity of B goes from 0 to > 0, its current edition must be downloaded again
	 *  to import its trust list, which was ignored before: The Score computation calls
	 *  markForRefetch() and storeStartFetchCommandWithoutCommit(), which must re-create the hint
	 *  for that edition from the Trust of A. */
	@Test public void testRefetchDueToCapacityChange() throws Exception {
		Identity b = mWoT.addIdentity(URI_B);
		mWoT.setTrust(mO.getID(), b.getID(), (byte)0, ""); // Eligible, capacity 0
		new IdentityXml("A", true).trust(URI_B, 3, 0, "").importAs(mWoT, URI_A, 1);
		assertEquals(list("A->B@3"), queue());
		mSlow.run();
		succeed(fetchOf(URI_B, 3), new IdentityXml("B", true).trust(URI_C, 7, 100, ""));
		processOutputQueue();
		b = identity(URI_B);
		assertEquals(3, b.getLastFetchedEdition());
		// The trust list of B was not imported as B has no capacity.
		assertEquals(list(), queue());
		
		mWoT.setTrust(mO.getID(), b.getID(), (byte)100, "");
		b = identity(URI_B);
		assertEquals(2, b.getLastFetchedEdition());
		assertEquals(list("A->B@3"), queue());
		mSlow.run();
		assertEquals(list("B@3"), runningFetches());
		succeed(fetchOf(URI_B, 3), new IdentityXml("B", true).trust(URI_C, 7, 100, ""));
		processOutputQueue();
		assertEquals(list("B->C@7"), queue());
		assertNoErrorsLogged();
	}

	// run() //////////////////////////////////////////////////////////////////////////////////////

	/** Only one download per Identity runs at once (Mantis 6940 / GitHub issue #13). */
	@Test public void testOneDownloadPerIdentity() throws Exception {
		new IdentityXml("A", true).trust(URI_B, 4, 100, "").trust(URI_C, 2, 100, "")
			.importAs(mWoT, URI_A, 1);
		new IdentityXml("A2", true).trust(URI_B, 3, 100, "").importAs(mWoT, URI_A2, 1);
		assertEquals(list("A->B@4", "A->C@2", "A2->B@3"), queue());
		
		mSlow.run();
		List<String> running = runningFetches();
		assertEquals(running.toString(), 2, running.size());
		assertTrue(running.toString(), running.contains("C@2"));
		mSlow.run();
		assertEquals(running, runningFetches());
		assertEquals(2, fetchCount());
		assertEquals(2, statistics().mRunningDownloads);
		assertEquals(3, statistics().mQueuedDownloads);
		assertNoErrorsLogged();
	}

	@Test public void testDownloadSuccessAndImport() throws Exception {
		setUpChain();
		mSlow.run();
		assertEquals(list("B@3"), runningFetches());
		
		succeed(fetchOf(URI_B, 3), new IdentityXml("B", true).trust(URI_C, 7, 100, ""));
		assertEquals(list(), runningFetches());
		assertEquals(1, statistics().mSucceededDownloads);
		// The hint is only deleted once the edition is imported.
		assertEquals(list("A->B@3"), queue());
		assertTrue(mWoT.getIdentityFileQueue().containsAnyEditionOf(
			identity(URI_B).getRequestURI()));
		
		// No new download of B while its edition waits for import.
		mSlow.run();
		assertEquals(list(), runningFetches());
		assertEquals(1, fetchCount());
		
		assertEquals(1, processOutputQueue());
		assertEquals(3, identity(URI_B).getLastFetchedEdition());
		assertEquals(list("B->C@7"), queue());
		assertNoErrorsLogged();
	}

	/** If the downloaded data cannot be read or stored, e.g. due to lack of disk space, the
	 *  Bucket is freed (GitHub issue #10), the hint is kept, and the download is retried only
	 *  after {@link IdentityDownloaderSlow#TEMPORARY_FAILURE_RETRY_DELAY_MS}. */
	@Test public void testDownloadSuccessButStoringFails() throws Exception {
		setUpChain();
		mSlow.run();
		mJob.mDelays.clear();
		final boolean[] freed = { false };
		ArrayBucket failing = new ArrayBucket(new byte[0]) {
			private static final long serialVersionUID = 1L;
			@Override public java.io.InputStream getInputStream() throws java.io.IOException {
				throw new java.io.IOException("Disk full, for example");
			}
			@Override public void free() {
				freed[0] = true;
				super.free();
			}
		};
		fetchOf(URI_B, 3).mFinished = true;
		mSlow.onSuccess(new FetchResult(new ClientMetadata(), failing), fetchOf(URI_B, 3));
		assertTrue(freed[0]);
		mSlow.processFinishedDownloads();
		assertEquals(list(), runningFetches());
		assertEquals(list("A->B@3"), queue());
		assertEquals(0, mWoT.getIdentityFileQueue().getSize());
		assertEquals(0, statistics().mSucceededDownloads);
		assertEquals(1, statistics().mFailedTemporarilyDownloads);
		assertEquals(delays(IdentityDownloaderSlow.TEMPORARY_FAILURE_RETRY_DELAY_MS),
			mJob.mDelays);
		mSlow.run();
		assertEquals(1, fetchCount());
		mErrors.clear(); // The IOException is logged as error.
	}

	/** A running download whose hint was deleted, here because a different IdentityDownloader
	 *  imported the edition: run() used to fail its assert(getRunningDownloadCount() <=
	 *  getQueue().size()). */
	@Test public void testRunningDownloadWithoutHint() throws Exception {
		setUpChain();
		mSlow.run();
		assertEquals(list("B@3"), runningFetches());
		new IdentityXml("B", true).importAs(mWoT, URI_B, 3);
		assertEquals(list(), queue());
		
		mSlow.run();
		assertEquals(list("B@3"), runningFetches());
		succeed(fetchOf(URI_B, 3), new IdentityXml("B", true));
		assertEquals(list(), runningFetches());
		// The XMLTransformer ignores the already imported edition.
		processOutputQueue();
		assertEquals(3, identity(URI_B).getLastFetchedEdition());
		assertNoErrorsLogged();
	}

	@Test public void testOutputQueueFull() throws Exception {
		setUpChain();
		IdentityFileQueue q = mWoT.getIdentityFileQueue();
		for(int i = 0; i <= q.getSizeSoftLimit(); ++i) {
			q.add(new IdentityFileQueue.IdentityFileStream(
				new FreenetURI(IdentityXml.uriWithEdition(URI_D, i)),
				new ByteArrayInputStream(new byte[0])));
		}
		mJob.mDelays.clear();
		mSlow.run();
		assertEquals(0, fetchCount());
		assertEquals(delays(IdentityDownloaderSlow.OUTPUT_QUEUE_FULL_DELAY_MS), mJob.mDelays);
		while(q.poll() != null);
	}

	// getMaxRunningDownloadCount() ///////////////////////////////////////////////////////////////

	/** A and A2 give hints for 500 identities each. */
	private void setUpLongQueue() {
		for(String source : new String[] { URI_A, URI_A2 }) {
			IdentityXml xml = new IdentityXml("A", true);
			for(int i = 0; i < 500; ++i)
				xml.trust(getRandomRequestURI().toString(), 1, 100, "");
			xml.importAs(mWoT, source, 1);
		}
	}

	/** Lets all running downloads fail in a way which deletes their hints, then starts others. */
	private void finishAllAndRefill() {
		for(FakeGetter g : mFetches)
			callOnFailure(g, FetchExceptionMode.DATA_NOT_FOUND);
		mFetches.clear();
		mSlow.run();
	}

	private AdaptiveDownloadLimit getLimit() throws Exception {
		return (AdaptiveDownloadLimit)getField(mSlow, "mMaxRunningDownloads");
	}

	/** GitHub issue #31: If no downloads were left when new ones could be started then more are
	 *  started at once. */
	@Test public void testLimitIsRaisedIfDownloadsRunOut() throws Exception {
		setUpLongQueue();
		mSlow.run();
		for(int i = 1; i < AdaptiveDownloadLimit.OBSERVATIONS; ++i) {
			finishAllAndRefill();
			assertEquals(64, mFetches.size());
		}
		assertEquals(64, mSlow.getMaxRunningDownloadCount());
		assertEquals(32, mSlow.getMinRunningDownloadCount());
		finishAllAndRefill();
		assertEquals(80, mFetches.size());
		assertEquals(80, statistics().mRunningDownloads);
		assertEquals(80, statistics().mMaxRunningDownloads);
		assertEquals(40, mSlow.getMinRunningDownloadCount());
		assertNoErrorsLogged();
	}

	/** If the IdentityFileQueue is full then a higher limit would only make it fuller. */
	@Test public void testLimitIsNotRaisedIfOutputQueueWasFull() throws Exception {
		setUpLongQueue();
		mSlow.run();
		for(int i = 1; i < AdaptiveDownloadLimit.OBSERVATIONS; ++i)
			finishAllAndRefill();
		IdentityFileQueue q = mWoT.getIdentityFileQueue();
		for(int i = 0; i <= q.getSizeSoftLimit(); ++i) {
			q.add(new IdentityFileQueue.IdentityFileStream(
				new FreenetURI(IdentityXml.uriWithEdition(URI_D, i)),
				new ByteArrayInputStream(new byte[0])));
		}
		finishAllAndRefill();
		assertEquals(0, mFetches.size());
		while(q.poll() != null);
		mSlow.run();
		assertEquals(64, mFetches.size());
		finishAllAndRefill();
		assertEquals(64, mFetches.size());
	}

	@Test public void testLimitIsNotRaisedIfQueueIsShort() throws Exception {
		setUpChain();
		for(int i = 0; i < 3 * AdaptiveDownloadLimit.OBSERVATIONS; ++i)
			mSlow.run();
		assertEquals(1, statistics().mRunningDownloads);
		assertEquals(64, mSlow.getMaxRunningDownloadCount());
	}

	/** If the limit is lowered below the number of running downloads then none are cancelled, but
	 *  no new ones are started until enough have finished. */
	@Test public void testLimitIsLoweredBelowRunningDownloads() throws Exception {
		setUpLongQueue();
		AdaptiveDownloadLimit limit = getLimit();
		for(int i = 0; i <= AdaptiveDownloadLimit.OBSERVATIONS; ++i) {
			limit.onRefillStarted(0, 0);
			limit.onRefillFinished(limit.get(), 0);
		}
		mSlow.run();
		assertEquals(80, mFetches.size());
		for(int i = 0; i <= AdaptiveDownloadLimit.OBSERVATIONS; ++i) {
			limit.onRefillFinished(limit.get(), 0);
			limit.onRefillStarted(80, AdaptiveDownloadLimit.MIN_INTERVAL_MS);
		}
		assertEquals(64, mSlow.getMaxRunningDownloadCount());

		mSlow.run();
		assertEquals(80, mFetches.size());
		assertEquals(80, statistics().mRunningDownloads);
		for(int i = 0; i < 17; ++i)
			fail(mFetches.get(i), FetchExceptionMode.DATA_NOT_FOUND);
		mSlow.run();
		assertEquals(81, mFetches.size());
		assertEquals(64, statistics().mRunningDownloads);
		assertNoErrorsLogged();
	}

	// getDownloadCounts() ////////////////////////////////////////////////////////////////////////

	private static List<Integer> values(RingBuffer<Pair<Long, Integer>> samples) {
		ArrayList<Integer> result = new ArrayList<Integer>();
		for(Pair<Long, Integer> sample : samples)
			result.add(sample.y);
		return result;
	}

	/** GitHub issue #30. The last value is always the current one. */
	@Test public void testDownloadCounts() throws Exception {
		DownloadCountHistory h = mSlow.getDownloadCounts();
		assertEquals(Arrays.asList(0, 0), values(h.mRunning));
		assertEquals(Arrays.asList(0, 0), values(h.mRunningAfterRefill));
		assertEquals(Arrays.asList(64, 64), values(h.mLimit));

		new IdentityXml("A", true).trust(URI_B, 3, 100, "").trust(URI_C, 2, 100, "")
			.importAs(mWoT, URI_A, 1);
		mSlow.run();
		mSlow.new DownloadCountSampler().run();
		fail(fetchOf(URI_B, 3), FetchExceptionMode.DATA_NOT_FOUND);
		h = mSlow.getDownloadCounts();
		assertEquals(Arrays.asList(0, 2, 1), values(h.mRunning));
		assertEquals(Arrays.asList(0, 2, 2), values(h.mRunningAfterRefill));
		assertEquals(Arrays.asList(64, 64, 64), values(h.mLimit));

		// The queue is empty now.
		mSlow.run();
		h = mSlow.getDownloadCounts();
		assertEquals(Arrays.asList(0, 2, 1), values(h.mRunning));
		assertEquals(Arrays.asList(0, 2, 1), values(h.mRunningAfterRefill));
	}

	/** The sampler schedules its next execution, and the memory usage does not grow forever. */
	@Test public void testDownloadCountSampler() throws Exception {
		RecordingJob job = new RecordingJob(
			(DelayedBackgroundJob)getField(mSlow, "mDownloadCountSampler"));
		setField(mSlow, "mDownloadCountSampler", job);
		mSlow.new DownloadCountSampler().run();
		assertEquals(delays(-1L), job.mDelays);
		assertEquals(3, mSlow.getDownloadCounts().mRunning.size());

		for(int i = 0; i < DownloadCountHistory.MAX_SAMPLES; ++i)
			mSlow.new DownloadCountSampler().run();
		DownloadCountHistory h = mSlow.getDownloadCounts();
		assertEquals(2880, DownloadCountHistory.MAX_SAMPLES);
		assertEquals(2880, h.mRunning.size());
		assertEquals(2880, h.mRunningAfterRefill.size());
		assertEquals(2880, h.mLimit.size());
	}

	/** Holding the locks of WoT for long is a reason for too few running downloads, so the graph
	 *  must show what happens meanwhile: fred is idle although WoT didn't notice it yet. */
	@Test public void testDownloadCountsDoNotWaitForWoTLocks() throws Exception {
		setUpChain();
		mSlow.run();
		final FakeGetter b = fetchOf(URI_B, 3);
		final List<List<Integer>> running
			= Collections.synchronizedList(new ArrayList<List<Integer>>());
		LockHolder locks = new LockHolder(mWoT);
		try {
			locks.assertCompletesWhileLocked("getDownloadCounts()", new Runnable() {
				@Override public void run() {
					mSlow.new DownloadCountSampler().run();
					callOnFailure(b, FetchExceptionMode.DATA_NOT_FOUND);
					running.add(values(mSlow.getDownloadCounts().mRunning));
					byte[] png = StatisticsPlotType.RunningHintDownloads.getPNG(mWoT);
					assertTrue(png.length > 0);
				}});
		} finally {
			locks.release();
		}
		assertEquals(Arrays.asList(Arrays.asList(0, 1, 0)), running);
	}

	// onFailure() ////////////////////////////////////////////////////////////////////////////////

	/** DataNotFound deletes all hints for the edition, also if multiple sources gave a hint for
	 *  it: That used to fail an assert(deletedHints <= 1). */
	@Test public void testDataNotFound() throws Exception {
		new IdentityXml("A", true).trust(URI_B, 3, 100, "").importAs(mWoT, URI_A, 1);
		new IdentityXml("A2", true).trust(URI_B, 3, 100, "").trust(URI_C, 2, 100, "")
			.importAs(mWoT, URI_A2, 1);
		assertEquals(list("A->B@3", "A2->B@3", "A2->C@2"), queue());
		mSlow.run();
		assertEquals(list("B@3", "C@2"), runningFetches());
		
		fail(fetchOf(URI_B, 3), FetchExceptionMode.DATA_NOT_FOUND);
		fail(fetchOf(URI_C, 2), FetchExceptionMode.ALL_DATA_NOT_FOUND);
		assertEquals(list(), queue());
		assertEquals(list(), runningFetches());
		assertEquals(2, statistics().mDataNotFoundDownloads);
		assertEquals(2, statistics().mFailedPermanentlyDownloads);
		assertNoErrorsLogged();
	}

	/** A download which fails due to corrupt data deletes the hint. */
	@Test public void testDefinitelyFatalFailure() throws Exception {
		setUpChain();
		mSlow.run();
		fail(fetchOf(URI_B, 3), FetchExceptionMode.INVALID_METADATA);
		assertEquals(list(), queue());
		assertEquals(1, statistics().mFailedPermanentlyDownloads);
		assertEquals(0, statistics().mDataNotFoundDownloads);
	}

	/** A cancelled download keeps its hint, it is downloaded again in the next session. */
	@Test public void testCancelledDownload() throws Exception {
		setUpChain();
		mSlow.run();
		fail(fetchOf(URI_B, 3), FetchExceptionMode.CANCELLED);
		assertEquals(list("A->B@3"), queue());
		assertEquals(list(), runningFetches());
		assertEquals(0, statistics().mFailedTemporarilyDownloads);
		assertEquals(0, statistics().mFailedPermanentlyDownloads);
		assertNoErrorsLogged();
	}

	/** Temporary failures keep the hint, and the download is retried only after
	 *  {@link IdentityDownloaderSlow#TEMPORARY_FAILURE_RETRY_DELAY_MS}, so the download
	 *  scheduler does not busy-loop e.g. if the disk is full. */
	@Test public void testTemporaryFailure() throws Exception {
		new IdentityXml("A", true).trust(URI_B, 3, 100, "").trust(URI_C, 2, 100, "")
			.importAs(mWoT, URI_A, 1);
		mSlow.run();
		assertEquals(list("B@3", "C@2"), runningFetches());
		mJob.mDelays.clear();
		
		fail(fetchOf(URI_B, 3), FetchExceptionMode.NOT_ENOUGH_DISK_SPACE);
		fail(fetchOf(URI_C, 2), FetchExceptionMode.ROUTE_NOT_FOUND);
		assertEquals(list("A->B@3", "A->C@2"), queue());
		assertEquals(list(), runningFetches());
		assertEquals(2, statistics().mFailedTemporarilyDownloads);
		assertEquals(delays(IdentityDownloaderSlow.TEMPORARY_FAILURE_RETRY_DELAY_MS,
			IdentityDownloaderSlow.TEMPORARY_FAILURE_RETRY_DELAY_MS), mJob.mDelays);
		
		// An early run(), e.g. because a different download finished, does not retry them.
		mSlow.run();
		assertEquals(list(), runningFetches());
		assertEquals(2, fetchCount());
	}

	// terminate() /////////////////////////////////////////////////////////////////////////////////

	/** GitHub issue #6: Unloading WoT must cancel all running downloads. Their hints are kept so
	 *  they are downloaded again in the next session. */
	@Test public void testTerminateCancelsDownloads() throws Exception {
		new IdentityXml("A", true).trust(URI_B, 3, 100, "").trust(URI_C, 2, 100, "")
			.importAs(mWoT, URI_A, 1);
		mSlow.run();
		assertEquals(list("B@3", "C@2"), runningFetches());
		assertEquals(2, mFetches.size());
		
		java.io.File database = mWoT.getDatabaseFile();
		WebOfTrust wot = mWoT;
		mWoT = null; // Prevent the @After function from terminating it again.
		wot.terminate();
		assertTrue(wot.isTerminated());
		for(FakeGetter g : mFetches)
			assertTrue(g.getURI().toString(), g.mCancelled);
		assertEquals(0, ((java.util.Map<?, ?>)getField(mSlow, "mDownloads")).size());
		// Cancelling is no failure. (statistics() would query the closed database.)
		assertEquals(0, getField(mSlow, "mFailedPermanentlyDownloads"));
		assertEquals(0, getField(mSlow, "mFailedTemporarilyDownloads"));
		
		WebOfTrust reopened = new WebOfTrust(database.toString());
		try {
			IdentityDownloaderSlow slow
				= reopened.getIdentityDownloaderController().getIdentityDownloaderSlow();
			synchronized(reopened) {
			synchronized(reopened.getIdentityDownloaderController()) {
				assertEquals(2, slow.getQueue().size());
			}}
			assertTrue(reopened.verifyDatabaseIntegrity());
		} finally {
			reopened.terminate();
		}
		assertNoErrorsLogged();
	}

	// Locking: GitHub issue #5 ///////////////////////////////////////////////////////////////////

	/**
	 * fred calls onSuccess() and onFailure() on its own threads. They must not wait for the
	 * WebOfTrust lock nor for the IdentityDownloaderController lock: WoT holds both during a whole
	 * trust list import or Score computation, which took minutes on a real node, so fred's
	 * threads would be blocked meanwhile (GitHub issue #5).
	 * The callbacks only record the result, the IdentityDownloaderSlow applies it with the locks
	 * held, and the result is the same as if the callbacks had taken the locks. */
	@Test public void testCallbacksDoNotWaitForWoTLocks() throws Exception {
		new IdentityXml("A", true).trust(URI_B, 3, 100, "").trust(URI_C, 2, 100, "")
			.trust(URI_D, 4, 100, "").importAs(mWoT, URI_A, 1);
		mSlow.run();
		assertEquals(list("B@3", "C@2", "D@4"), runningFetches());
		final FakeGetter b = fetchOf(URI_B, 3);
		final FakeGetter c = fetchOf(URI_C, 2);
		final FakeGetter d = fetchOf(URI_D, 4);
		mJob.mDelays.clear();

		LockHolder locks = new LockHolder(mWoT);
		try {
			locks.assertCompletesWhileLocked("onSuccess()", new Runnable() {
				@Override public void run() {
					callOnSuccess(b, new IdentityXml("B", true));
				}});
			locks.assertCompletesWhileLocked("onFailure(DATA_NOT_FOUND)", new Runnable() {
				@Override public void run() {
					callOnFailure(c, FetchExceptionMode.DATA_NOT_FOUND);
				}});
			locks.assertCompletesWhileLocked("onFailure(ROUTE_NOT_FOUND)", new Runnable() {
				@Override public void run() {
					callOnFailure(d, FetchExceptionMode.ROUTE_NOT_FOUND);
				}});
		} finally {
			locks.release();
		}

		// The results are applied once the IdentityDownloaderSlow gets the locks. Until then the
		// downloads count as running, so run() cannot start them again.
		assertEquals(list("B@3", "C@2", "D@4"), runningFetches());
		assertEquals(list("A->B@3", "A->C@2", "A->D@4"), queue());
		assertEquals(1, mWoT.getIdentityFileQueue().getSize());

		mSlow.processFinishedDownloads();
		assertEquals(list(), runningFetches());
		// B: Hint kept until the edition is imported. C: DataNotFound deletes the hint.
		// D: Temporary failure keeps the hint.
		assertEquals(list("A->B@3", "A->D@4"), queue());
		IdentityDownloaderSlow.IdentityDownloaderSlowStatistics s = statistics();
		assertEquals(1, s.mSucceededDownloads);
		assertEquals(1, s.mDataNotFoundDownloads);
		assertEquals(1, s.mFailedPermanentlyDownloads);
		assertEquals(1, s.mFailedTemporarilyDownloads);
		assertEquals(0, s.mRunningDownloads);
		assertTrue(mJob.mDelays.contains(IdentityDownloaderSlow.TEMPORARY_FAILURE_RETRY_DELAY_MS));

		// D is not retried before the delay, B not before its edition is imported.
		mSlow.run();
		assertEquals(list(), runningFetches());
		assertEquals(1, processOutputQueue());
		assertEquals(list("A->D@4"), queue());
		assertNoErrorsLogged();
	}

	/** run() applies the results of finished downloads before it schedules new ones, so it does
	 *  not need a separate execution of {@link IdentityDownloaderSlow#processFinishedDownloads()}.
	 *  The statistics also apply them, so they are up to date. */
	@Test public void testRunAndStatisticsApplyFinishedDownloads() throws Exception {
		new IdentityXml("A", true).trust(URI_B, 3, 100, "").trust(URI_C, 2, 100, "")
			.importAs(mWoT, URI_A, 1);
		mSlow.run();
		callOnFailure(fetchOf(URI_B, 3), FetchExceptionMode.DATA_NOT_FOUND);
		assertEquals(1, statistics().mDataNotFoundDownloads);
		assertEquals(list("A->C@2"), queue());
		assertEquals(list("C@2"), runningFetches());

		callOnFailure(fetchOf(URI_C, 2), FetchExceptionMode.DATA_NOT_FOUND);
		assertEquals(list("C@2"), runningFetches());
		mSlow.run();
		assertEquals(list(), runningFetches());
		assertEquals(list(), queue());
		assertEquals(2, fetchCount());
		assertNoErrorsLogged();
	}

	/** Terminating the IdentityDownloaderSlow applies the results of finished downloads which
	 *  were not applied yet, e.g. a DataNotFound, which deletes the hint from the database. */
	@Test public void testTerminateAppliesFinishedDownloads() throws Exception {
		setUpChain();
		mSlow.run();
		callOnFailure(fetchOf(URI_B, 3), FetchExceptionMode.DATA_NOT_FOUND);

		java.io.File database = mWoT.getDatabaseFile();
		mWoT.terminate();
		assertTrue(mWoT.isTerminated());
		mWoT = new WebOfTrust(database.toString());
		synchronized(mWoT) {
		synchronized(mWoT.getIdentityDownloaderController()) {
			assertEquals(0, mWoT.getIdentityDownloaderController().getIdentityDownloaderSlow()
				.getQueue().size());
		}}
		assertNoErrorsLogged();
	}

	/** A download which fred has finished but whose result was not applied yet still counts as
	 *  running. If WoT cancels it meanwhile, e.g. because the target became distrusted, fred
	 *  ignores the cancel(), and the result is applied later as usual. */
	@Test public void testCancelOfFinishedDownloadBeforeItsResultIsApplied() throws Exception {
		setUpChain();
		mSlow.run();
		FakeGetter b = fetchOf(URI_B, 3);
		callOnSuccess(b, new IdentityXml("B", true));

		mWoT.setTrust(mO.getID(), mA.getID(), (byte)-100, "");
		assertEquals(list(), queue());
		assertFalse(b.mCancelled);
		assertEquals(list("B@3"), runningFetches());

		mSlow.processFinishedDownloads();
		assertEquals(list(), runningFetches());
		assertEquals(1, statistics().mSucceededDownloads);
		assertNoErrorsLogged();
	}

	/** Downloads which WoT cancels while holding the locks, e.g. because the target became
	 *  distrusted, are removed at once, as fred calls onFailure() on the same thread. */
	@Test public void testCancelWhileHoldingLocksIsAppliedAtOnce() throws Exception {
		setUpChain();
		mSlow.run();
		assertEquals(list("B@3"), runningFetches());
		final FakeGetter b = fetchOf(URI_B, 3);
		inTransaction(new Runnable() { @Override public void run() {
			b.cancel(null);
			assertEquals(list(), runningFetches());
		}});
		assertEquals(list("A->B@3"), queue());
		assertNoErrorsLogged();
	}

	// storeAbortFetchCommandWithoutCommit() //////////////////////////////////////////////////////

	/** If the target becomes non-eligible its hints are deleted and its download cancelled. */
	@Test public void testAbortFetchOfTarget() throws Exception {
		setUpChain();
		mSlow.run();
		assertEquals(list("B@3"), runningFetches());
		
		mWoT.setTrust(mO.getID(), mA.getID(), (byte)-100, "");
		assertEquals(list(), queue());
		assertEquals(list(), runningFetches());
		assertTrue(fetchOf(URI_B, 3).mCancelled);
		assertNoErrorsLogged();
	}

	/** If the source of a hint becomes non-eligible while the target stays eligible, the hints
	 *  of the source are deleted, and the downloads which only they had caused are cancelled. */
	@Test public void testAbortFetchOfSource() throws Exception {
		// B and C stay eligible thanks to A2, which gives no hints but a hint for D.
		new IdentityXml("A", true).trust(URI_B, 3, 100, "").trust(URI_C, 5, 100, "")
			.importAs(mWoT, URI_A, 1);
		new IdentityXml("A2", true).trust(URI_B, -1, 100, "").trust(URI_C, 5, 100, "")
			.trust(URI_D, 2, 100, "").importAs(mWoT, URI_A2, 1);
		assertEquals(list("A->B@3", "A->C@5", "A2->C@5", "A2->D@2"), queue());
		mSlow.run();
		assertEquals(list("B@3", "C@5", "D@2"), runningFetches());
		
		mWoT.setTrust(mO.getID(), mA.getID(), (byte)-100, "");
		assertEquals(list("A2->C@5", "A2->D@2"), queue());
		// B@3 was hinted by A only: cancelled. C@5 is hinted by A2 as well: kept.
		assertEquals(list("C@5", "D@2"), runningFetches());
		assertTrue(fetchOf(URI_B, 3).mCancelled);
		assertFalse(fetchOf(URI_C, 5).mCancelled);
		assertNoErrorsLogged();
	}

	/** If the source of a hint loses its capacity while it stays eligible for download, its
	 *  hints must not be downloaded anymore as their source isn't allowed to give hints, see
	 *  {@link IdentityDownloaderSlow#shouldAcceptHintsOf(Identity)}. WoT tells us by
	 *  {@link IdentityDownloaderSlow#storeScoresChangedCommandWithoutCommit(Identity)}.
	 *  (Before that callback existed WoT didn't call any callback, and run() used to fail an
	 *  assert() then, and the database integrity test failed.) */
	@Test public void testSourceLosesCapacity() throws Exception {
		// B stays eligible thanks to A2, which gives no hint for it.
		new IdentityXml("A", true).trust(URI_B, 3, 100, "").importAs(mWoT, URI_A, 1);
		new IdentityXml("A2", true).trust(URI_B, -1, 100, "").importAs(mWoT, URI_A2, 1);
		assertEquals(list("A->B@3"), queue());
		mSlow.run();
		assertEquals(list("B@3"), runningFetches());
		
		// A keeps a Score of 0, so it stays eligible for download, but has no capacity.
		mWoT.setTrust(mO.getID(), mA.getID(), (byte)0, "");
		assertTrue(mWoT.shouldFetchIdentity(identity(URI_A)));
		assertTrue(mWoT.shouldFetchIdentity(identity(URI_B)));
		
		// The hint is deleted and its download cancelled right away.
		assertEquals(list(), queue());
		assertEquals(list(), runningFetches());
		assertTrue(fetchOf(URI_B, 3).mCancelled);
		mSlow.run();
		assertEquals(list(), runningFetches());
		assertEquals(list(), queue());
		assertNoErrorsLogged();
	}

	// OwnIdentity deletion ///////////////////////////////////////////////////////////////////////

	/** storePostDeleteOwnIdentityCommand() creates the hints which the replacement of the
	 *  deleted OwnIdentity gives by its Trusts, e.g. about the seed identities. Tested with a
	 *  non-own Identity as WebOfTrust.deleteOwnIdentity() currently doesn't copy the editions of
	 *  the given Trusts to the replacement. */
	@Test public void testPostDeleteOwnIdentityCommandUsesGivenTrusts() throws Exception {
		setUpChain();
		mSlow.deleteAllCommands();
		assertEquals(list(), queue());
		
		inTransaction(new Runnable() { @Override public void run() {
			mSlow.storePostDeleteOwnIdentityCommand(mA);
		}});
		assertEquals(list("A->B@3"), queue());
		// Idempotent
		inTransaction(new Runnable() { @Override public void run() {
			mSlow.storePostDeleteOwnIdentityCommand(mA);
		}});
		assertEquals(list("A->B@3"), queue());
		assertNoErrorsLogged();
	}

	@Test public void testDeleteOwnIdentity() throws Exception {
		setUpChain();
		OwnIdentity o2 = mWoT.createOwnIdentity(new FreenetURI(Keys.INSERT_B), "O2", true, null);
		mWoT.setTrust(o2.getID(), mA2.getID(), (byte)100, "");
		mWoT.setTrust(mO.getID(), o2.getID(), (byte)100, "");
		mWoT.deleteOwnIdentity(o2.getID());
		assertFalse(identity(IdentityXml.uriWithEdition(Keys.REQUEST_B, 0))
			instanceof OwnIdentity);
		assertEquals(list("A->B@3"), queue());
		assertNoErrorsLogged();
	}
}
