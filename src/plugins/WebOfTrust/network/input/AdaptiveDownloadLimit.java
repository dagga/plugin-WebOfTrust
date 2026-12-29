/* This code is part of WoT, a plugin for Freenet. It is distributed 
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.network.input;

import static java.lang.Math.max;
import static java.lang.Math.min;
import static java.util.concurrent.TimeUnit.SECONDS;

/**
 * Decides how many downloads {@link IdentityDownloaderSlow} may run in parallel.
 * Only contains the decision, it neither knows the downloads nor the clock.
 * 
 * What the limit is for: fred decides on its own how many of the requests which we give to it are
 * sent to the network at once, the others wait at fred. The IdentityDownloaderSlow only gives new
 * ones to it every now and then, by its "refill" {@link IdentityDownloaderSlow#run()}. So the
 * downloads must be enough to keep fred busy until the next refill, which can be late as it has to
 * wait for the locks of WoT.
 * If few downloads are left when a refill starts then fred was, or almost was, idle: The limit is
 * raised. If most are left then it is lowered again. (Usually about half are left as this is what
 * triggers the refill, see {@link IdentityDownloaderSlow#DOWNLOAD_REFILL_THRESHOLD}. So a raised
 * limit is kept until the downloads become slow.)
 * 
 * Only refills which follow one that reached the limit are considered. Otherwise few downloads are
 * running because there are few {@link EditionHint}s, or because the
 * {@link IdentityFileQueue} was full, and a higher limit would not change that.
 * 
 * The limit cannot oscillate if the network behaves the same all the time: It is changed by at most
 * a quarter of its value, which is too few to get from below {@link #RAISE_BELOW} to above
 * {@link #LOWER_ABOVE} or vice versa; and the observations made with the old limit are discarded.
 * 
 * The limit is not stored in the database, each session starts with the minimum.
 * 
 * This class is thread-safe. Its lock is only held for short computations, and no other lock is
 * acquired meanwhile. */
final class AdaptiveDownloadLimit {

	/**
	 * This was the constant limit before it became adaptive.
	 * It is the minimum because many running downloads do not prove that a lower limit would
	 * suffice: If each download takes long then most are still running at the next refill no matter
	 * how low the limit is. So it would be lowered down to the minimum, and with it the throughput,
	 * which is the limit divided by the duration of a download then. */
	static final int MIN = 64;

	/**
	 * Is limited to twice the {@link #MIN}, i.e. what we always did:
	 * - fred restricts how many requests are sent at once, by the replies of its peers. On a node
	 *   with 10 peers 18 SSK requests were running on average while we had 47 downloads. So
	 *   a higher limit mostly makes requests wait at fred. But fred does not guarantee a maximum,
	 *   and each request which is sent occupies a thread of it.
	 * - Requests which wait at fred compete with the ones of other clients of the same priority, and
	 *   cannot be replaced anymore if a better {@link EditionHint} is received.
	 * - The {@link IdentityFileQueue} can exceed its {@link IdentityFileQueue#getSizeSoftLimit()} by
	 *   the running downloads, with up to 1 MiB each. */
	static final int MAX = 2 * MIN;

	/** Fraction of the limit. */
	static final double RAISE_BELOW = 0.25;

	/** Fraction of the limit. */
	static final double LOWER_ABOVE = 0.75;

	/** The limit is only changed after this many observations with the same limit. */
	static final int OBSERVATIONS = 10;

	/**
	 * Refills can be executed directly after each other, for example if many downloads finished
	 * while the first one was waiting for the locks. The second one finds almost all downloads
	 * running then, which says nothing about their speed. So if less than this time has passed since
	 * the previous refill, only few running downloads count as an observation, not many. */
	static final long MIN_INTERVAL_MS = SECONDS.toMillis(30);

	private final int mMin;

	private final int mMax;

	private int mLimit;

	/** Whether the previous refill reached the limit. */
	private boolean mWasFull = false;

	/** Time of the previous refill, only valid if {@link #mWasFull}. */
	private long mTimeOfRefill;

	private int mObservations = 0;

	/** Sum of the fractions of the limit which were running at the {@link #mObservations}. */
	private double mSumOfFractions = 0;


	AdaptiveDownloadLimit() {
		this(MIN, MAX);
	}

	/** For unit tests, which use it to compare different limits. */
	AdaptiveDownloadLimit(int min, int max) {
		assert(min > 0);
		assert(max >= min);
		mMin = min;
		mMax = max;
		mLimit = min;
	}

	synchronized int get() {
		return mLimit;
	}

	/**
	 * Must be called when a refill starts, before new downloads are started. May change the limit.
	 * The limit can be lower than the number of running downloads afterwards. None have to be
	 * cancelled then, it is sufficient to not start new ones.
	 * 
	 * @param running Number of downloads which are still running.
	 * @param time In milliseconds, relative to any constant point in time. */
	synchronized void onRefillStarted(int running, long time) {
		if(!mWasFull) {
			discardObservations();
			return;
		}
		
		double fraction = (double)running / mLimit;
		if(fraction > 0.5 && time - mTimeOfRefill < MIN_INTERVAL_MS)
			return;
		
		mSumOfFractions += fraction;
		if(++mObservations < OBSERVATIONS)
			return;
		
		double average = mSumOfFractions / mObservations;
		discardObservations();
		if(average < RAISE_BELOW)
			mLimit = min(mLimit + getStep(), mMax);
		else if(average > LOWER_ABOVE)
			mLimit = max(mLimit - getStep(), mMin);
	}

	/**
	 * Must be called when a refill has finished.
	 * 
	 * @param running Number of downloads which are running now.
	 * @param time See {@link #onRefillStarted(int, long)}. */
	synchronized void onRefillFinished(int running, long time) {
		mWasFull = running >= mLimit;
		mTimeOfRefill = time;
	}

	/** Must be called if a refill could not be done for a reason which a higher limit would not
	 *  change. */
	synchronized void onRefillPostponed() {
		mWasFull = false;
	}

	private int getStep() {
		return max(mMin / 4, 1);
	}

	private void discardObservations() {
		mObservations = 0;
		mSumOfFractions = 0;
	}
}
