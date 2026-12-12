/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Method;
import java.net.MalformedURLException;

import org.junit.Test;

import freenet.client.ClientMetadata;
import freenet.client.FetchContext;
import freenet.client.FetchException;
import freenet.client.FetchException.FetchExceptionMode;
import freenet.client.FetchResult;
import freenet.client.InsertException;
import freenet.client.InsertException.InsertExceptionMode;
import freenet.client.async.BaseClientPutter;
import freenet.client.async.ClientContext;
import freenet.client.async.ClientGetCallback;
import freenet.client.async.ClientGetter;
import freenet.client.async.ClientPutter;
import freenet.keys.FreenetURI;
import freenet.node.RequestStarter;
import freenet.support.io.ArrayBucket;
import plugins.WebOfTrust.introduction.IntroductionClient;
import plugins.WebOfTrust.introduction.IntroductionPuzzle;
import plugins.WebOfTrust.introduction.IntroductionServer;
import plugins.WebOfTrust.tnr.Keys;
import plugins.WebOfTrust.util.TransferThread;

/**
 * Tests the cleanup of fred requests by the subclasses of {@link TransferThread}: the puzzle
 * downloader and solution inserter {@link IntroductionClient}, the puzzle inserter and solution
 * downloader {@link IntroductionServer}, and the {@link IdentityInserter}.
 * - GitHub issue #10: The callbacks free the Bucket of a FetchResult, and the data Bucket of an
 *   insert, also if processing fails.
 * - GitHub issue #6: Terminating WoT cancels all their running requests.
 *
 * The classes need a Freenet node, so this runs one. The requests are fakes which are never
 * started at the node: The test only adds them to the TransferThreads' lists of running
 * requests, and calls the callbacks on its own. */
public final class TransferThreadCleanupTest extends AbstractSingleNodeTest {

	@Override public boolean shouldTerminateAllWoTThreads() {
		// testTerminateCancelsTransfers() needs the TransferThreads to be running.
		return false;
	}

	@Override public String getDetailedLogLevel() {
		return "freenet:NONE";
	}

	/** A download which is never started. Cancelling it calls onFailure() like fred does. */
	private static final class FakeGetter extends ClientGetter {
		private final ClientGetCallback mCallback;

		volatile boolean mCancelled = false;

		FakeGetter(ClientGetCallback cb, FreenetURI uri) {
			super(cb, uri, newFetchContext(), RequestStarter.INTERACTIVE_PRIORITY_CLASS);
			mCallback = cb;
		}

		@Override public void cancel(ClientContext context) {
			mCancelled = true;
			mCallback.onFailure(new FetchException(FetchExceptionMode.CANCELLED), this);
		}
	}

	private static FetchContext newFetchContext() {
		return new FetchContext(1024 * 1024, 1024 * 1024, 1024, 1, 0, 0, false, 0, 0, 0, false,
			false, false, false, 0, 0, null, null, false, false, null, null, null);
	}

	/** Records whether {@link #free()} was called. */
	@SuppressWarnings("serial")
	private static final class FreeRecordingBucket extends ArrayBucket {
		volatile boolean mFreed = false;

		FreeRecordingBucket() {
			super("Not a valid file".getBytes());
		}

		@Override public void free() {
			mFreed = true;
			super.free();
		}
	}

	/** An insert which is never started. Cancelling it calls onFailure(), see
	 *  {@link ClientPutter#cancel(ClientContext)}. */
	private static ClientPutter newPutter(TransferThread callback, FreeRecordingBucket data)
			throws MalformedURLException {
		return new ClientPutter(callback, data, newSolutionURI(), null, null,
			RequestStarter.INTERACTIVE_PRIORITY_CLASS, false, null, false, null, null, 0);
	}

	private static int sSolutionCounter = 0;

	/** A URI of the format of {@link IntroductionPuzzle#getSolutionURI()}, so the
	 *  IntroductionClient can track the insert, for a puzzle which doesn't exist. */
	private static synchronized FreenetURI newSolutionURI() throws MalformedURLException {
		return new FreenetURI("KSK@WebOfTrust|Introduction|test-" + (++sSolutionCounter)
			+ "|Solution");
	}

