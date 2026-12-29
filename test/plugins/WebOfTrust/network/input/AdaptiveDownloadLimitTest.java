/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.network.input;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static plugins.WebOfTrust.network.input.AdaptiveDownloadLimit.MAX;
import static plugins.WebOfTrust.network.input.AdaptiveDownloadLimit.MIN;
import static plugins.WebOfTrust.network.input.AdaptiveDownloadLimit.MIN_INTERVAL_MS;
import static plugins.WebOfTrust.network.input.AdaptiveDownloadLimit.OBSERVATIONS;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.Test;

/** Tests the decisions of {@link AdaptiveDownloadLimit}, and simulates their effect upon the
 *  throughput as compared to a constant limit. Does not use threads, a clock or random numbers. */
public final class AdaptiveDownloadLimitTest {

	private final AdaptiveDownloadLimit mLimit = new AdaptiveDownloadLimit();

	private long mTime = 0;

	/** Refills which each find the given number of downloads, and which reach the limit. */
	private void refill(int times, int running) {
		for(int i = 0; i < times; ++i) {
			mLimit.onRefillStarted(running, mTime += MIN_INTERVAL_MS);
			mLimit.onRefillFinished(mLimit.get(), mTime);
		}
	}

	@Test public void testInitialLimit() {
		assertEquals(64, mLimit.get());
		assertEquals(64, MIN);
		assertEquals(128, MAX);
	}

	/** The first refill has no predecessor, so only the ones after it are observations. */
	@Test public void testRaisedAfterEnoughObservations() {
		refill(1 + OBSERVATIONS - 1, 0);
		assertEquals(64, mLimit.get());
		refill(1, 0);
		assertEquals(80, mLimit.get());
		// Observations made with the old limit don't count
		refill(OBSERVATIONS - 1, 0);
		assertEquals(80, mLimit.get());
		refill(1, 0);
		assertEquals(96, mLimit.get());
	}

	@Test public void testNeverLeavesMinimumAndMaximum() {
		refill(100 * OBSERVATIONS, 0);
		assertEquals(MAX, mLimit.get());
		refill(100 * OBSERVATIONS, MAX);
		assertEquals(MIN, mLimit.get());
	}

	@Test public void testThresholds() {
		refill(1 + 10 * OBSERVATIONS, 16); // = 25 %
		assertEquals(64, mLimit.get());
		refill(OBSERVATIONS, 15);
		assertEquals(80, mLimit.get());
		refill(10 * OBSERVATIONS, 60); // = 75 %
		assertEquals(80, mLimit.get());
		refill(OBSERVATIONS, 61);
		assertEquals(64, mLimit.get());
	}

	/** The average counts, not each single value. */
	@Test public void testAverage() {
		refill(1, 0);
		refill(OBSERVATIONS - 1, 10);
		refill(1, 64);
		assertEquals(80, mLimit.get()); // (9 * 10 + 64) / 10 < 16
		refill(OBSERVATIONS - 2, 10);
		refill(2, 80);
		assertEquals(80, mLimit.get()); // (8 * 10 + 2 * 80) / 10 > 20
	}

	/** Few downloads because the queue is too short are no reason to raise the limit. */
	@Test public void testNotRaisedIfQueueIsTooShort() {
		for(int i = 0; i < 100 * OBSERVATIONS; ++i) {
			mLimit.onRefillStarted(0, mTime += MIN_INTERVAL_MS);
			mLimit.onRefillFinished(MIN - 1, mTime);
		}
		assertEquals(MIN, mLimit.get());
	}

	/** An interruption by a short queue or a full IdentityFileQueue discards the observations. */
	@Test public void testOnlyConsecutiveObservationsCount() {
		for(int i = 0; i < 10; ++i) {
			refill(OBSERVATIONS, 0);
			mLimit.onRefillPostponed();
		}
		assertEquals(MIN, mLimit.get());
		for(int i = 0; i < 10; ++i) {
			refill(OBSERVATIONS, 0);
			mLimit.onRefillFinished(MIN - 1, mTime);
		}
		assertEquals(MIN, mLimit.get());
		refill(1 + OBSERVATIONS, 0);
		assertEquals(MIN + 16, mLimit.get());
	}

	/** Refills directly after another one find all downloads running. This must not hide that the
	 *  ones before found none. */
	@Test public void testImmediateRepetitionIsNoObservation() {
		refill(1, 0);
		for(int i = 0; i < OBSERVATIONS; ++i) {
			assertEquals(MIN, mLimit.get());
			refill(1, 0);
			mLimit.onRefillStarted(mLimit.get(), mTime + MIN_INTERVAL_MS - 1);
			mLimit.onRefillFinished(mLimit.get(), mTime);
		}
		assertEquals(MIN + 16, mLimit.get());
	}

