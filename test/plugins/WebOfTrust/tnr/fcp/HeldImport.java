/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr.fcp;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeoutException;

import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.tnr.Keys;

/**
 * Imports a new trust list of the identity S of the {@link FcpFixture}, and stops when everything
 * is stored but not committed yet. So all locks are held until {@link #finish()} is called.
 *
 * The import changes the contexts, properties and trusts of S: It distrusts C and trusts N. */
public final class HeldImport implements AutoCloseable {

	/** For how long a request is given the chance to be answered although it should wait. */
	private static final long GRACE_MILLIS = 300;

	private static final long TIMEOUT_SECONDS = 60;

	private final CountDownLatch mMayContinue = new CountDownLatch(1);

	private final ExecutorService mThreads = Executors.newCachedThreadPool();

	private final Future<?> mImport;

	/** Key = title. The requests which did not get a reply yet. */
	private final Map<String, Future<String>> mWaiting = new TreeMap<String, Future<String>>();

	public HeldImport(WebOfTrust wot) throws Exception {
		DownloaderHook hook = new DownloaderHook(wot);
		CountDownLatch everythingStored = new CountDownLatch(1);
		hook.set(function -> {
			if(!function.equals("onNewEditionImported"))
				return;
			everythingStored.countDown();
			try {
				assertTrue(mMayContinue.await(TIMEOUT_SECONDS, SECONDS));
			} catch(InterruptedException e) {
				throw new RuntimeException(e);
			}
		});
		mImport = mThreads.submit(() -> {
			FcpFixture.importXML(wot, FcpFixture.withEdition(Keys.REQUEST_S, 4),
				  "<Identity Version=\"1\" Name=\"Seed\" PublishesTrustList=\"true\">"
				+ "<Context Name=\"Introduction\"/>"
				+ "<Context Name=\"New\"/>"
				+ "<Property Name=\"Freetalk.Version\" Value=\"3\"/>"
				+ "<TrustList>"
				+ "<Trust Identity=\"" + Keys.REQUEST_O + "\" Value=\"70\" Comment=\"New\"/>"
				+ "<Trust Identity=\"" + Keys.REQUEST_C + "\" Value=\"-100\" Comment=\"New\"/>"
				+ "<Trust Identity=\"" + FcpFixture.REQUEST_N + "\" Value=\"60\" Comment=\"New\"/>"
				+ "</TrustList>"
				+ "</Identity>");
			return null;
		});
		assertTrue(everythingStored.await(TIMEOUT_SECONDS, SECONDS));
	}

	/** Asserts that the request is answered although the import is running.
	 *  @return The reply. */
	public String assertAnswered(String title, Callable<String> request) throws Exception {
		Future<String> reply = mThreads.submit(request);
		try {
			String result = reply.get(TIMEOUT_SECONDS / 2, SECONDS);
			assertFalse(mImport.isDone());
			return result;
		} catch(TimeoutException e) {
			fail("Waits for the import: " + title);
			throw e;
		}
	}

	/** Asserts that the request waits for the import. Its reply can be obtained by
	 *  {@link #finish()}. */
	public void assertWaits(String title, Callable<String> request) throws Exception {
		Future<String> reply = mThreads.submit(request);
		try {
			reply.get(GRACE_MILLIS, MILLISECONDS);
			fail("Does not wait for the import: " + title);
		} catch(TimeoutException e) {
			mWaiting.put(title, reply);
		}
	}

	/** Lets the import commit, and waits for it and all requests.
	 *  @return Key = title, value = reply of the requests which had to wait. */
	public Map<String, String> finish() throws Exception {
		mMayContinue.countDown();
		mImport.get(TIMEOUT_SECONDS, SECONDS);
		Map<String, String> result = new TreeMap<String, String>();
		for(Map.Entry<String, Future<String>> waiting : mWaiting.entrySet())
			result.put(waiting.getKey(), waiting.getValue().get(TIMEOUT_SECONDS, SECONDS));
		mThreads.shutdown();
		assertTrue(mThreads.awaitTermination(TIMEOUT_SECONDS, SECONDS));
		return result;
	}

	/** Lets the import continue if a test failed: Otherwise WoT could not be terminated. */
	@Override public void close() {
		mMayContinue.countDown();
		mThreads.shutdown();
	}

}
