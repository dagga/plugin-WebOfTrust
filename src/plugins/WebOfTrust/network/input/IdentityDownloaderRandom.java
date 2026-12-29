/* This code is part of WoT, a plugin for Freenet. It is distributed 
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.network.input;

import static java.util.Objects.requireNonNull;
import static java.util.concurrent.TimeUnit.DAYS;
import static java.util.concurrent.TimeUnit.HOURS;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.MINUTES;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static plugins.WebOfTrust.Configuration.IS_UNIT_TEST;

import java.io.IOException;
import java.io.InputStream;
import java.net.MalformedURLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.IdentityFileQueue;
import plugins.WebOfTrust.IdentityFileQueue.IdentityFileStream;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.Score;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.exceptions.UnknownIdentityException;
import plugins.WebOfTrust.network.input.IdentityDownloaderFast.USKSubscriber;
import plugins.WebOfTrust.util.Daemon;
import plugins.WebOfTrust.util.DetachableClientCallback;
import plugins.WebOfTrust.util.jobs.DelayedBackgroundJob;
import plugins.WebOfTrust.util.jobs.MockDelayedBackgroundJob;
import plugins.WebOfTrust.util.jobs.TickerDelayedBackgroundJob;

import freenet.client.FetchResult;
import freenet.client.async.USKRetriever;
import freenet.client.async.USKRetrieverCallback;
import freenet.keys.FreenetURI;
import freenet.keys.USK;
import freenet.node.PrioRunnable;
import freenet.node.RequestStarter;
import freenet.pluginmanager.PluginRespirator;
import freenet.support.CurrentTimeUTC;
import freenet.support.Logger;
import freenet.support.api.Bucket;
import freenet.support.io.Closer;
import freenet.support.io.NativeThread;

/**
 * Subscribes to the USKs of a changing, random group of the recently active {@link Identity}s which
 * {@link IdentityDownloaderFast} does not subscribe to, i.e. which no {@link OwnIdentity} trusts
 * directly. See GitHub issue #28.
 *
 * Without this class {@link IdentityDownloaderSlow} is the only one which downloads them. It needs
 * an {@link EditionHint}, which it can only get from the files of other Identitys. If the user has
 * trusted few active Identitys then new editions were noticed hours late: On a real node 18 of 100
 * recently active Identitys had a newer edition which WoT did not know of. Each file which this
 * class downloads also contains hints about others for the IdentityDownloaderSlow.
 *
 * <b>Rounds:</b>
 * Every {@link #ROUND_DURATION_MS} all subscriptions are replaced. Those Identitys are chosen whose
 * last turn is the longest ago, in random order. So all of the candidates get their turn.
 * Keeping the same subscriptions would be of little use: fred searches for new editions when a
 * subscription is started, and then waits longer and longer between the searches, up to a day (see
 * USKFetcher.sleepTime of fred). It also does not retry an edition which it failed to download,
 * a new subscription does.
 *
 * <b>Load on the network:</b>
 * The amount of subscriptions is limited by {@link #MAX_SUBSCRIPTIONS}, which includes the ones of
 * the IdentityDownloaderFast. build0021 subscribed to all Identitys, i.e. more than 20 000.
 *
 * <b>Scalability:</b>
 * Neither the amount of subscriptions nor the work of choosing them may depend on the size of the
 * network: The subscriptions are limited as described above, and at most {@link #MAX_EXAMINED}
 * Identitys are examined once per round. If there are more active Identitys than candidates then the
 * most recent ones are preferred, and the others are still downloaded by the
 * IdentityDownloaderSlow. So a growing network makes this class less complete, not more expensive.
 *
 * <b>Attackers:</b>
 * Everyone can create many active Identitys and get a Trust of 0 for them by solving
 * {@link plugins.WebOfTrust.introduction.IntroductionPuzzle}s. They have a capacity of 0. So such
 * Identitys get at most half of the subscriptions if there are enough others.
 *
 * <b>State:</b>
 * Nothing is stored in the database: The callbacks are called in transactions which might be
 * rolled back, so they only schedule {@link Scheduler}, which then looks at the database. If this
 * class fails to download something then the IdentityDownloaderSlow does it once there is a hint,
 * so it is no problem that this happens with a delay.
 *
 * <b>Locking:</b> See {@link IdentityDownloaderController}. */