	// Simulation /////////////////////////////////////////////////////////////////////////////////

	/**
	 * Simulates IdentityDownloaderSlow and fred in steps of one second:
	 * - fred sends at most {@link #mWindow} requests at once, each one takes {@link #mDuration}.
	 * - A refill is triggered if less than half of the limit is running, and once per minute as new
	 *   hints arrive. It is executed {@link #mDelay} later: It waits for the locks of WoT. */
	private static final class Simulation {
		final AdaptiveDownloadLimit mLimit;
		final int mWindow;
		final int mDuration;
		final int mDelay;

		int mHints = 0;
		int mWaitingAtFred = 0;
		/** Times at which the requests which fred has sent will finish. */
		final ArrayDeque<Integer> mSent = new ArrayDeque<Integer>();

		int mNow = 0;
		int mTimeOfRefill = 0;
		int mFinished = 0;
		int mMaxRunning = 0;
		/** The initial limit and all changes of it. */
		final List<Integer> mLimits = new ArrayList<Integer>();

		Simulation(AdaptiveDownloadLimit limit, int window, int duration, int delay) {
			mLimit = limit;
			mWindow = window;
			mDuration = duration;
			mDelay = delay;
			mLimits.add(limit.get());
		}

		int getRunning() {
			return mWaitingAtFred + mSent.size();
		}

		Simulation run(int seconds) {
			for(int end = mNow + seconds; mNow < end; ++mNow) {
				while(!mSent.isEmpty() && mSent.peekFirst() <= mNow) {
					mSent.removeFirst();
					++mFinished;
				}
				if(mNow >= mTimeOfRefill)
					refill();
				if(getRunning() < mLimit.get() / 2)
					mTimeOfRefill = Math.min(mTimeOfRefill, mNow + 1 + mDelay);
				for(; mWaitingAtFred > 0 && mSent.size() < mWindow; --mWaitingAtFred)
					mSent.addLast(mNow + mDuration);
			}
			return this;
		}

		private void refill() {
			mLimit.onRefillStarted(getRunning(), mNow * 1000L);
			while(mHints > 0 && getRunning() < mLimit.get()) {
				--mHints;
				++mWaitingAtFred;
			}
			mLimit.onRefillFinished(getRunning(), mNow * 1000L);
			mMaxRunning = Math.max(mMaxRunning, getRunning());
			if(mLimits.get(mLimits.size() - 1) != mLimit.get())
				mLimits.add(mLimit.get());
			mTimeOfRefill = mNow + 60;
		}
	}

	private static final int HOUR = 3600;

	/** fred sends as many as it gets. */
	private static final int UNLIMITED = Integer.MAX_VALUE;

	/** @return The state after 10 hours with a queue which never ends. */
	private static Simulation longQueue(int min, int max, int window, int duration, int delay) {
		Simulation s = new Simulation(new AdaptiveDownloadLimit(min, max), window, duration, delay);
		s.mHints = Integer.MAX_VALUE;
		return s.run(10 * HOUR);
	}

	/** The downloads finish long before the refill. With twice the downloads twice as many
	 *  finish. */
	@Test public void testLongQueueWithFastDownloads() {
		Simulation adaptive = longQueue(MIN, MAX, UNLIMITED, 5, 20);
		Simulation constant = longQueue(MIN, MIN, UNLIMITED, 5, 20);
		assertEquals(Arrays.asList(64, 80, 96, 112, 128), adaptive.mLimits);
		assertEquals(MAX, adaptive.mMaxRunning);
		assertTrue(adaptive.mFinished > 1.9 * constant.mFinished);
	}

	/**
	 * As measured with a real node of 10 peers on 2026-12-12: 18 requests sent at once, 2.5
	 * downloads finished per second, i.e. 7 seconds per download.
	 * If the refills happen in time then fred is always busy: The limit is not raised as that would
	 * not help. */
	@Test public void testMeasuredNode() {
		Simulation adaptive = longQueue(MIN, MAX, 18, 7, 1);
		Simulation constant = longQueue(MIN, MIN, 18, 7, 1);
		assertEquals(Arrays.asList(64), adaptive.mLimits);
		assertEquals(constant.mFinished, adaptive.mFinished);
	}

	/** Like {@link #testMeasuredNode()} but WoT is busy, so the refills are late. */
	@Test public void testMeasuredNodeWithLateRefills() {
		Simulation adaptive = longQueue(MIN, MAX, 18, 7, 20);
		Simulation constant = longQueue(MIN, MIN, 18, 7, 20);
		assertEquals(Arrays.asList(64, 80, 96, 112, 128), adaptive.mLimits);
		assertTrue(adaptive.mFinished > 1.3 * constant.mFinished);
	}

