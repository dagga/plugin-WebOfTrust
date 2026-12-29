/* This code is part of WoT, a plugin for Freenet. It is distributed 
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.network.input;

import static java.util.concurrent.TimeUnit.DAYS;
import static java.util.concurrent.TimeUnit.SECONDS;

import plugins.WebOfTrust.util.CurrentTimeUTC;
import plugins.WebOfTrust.util.Pair;
import plugins.WebOfTrust.util.RingBuffer;

/**
 * How many downloads {@link IdentityDownloaderSlow} was running during the last
 * {@link #MAX_SAMPLES} * {@link #SAMPLE_INTERVAL_MS} = 24 hours, for a plot.
 * 
 * In each buffer {@link Pair#x} is the {@link CurrentTimeUTC#getInMillis()} of the sample and
 * {@link Pair#y} the number. They always contain at least one sample: The first one is added at
 * construction and says that nothing was running.
 * 
 * Not thread-safe, the user must synchronize. */
public final class DownloadCountHistory {

	public static final long SAMPLE_INTERVAL_MS = SECONDS.toMillis(30);

	/** Is about 300 KiB of memory for all buffers. */
	public static final int MAX_SAMPLES = (int)(DAYS.toMillis(1) / SAMPLE_INTERVAL_MS);

	public final long mStartupTimeMilliseconds;

	/** Downloads which fred was processing. */
	public final RingBuffer<Pair<Long, Integer>> mRunning;

	/**
	 * Downloads which were running once {@link IdentityDownloaderSlow#run()} had started new ones
	 * for the last time.
	 * If this is less than {@link #mLimit} there were no more {@link EditionHint}s to download.
	 * Otherwise there probably were, so if {@link #mRunning} is much lower than this then new
	 * downloads should have been started earlier, or more of them. */
	public final RingBuffer<Pair<Long, Integer>> mRunningAfterRefill;

	/** {@link IdentityDownloaderSlow#getMaxRunningDownloadCount()} */
	public final RingBuffer<Pair<Long, Integer>> mLimit;


	DownloadCountHistory(int limit) {
		mStartupTimeMilliseconds = CurrentTimeUTC.getInMillis();
		mRunning = new RingBuffer<>(MAX_SAMPLES);
		mRunningAfterRefill = new RingBuffer<>(MAX_SAMPLES);
		mLimit = new RingBuffer<>(MAX_SAMPLES);
		add(0, 0, limit);
	}

	/** Copy-constructor */
	DownloadCountHistory(DownloadCountHistory original) {
		mStartupTimeMilliseconds = original.mStartupTimeMilliseconds;
		mRunning = original.mRunning.clone();
		mRunningAfterRefill = original.mRunningAfterRefill.clone();
		mLimit = original.mLimit.clone();
	}

	void add(int running, int runningAfterRefill, int limit) {
		Long now = CurrentTimeUTC.getInMillis();
		mRunning.addLast(new Pair<>(now, running));
		mRunningAfterRefill.addLast(new Pair<>(now, runningAfterRefill));
		mLimit.addLast(new Pair<>(now, limit));
	}
}
