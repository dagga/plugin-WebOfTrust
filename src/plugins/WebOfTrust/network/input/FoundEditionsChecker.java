/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.network.input;

import static java.util.Objects.requireNonNull;
import static java.util.concurrent.TimeUnit.MINUTES;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Map.Entry;
import java.util.concurrent.atomic.AtomicLong;

import freenet.client.FetchResult;
import freenet.client.async.USKManager;
import freenet.client.async.USKRetriever;
import freenet.client.async.USKRetrieverCallback;
import freenet.keys.USK;
import freenet.support.Logger;

/**
 * Downloads the editions which fred has found for our USK subscriptions but does not deliver.
 *
 * Necessary because of two properties of fred's {@link USKManager}:
 * - It delivers what it finds during the first search of a new subscription only at certain moments
 *   of the search. If the edition is found at the wrong moment, it is held back until the search is
 *   finished. That can be never, because fred also waits for the request which has found it.
 * - A new subscription is only told about editions which are higher than the requested one. If fred
 *   knows the requested edition already, e.g. because of the above, it neither delivers it nor
 *   searches for it again.
 * With four nodes this happened to 9 of 22 new subscriptions, and 6 of the 9 editions were not
 * delivered to two further subscriptions either. Then an edition was missing until the next one was
 * published or an {@link plugins.WebOfTrust.EditionHint} was received. See GitHub issue #28.
 *
 * So {@link #run()} regularly compares what fred knows with what was delivered. An edition which is
 * missing twice in a row, i.e. which fred had the time to deliver, is downloaded. This only reads a
 * number from memory for each subscription, there is no network traffic unless one is missing.
 *
 * Is thread-safe. Its lock may be taken while holding the locks of WoT. It does not take them. */
final class FoundEditionsChecker implements Runnable {

	/** An edition is downloaded after one to two times this delay. */
	static final long CHECK_DELAY_MS = MINUTES.toMillis(1);

	/** Exists to allow unit tests to replace fred. */
	interface USKTracker {
		/** @return The latest edition of which fred knows that it exists, -1 if it knows none.
		 *  @see USKManager#lookupLatestSlot(USK) */
		long getLatestFoundEdition(USK usk);

		/** Makes the retriever download the edition and pass it to its callback. */
		void download(USKRetriever retriever, USK usk, long edition);
	}

	/** Passes everything to the callback of the subscription and remembers what was delivered.
	 *  Static as fred may keep it after the subscription was stopped. */
	static final class Subscription implements USKRetrieverCallback {
		private final USK mUSK;

		private final USKRetrieverCallback mCallback;

		/** The latest edition which was delivered or which {@link USKTracker#download(USKRetriever,
		 *  USK, long)} was called for. */
		private final AtomicLong mLatestDelivered;

		/** The edition which was missing at the previous check. Guarded by the lock of the
		 *  {@link FoundEditionsChecker}. */
		private long mMissing = -1;

		Subscription(USK usk, USKRetrieverCallback callback) {
			mUSK = requireNonNull(usk);
			mCallback = requireNonNull(callback);
			mLatestDelivered = new AtomicLong(usk.suggestedEdition - 1);
		}

		private void setDelivered(long edition) {
			long current;
			do {
				current = mLatestDelivered.get();
			} while(edition > current && !mLatestDelivered.compareAndSet(current, edition));
		}

		@Override public void onFound(USK origUSK, long edition, FetchResult data) {
			setDelivered(edition);
			mCallback.onFound(origUSK, edition, data);
		}

		@Override public short getPollingPriorityNormal() {
			return mCallback.getPollingPriorityNormal();
		}

		@Override public short getPollingPriorityProgress() {
			return mCallback.getPollingPriorityProgress();
		}
	}

	private final USKTracker mTracker;

	/** Guarded by the lock of this object. */
	private final Map<USKRetriever, Subscription> mSubscriptions = new IdentityHashMap<>();


	FoundEditionsChecker(USKTracker tracker) {
		mTracker = requireNonNull(tracker);
	}

	/** @param subscription Must have been given to fred as callback of the retriever. */
	synchronized void add(USKRetriever retriever, Subscription subscription) {
		mSubscriptions.put(requireNonNull(retriever), requireNonNull(subscription));
	}

	/** Must be called before the retriever is cancelled: Nothing is downloaded for it after this
	 *  has returned. */
	synchronized void remove(USKRetriever retriever) {
		mSubscriptions.remove(retriever);
	}

	@Override public synchronized void run() {
		for(Entry<USKRetriever, Subscription> e : mSubscriptions.entrySet()) {
			Subscription s = e.getValue();
			// One which fails must not prevent the others.
			try {
				long found = mTracker.getLatestFoundEdition(s.mUSK);
				if(found <= s.mLatestDelivered.get())
					s.mMissing = -1;
				else if(found != s.mMissing)
					s.mMissing = found;
				else {
					Logger.normal(this, "Found but not delivered, downloading edition " + found
						+ " of: " + s.mUSK);
					mTracker.download(e.getKey(), s.mUSK, found);
					s.setDelivered(found);
					s.mMissing = -1;
				}
			} catch(RuntimeException ex) {
				Logger.error(this, "Failed for: " + s.mUSK, ex);
			}
		}
	}
}