	/** Most downloads are still running at each refill. That is no reason to go below the previous
	 *  constant. */
	@Test public void testLongQueueWithSlowDownloads() {
		Simulation adaptive = longQueue(MIN, MAX, UNLIMITED, 600, 1);
		Simulation constant = longQueue(MIN, MIN, UNLIMITED, 600, 1);
		assertEquals(Arrays.asList(64), adaptive.mLimits);
		assertEquals(constant.mFinished, adaptive.mFinished);
	}

	/** Why {@link AdaptiveDownloadLimit#MIN} is not lower: The share of the downloads which are
	 *  still running does not depend on the limit if the downloads are slow, so the limit would
	 *  always be lowered down to the minimum, and the throughput with it. */
	@Test public void testLowerMinimumWouldHarmSlowDownloads() {
		AdaptiveDownloadLimit limit = new AdaptiveDownloadLimit(8, 64);
		for(int time = 0; limit.get() < 64; time += 60000) {
			limit.onRefillStarted(0, time);
			limit.onRefillFinished(limit.get(), time);
		}
		Simulation low = new Simulation(limit, UNLIMITED, 600, 1);
		low.mHints = Integer.MAX_VALUE;
		low.run(24 * HOUR);
		assertEquals(8, limit.get());

		int before = low.mFinished;
		low.run(10 * HOUR);
		Simulation constant = longQueue(MIN, MIN, UNLIMITED, 600, 1);
		assertTrue(low.mFinished - before < constant.mFinished / 7);
	}

	/** The downloads become slow after the limit was raised: It is lowered once, and does not
	 *  oscillate. */
	@Test public void testDownloadsBecomeSlow() {
		AdaptiveDownloadLimit limit = new AdaptiveDownloadLimit();
		Simulation fast = new Simulation(limit, UNLIMITED, 5, 20);
		fast.mHints = Integer.MAX_VALUE;
		fast.run(HOUR);
		assertEquals(MAX, limit.get());
		Simulation slow = new Simulation(limit, UNLIMITED, 600, 20);
		slow.mHints = Integer.MAX_VALUE;
		slow.run(100 * HOUR);
		assertEquals(Arrays.asList(128, 112, 96, 80, 64), slow.mLimits);
	}

	/** For any constant behaviour of the network the limit moves into one direction only, and the
	 *  throughput is not lower than with the previous constant limit. */
	@Test public void testNoOscillationAndNeverSlowerThanConstant() {
		for(int window : new int[] { 1, 5, 18, 40, 100, UNLIMITED }) {
			for(int duration : new int[] { 1, 3, 7, 15, 30, 60, 120, 600 }) {
				for(int delay : new int[] { 0, 1, 5, 10, 20, 40, 59, 120, 300 }) {
					Simulation adaptive = longQueue(MIN, MAX, window, duration, delay);
					Simulation constant = longQueue(MIN, MIN, window, duration, delay);
					String parameters = window + ", " + duration + ", " + delay;
					for(int i = 1; i < adaptive.mLimits.size(); ++i) {
						assertTrue(parameters + ": " + adaptive.mLimits,
							adaptive.mLimits.get(i - 1) < adaptive.mLimits.get(i));
					}
					assertTrue(parameters, adaptive.mMaxRunning <= MAX);
					assertTrue(parameters + ": " + adaptive.mFinished + " < " + constant.mFinished,
						adaptive.mFinished >= constant.mFinished);
				}
			}
		}
	}

	/** New hints arrive all the time but fewer than the limit. */
	@Test public void testShortQueue() {
		Simulation s = new Simulation(new AdaptiveDownloadLimit(), UNLIMITED, 5, 20);
		for(int minute = 0; minute < 600; ++minute) {
			s.mHints += 40;
			s.run(60);
		}
		assertEquals(Arrays.asList(64), s.mLimits);
		assertEquals(600 * 40, s.mFinished);
	}

	@Test public void testEmptyQueue() {
		Simulation s = new Simulation(new AdaptiveDownloadLimit(), UNLIMITED, 5, 20);
		s.run(100 * HOUR);
		assertEquals(Arrays.asList(64), s.mLimits);
		assertEquals(0, s.mFinished);
	}

	/** The queue ends while the limit is being raised, and a new long one arrives later. */
	@Test public void testSuddenEndOfQueue() {
		Simulation s = new Simulation(new AdaptiveDownloadLimit(), UNLIMITED, 5, 20);
		s.mHints = 1000;
		s.run(100 * HOUR);
		assertEquals(1000, s.mFinished);
		assertEquals(Arrays.asList(64, 80), s.mLimits);
		s.mHints = Integer.MAX_VALUE;
		s.run(HOUR);
		assertEquals(Arrays.asList(64, 80, 96, 112, 128), s.mLimits);
	}
}