	private static Object call(TransferThread t, String method, Class<?> parameterType,
			Object parameter) throws Exception {
		Method m = parameterType != null
			? TransferThread.class.getDeclaredMethod(method, parameterType)
			: TransferThread.class.getDeclaredMethod(method);
		m.setAccessible(true);
		return parameterType != null ? m.invoke(t, parameter) : m.invoke(t);
	}

	private TransferThread[] transferThreads() {
		return new TransferThread[] {
			mWebOfTrust.getIntroductionClient(),
			mWebOfTrust.getIntroductionServer(),
			mWebOfTrust.getIdentityInserter()
		};
	}

	/** GitHub issue #10: The puzzle and puzzle solution downloads free the Bucket of the
	 *  FetchResult if importing the data fails. */
	@Test public void testFetchResultIsFreed() throws Exception {
		for(TransferThread t : new TransferThread[] {
				mWebOfTrust.getIntroductionClient(), mWebOfTrust.getIntroductionServer() }) {
			FreeRecordingBucket data = new FreeRecordingBucket();
			FakeGetter getter = new FakeGetter(t, new FreenetURI(Keys.REQUEST_E));
			call(t, "addFetch", ClientGetter.class, getter);
			// Neither is the data a valid puzzle nor the URI the one of a puzzle (solution).
			t.onSuccess(new FetchResult(new ClientMetadata(), data), getter);
			assertTrue(t.getClass().getSimpleName(), data.mFreed);
			assertEquals(0, call(t, "fetchCount", null, null));
		}
	}

	/** GitHub issue #10: The inserts free their data once they succeeded or failed, also if
	 *  processing the result fails. */
	@Test public void testInsertDataIsFreed() throws Exception {
		for(TransferThread t : transferThreads()) {
			// The URI doesn't belong to any puzzle (solution) or OwnIdentity, so processing the
			// success fails.
			FreeRecordingBucket data = new FreeRecordingBucket();
			ClientPutter putter = newPutter(t, data);
			call(t, "addInsert", BaseClientPutter.class, putter);
			t.onSuccess(putter);
			assertTrue(t.getClass().getSimpleName(), data.mFreed);

			data = new FreeRecordingBucket();
			putter = newPutter(t, data);
			call(t, "addInsert", BaseClientPutter.class, putter);
			t.onFailure(new InsertException(InsertExceptionMode.REJECTED_OVERLOAD), putter);
			assertTrue(t.getClass().getSimpleName(), data.mFreed);
			assertEquals(0, call(t, "insertCount", null, null));
		}
	}

	/** GitHub issue #6: Terminating WoT cancels all running downloads and inserts of the
	 *  TransferThreads, which frees the data of the inserts. */
	@Test public void testTerminateCancelsTransfers() throws Exception {
		TransferThread[] threads = transferThreads();
		FakeGetter[] getters = new FakeGetter[threads.length];
		ClientPutter[] putters = new ClientPutter[threads.length];
		FreeRecordingBucket[] data = new FreeRecordingBucket[threads.length];
		for(int i = 0; i < threads.length; ++i) {
			// The IdentityInserter has no storage for downloads, it doesn't do any.
			if(!(threads[i] instanceof IdentityInserter)) {
				getters[i] = new FakeGetter(threads[i], new FreenetURI(Keys.REQUEST_E));
				call(threads[i], "addFetch", ClientGetter.class, getters[i]);
			}
			data[i] = new FreeRecordingBucket();
			putters[i] = newPutter(threads[i], data[i]);
			call(threads[i], "addInsert", BaseClientPutter.class, putters[i]);
		}

		// Terminates the same subsystems as terminate() but keeps the plugin loaded, which the
		// @After function of the parent class needs.
		mWebOfTrust.terminateSubsystemThreads();

		for(int i = 0; i < threads.length; ++i) {
			String name = threads[i].getClass().getSimpleName();
			if(getters[i] != null) {
				assertTrue(name, getters[i].mCancelled);
				assertEquals(name, 0, call(threads[i], "fetchCount", null, null));
			}
			assertTrue(name, putters[i].isCancelled());
			assertTrue(name, data[i].mFreed);
			assertEquals(name, 0, call(threads[i], "insertCount", null, null));
		}
	}
}
