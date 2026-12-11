/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.network.input;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.concurrent.CountDownLatch;

import plugins.WebOfTrust.Persistent;
import plugins.WebOfTrust.WebOfTrust;

/**
 * Holds the locks which {@link WebOfTrust} holds during a trust list import or a Score
 * computation - the WebOfTrust, its {@link IdentityDownloaderController} and the database
 * transaction lock - on a thread of its own until {@link #release()} is called.
 *
 * For testing that callbacks which fred calls on its own threads do not wait for those locks:
 * WoT can hold them for minutes, e.g. when the Scores are recomputed after a distrust.
 * (GitHub issue #5, Mantis 5970.) */
final class LockHolder {

	/** Upper bound of the time a callback may take while the locks are held. It returns within
	 *  milliseconds if it does not wait for the locks, so this only matters if it does wait. */
	static final long CALLBACK_TIMEOUT_SECONDS = 10;

	private final CountDownLatch mLocked = new CountDownLatch(1);

	private final CountDownLatch mRelease = new CountDownLatch(1);

	private final Thread mThread;

	/** Acquires the locks on a new thread and returns once they are held. */
	LockHolder(final WebOfTrust wot) throws InterruptedException {
		mThread = new Thread(new Runnable() { @Override public void run() {
			synchronized(wot) {
			synchronized(wot.getIdentityDownloaderController()) {
			synchronized(Persistent.transactionLock(wot.getDatabase())) {
				mLocked.countDown();
				try {
					mRelease.await();
				} catch(InterruptedException e) {
					throw new RuntimeException(e);
				}
			}}}
		}}, "LockHolder");
		mThread.setDaemon(true);
		mThread.start();
		assertTrue(mLocked.await(CALLBACK_TIMEOUT_SECONDS, SECONDS));
	}

	/** Runs the given code on a new thread and fails if it does not complete within
	 *  {@link #CALLBACK_TIMEOUT_SECONDS} while the locks are held.
	 *  The code must not use JUnit's assert*(): Failures are not passed to the caller, only
	 *  exceptions are. */
	void assertCompletesWhileLocked(String what, final Runnable code) throws InterruptedException {
		final Throwable[] failure = { null };
		Thread t = new Thread(new Runnable() { @Override public void run() {
			try {
				code.run();
			} catch(RuntimeException | Error e) {
				failure[0] = e;
			}
		}}, "LockHolder caller");
		t.setDaemon(true);
		t.start();
		t.join(SECONDS.toMillis(CALLBACK_TIMEOUT_SECONDS));
		if(t.isAlive()) {
			StringBuilder trace = new StringBuilder();
			for(StackTraceElement e : t.getStackTrace())
				trace.append("\n    at ").append(e);
			// Not released here: release() is called by the caller's finally{}, which lets the
			// blocked thread finish.
			fail(what + " waits for the WebOfTrust / IdentityDownloaderController lock:" + trace);
		}
		if(failure[0] != null)
			throw new AssertionError(what + " failed", failure[0]);
	}

	/** Releases the locks and waits until they are released. */
	void release() throws InterruptedException {
		mRelease.countDown();
		mThread.join();
	}
}