public final class IdentityDownloaderRandom implements
		IdentityDownloader,
		Daemon,
		USKRetrieverCallback {

	/**
	 * After this time the Identitys are replaced by others.
	 * Is long enough for the search which fred does when a subscription is started: On a real node
	 * almost all files arrived in the first 8 minutes of a round. When this was an hour there was
	 * hardly any download for the rest of it.
	 * The load on the network is still limited, see {@link #MAX_SUBSCRIPTIONS}: A round starts at
	 * most that many searches, however large the network is. */
	public static final long ROUND_DURATION_MS = MINUTES.toMillis(20);

	/**
	 * Delay of the first round after startup. Lets the node connect to its peers first.
	 * Unit tests start the rounds on their own, see {@link #startRoundForUnitTests()}. */
	public static final long FIRST_ROUND_DELAY_MS
		= IS_UNIT_TEST ? HOURS.toMillis(1) : MINUTES.toMillis(2);

	/** Delay after which a subscription is stopped if its Identity shall not be downloaded by this
	 *  class anymore. Is > 0 so many changes are processed at once. */
	public static final long REVIEW_DELAY_MS = MINUTES.toMillis(1);

	/** Maximum amount of USK subscriptions, including the ones of the
	 *  {@link IdentityDownloaderFast}. */
	public static final int MAX_SUBSCRIPTIONS = 128;

	/** We use this many subscriptions even if this exceeds {@link #MAX_SUBSCRIPTIONS} because the
	 *  {@link IdentityDownloaderFast} has many. */
	public static final int MIN_RANDOM_SUBSCRIPTIONS = 32;

	/**
	 * Is lower than {@link IdentityDownloaderSlow#DOWNLOAD_PRIORITY}: A new subscription starts many
	 * requests which search for editions which probably do not exist, while an {@link EditionHint}
	 * almost always is about one which does. When this was higher the searches occupied all SSK
	 * requests which the node may run at once, so on a new node only 15 instead of 700 files per
	 * minute were downloaded.
	 *
	 * Is used for both the normal and the progress polling priority because fred does the first
	 * search of a subscription with the latter.
	 *
	 * Also see the file "developer-documentation/RequestClient and priority map.txt" */
	public static final short DOWNLOAD_PRIORITY = RequestStarter.PREFETCH_PRIORITY_CLASS;

	/** Identitys of which we have not downloaded anything for this time are considered as
	 *  inactive. */
	public static final long MAX_INACTIVITY_MS = DAYS.toMillis(14);

	/**
	 * Only this many times the amount of subscriptions are considered as candidates, those which
	 * were downloaded most recently. So this is the maximum number of rounds until a candidate gets
	 * its next turn.
	 * After the first start of WoT all Identitys were downloaded recently, not only the active ones,
	 * so {@link #MAX_INACTIVITY_MS} is not sufficient. */
	public static final int MAX_ROUNDS_PER_TURN = 4;

	/** Examining an Identity needs multiple database queries, so this limits how long a round can
	 *  keep the lock of WoT, however many Identitys are active. */
	public static final int MAX_EXAMINED = 4000;


	private final WebOfTrust mWoT;

	/** Is also the lock for all of the following variables, except where noted. */
	private final IdentityDownloaderController mLock;

	private final IdentityDownloaderFast mFast;

	private final IdentityFileQueue mOutputQueue;

	/** Is null in unit tests unless they use {@link #setUSKSubscriber(USKSubscriber)}. */
	private USKSubscriber mUSKSubscriber;

	/** The running subscriptions. Key = {@link Identity#getID()}. */
	private final HashMap<String, USKRetriever> mDownloads = new HashMap<>();

	/** Key = {@link Identity#getID()} of a candidate, value = number of the last round in which it
	 *  was subscribed to. Contains no entry if it had no turn yet. */
	private final HashMap<String, Integer> mLastTurns = new HashMap<>();

	/** Number of rounds since startup. */
	private int mRound = 0;

	/** Amount of Identitys among which the ones of the current round were chosen. */
	private int mCandidates = 0;

	/** Value of {@link System#nanoTime()} at which the next round starts. Not the time of the
	 *  computer's clock as it can be changed. */
	private long mNextRoundNanos;

	/** Is only changed by unit tests. */
	int mMaxExamined = MAX_EXAMINED;

	private final Random mRandom = new Random();

	private final Scheduler mScheduler = new Scheduler();

	/** Runs {@link #mScheduler}. Stays the default if there is no node, i.e. in unit tests. */
	private volatile DelayedBackgroundJob mSchedulerThread = MockDelayedBackgroundJob.DEFAULT;

	/** Is given to fred instead of this for all {@link #mDownloads}. */
	private final DetachableClientCallback mCallback = new DetachableClientCallback(this);

	/** Not guarded by {@link #mLock} so {@link #onFound(USK, long, FetchResult)} doesn't have to
	 *  wait for it. */
	private final AtomicInteger mDownloadedEditions = new AtomicInteger(0);

	/** @see #mDownloadedEditions */
	private final AtomicInteger mDownloadProcessingFailures = new AtomicInteger(0);

	/** Same purpose as the one of {@link IdentityDownloaderFast}: Ensures that nothing is added to
	 *  {@link #mOutputQueue} after {@link #terminate()}. */
	private final ReentrantReadWriteLock mOnFoundLock = new ReentrantReadWriteLock();

	/** Guarded by {@link #mOnFoundLock}. */
	private boolean mStopped = false;

	private static transient volatile boolean logDEBUG = false;

	private static transient volatile boolean logMINOR = false;

	static {
		Logger.registerClass(IdentityDownloaderRandom.class);
	}


	IdentityDownloaderRandom(IdentityDownloaderController controller, IdentityDownloaderFast fast) {
		mWoT = controller.getWebOfTrust();
		mLock = controller;
		mFast = requireNonNull(fast);
		mOutputQueue = mWoT.getIdentityFileQueue();
		mUSKSubscriber = fast.getUSKSubscriber();
		mNextRoundNanos = System.nanoTime() + MILLISECONDS.toNanos(FIRST_ROUND_DELAY_MS);
	}

	@Override public void start() {
		Logger.normal(this, "start()...");
		PluginRespirator respirator = mWoT.getPluginRespirator();
		if(respirator == null) {
			Logger.warning(this, "No PluginRespirator available, will never run job. "
				+ "This should only happen in unit tests!");
			return;
		}
		
		synchronized(mLock) {
			if(mSchedulerThread != MockDelayedBackgroundJob.DEFAULT)
				throw new IllegalStateException("start() was already called!");
			
			mSchedulerThread = new TickerDelayedBackgroundJob(mScheduler,
				"WoT IdentityDownloaderRandom", REVIEW_DELAY_MS, respirator.getNode().getTicker());
			mSchedulerThread.triggerExecution(FIRST_ROUND_DELAY_MS);
		}
		Logger.normal(this, "start() finished.");
	}

	@Override public void terminate() {
		Logger.normal(this, "terminate()...");
		
		// Without mLock, as the thread needs it to finish.
		mSchedulerThread.terminate();
		try {
			mSchedulerThread.waitForTermination(Long.MAX_VALUE);
		} catch(InterruptedException e) {
			Logger.error(this, "terminate() should not be interrupt()ed.", e);
		}
		
		synchronized(mLock) {
			for(String id : new ArrayList<>(mDownloads.keySet()))
				stopDownload(id);
		}
		
		// Waits for running onFound() calls.
		mOnFoundLock.writeLock().lock();
		try {
			mStopped = true;
		} finally {
			mOnFoundLock.writeLock().unlock();
		}
		mCallback.detach();
		
		Logger.normal(this, "terminate() finished.");
	}

	/** Must be called while synchronized on {@link #mWoT} and {@link #mLock}. */
	private boolean shouldDownload(Identity identity) {
		return !(identity instanceof OwnIdentity)
			&& mWoT.shouldFetchIdentity(identity)
			&& !mFast.shouldDownload(identity);
	}

	/** Must be called while synchronized on {@link #mWoT}. */
	private boolean hasCapacity(Identity identity) {
		for(Score s : mWoT.getScores(identity)) {
			if(s.getCapacity() > 0)
				return true;
		}
		return false;
	}

	/** Amount of subscriptions per round.
	 *  Must be called while synchronized on {@link #mWoT} and {@link #mLock}. */
	private int getMaxDownloads() {
		return Math.max(MIN_RANDOM_SUBSCRIPTIONS,
			MAX_SUBSCRIPTIONS - mFast.getIdentitiesToDownload().size());
	}

	/**
	 * Chooses the Identitys of the next round, and updates {@link #mLastTurns} and
	 * {@link #mCandidates}.
	 * 
	 * Must be called while synchronized on {@link #mWoT} and {@link #mLock}. */
	private List<Identity> chooseIdentities() {
		final int amount = getMaxDownloads();
		final int maxCandidates = amount * MAX_ROUNDS_PER_TURN / 2; // For each of the lists
		final Date oldest = new Date(CurrentTimeUTC.getInMillis() - MAX_INACTIVITY_MS);
		List<Identity> withCapacity = new ArrayList<>();
		List<Identity> withoutCapacity = new ArrayList<>();
		
		int examined = 0;
		for(Identity i : mWoT.getIdentitiesFetchedAfter(oldest)) {
			if(++examined > mMaxExamined)
				break;
			
			if(!shouldDownload(i))
				continue;
			
			List<Identity> list = hasCapacity(i) ? withCapacity : withoutCapacity;
			if(list.size() < maxCandidates)
				list.add(i);
			else if(withCapacity.size() + withoutCapacity.size() >= 2 * maxCandidates)
				break;
		}
		
		// Forget those which are no candidates anymore so the map cannot grow forever.
		Set<String> candidates = new HashSet<>();
		for(Identity i : withCapacity)
			candidates.add(i.getID());
		for(Identity i : withoutCapacity)
			candidates.add(i.getID());
		mLastTurns.keySet().retainAll(candidates);
		mCandidates = candidates.size();
		
		sortByTurn(withCapacity);
		sortByTurn(withoutCapacity);
		int without = Math.min(withoutCapacity.size(), amount / 2);
		int with = Math.min(withCapacity.size(), amount - without);
		without = Math.min(withoutCapacity.size(), amount - with);
		
		List<Identity> result = new ArrayList<>(withCapacity.subList(0, with));
		result.addAll(withoutCapacity.subList(0, without));
		return result;
	}

	/** Those whose last turn is the longest ago first, random order among equal ones. */
	private void sortByTurn(List<Identity> identities) {
		Collections.shuffle(identities, mRandom);
		final Map<String, Integer> lastTurns = mLastTurns;
		Collections.sort(identities, new Comparator<Identity>() {
			private int lastTurn(Identity i) {
				Integer turn = lastTurns.get(i.getID());
				return turn != null ? turn : 0;
			}

			@Override public int compare(Identity a, Identity b) {
				return Integer.compare(lastTurn(a), lastTurn(b));
			}
		});
	}

	/** Must be called while synchronized on {@link #mWoT} and {@link #mLock}. */
	private void startRound() {
		if(mUSKSubscriber == null) {
			Logger.warning(this, "No USKSubscriber, not downloading anything! Valid in tests.");
			return;
		}
		
		List<Identity> chosen = chooseIdentities();
		++mRound;
		
		for(String id : new ArrayList<>(mDownloads.keySet()))
			stopDownload(id);
		
		for(Identity i : chosen) {
			// Only if stopping it has failed.
			if(mDownloads.containsKey(i.getID()))
				continue;
			
			// One which fails must not prevent the others.
			try {
				USK usk = USK.create(
					i.getRequestURI().setSuggestedEdition(i.getNextEditionToFetch()));
				mDownloads.put(i.getID(), requireNonNull(mUSKSubscriber.subscribe(usk, mCallback)));
				mLastTurns.put(i.getID(), mRound);
				if(logMINOR)
					Logger.minor(this, "startRound(): Subscribed to " + usk);
			} catch(MalformedURLException | RuntimeException e) {
				Logger.error(this, "startRound(): Failed to subscribe to: " + i, e);
			}
		}
		
		Logger.normal(this, "startRound(): Round " + mRound + ": Subscribed to " + mDownloads.size()
			+ " of " + mCandidates + " candidates.");
	}

	/** Stops the subscriptions of Identitys which were deleted, are distrusted, or which the
	 *  {@link IdentityDownloaderFast} subscribes to now.
	 *  Must be called while synchronized on {@link #mWoT} and {@link #mLock}. */
	private void stopUnwantedDownloads() {
		for(String id : new ArrayList<>(mDownloads.keySet())) {
			boolean wanted;
			try {
				wanted = shouldDownload(mWoT.getIdentityByID(id));
			} catch(UnknownIdentityException e) {
				wanted = false;
			}
			if(!wanted)
				stopDownload(id);
		}
	}

	/** If this fails the download stays in {@link #mDownloads} so it is tried again later.
	 *  Must be called while synchronized on {@link #mLock}. */
	private void stopDownload(String identityID) {
		try {
			mUSKSubscriber.unsubscribe(mDownloads.get(identityID));
			mDownloads.remove(identityID);
		} catch(RuntimeException e) {
			Logger.error(this, "Failed to stop USK subscription of: " + identityID, e);
		}
	}

	private final class Scheduler implements PrioRunnable {
		@Override public void run() {
			long delay = REVIEW_DELAY_MS;
			try {
				synchronized(mWoT) {
				synchronized(mLock) {
					if(System.nanoTime() - mNextRoundNanos >= 0) {
						mNextRoundNanos
							= System.nanoTime() + MILLISECONDS.toNanos(ROUND_DURATION_MS);
						startRound();
					} else
						stopUnwantedDownloads();
					
					delay = Math.max(0,
						NANOSECONDS.toMillis(mNextRoundNanos - System.nanoTime()) + 1);
				}}
			} catch(RuntimeException | Error e) {
				Logger.error(this, "Error in Scheduler.run()! Retrying later...", e);
			} finally {
				mSchedulerThread.triggerExecution(delay);
			}
		}

		/** Low as this delays no one: It is about Identitys which the user has not chosen. */
		@Override public int getPriority() {
			return NativeThread.LOW_PRIORITY;
		}
	}

	/** ATTENTION: For unit test purposes only! Starts the next round now, on this thread. */
	void startRoundForUnitTests() {
		synchronized(mLock) {
			mNextRoundNanos = System.nanoTime();
		}
		mScheduler.run();
	}

	/** ATTENTION: For unit test purposes only! */
	Runnable getScheduler() {
		return mScheduler;
	}

	/** ATTENTION: For unit test purposes only!
	 *  @see IdentityDownloaderFast#setUSKSubscriber(USKSubscriber) */
	void setUSKSubscriber(USKSubscriber subscriber) {
		synchronized(mLock) {
			if(!mDownloads.isEmpty())
				throw new IllegalStateException("Downloads were started already!");
			
			mUSKSubscriber = subscriber;
		}
	}

	/* USKRetrieverCallback */

	/** Uses neither the lock of WoT nor {@link #mLock}: They can be taken for a long time. */
	@Override public void onFound(USK origUSK, long edition, FetchResult data) {
		Bucket bucket = null;
		InputStream inputStream = null;
		
		mOnFoundLock.readLock().lock();
		try {
			bucket = data.asBucket();
			if(mStopped)
				return;
			
			inputStream = bucket.getInputStream();
			FreenetURI uri = origUSK.getURI().setSuggestedEdition(edition);
			if(logMINOR)
				Logger.minor(this, "onFound(): Downloaded Identity XML: " + uri);
			
			mOutputQueue.add(new IdentityFileStream(uri, inputStream));
			mDownloadedEditions.incrementAndGet();
		} catch(IOException | RuntimeException | Error e) {
			mDownloadProcessingFailures.incrementAndGet();
			Logger.error(this, "onFound(): Failed for URI: " + origUSK + "; edition: " + edition, e);
		} finally {
			Closer.close(inputStream);
			Closer.close(bucket);
			mOnFoundLock.readLock().unlock();
		}
	}

	@Override public short getPollingPriorityNormal() {
		return DOWNLOAD_PRIORITY;
	}

	@Override public short getPollingPriorityProgress() {
		return DOWNLOAD_PRIORITY;
	}

	/* IdentityDownloader */

	/** Must be called while synchronized on {@link #mLock}, which all the callbacks are. */
	private void reviewIfDownloading(Identity identity) {
		if(mDownloads.containsKey(identity.getID()))
			mSchedulerThread.triggerExecution();
	}

	/** It can become a candidate for the next round, there is nothing to do now. */
	@Override public void storeStartFetchCommandWithoutCommit(Identity identity) { }

	@Override public void storeAbortFetchCommandWithoutCommit(Identity identity) {
		reviewIfDownloading(identity);
	}

	/** The {@link IdentityDownloaderSlow} does this. */
	@Override public void storeRefetchCommandWithoutCommit(Identity identity) { }

	/** It might be trusted directly now. */
	@Override public void storeScoresChangedCommandWithoutCommit(Identity identity) {
		reviewIfDownloading(identity);
	}

	@Override public void storePreDeleteOwnIdentityCommand(OwnIdentity oldIdentity) { }

	@Override public void storePostDeleteOwnIdentityCommand(Identity newIdentity) { }

	@Override public void storePreDeleteIdentityCommand(Identity oldIdentity) {
		reviewIfDownloading(oldIdentity);
	}

	@Override public void storePreRestoreOwnIdentityCommand(Identity oldIdentity) { }

	/** The {@link IdentityDownloaderFast} subscribes to it now. */
	@Override public void storePostRestoreOwnIdentityCommand(OwnIdentity newIdentity) {
		reviewIfDownloading(newIdentity);
	}

	@Override public void storeNewEditionHintCommandWithoutCommit(EditionHint hint) { }

	@Override public void onNewEditionImported(Identity identity) { }

	/** There are no commands, see the JavaDoc of the class. */
	@Override public void deleteAllCommands() { }

	@Override public void scheduleImmediateCommandProcessing() {
		mSchedulerThread.triggerExecution(0);
	}

	/** Always true: No Identity needs to be downloaded by this class, and superfluous downloads
	 *  are allowed until {@link Scheduler} has run. */
	@Override public boolean selfTest(Identity identity) {
		return true;
	}

	public final class IdentityDownloaderRandomStatistics {
		/** Number of running USK subscriptions. */
		public final int mRunningDownloads;

		/** Number of recently active Identitys among which they were chosen. */
		public final int mCandidates;

		/** Number of times the subscriptions were replaced since startup. */
		public final int mRounds;

		/** Number of editions which the subscriptions have downloaded. */
		public final int mDownloadedEditions;

		/** Number of downloaded editions which could not be added to the {@link IdentityFileQueue}. */
		public final int mDownloadProcessingFailures;

		public IdentityDownloaderRandomStatistics() {
			IdentityDownloaderRandom d = IdentityDownloaderRandom.this;
			synchronized(d.mLock) {
				mRunningDownloads = d.mDownloads.size();
				mCandidates = d.mCandidates;
				mRounds = d.mRound;
			}
			mDownloadedEditions = d.mDownloadedEditions.get();
			mDownloadProcessingFailures = d.mDownloadProcessingFailures.get();
		}
	}
}
