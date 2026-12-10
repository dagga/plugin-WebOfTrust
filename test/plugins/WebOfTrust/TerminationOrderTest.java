/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import plugins.WebOfTrust.network.input.IdentityDownloaderController;
import plugins.WebOfTrust.util.jobs.DelayedBackgroundJob;

/**
 * Tests that {@link WebOfTrust#terminate()} stops the parts of the pipe through which identity
 * files flow in the order of the flow, beginning with the source:
 *     IdentityDownloaderController -> IdentityFileQueue -> IdentityFileProcessor
 * I.e. the downloaders first, then the processor, then the queue, so no download callback can
 * add a file to the stopped queue (https://bugs.freenetproject.org/view.php?id=4948).
 *
 * The unit test WebOfTrust doesn't run the threads of these subsystems, so the test replaces
 * their thread objects with proxies which record the calls of terminate() and
 * waitForTermination(). */
public final class TerminationOrderTest extends AbstractJUnit4BaseTest {

	private WebOfTrust mWoT;

	/** The calls of the proxies, in order. */
	private final List<String> mEvents = new ArrayList<String>();

	/** Counted down when the queue is stopped. */
	private final CountDownLatch mQueueStopped = new CountDownLatch(1);

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	private void event(String e) {
		synchronized(mEvents) {
			mEvents.add(e);
		}
	}

	/** A {@link DelayedBackgroundJob} which records terminate() and waitForTermination().
	 *  If waitForQueueStop is true, its waitForTermination() waits up to 2 seconds for the
	 *  queue to be stopped before it returns: If the queue was stopped concurrently with the
	 *  downloaders, as before the fix, the test then fails reliably. When stopped in the right
	 *  order the queue is never stopped before, so the delay doesn't affect the result. */
	private DelayedBackgroundJob recordingJob(final String name, final boolean waitForQueueStop) {
		return (DelayedBackgroundJob)Proxy.newProxyInstance(
			DelayedBackgroundJob.class.getClassLoader(),
			new Class<?>[] { DelayedBackgroundJob.class },
			new InvocationHandler() {
				private volatile boolean mTerminated = false;

				@Override public Object invoke(Object proxy, Method method, Object[] args)
						throws InterruptedException {
					switch(method.getName()) {
						case "terminate":
							event(name + ".terminate");
							mTerminated = true;
							return null;
						case "isTerminated":
							return mTerminated;
						case "waitForTermination":
							if(waitForQueueStop)
								mQueueStopped.await(2, TimeUnit.SECONDS);
							event(name + ".terminated");
							return null;
						case "hashCode":
							return System.identityHashCode(proxy);
						case "equals":
							return proxy == args[0];
						case "toString":
							return name;
						default:
							// The test doesn't trigger or schedule the jobs.
							throw new UnsupportedOperationException(method.getName());
					}
				}
			});
	}

	@Test public void testIdentityFilePipeIsStoppedInOrder() throws Exception {
		mWoT = constructEmptyWebOfTrust();
		IdentityDownloaderController fetcher = mWoT.getIdentityDownloaderController();
		IdentityFileProcessor processor = mWoT.getIdentityFileProcessor();
		final IdentityFileQueue queue = mWoT.getIdentityFileQueue();
		assertNotNull(fetcher);
		assertNotNull(processor);
		assertNotNull(queue);

		setField(fetcher.getIdentityDownloaderFast(), "mDownloadSchedulerThread",
			recordingJob("fast", true));
		setField(fetcher.getIdentityDownloaderSlow(), "mDownloadSchedulerThread",
			recordingJob("slow", false));
		setField(processor, "mRealDelayedBackgroundJob", recordingJob("processor", false));

		IdentityFileQueue recordingQueue = (IdentityFileQueue)Proxy.newProxyInstance(
			IdentityFileQueue.class.getClassLoader(), new Class<?>[] { IdentityFileQueue.class },
			new InvocationHandler() {
				@Override public Object invoke(Object proxy, Method method, Object[] args)
						throws Throwable {
					if(method.getName().equals("stop")) {
						event("queue.stop");
						mQueueStopped.countDown();
					}
					try {
						return method.invoke(queue, args);
					} catch(InvocationTargetException e) {
						throw e.getCause();
					}
				}
			});
		setField(mWoT, "mIdentityFileQueue", recordingQueue);

		mWoT.terminate();
		assertTrue(mWoT.isTerminated());
		mWoT = null; // terminate() must not be called twice by the @After function.

		List<String> events;
		synchronized(mEvents) {
			events = new ArrayList<String>(mEvents);
		}
		// The order of fast and slow is the order of IdentityDownloaderController.mDownloaders.
		// All of the pipe is stopped by a single thread so the whole order is deterministic.
		assertEquals(Arrays.asList(
				"fast.terminate", "fast.terminated",
				"slow.terminate", "slow.terminated",
				"processor.terminate", "processor.terminated",
				"queue.stop"),
			events);
	}

	private static void setField(Object o, String name, Object value) throws Exception {
		Field f = o.getClass().getDeclaredField(name);
		f.setAccessible(true);
		f.set(o, value);
	}
}
