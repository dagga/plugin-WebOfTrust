/* This code is part of WoT, a plugin for Freenet. It is distributed 
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.network.input;

import static java.lang.Math.max;
import static java.lang.Thread.currentThread;
import static java.lang.Thread.sleep;
import static java.util.Collections.sort;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.MINUTES;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static plugins.WebOfTrust.Configuration.IS_UNIT_TEST;
import static plugins.WebOfTrust.network.input.DownloadCountHistory.SAMPLE_INTERVAL_MS;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map.Entry;
import java.util.concurrent.ConcurrentHashMap;

import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.Identity.FetchState;
import plugins.WebOfTrust.Identity.IdentityID;
import plugins.WebOfTrust.IdentityFetcher;
import plugins.WebOfTrust.IdentityFile;
import plugins.WebOfTrust.IdentityFileQueue;
import plugins.WebOfTrust.IdentityFileQueue.IdentityFileStream;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.Persistent;
import plugins.WebOfTrust.Persistent.InitializingObjectSet;
import plugins.WebOfTrust.Persistent.NeedsTransaction;
import plugins.WebOfTrust.Score;
import plugins.WebOfTrust.SubscriptionManager;
import plugins.WebOfTrust.Trust;
import plugins.WebOfTrust.Trust.TrustID;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.WebOfTrustQueries;
import plugins.WebOfTrust.XMLTransformer;
import plugins.WebOfTrust.exceptions.DuplicateObjectException;
import plugins.WebOfTrust.exceptions.NotInTrustTreeException;
import plugins.WebOfTrust.exceptions.UnknownEditionHintException;
import plugins.WebOfTrust.exceptions.UnknownIdentityException;
import plugins.WebOfTrust.ui.web.StatisticsPage;
import plugins.WebOfTrust.util.DetachableClientCallback;
import plugins.WebOfTrust.util.Daemon;
import plugins.WebOfTrust.util.jobs.DelayedBackgroundJob;
import plugins.WebOfTrust.util.jobs.MockDelayedBackgroundJob;
import plugins.WebOfTrust.util.jobs.TickerDelayedBackgroundJob;
import plugins.WebOfTrust.database.Database;
import plugins.WebOfTrust.database.ObjectSet;
import plugins.WebOfTrust.database.Query;

import freenet.client.FetchContext;
import freenet.client.FetchException;
import freenet.client.FetchException.FetchExceptionMode;
import freenet.client.FetchResult;
import freenet.client.HighLevelSimpleClient;
import freenet.client.async.ClientContext;
import freenet.client.async.ClientGetCallback;
import freenet.client.async.ClientGetter;
import freenet.keys.FreenetURI;
import freenet.node.PrioRunnable;
import freenet.node.RequestClient;
import freenet.node.RequestStarter;
import freenet.pluginmanager.PluginRespirator;
import plugins.WebOfTrust.util.CurrentTimeUTC;
import freenet.support.Logger;
import freenet.support.PooledExecutor;
import freenet.support.PrioritizedTicker;
import freenet.support.Ticker;
import freenet.support.api.Bucket;
import freenet.support.io.Closer;
import freenet.support.io.NativeThread;
import freenet.support.io.ResumeFailedException;

/**
 * Uses USK edition hints to download {@link Identity}s from the network for which we have a
 * significant confidence that a certain edition exists.
 * For an explanation of what an edition hint is, see {@link EditionHint}.
 * This class is the manager for storage of {@link EditionHint} objects.
 * 
 * The downloads happen as a direct SSK request, and thus don't cause as much network load as the
 * USK subscriptions which {@link IdentityDownloaderFast} would do.
 * 
 * This class mostly deals with the {@link Identity}s which {@link IdentityDownloaderFast} does
 * not download, so in combination the both of these classes download all {@link Identity}s.
 * 
 * Overlap with {@link IdentityDownloaderFast}: "mostly" because this class is unaware of the
 * efforts of the IdentityDownloaderFast. It also downloads the hinted editions of the Identitys
 * which the IdentityDownloaderFast downloads by USK subscription, i.e. the {@link OwnIdentity}s
 * and their direct trustees, if another Identity has given a hint about them.
 * This is a known and accepted inefficiency, not a correctness issue:
 * - The duplicate downloads are bounded by the number of direct trustees of the OwnIdentitys,
 *   and only happen when a new edition is hinted.
 * - Both downloaders deliver their files to the same {@link IdentityFileQueue}. The
 *   XMLTransformer ignores editions which were already imported, and
 *   {@link #onNewEditionImported(Identity)} deletes our hints for an edition which the
 *   IdentityDownloaderFast has imported. So an edition downloaded by the IdentityDownloaderFast
 *   is not downloaded by us anymore once it is imported, and a running download of ours for it
 *   merely yields a file which is discarded.
 * - Downloading those Identitys here as well is a fallback if the USK subscription of the
 *   IdentityDownloaderFast doesn't find the edition: Its date-based hinting is less precise
 *   than our edition hints.
 * We don't skip the Identitys which the IdentityDownloaderFast downloads because it would require
 * replicating its eligibility rules here, which change with each Trust given by an OwnIdentity,
 * and because that would remove the above fallback.
 * TODO: Performance: Either feed our {@link EditionHint}s about those Identitys to the USK
 * fetching code of fred which the IdentityDownloaderFast uses and not fetch them ourselves, or
 * communicate {@link #onSuccess(FetchResult, ClientGetter)} and
 * {@link #onFailure(FetchException, ClientGetter)} to the IdentityDownloaderFast and vice versa.
 * {@link #onNewEditionImported(Identity)} already implements the onSuccess()-communication from
 * the IdentityDownloaderFast to us; the reverse isn't implemented at
 * {@link IdentityDownloaderFast#onNewEditionImported(Identity)} yet.
 * Notice: An *invalid* approach for handling a downloaded or failed to download edition in
 * IdentityDownloaderFast would be to call fred's function for passing an edition hint to its USK
 * code with edition = fetchedOrFailedEdition + 1: fred considers edition hints as non-mandatory so
 * it would continue trying to fetch lower editions if downloading the hint fails, which it may do
 * as the edition may not have been published yet.
 * It may actually not be necessary to do anything in IdentityDownloaderFast: Fred probably passes
 * the knowledge about an edition which was fetched by SSK to its USK code internally, though that
 * is not verified. It is possible it only does that if the USK code was already running a
 * request for that edition.
 * 
 * Some of the storage policy of {@link EditionHint} objects:
 * - An Identity is eligible for download if {@link WebOfTrust#shouldFetchIdentity(Identity)} is
 *   true. See {@link #shouldDownload(Identity)}.
 * - Identitys which are not eligible for download will not have their received EditionHints stored.
 *   I.e. EditionHints can only exist for values of {@link EditionHint#getTargetIdentity()} where
 *   that Identity is eligible for download. Thereby the set of all EditionHints represents our
 *   download queue {@link #getQueue()}.
 * - All Identitys which are eligible for download will have their *given* EditionHints (hints
 *   where {@link EditionHint#getSourceIdentity()} == the identity) accepted, i.e. stored, if
 *   {@link WebOfTrust#getBestCapacity(Identity)} of the Identity is greater or equals to
 *   {@link EditionHint#MIN_CAPACITY}.
 *   See {@link #shouldAcceptHintsOf(Identity)}.
 * - An Identity which is not eligible for download is not eligible for giving EditionHints to other
 *   Identitys. I.e. if {@link WebOfTrust#shouldFetchIdentity(Identity)} is false for an Identity,
 *   then no EditionHint objects will be stored with {@link EditionHint#getSourceIdentity()} ==
 *   the given Identity.
 *   Also see {@link #shouldAcceptHintsOf(Identity)}.
 * - For a given pair of an Identity as specified by {@link EditionHint#getSourceIdentity()} and an
 *   Identity as specified by {@link EditionHint#getTargetIdentity()} there can only be a single
 *   EditionHint object stored. This is because there can only be a single latest edition of a given
 *   targetIdentity, and the sourceIdentity thus cannot say that there are multiple.
 * - Once an edition of a given targetIdentity was imported, {@link #onNewEditionImported(Identity)}
 *   will delete all EditionHints of that edition or lower ones.  
 *   In other words: EditionHint objects are only stored for editions which we haven't acquired yet,
 *   they are our download queue.  
 *   NOTICE: {@link #onNewEditionImported(Identity)} is not called right when the edition was
 *   downloaded but deferred until its import, which can happen many minutes later!  
 *   The obsolete hints will continue to exist meanwhile and the download scheduler must use
 *   appropriate means to ignore them.  
 *   See the large documentation inside {@link #onSuccess(FetchResult, ClientGetter)} for why we
 *   don't delete the hints right after their download.
 * - For a given targetIdentity, there *CAN* be multiple EditionHint objects stored for the same
 *   edition! This is because:
 *   * The priority/position in the download queue of all hints is affected by lots of attributes
 *     (see {@link EditionHint#compareTo(EditionHint)}) such as especially the trustworthiness of
 *     the sourceIdentity - and it thus is easier to just store multiple EditionHint objects for the
 *     same edition to let the database compute the one with the highest priority by their natural
 *     ordering than to manually decide before storing them which one has the highest priority and
 *     not storing all others.
 *   * Further, when a sourceIdentity is distrusted by the WebOfTrust calling
 *     {@link #storeAbortFetchCommandWithoutCommit(Identity)}), we have to delete all EditionHints
 *     it gave. But their editions may be valid, e.g. also hinted at by a different sourceIdentity
 *     - so if we didn't keep all EditionHint objects for the same edition we would have to figure
 *     out if there was a different sourceIdentity providing a hint for that edition to store
 *     an EditionHint object for it. And we would have to do that for all trustees of the distrusted
 *     Identity by iterating over all their received trusts - so that would be an operation of cost
 *     O(number_of_trustees_of_distrusted_identity * number_of_trusters_of_each_trustee) = O(N*M)
 *     TODO: Performance:
 *     The complexity of this actually wouldn't be that bad so a possible future revision of this
 *     class may implement it to save the disk space of having multiple EditionHint objects for the
 *     same edition: N, the number of trustees, is actually limited to a constant value
 *     ({@link XMLTransformer#MAX_IDENTITY_XML_TRUSTEE_AMOUNT}), so the complexity may be bearable.
 *     It may also be worthy to trade this time for the disk space as someone becoming distrusted
 *     should hopefully not happen very often - but the disk usage we currently have is taken all
 *     the time, and it is in fact also O(N*512): Each truster/trustee pair constitutes an
 *     EditionHint.  
 *     However IMHO it is not worth the additional complexity of the code to change this.
 * More details about the EditionHint storage policy can be seen at:
 * - {@link #storeStartFetchCommandWithoutCommit(Identity)}
 * - {@link #storeAbortFetchCommandWithoutCommit(Identity)}
 * - {@link #storeNewEditionHintCommandWithoutCommit(EditionHint)}
 * - further event handlers of this class.
 * - {@link #testDatabaseIntegrity()} and {@link EditionHint#startupDatabaseIntegrityTest()} */
public final class IdentityDownloaderSlow implements
		IdentityDownloader,
		Daemon,
		PrioRunnable,
		ClientGetCallback {

	/** 
	 * Once we have stored an {@link EditionHint} to the database, {@link #run()} is scheduled to
	 * execute and start downloading of the pending hint queue after this delay.
	 * As we download multiple hints in parallel, the delay is non-zero to ensure we don't have to
	 * do multiple database queries if multiple hints arrive in a short timespan - database queries
	 * are likely the most expensive operation.
	 * FIXME: Performance: Use a delay of 0 if no downloads are running currently, i.e. if
	 * mDownloads.size() == 0.
	 * TODO: Code quality: Make configurable. */
	public static final long QUEUE_BATCHING_DELAY_MS
		= IS_UNIT_TEST ? SECONDS.toMillis(1) : MINUTES.toMillis(1);

	/** If {@link #mOutputQueue}'s {@link IdentityFileQueue#getSize()} is above
	 *  {@link IdentityFileQueue#getSizeSoftLimit()} we will delay scheduling further downloads for
	 *  this delay of milliseconds.  
	 *  FIXME: Adjust to a reasonable value before release, based on the time it takes to process
	 *  the queue as measured on the {@link StatisticsPage}. */
	public static final long OUTPUT_QUEUE_FULL_DELAY_MS
		= IS_UNIT_TEST ? MILLISECONDS.toMillis(500) : SECONDS.toMillis(30);

	/**
	 * If a download fails temporarily, e.g. due to lack of disk space or network connectivity,
	 * its {@link EditionHint} is kept, and the download is retried after this delay at the
	 * earliest. This prevents the download scheduler {@link #run()} from busy-looping on downloads
	 * which keep failing.
	 * See {@link #onFailure(FetchException, ClientGetter)} and
	 * {@link #mTemporarilyFailedDownloads}.
	 * TODO: Code quality: Make configurable. */
	public static final long TEMPORARY_FAILURE_RETRY_DELAY_MS = MINUTES.toMillis(1);

	/**
	 * Priority of network requests, relative to {@link IdentityDownloaderFast} as we use a single
	 * {@link RequestClient} for that downloader and this one.
	 * 
	 * Also see the file "developer-documentation/RequestClient and priority map.txt" */
	public static final short DOWNLOAD_PRIORITY = RequestStarter.BULK_SPLITFILE_PRIORITY_CLASS;

	/**
	 * When a download completes new downloads will be started immediately if the number of still
	 * running downloads is less than {@link #getMaxRunningDownloadCount()} divided by this
	 * constant.
	 * See {@link #getMinRunningDownloadCount()} and its callers.
	 * 
	 * TODO: Performance: Profile the performance impact of various values of this - refilling the
	 * downloads does a dababase query by {@link #getQueue()}, which returns all {@link EditionHint}
	 * objects in the database. Those can be in the multiple thousands so it may take some CPU time
	 * while we're not configuring db4o to do lazy query evaluation yet. */
	public static final int DOWNLOAD_REFILL_THRESHOLD = 2;

	/**
	 * Priority of the {@link #run()} thread which starts downloads of the edition hint queue.
	 * 
	 * Below NORM_PRIORITY because we are a background thread and not relevant to UI actions.
	 * Above MIN_PRIORITY because we're not merely a cleanup thread.
	 * -> LOW_PRIORITY is the only choice. */
	public static transient final int DOWNLOADER_THREAD_PRIORITY = NativeThread.LOW_PRIORITY;


	private final WebOfTrust mWoT;

	/** Is null in unit tests */
	private final ClientContext mClientContext;

	/** Is null in unit tests */
	private final HighLevelSimpleClient mHighLevelSimpleClient;

	/** @see #getRequestClient() */
	private final RequestClient mRequestClient;

	/**
	 * The central lock upon which we use synchronized() during concurrent read/write access of the
	 * non-constant members of this class and the database entries managed by it, i.e. objects of
	 * class {@link EditionHint}.
	 * 
	 * Is set to the value of {@link WebOfTrust#getIdentityDownloaderController()}.
	 * Thereby is equal to the lock which is specified in the {@link IdentityDownloader} interface
	 * as lock for its callbacks. This means we can assume this lock to be held in all
	 * IdentityDownloader callbacks which are implemented here, and thus there we can safely access
	 * our EditionHint queue and member variables without further locking. */
	private final IdentityDownloaderController mLock;
	
	private final Database mDB;

	/**
	 * When we download an {@link Identity} the resulting {@link IdentityFile} is stored for
	 * processing at this {@link IdentityFileQueue}. */
	private final IdentityFileQueue mOutputQueue;

	/**
	 * The IdentityDownloaderSlow schedules execution of its download queue processing thread
	 * {@link #run()} on this {@link DelayedBackgroundJob}.
	 * The execution typically is scheduled after a delay of {@link #QUEUE_BATCHING_DELAY_MS}.
	 * 
	 * The value distinguishes the run state of this IdentityDownloaderSlow as follows:
	 * - Until {@link #start()} was called, defaults to {@link MockDelayedBackgroundJob#DEFAULT}
	 *   with {@link DelayedBackgroundJob#isTerminated()} == true.
	 * - Once {@link #start()} has been called, becomes a
	 *   {@link TickerDelayedBackgroundJob} with {@link DelayedBackgroundJob#isTerminated()}
	 *   == false.
	 * - Once {@link #stop()} has been called, stays a {@link TickerDelayedBackgroundJob} but has
	 *   {@link DelayedBackgroundJob#isTerminated()} == true for ever.
	 * 
	 * There can be exactly one start() - stop() lifecycle, an IdentityDownloaderSlow cannot be
	 * recycled.
	 * 
	 * Concurrent write access to this variable by start() is guarded by {@link #mLock}.
	 * Volatile since stop() needs to read it without synchronization.
	 * 
	 * {@link IdentityDownloaderFast#mDownloadSchedulerThread} and {@link SubscriptionManager#mJob}
	 * are related to this, please apply changes there as well. */
	private volatile DelayedBackgroundJob mDownloadSchedulerThread
		= MockDelayedBackgroundJob.DEFAULT;

	/** @see #getMaxRunningDownloadCount() */
	private final AdaptiveDownloadLimit mMaxRunningDownloads = new AdaptiveDownloadLimit();

	/** Is a ConcurrentHashMap so {@link #getDownloadCounts()} can use its size without waiting for
	 *  {@link #mLock}. Everything else must synchronize upon mLock. */
	private final ConcurrentHashMap<FreenetURI, ClientGetter> mDownloads;

	/** Is given to fred instead of this for all {@link #mDownloads}. */
	private final DetachableClientCallback mCallback = new DetachableClientCallback(this);

	/**
	 * Downloads which fred has finished by calling {@link #onSuccess(FetchResult, ClientGetter)}
	 * or {@link #onFailure(FetchException, ClientGetter)}, in the order of the calls, whose
	 * results were not applied by {@link #processFinishedDownloads()} yet.
	 *
	 * fred calls the callbacks on its own threads. Applying their result requires the locks of
	 * {@link #mWoT} and {@link #mLock}, which WoT holds during a whole trust list import or Score
	 * computation - for minutes on a real node after a distrust. So the callbacks only add their
	 * result here and schedule {@link #mFinishedDownloadsProcessor}, which applies it on a thread
	 * of WoT. The callbacks thereby never wait for those locks (GitHub issue #5, Mantis 5970).
	 * The downloads stay in {@link #mDownloads} until their result is applied, so they are not
	 * started again before.
	 *
	 * Guarded by synchronized(mFinishedDownloads), which is the innermost lock: No other lock may
	 * be acquired while holding it. */
	private final ArrayList<FinishedDownload> mFinishedDownloads = new ArrayList<>();

	/**
	 * Runs {@link #processFinishedDownloads()} after {@link #mFinishedDownloads} got a new entry.
	 * Lifecycle like {@link #mDownloadSchedulerThread}, it is set by {@link #start()} before that
	 * one.
	 * Volatile since the callbacks of fred and stop() read it without synchronization. */
	private volatile DelayedBackgroundJob mFinishedDownloadsProcessor
		= MockDelayedBackgroundJob.DEFAULT;

	/**
	 * Key = {@link EditionHint#getURI()} of a download which failed temporarily, value =
	 * {@link System#nanoTime()} until which {@link #run()} must not retry it, see
	 * {@link #TEMPORARY_FAILURE_RETRY_DELAY_MS}.
	 * Not stored in the database: After a restart retrying immediately is fine.
	 * Entries are removed by run() once they have expired.
	 * Guarded by {@link #mLock}. */
	private final HashMap<FreenetURI, Long> mTemporarilyFailedDownloads = new HashMap<>();

	/** {@link #getRunningDownloadCount()} at the end of the last {@link #run()} which was not
	 *  postponed. Volatile as {@link #getDownloadCounts()} reads it without {@link #mLock}. */
	private volatile int mRunningAfterRefill = 0;

	/** Guarded by itself. No other lock may be acquired while holding it, except for the one of
	 *  {@link #mFinishedDownloads}. */
	private final DownloadCountHistory mDownloadCounts;

	/**
	 * Adds a sample to {@link #mDownloadCounts} every
	 * {@link DownloadCountHistory#SAMPLE_INTERVAL_MS}.
	 * Lifecycle like {@link #mFinishedDownloadsProcessor}. */
	private volatile DelayedBackgroundJob mDownloadCountSampler = MockDelayedBackgroundJob.DEFAULT;

	/**
	 * TODO: Code quality: This is incremented inside transactions but not decremented upon
	 * rollback. Fix by computing it from the database contents. E.g. use the number of still queued
	 * EditionHints minus the numbers of succeeded and failed downloads.
	 * On the other hand perhaps it is good to have this as an indicator in the UI: If queued
	 * downloads are rolled back before they are processed that will show up by the other numbers
	 * not adding up to this, which allows users to notice rollbacks. Perhaps a tradeoff would
	 * be to show the difference in the UI.
	 * The same issue may or may not apply to the other statistics.
	 * 
	 * TODO: Code quality: Move the documentation to {@link IdentityDownloaderSlowStatistics} as
	 * that's what external users of the class will run into first, add "@see" here instead.
	 * Also add "@see" to all the other statistics variables below. */
	private int mTotalQueuedDownloadsInSession = 0;

	private int mSucceededDownloads = 0;

	/** @see IdentityDownloaderSlowStatistics#mSkippedDownloads */
	private int mSkippedDownloads = 0;

	private int mFailedTemporarilyDownloads = 0;

	private int mFailedPermanentlyDownloads = 0;
	
	private int mDataNotFoundDownloads = 0;

	private static transient volatile boolean logDEBUG = false;

	private static transient volatile boolean logMINOR = false;

	static {
		Logger.registerClass(IdentityDownloaderSlow.class);
	}


	public IdentityDownloaderSlow(IdentityDownloaderController controller) {
		assert(controller != null);
		
		mWoT = controller.getWebOfTrust();
		
		PluginRespirator pr = mWoT.getPluginRespirator();
		if(pr != null) {
			mClientContext = pr.getNode().clientCore.clientContext;
			mHighLevelSimpleClient = pr.getHLSimpleClient();
		} else { // Unit test
			mClientContext = null;
			mHighLevelSimpleClient = null;
		}
		
		mRequestClient = mWoT.getRequestClient();
		mLock = controller;
		mDB = mWoT.getDatabase();
		mOutputQueue = mWoT.getIdentityFileQueue();
		mDownloads = new ConcurrentHashMap<>(getMaxRunningDownloadCount() * 2);
		mDownloadCounts = new DownloadCountHistory(getMaxRunningDownloadCount());
	}

	/**
	 * Enables processing of the download queue.
	 * Commands enqueued before this was called will be obeyed.
	 * 
	 * Based on {@link SubscriptionManager#start()}, which is related to
	 * {@link IdentityFetcher#start()}, please apply changes there as well. */
	@Override public void start() {
		Logger.normal(this, "start() ...");
		
		synchronized(mWoT) {
		synchronized(mLock) {
		// A transaction block is not necessary: We only do read access.
		/* synchronized(Persistent.transactionLock(mDB)) {
		   try { */
			
			// This is thread-safe guard against concurrent multiple calls to start() / stop() since
			// stop() does not modify the variable and start() is synchronized. 
			if(mDownloadSchedulerThread != MockDelayedBackgroundJob.DEFAULT)
				throw new IllegalStateException("start() was already called!");
			
			if(logDEBUG)
				testDatabaseIntegrity();
			
			// No need to schedule downloads by creating EditionHints, we can keep using the
			// EditionHints of the last run of WoT:
			// We don't delete EditionHints when having started a download from the queue, we only
			// delete them once the download is finished. So the running downloads of the previous
			// session which were aborted during shutdown are not lost, they're still scheduled in
			// the queue.
			// FIXME: What we hereby put into it contradicts the naming of the variable. Perhaps fix
			// this by removing the "InSession" suffix. Optionally introduce a similar separate
			// variable as IdentityFileQueueStatistics.mLeftoverFilesOfLastSession, if only for
			// display on the StatisticsPage?
			mTotalQueuedDownloadsInSession = getQueue().size();
			
			PluginRespirator respirator = mWoT.getPluginRespirator();
			Ticker ticker;
			Runnable jobRunnable;
			Runnable processorRunnable;
			Runnable samplerRunnable;
			
			if(respirator != null) { // We are connected to a node
				ticker = respirator.getNode().getTicker();
				jobRunnable = this;
				processorRunnable = new FinishedDownloadsProcessor();
				samplerRunnable = new DownloadCountSampler();
			} else { // We are inside of a unit test
				Logger.warning(this,
				    "No PluginRespirator available, will never run mDownloadSchedulerThread. "
				  + "This should only happen in unit tests!");
				
				// Generate our own Ticker so we can set mDownloadSchedulerThread to be a real
				// TickerDelayedBackgroundJob. This is better than leaving it be a
				// MockDelayedBackgroundJob because it allows us to clearly distinguish the run
				// state (start() not called, start() called, terminate() called) by checking
				// whether mDownloadSchedulerThread is at the default or not, and if not checking
				// the run state of mDownloadSchedulerThread itself.
				ticker = new PrioritizedTicker(new PooledExecutor(), 0);
				jobRunnable = new Runnable() { @Override public void run() {
					 // Do nothing because:
					 // - We shouldn't do work on custom executors, we should only ever use the main
					 //   one of the node.
					 // - Unit tests execute instantly after loading the WoT plugin, so delayed jobs
					 //   should not happen since their timing cannot be guaranteed to match the
					 //   unit tests execution state.
				}};
				// Unit tests call processFinishedDownloads() manually, for the same reasons.
				processorRunnable = jobRunnable;
				samplerRunnable = jobRunnable;
			}

			mFinishedDownloadsProcessor = new TickerDelayedBackgroundJob(processorRunnable,
				"WoT IdentityDownloaderSlow finished downloads", 0, ticker);
			mDownloadCountSampler = new TickerDelayedBackgroundJob(samplerRunnable,
				"WoT IdentityDownloaderSlow statistics", SAMPLE_INTERVAL_MS, ticker);
			mDownloadCountSampler.triggerExecution();
			
			// Set the volatile mDownloadSchedulerThread after everything which terminate() must
			// cleanup is initialized to ensure that terminate() can use the variable (without
			// synchronization) to check whether cleanup will cover everything.
			mDownloadSchedulerThread = new TickerDelayedBackgroundJob(
				jobRunnable, "WoT IdentityDownloaderSlow", QUEUE_BATCHING_DELAY_MS, ticker);
			
			// If downloads are enqueued from the previous session schedule run() to execute to
			// start them.
			if(mTotalQueuedDownloadsInSession > 0) {
				// Use 0 as delay instead of the QUEUE_BATCHING_DELAY_MS which is > 0 as no network
				// requests are running yet and thus we cannot download any EditionHints which would
				// make sense to batch-process along with the existing ones.
				// (Doing triggerExecution() after the above greenlight for terminate() isn't a
				// problem because terminate will use mDownloadSchedulerThread.waitForTermination()
				// to take account for triggerExecution() maybe being called concurrently.)
				mDownloadSchedulerThread.triggerExecution(0);
			}
		}
		}
		
		Logger.normal(this, "start() finished.");
	}

	/**
	 * Shuts down the IdentityDownloaderSlow by aborting all running downloads and also interrupting
	 * {@link #run()}'s efforts to enqueue more downloads.
	 * The downloads queue will be preserved in the database for the next session. 
	 * Blocking: Once it returns shutdown is guaranteed to be finished.
	 * 
	 * Based on {@link SubscriptionManager#stop()}, which is based on
	 * {@link IdentityFetcher#stop()}, please apply changes there as well. */
	private void stop() {
		Logger.normal(this, "stop() ...");
		
		// The following code intentionally does NOT write to the mDownloadSchedulerThread variable
		// so it does not have to use synchronized(mLock). We do not want to synchronize because:
		// 1) run() is synchronized(mLock), so we would not get the lock until run() is finished.
		//    But we want to call mDownloadSchedulerThread.terminate() immediately while run() is
		//    still executing to make it call Thread.interrupt() upon run() to speed up its
		//    termination. So we shouldn't require acquisition of the lock before
		//    mDownloadSchedulerThread.terminate().
		// 2) Keeping mDownloadSchedulerThread as is makes sure that start() is not possible anymore
		//    so this object can only have a single lifecycle. Recycling being impossible reduces
		//    complexity and is not needed for normal operation of WoT anyway.
		
		
		// Since mDownloadSchedulerThread can only transition from not "not started yet", as implied
		// by the "==" here, to "started" as implied by "!=", but never backwards, is volatile, and
		// is set by start() *after* everything is initialized, this is safe against concurrent
		// start() / stop().
		if(mDownloadSchedulerThread == MockDelayedBackgroundJob.DEFAULT)
			throw new IllegalStateException("start() not called/finished yet!");
		
		// We cannot guard against concurrent stop() here since we don't synchronize, we can only
		// probabilistically detect it by assert(). Concurrent stop() is not a problem though since
		// restarting jobs is not possible: We cannot run into a situation where we accidentally
		// stop the wrong lifecycle. It can only happen that we do cleanup the cleanup which a
		// different thread would have done, but they won't care since all actions below will
		// succeed silently if done multiple times.
		assert !mDownloadSchedulerThread.isTerminated() : "stop() called already";
		
		mDownloadSchedulerThread.terminate();
		try {
			// TODO: Performance: Decrease if it doesn't interfere with plugin unloading. I would
			// rather not though: Plugin unloading unloads the JAR of the plugin, and thus all its
			// classes. That will probably cause havoc if threads of it are still running.
			mDownloadSchedulerThread.waitForTermination(Long.MAX_VALUE);
		} catch (InterruptedException e) {
			// We are a shutdown function, there is no sense in sending a shutdown signal to us.
			Logger.error(this, "stop() should not be interrupt()ed.", e);
		}
		
		// Results of finished downloads which arrive from now on are applied by the loop at the
		// end of this function.
		mFinishedDownloadsProcessor.terminate();
		mDownloadCountSampler.terminate();
		try {
			mFinishedDownloadsProcessor.waitForTermination(Long.MAX_VALUE);
			mDownloadCountSampler.waitForTermination(Long.MAX_VALUE);
		} catch (InterruptedException e) {
			Logger.error(this, "stop() should not be interrupt()ed.", e);
		}

		// Nothing can start downloads anymore so we can now cancel the running ones.
		// We still do need to acquire locks: Downloads may finish concurrently via the onSuccess()
		// and onFailure() callbacks - whose results we apply to the same data structure
		// (mDownloads) as we access now.
		synchronized(mWoT) { // For processFinishedDownloads()
		synchronized(mLock) { // For access of mDownloads
			// Apply the results which are pending already so we don't cancel finished downloads.
			processFinishedDownloads();

			// To prevent modification of mDownloads while we iterate over it we must copy it: While
			// we iterate over it we want to call ClientGetter.cancel() on the entries, but that
			// will call this.onFailure() on the same thread, which will remove the relevant entries
			// from mDownloads.
			ClientGetter[] downloads
				= mDownloads.values().toArray(new ClientGetter[mDownloads.size()]);
			for(ClientGetter download : downloads) {
				if(logMINOR)
					Logger.minor(this, "stop(): Cancelling download: " + download.getURI());
				
				download.cancel(mClientContext);
				
				// We don't need to store the download in the queue database:
				// The code for starting downloads doesn't remove them from the queue.
			}
		}
		}
		
		// For some downloads onFailure() / onSuccess() may have already been in progress while we
		// tried to cancel all downloads above, or fred may call them on a different thread than
		// cancel().
		// Their results are added to mFinishedDownloads and only removed from mDownloads by
		// processFinishedDownloads(), which mFinishedDownloadsProcessor won't run anymore.
		// Thus, to ensure no more onFailure() / onSuccess() are running and all downloads are
		// really gone, we must apply their results here until mDownloads.size() == 0.
		// FIXME: Fix the lack of this in all other WoT/FT classes which start fetches/inserts, and
		// also in fred class TransferThread.
		while(true) {
			synchronized(mWoT) {
			synchronized(mLock) {
				processFinishedDownloads();
				if(mDownloads.size() == 0)
					break;
			}}
			
			try {
				sleep(100);
			} catch (InterruptedException e) {
				throw new RuntimeException("Interrupting stop() to stop doesn't make sense!", e);
			}
		}
		
		mCallback.detach();
		Logger.normal(this, "stop() finished.");
	}

	@Override public void terminate() {
		// terminate() is merely a wrapper around stop() in preparation of the TODO at
		// Daemon.terminate() which requests renaming it to stop().
		stop();
	}

	/**
	 * ATTENTION: For internal use only! TODO: Code quality: Wrap in a private class to hide it like
	 * e.g. {@link IdentityDownloaderFast.DownloadScheduler}. Update the documentation of
	 * {@link #mDownloadSchedulerThread} to reflect that.
	 * 
	 * The actual downloader, also called "download scheduler" in documentation.  
	 * Starts fetches for the head of {@link #getQueue()}.
	 * 
	 * Executed on an own thread after {@link DelayedBackgroundJob#triggerExecution()} was called
	 * on {@link #mDownloadSchedulerThread}. That function is called by this class whenever the
	 * download queue changes, namely when the event handlers of interface
	 * {@link IdentityDownloader} are called on it.
	 * 
	 * Respects {@link Thread#interrupt()} to speed up shutdown, which
	 * {@link DelayedBackgroundJob#terminate()} will make use of. */
	@Override public void run() {
		// Defer scheduling more downloads for a delay of OUTPUT_QUEUE_FULL_DELAY_MS if the output
		// queue contains many files.
		// This is important because when processing our EditionHint database below to look for
		// downloads to start we will skip over any EditionHints about Identitys for which
		// mOutputQueue.containsAnyEditionOf() == true.
		// So the loop will query O(N) useless objects from the database where N is the size of the
		// output queue.
		// To justify that we must keep the N sufficiently small.
		// As a side effect this also keeps disk / memory usage of the queue small.
		//
		// Notice: This is intentionally done *outside* of the below synchronized() blocks even
		// though the size of the queue may be different until we acquire the locks. That is
		// necessary because mOutputQueue.getSize() takes the lock of the queue and for that WoT
		// currently has no locking order convention (to avoid deadlocks) in relation to the locks
		// taken below.
		// The queue potentially growing meanwhile is not an issue because the "Soft" part of the
		// queue size limit is to allow some leeway for already running downloads which may
		// complete after the queue is full already.
		if(mOutputQueue.getSize() > mOutputQueue.getSizeSoftLimit()) {
			if(logMINOR) {
				Logger.minor(this,
					"run(): mOutputQueue too full, not starting new downloads, getSize(): "
					+ mOutputQueue.getSize());
			}
			// FIXME: Use an intelligent delay instead of a fixed one, e.g.:
			// - IdentityFileProcessor computes the average time it takes to process a file, see
			//   IdentityFileProcessor.Statistics.getAverageXMLImportTime().
			//   Multiply the queue size by that to get the time until it will be empty, and use
			//   that as delay.
			// - Refine the above by computing the time until only a small amount of files is left
			//   in the queue and use that as delay. Once the delay is over, and we run here and
			//   see that the queue size is that small, sleep for only 1 second, check if it is
			//   empty now, and if not again sleep 1 second, etc.
			// - Don't do delay-based polling of the queue size but use an event-driven mechanism
			//   where the queue triggers our execution once it is empty enough.
			//   Should be implemented similar to IdentityFileQueue.registerEventHandler() - rename
			//   that function to be more descriptive and thus distinguish the both then.
			mDownloadSchedulerThread.triggerExecution(OUTPUT_QUEUE_FULL_DELAY_MS);
			mMaxRunningDownloads.onRefillPostponed();
			// FIXME: Trigger immediate execution of the IdentityFileProcessor so the files in the
			// queue go away instead of sitting there for the whole of its batching delay.
			return;
		}
		
		synchronized(mWoT) {
		synchronized(mLock) {
			if(logMINOR) Logger.minor(this, "run()...");

			// Not necessary as mFinishedDownloadsProcessor does it, but gives an accurate
			// getRunningDownloadCount() in case it didn't get the locks yet.
			processFinishedDownloads();
			
			int runningBefore = getRunningDownloadCount();
			mMaxRunningDownloads.onRefillStarted(runningBefore,
				NANOSECONDS.toMillis(System.nanoTime()));
			
			// We don't have to take a database transaction lock:
			// We don't write anything to the database here.
			// We nevertheless try/catch to re-schedule the thread for execution in case of
			// unexpected exceptions being thrown: Keeping downloads running is important to
			// ensure WoT keeps working, some defensive programming cannot hurt.
			try {
				int maxDownloads = getMaxRunningDownloadCount();
				int downloadsToSchedule = maxDownloads - runningBefore;
				// Check whether we actually need to do something before the expensive getQueue().
				// TODO: Performance: Measure how many downloads we schedule on average to see if
				// only scheduling new downloads if downloadsToSchedule is significantly above 0
				// would make sense, e.g. if it is > 50% of getMaxRunningDownloadCount().
				// That may make sense because mDownloadSchedulerThread.triggerExecution() is called
				// every time a single new EditionHint stored to the database, and there are many
				// new ones during bootstrapping of WoT.
				// So the scheduler might be woken up much more often than is necessary and thus do
				// the getQueue() database query too often to justify the overhead.
				if(downloadsToSchedule <= 0)
					return;
				
				// Key = Identity.getID()
				HashSet<String> identitiesToIgnore = new HashSet<>(maxDownloads * 2);
				
				// Only run one download per Identity at once by adding all existing downloads to
				// identitiesToIgnore.
				// This is necessary because:
				// - it can easily occur that we have many EditionHints in the queue for the
				//   same Identity which all have almost the same EditionHint.getPriority()
				//   value = will be next to each other in the queue, so we would end up trying
				//   to download lots of hints for the same Identity at once which:
				//   - doesn't make sense because the first of them may have a higher edition
				//     than all the others and we're only interested in the highest edition.
				//   - blocks the download of other identities.
				//   So by ignoring identities which already are being downloaded, identities are
				//   approximately downloaded in a round-robin and thus more fair fashion.
				// - A single identity will have a rather constant trust list probably, downloading
				//   different versions of it won't yield many different trustees.
				//   So for the round-robin fashion it is imaginable that for new users this yields
				//   a faster discovery of all remote identities because the more trust lists we
				//   download from different identities the higher the chance of discovering new
				//   ones in them.
				// - Because we download more diverse trust lists we also might get more fresh hints
				//   from the more various Identitys we download and thus a higher chance of
				//   avoiding usage of obsolete edition hints, i.e. hints for editions which
				//   are lower than the actual most recent edition of an Identity.
				//   (This is a weak conclusion though because EditionHint.getPriority(), which
				//   sorts our download queue, uses the hint's date as the first sorting key so old
				//   hints will be deferred anyway.
				//   Notice that even though currently this is the date when they were gathered from
				//   trust lists and thus is mostly the same for new databases and thereby the
				//   deferring is voided, in a near update remote Identitys will be allowed to
				//   propagate the date on which they observed a hint to ensure usage of old hints
				//   is indeed deferred. Nevertheless lets document this here for future
				//   considerations.)
				// (We could avoid having to ignore the Identitys here by instead ensuring that
				// no EditionHints are stored which have almost the same priority as others.
				// However ignoring them here is a lot easier than changing the storage
				// logic across the whole class, especially considering that we would have to
				// restore the non-stored hints from the Identity's received Trusts as soon as
				// the single stored one fails to download or gets deleted due to a trust
				// change.)
				// TODO: Performance: Key mDownloads by the ID of the Identity, not the URI of
				// the specific edition being downloaded, so we can replace this loop with
				// identitiesToIgnore.addAll(mDownloads.keySet()).
				for(FreenetURI u : mDownloads.keySet()) {
					// FIXME: Performance: We don't need URI validation here.
					identitiesToIgnore.add(
						IdentityID.constructAndValidateFromURI(u).toString());
				}
				
				long now = System.nanoTime();
				for(Iterator<Long> i = mTemporarilyFailedDownloads.values().iterator();
						i.hasNext(); ) {
					
					if(i.next() - now <= 0)
						i.remove();
				}
				
				int ignoredHints = 0;
				int ignoredIdentitysDueToOutputQueue = 0;
				ArrayList<EditionHint> hintsOfIneligibleSources = new ArrayList<>();
				for(EditionHint h : getQueue()) {
					// The source of a hint can lose the right to give hints while it stays
					// eligible for download, e.g. if its capacity drops to 0 but its Score stays
					// >= 0. storeScoresChangedCommandWithoutCommit() deletes its hints then, so
					// this shouldn't happen. But skipping them here, and deleting them below, is
					// cheap and keeps the downloads safe against bugs of that.
					if(!shouldAcceptHintsOf(h.getSourceIdentity())) {
						hintsOfIneligibleSources.add(h);
						++ignoredHints;
						continue;
					}
					
					// Test if our logic of storing only eligible EditionHints is correct.
					assert(shouldDownload(h.getTargetIdentity()));
					assert(h.getEdition() > h.getTargetIdentity().getLastFetchedEdition());
					
					String targetIdentityID = h.getTargetIdentityID();
					// FIXME: This doesn't seem to work, I've seen the following two downloads
					// being in progress on the StatisticsPage:
					// 65 	2019-11-16 01:00:00 	40 	1 	Not downloaded yet@ABAUB... 	47 	xor@QeTBV...
					// 66 	2019-11-16 01:00:00 	40 	1 	Not downloaded yet@ABAUB... 	47 	zidel@D3MrA...
					// I.e. the same edition of the same identity was being downloaded twice.
					// I had also confirmed that it is indeed the same identity, not just the IDs
					// both starting with ABAUB.
					// I didn't have assertions enabled so it wasn't caught by the assert() in
					// download(), which it probably would have been.
					// EDIT: This is merely an UI issue of StatisticsPage:
					// It marks any EditionHint as running download whose target URI is being
					// downloaded - but multiple EditionHints can point to the same URI if they
					// point to the same edition of a single Identity.
					if(identitiesToIgnore.contains(targetIdentityID)) {
						++ignoredHints;
						continue;
					}
					
					// Back off from retrying a download which failed temporarily, see
					// TEMPORARY_FAILURE_RETRY_DELAY_MS. (Other editions of the same Identity may
					// be tried meanwhile.)
					if(mTemporarilyFailedDownloads.containsKey(h.getURI())) {
						++ignoredHints;
						continue;
					}
					
					// Don't start another download for an Identity for which we already downloaded
					// an edition to disk but merely not imported it yet.
					// This is strictly necessary to avoid downloading the same edition over and
					// over again while it is pending import:
					// When a download finishes we cannot delete the EditionHint which triggered it
					// from the download queue right away (see onSuccess() and the documentation
					// there).
					// Instead the hint will stay in the queue until the IdentityFileProcessor
					// imports the edition from disk - and it delays that for 1 minute for batch
					// processing typically, so much re-downloading could happen during that time.
					//
					// In addition this has the same positive effects as those of ignoring Identitys
					// for which there is a running download, they had been explained in a long
					// comment some lines above.
					if(mOutputQueue.containsAnyEditionOf(h.getURI())) {
						// Opportunistically cache `containsAnyEditionOf() == true` via our
						// identitiesToIgnore HashSet so we can skip further EditionHints for the
						// same Identity without using mOutputQueue.containsAnyEditionOf().
						// This is good because containsAnyEditionOf() possibly accesses the
						// filesystem and thereby may be rather slow as compared to HashSet.
						// (containsAnyEditionOf() == false needs not to be cached because we'll
						// start downloading such Identitys below and then add them to
						// identitiesToIgnore to only run one download per Identity. So the next
						// iteration of this loop won't even reach the point of checking
						// containsAnyEditionOf() for those Identitys.)
						identitiesToIgnore.add(targetIdentityID);
						++ignoredIdentitysDueToOutputQueue;
						
						++ignoredHints;
						continue;
					}
					
					try {
						download(h);
						identitiesToIgnore.add(targetIdentityID);
						if(--downloadsToSchedule <= 0)
							break;
					} catch(FetchException e) {
						Logger.error(this, "run(): FetchException for: " + h, e);
					}
					
					if(currentThread().isInterrupted()) {
						Logger.normal(this, "run(): Received interrupt, aborting.");
						break;
					}
				}
				
				if(hintsOfIneligibleSources.size() > 0)
					deleteHintsOfIneligibleSourcesAndCommit(hintsOfIneligibleSources);
				
				if(logMINOR) {
					// If this gets too large as compared to the number of started downloads we're
					// doing excessive I/O:
					// Then we're querying very many hints from the database for getting little
					// useful ones.
					// This issue is what we're trying to limit by obeying
					// mOutputQueue.getSizeSoftLimit() at the beginning of the function.
					Logger.minor(this, "run(): Ignored hints: " + ignoredHints);
					
					Logger.minor(this,
						"run(): Ignored Identitys due to IdentityFileQueue.containsAnyEditionOf(): "
						+ ignoredIdentitysDueToOutputQueue);
				}
			} catch(RuntimeException | Error e) {
				// Not necessary as we don't write anything to the database
				/* Persistent.checkedRollback(mDB, this, e); */
				
				Logger.error(this, "Error in run()! Retrying later...", e);
				mDownloadSchedulerThread.triggerExecution(QUEUE_BATCHING_DELAY_MS);
			} finally {
				mRunningAfterRefill = getRunningDownloadCount();
				mMaxRunningDownloads.onRefillFinished(mRunningAfterRefill,
					NANOSECONDS.toMillis(System.nanoTime()));
				// More than the maximum can be running if it was lowered.
				assert(mRunningAfterRefill <= max(runningBefore, getMaxRunningDownloadCount()));
				// There is intentionally no assert(getRunningDownloadCount() <= getQueue().size()):
				// A running download can legitimately have no hint in the queue anymore, so the
				// number of running downloads can exceed the queue size: onNewEditionImported()
				// deletes the hints of an edition which a different IdentityDownloader imported
				// meanwhile, and it does not cancel our download of it (see the comment there).
				// The assert() used to fail in practice. (Also getQueue() is an expensive query.)
				
				if(logMINOR) Logger.minor(this, "run() finished.");
			}
		}
		}
	}

	/**
	 * Deletes the given hints, whose source is not allowed to give hints anymore as per
	 * {@link #shouldAcceptHintsOf(Identity)}, and cancels their running downloads unless a
	 * different source gave a hint for the same edition.
	 * For use by {@link #run()}, which explains why this is necessary.
	 * 
	 * Must be called while synchronized on {@link #mWoT} and {@link #mLock}. */
	private void deleteHintsOfIneligibleSourcesAndCommit(ArrayList<EditionHint> hints) {
		synchronized(Persistent.transactionLock(mDB)) {
			try {
				ArrayList<EditionHint> withRunningDownload = new ArrayList<>();
				for(EditionHint h : hints) {
					Logger.normal(this, "Deleting hint of Identity which isn't allowed to give "
						+ "hints anymore: " + h);
					if(isDownloadInProgress(h))
						withRunningDownload.add(h);
					h.deleteWithoutCommit();
					--mTotalQueuedDownloadsInSession;
				}
				cancelDownloadsOfDeletedHints(withRunningDownload);
				Persistent.checkedCommit(mDB, this);
			} catch(RuntimeException | Error e) {
				Persistent.checkedRollback(mDB, this, e);
				// The hints will be retried at the next run(), which our caller schedules
				throw e;
			}
		}
	}

	/** You must synchronize upon {@link #mLock} when using this! */
	private int getRunningDownloadCount() {
		return mDownloads.size();
	}

	/**
	 * Number of SSK requests for USK {@link EditionHint}s which this downloader will do in
	 * parallel.
	 * It is adapted to how many are still running when {@link #run()} starts new ones, see
	 * {@link AdaptiveDownloadLimit} (Mantis 7117 / GitHub issue #31).
	 * Thus it can change whenever run() is executed. Does not need any lock of WoT.
	 * 
	 * Alternatives which were not chosen:
	 * - Asking the load management code of fred how many SSK requests it can currently handle: It
	 *   has no such function for plugins. And it isn't needed to not overload the network because
	 *   fred applies its load management to our requests anyway.
	 * - Making this configurable on the WoT web interface: Users can hardly know a good value. */
	public int getMaxRunningDownloadCount() {
		return mMaxRunningDownloads.get();
	}

	/** @see #DOWNLOAD_REFILL_THRESHOLD */
	public int getMinRunningDownloadCount() {
		int maxDownloads = getMaxRunningDownloadCount();
		
		if(maxDownloads == 0)
			return 0;
		
		// Integer division by the threshold would result in 0 for a very low maximum. Thus return
		// at least 1.
		return max(1, maxDownloads / DOWNLOAD_REFILL_THRESHOLD);
	}

	/** Must be called while synchronized on {@link #mLock}
	 *  = {@link WebOfTrust#getIdentityDownloaderController()} */
	public boolean isDownloadInProgress(EditionHint h) {
		return mDownloads.containsKey(h.getURI());
	}

	/** True if this class would accept {@link EditionHint}s which the given Identity has
	 *  propagated into the queue of hints to download.
	 *  Those are hints where:
	 *  - {@link EditionHint#getSourceIdentity()} == the given Identity
	 *  - and the given Identity is eligible for download not just by us but in WoT's global terms
	 *    for all IdentityDownloader implementations according to
	 *    {@link WebOfTrust#shouldFetchIdentity(Identity)} (if it weren't eligible then its hints
	 *    should not be possible to be obtain anyway).
	 *  - and the given Identity has sufficient capacity as compared to
	 *    {@link EditionHint#MIN_CAPACITY}.
	 *  
	 *  TODO: Code quality: Has been added after most of the class had been written already. Its
	 *  code is thus probably duplicated across the class and should be replaced by calls to this.
	 *  TODO: Code quality: Add a version of this which only consumes a capacity and use it in
	 *  XMLTransformer instead of hardcoding the logic there. (It also won't be necessary there to
	 *  check shouldFetchIdentity() because shouldFetchIdentity() will be true for all identities
	 *  which XMLTransformer obtains hints of because XML is only downloaded for precisely those
	 *  Identities for which shouldFetchIdentity() is true.)
	 *  
	 *  Must be called while synchronized on {@link #mWoT}. */
	private boolean shouldAcceptHintsOf(Identity i) {
		boolean hasEnoughCapacity;
		try {
			hasEnoughCapacity = mWoT.getBestCapacity(i) >= EditionHint.MIN_CAPACITY;
		} catch (NotInTrustTreeException e) {
			hasEnoughCapacity = false;
		}
		
		if(hasEnoughCapacity) {
			// No need to check mWoT.shouldFetchIdentity(i) to return false if it is false:
			// We hereby only return true if the capacity is > 0, and if an Identity has
			// capacity > 0 then shouldFetchIdentity() will always be true.
			// FIXME: It is dangerous to only assert() that it will stay like this because both the
			// JavaDoc of this function as well as the related JavaDoc at class level promises that
			// the function does check shouldFetchIdentity(). Either do check it or remove those
			// promises.
			assert(EditionHint.MIN_CAPACITY > 0);
			assert(mWoT.shouldFetchIdentity(i));
			return true;
		} else
			return false;
	}

	/** True if this class would accept {@link EditionHint}s which have this Identity as
	 *  {@link EditionHint#getTargetIdentity()} into its queue of hints to download.
	 *  
	 *  TODO: Code quality: Has been added after most of the class had been written already. Its
	 *  code is thus probably duplicated across the class and should be replaced by calls to this.
	 *  
	 *  Must be called while synchronized on {@link #mWoT}. */
	private boolean shouldDownload(Identity i) {
		return mWoT.shouldFetchIdentity(i);
	}

	/** True if a new {@link EditionHint} which has the given Identity as
	 *  {@link EditionHint#getTargetIdentity()} shall be stored into our download queue.
	 *  
	 *  Same as {@link #shouldDownload(Identity)} except for {@link OwnIdentity}s:
	 *  We are the authority about the editions of an OwnIdentity, we insert them, so hints about
	 *  it from remote trust lists are not stored. Such a hint is only useful while the
	 *  OwnIdentity is being restored by {@link WebOfTrust#restoreOwnIdentity(FreenetURI)}, i.e.
	 *  until the edition it was restored with has been downloaded: Then its
	 *  {@link Identity#getCurrentEditionFetchState()} is {@link FetchState#NotFetched}.
	 *  (A created OwnIdentity is {@link FetchState#Fetched}, the edition of its URI is the one
	 *  we will insert.)
	 *  Hints which were stored while the OwnIdentity was being restored are not deleted once it
	 *  is restored: Hints for newer editions than the one it was restored with may still be
	 *  useful, as the user may have provided an outdated edition.
	 *  
	 *  Must be called while synchronized on {@link #mWoT}. */
	private boolean shouldStoreHintsAbout(Identity i) {
		if(i instanceof OwnIdentity && i.getCurrentEditionFetchState() != FetchState.NotFetched)
			return false;
		
		return shouldDownload(i);
	}

	/**
	 * Must be called while synchronized on {@link #mLock}.
	 * Must not be called if {@link #isDownloadInProgress(EditionHint)} == true.*/
	private void download(EditionHint h) throws FetchException {
		assert(!isDownloadInProgress(h));
		
		FreenetURI fetchURI = h.getURI();
		assert(fetchURI.isSSK());
		
		FetchContext fetchContext = mHighLevelSimpleClient.getFetchContext();
		// Because archives can become huge and WoT does not use them, we should disallow them.
		// See JavaDoc of the variable.
		fetchContext.maxArchiveLevels = 0;
		// EditionHints can maliciously point to inexistent editions so we only do one download
		// attempt. (The retry-count does not include the first attempt.)
		fetchContext.maxSplitfileBlockRetries = 0;
		fetchContext.maxNonSplitfileRetries = 0;
		fetchContext.maxOutputLength = XMLTransformer.MAX_IDENTITY_XML_BYTE_SIZE;
		short fetchPriority = DOWNLOAD_PRIORITY;
		
		if(logMINOR)
			Logger.minor(this, "Downloading: " + fetchURI + " from: " + h);
		
		ClientGetter getter = mHighLevelSimpleClient.fetch(
			fetchURI,
			fetchContext.maxOutputLength,
			mCallback,
			fetchContext,
			fetchPriority);
		
		ClientGetter g = mDownloads.put(fetchURI, getter);
		assert(g == null);
	}

	/** @return {@link WebOfTrust#getRequestClient()} */
	@Override public RequestClient getRequestClient() {
		return mRequestClient;
	}

	@Override public void onSuccess(FetchResult result, ClientGetter state) {
		FreenetURI uri = null;
		Bucket bucket = null;
		InputStream inputStream = null;
		boolean queued = false;
		
		try {
			// Must be the first statement in the try{} to ensure the Bucket is freed by the
			// finally{} block even if anything else fails (Mantis 6947 / GitHub issue #10).
			bucket = result.asBucket();
			uri = state.getURI();
			
			if(logMINOR)
				Logger.minor(this, "onSuccess(): Downloaded Identity: " + uri);
			
			inputStream = bucket.getInputStream();
			
			// Thanks to IdentityFileQueue we do NOT have to take mLock while consuming the
			// InputStream:
			// The queue exists to allow delaying import of the IdentityFileStream into the db4o
			// database by serializing it to disk and having the separate thread of
			// IdentityFileProcessor do the importing.
			// This was implemented because download of IdentityFiles is usually faster than
			// their processing and happens in parallel, so possibly many threads would call this 
			// function here concurrently - but processing requires mLock so hundreds of threads
			// would stall here if we did the processing in this function already.
			//
			// IdentityFileStream currently does not need to be close()d so we don't store it
			// FIXME: It is very unsafe to assume the stream implementation won't be changed to
			// need closure, just close it here anyway.
			mOutputQueue.add(new IdentityFileStream(uri, inputStream));
			queued = true;
			
			// Naively we now would delete any EditionHints from the download queue which are lower
			// than or equal to the edition we've just downloaded:
			/*
				int deletedHints = deleteEditionHintsAndCommit(uri, true, null);
				if(deletedHints > 1) {
					synchronized(mLock) {
						mSkippedDownloads += deletedHints - 1;
					}
				}
			*/
			// But we instead defer this to onNewEditionImported(), which is called when the
			// downloaded edition is imported by the IdentityFileProcessor.
			// This is well justified:
			// 
			// Doing deleteEditionHintsAndCommit() here would break the convention of not relying on
			// any disk storage to be reliable except the database in order to keep the database
			// consistent, which would break the ACID properties of the database:
			// If the mOutputQueue would get its files deleted after the call (which not only the
			// user or power loss could cause, but also normal operation of IdentityFileQueue
			// implementations! - see its JavaDoc) then we wouldn't try downloading the the
			// missing files again because their EditionHints are gone.
			// This would mean WebOfTrust.db4o isn't self-contained anymore, which in turn would
			// cause our backup and defrag code and users to also have to copy the queue directory
			// for backup purposes, not just the database.
			// Copying a whole directory hierachy instead of just a database file is a non-trivial
			// operation which can also be interrupted at an arbitrary incompleteness so then
			// validating if a backup is valid would also be more complex.
			// And then we still haven't even dealt with the implications of perhaps someday
			// IdentityFileDiskQueue being replaced with IdentityFileMemoryQueue for some users
			// (e.g. those without a SSD or with a cheap SSD which mustn't be written to much) - it
			// would lose **all** of its contents upon power loss.
			// 
			// There are two potential fixes:
			// 1. Ensure the above mOutputQueue.add() does fsync before returning.
			//    This doesn't fix the backup code though and is still not 100% theoretically
			//    precise because it doesn't take account for other types of transactional
			//    decoherence between the database and the IdentityFileQueue besides the already
			//    mentioned ones, e.g. filesystem corruption which causes the queue directory to be
			//    lost *after* the fsync. (Notice that saying "But the filesystem could also cause
			//    corruption in the database file!" is not an argument against this: The database
			//    implementation can contain checksums and other mechanisms to ensure the ACID
			//    properties of transactions. Outside files such as our output queue which aren't
			//    visible to the database code cannot be guarded by the database code.)
			//    It also wouldn't work with IdentityFileMemoryQueue.
			//    Further fsync is an expensive operation as it prevents write caching.
			// 2. Don't do the deleteEditionHintsAndCommit() here but when actually importing the
			//    IdentityFile from the IdentityFileQueue mOutputQueue - which is the fix I've
			//    decided to use via the new onNewEditionImported() callback of our interface
			//    IdentityDownloader.
			//    It is called by WoT upon import of the IdentityFile from the queue and its
			//    implementation in this class then looks at the new value of
			//    Identity.getLastFetchedEdition() to call deleteEditionHints() accordingly (it
			//    uses the non-*AndCommit() version because the callback is part of a transaction
			//    which is started by XMLTransformer and ought to be committed by it).
			//    To prevent the mDownloadSchedulerThread from starting a download for the same
			//    edition again while it is still queued for processing code was added to it which
			//    before starting a download checks mOutputQueue.containsAnyEditionOf() for whether
			//    any edition of the particular Identity was downloaded but not processed yet.
			//    New downloads are not started for Identitys of which an edition is pending
			//    processing.
			//    Further advantages beyond ACID of this approach are:
			//    - it also allows IdentityDownloader implementations to tell each other when one of
			//      them has found a new edition, which is necessary anyway to ensure they don't
			//      duplicate each other's efforts.
			//      E.g. if IdentityDownloaderFast downloads an edition, our onNewEditionImported()
			//      will deleteEditionHints() upon the hints older than that edition.
			//    - it allows onSuccess() to keep obeying the concept of not taking the mLock
			//      which was explained earlier in the function. That prevents the potential issue
			//      of hundreds of threads stalling in onSuccess() due to contention of the lock.
			//    - Checking mOutputQueue.containsAnyEditionOf() before starting a download and
			//      not starting downloads for which it is true would be necessary to prevent
			//      downloading the same editions over and over again **even if** onSuccess() still
			//      did deleteEditionHintsAndCommit():
			//      Once an edition was downloaded and we would've deleted the EditionHints to it
			//      with deleteEditionHintsAndCommit() here, the hints for the edition could be
			//      stored again and thus downloaded again if we meanwhile imported the trust list
			//      of a different Identity and obtained the affected hints from it:
			//      storeNewEditionHintCommandWithoutCommit() will accept any hints which are newer
			//      than the Identity.getLastFetchedEdition() as stored in the database.
			//      But it will take some time for its edition in the database to match what we've
			//      just downloaded because importing new editions usually is much slower than
			//      downloading them (due to the resulting Trust/Score computations).
			//
			// Thereby I strongly prefer approach 2 and have implemented it.
		} catch (IOException | Error | RuntimeException e) {
			Logger.error(this, "onSuccess(): Failed for URI: " + uri, e);
		} finally {
			Closer.close(inputStream);
			Closer.close(bucket);
			
			// The statistics etc. are not updated here but by processFinishedDownloads() to not
			// wait for mLock: The IdentityFileProcessor and WoT's Score computation may hold the
			// lock for a long time, and the purpose of the IdentityFileQueue is to not stall
			// downloads meanwhile.
			// If storing failed, e.g. due to lack of disk space, the hint was kept so the
			// download will be retried, so it is counted as a temporary failure, and the
			// retry is delayed like for other temporary failures.
			onDownloadFinished(new FinishedDownload(state, uri,
				queued ? DownloadResult.SUCCEEDED : DownloadResult.FAILED_TEMPORARILY, null));
		}
	}

	@Override public void onNewEditionImported(Identity identity) {
		if(logMINOR)
			Logger.minor(this, "onNewEditionImported() for " + identity + " ...");
		
		FreenetURI uri = identity.getRequestURI();
		assert(uri.getEdition() == identity.getLastFetchedEdition());
		
		int deletedHints = deleteEditionHints(uri, true, null);
		assert(deletedHints > 0
		    || deletedHints == 0 /* A different IdentityDownloader downloaded it. */);
		
		if(deletedHints > 1)
			mSkippedDownloads += deletedHints - 1;
		
		// We don't have to try to cancel a potentially running download for e.g. a less recent
		// edition because in theory there can be no other running download of this Identity at
		// this point: While there is a succeeded download of an Identity in the IdentityFileQueue
		// waiting for processing - which there was, as we're processing it here - the
		// IdentityDownloaderSlow must not start any further downloads for the Identity. (See the
		// documentation in onSuccess() for why that is the case).
		//
		// Given that it would be tempting to add code similar to:
			/* assert(!mDownloads.containsAnyDownloadForTheGivenIdentity()); */
		// But that assert() would not be valid:
		// A different IdentityDownloader implementation might start a download for the Identity
		// while we are already running one, and that download might yield a new edition being
		// imported concurrently and hence this function here being called in a state where the
		// assert would fail because we do have a running download for the Identity.
		// Still we don't try to cancel such downloads because the set of Identitys which the
		// current only other IdentityDownloader implementation - IdentityDownloaderFast - downloads
		// is small so the probability of this condition occurring is too low to justify checking
		// mDownloads at every call to this function.
		// Instead the unnecessarily re-downloaded edition will be discarded by the XMLTransformer
		// during import.
		
		if(logMINOR)
			Logger.minor(this, "onNewEditionImported() finished.");
	}

	@Override public void onFailure(FetchException e, ClientGetter state) {
		FreenetURI uri = null;
		DownloadResult result = DownloadResult.UNKNOWN_FAILURE;
		
		try {
			uri = state.getURI();
			
			if(e.isDNF()) {
				Logger.warning(this,
					"Download failed with DataNotFound, bogus EditionHint? URI: " + uri);
				
				// Someone gave us a fake EditionHint to an edition which doesn't actually exist
				// -> Doesn't make sense to retry.
				result = DownloadResult.DATA_NOT_FOUND;
				
				// FIXME: Punish the publisher of the bogus hint
				// NOTICE: Hints for edition 0 must not be punished: Old WoT versions (build0020,
				// build0021 and branch "next") publish edition 0 for trustees which they never
				// downloaded.
			} else if(e.getMode() == FetchExceptionMode.CANCELLED) {
				if(logMINOR)
					Logger.minor(this, "Download cancelled: " + uri);
					
				// This happening is a normal part of terminate()ing -> Don't delete the hint
				result = DownloadResult.CANCELLED;
			} else if(e.isDefinitelyFatal()) {
				Logger.error(this, "Download failed fatally, possibly due to corrupt remote data: "
					+ uri, e);
				
				// isDefinitelyFatal() includes post-download problems such as errors in the archive
				// metadata so we must delete the hint to ensure it doesn't clog the download queue.
				result = DownloadResult.FAILED_PERMANENTLY;
			} else if(e.isFatal()) {
				Logger.error(this, "Download failed fatally: " + uri, e);
				
				// isFatal() includes temporary problems such as running out of disk space.
				// Thus don't delete the hint so we can try downloading it again. 
				result = DownloadResult.FAILED_TEMPORARILY;
				// FIXME: It probably would be more safe to replace usage of fred's isFatal(),
				// and also the above usage of isDefinitelyFatal(), with code of our own which
				// contains a switch() to handle *all* FetchException failure modes:
				// That would ensure we don't constantly retry fetching something which cannot be
				// fetched because we didn't inspect fred's isFatal() implementation well enough or
				// because someone changes it.
				// It would also ensure we do retry stuff which should be retried.
			} else {
				Logger.warning(this, "Download failed non-fatally: " + uri, e);
				
				// What remains here is problems such as lack of network connectivity so we must
				// not delete the hint as retrying will likely work.
				result = DownloadResult.FAILED_TEMPORARILY;
			}
		} catch(Error | RuntimeException e2) {
			Logger.error(this, "onFailure(): Double fault for: " + uri, e2);
		} finally {
			onDownloadFinished(new FinishedDownload(state, uri, result, e));
		}
	}
				
	/** The result of a download, as passed by {@link FinishedDownload} from the callbacks of fred
	 *  to {@link IdentityDownloaderSlow#processFinishedDownloads()}. */
	private enum DownloadResult {
		/** The edition was stored to the {@link IdentityDownloaderSlow#mOutputQueue}. */
		SUCCEEDED,
		/** Deletes the hints for the edition. */
		DATA_NOT_FOUND,
		/** E.g. corrupt data. Deletes the hints for the edition. */
		FAILED_PERMANENTLY,
		/** Keeps the hints. */
		CANCELLED,
		/** Keeps the hints, the download is retried after
		 *  {@link IdentityDownloaderSlow#TEMPORARY_FAILURE_RETRY_DELAY_MS}. Includes downloads which
		 *  succeeded but could not be stored to the IdentityFileQueue. */
		FAILED_TEMPORARILY,
		/** onFailure() failed to determine the result. Keeps the hints. */
		UNKNOWN_FAILURE
	}

	/** A download which fred has finished, see {@link IdentityDownloaderSlow#mFinishedDownloads}.
	 *  Not stored in the database. */
	private static final class FinishedDownload {
		final ClientGetter mDownload;
		
		/** Null if {@link ClientGetter#getURI()} failed. */
		final FreenetURI mURI;
		
		final DownloadResult mResult;
		
		/** Null if the download succeeded. */
		final FetchException mFailure;
		
		FinishedDownload(ClientGetter download, FreenetURI uri, DownloadResult result,
				FetchException failure) {
			mDownload = download;
			mURI = uri;
			mResult = result;
			mFailure = failure;
		}
	}

	/**
	 * Called by the callbacks of fred when a download has finished. Must not acquire any lock
	 * besides {@link #mFinishedDownloads}, see its JavaDoc.
	 * 
	 * Exception: If the calling thread holds the locks of {@link #mWoT} and {@link #mLock}
	 * already, the result is applied at once, as these callbacks used to do. That is the case
	 * when WoT cancels a download itself, e.g. by {@link #stop()} or
	 * {@link #storeAbortFetchCommandWithoutCommit(Identity)}: fred calls onFailure() on the thread
	 * which calls {@link ClientGetter#cancel(ClientContext)}, and those functions expect the
	 * download to be removed from {@link #mDownloads} once cancel() returns.
	 * Only the given result is applied then, not the pending ones of other threads: The caller
	 * may be in the middle of a transaction, which applying a DataNotFound would commit. */
	private void onDownloadFinished(FinishedDownload d) {
		if(Thread.holdsLock(mWoT) && Thread.holdsLock(mLock)) {
			processFinishedDownload(d);
			return;
		}

		synchronized(mFinishedDownloads) {
			mFinishedDownloads.add(d);
		}
		mFinishedDownloadsProcessor.triggerExecution(0);
	}

	/**
	 * Applies the results of the downloads in {@link #mFinishedDownloads}, in the order in which
	 * they finished: Updates the statistics, removes the downloads from {@link #mDownloads},
	 * deletes the hints of editions which cannot be downloaded, and schedules {@link #run()} to
	 * start further downloads or to retry the temporarily failed ones.
	 * 
	 * Acquires the locks of {@link #mWoT} and {@link #mLock}, and the database transaction lock
	 * if hints are deleted.
	 * Package-private for unit tests: They don't run the {@link #mFinishedDownloadsProcessor}, see
	 * {@link #start()}. */
	void processFinishedDownloads() {
		synchronized(mWoT) {
		synchronized(mLock) {
			while(true) {
				FinishedDownload d;
				synchronized(mFinishedDownloads) {
					if(mFinishedDownloads.isEmpty())
						return;
					d = mFinishedDownloads.remove(0);
				}
				processFinishedDownload(d);
			}
		}}
	}

	/** Must be called while synchronized on {@link #mWoT} and {@link #mLock}. */
	private void processFinishedDownload(FinishedDownload d) {
		FreenetURI uri = d.mURI;
		
		try {
			switch(d.mResult) {
				case SUCCEEDED:
					++mSucceededDownloads;
					break;
				case DATA_NOT_FOUND:
					++mFailedPermanentlyDownloads;
					++mDataNotFoundDownloads;
					dequeueNotDownloadableEdition(uri, d.mFailure);
					break;
				case FAILED_PERMANENTLY:
					++mFailedPermanentlyDownloads;
					dequeueNotDownloadableEdition(uri, d.mFailure);
					break;
				case FAILED_TEMPORARILY:
					++mFailedTemporarilyDownloads;
					break;
				case CANCELLED:
				case UNKNOWN_FAILURE:
					break;
				default:
					throw new IllegalStateException("Unknown result: " + d.mResult);
			}
		} catch(Error | RuntimeException e) {
			Logger.error(this, "processFinishedDownload(): Failed for: " + uri, e);
		} finally {
			ClientGetter removed = (uri != null ? mDownloads.remove(uri) : null);
			assert(d.mDownload == removed);
			
			if(d.mResult == DownloadResult.FAILED_TEMPORARILY) {
				backOffFromRetrying(uri);
			} else if(mDownloads.size() < getMinRunningDownloadCount()) {
				// Schedule new downloads. Intentionally don't not do that if the failure mode
				// is CANCELLED, i.e. if we are shutting down:
				// The shutdown function stop() will disable mDownloadSchedulerThread anyway,
				// so we don't need to introduce additional check here which would get executed
				// during the whole uptime only for being useful for a finite amount of
				// executions during shutdown.
				mDownloadSchedulerThread.triggerExecution(0);
			}
		}
	}

	/** Runs {@link IdentityDownloaderSlow#processFinishedDownloads()} on
	 *  {@link IdentityDownloaderSlow#mFinishedDownloadsProcessor}. */
	private final class FinishedDownloadsProcessor implements PrioRunnable {
		@Override public void run() {
			processFinishedDownloads();
		}

		@Override public int getPriority() {
			return DOWNLOADER_THREAD_PRIORITY;
		}
	}

	/**
	 * Prevents {@link #run()} from retrying the download of the given URI, which failed
	 * temporarily, for {@link #TEMPORARY_FAILURE_RETRY_DELAY_MS}, and schedules run() for when
	 * that delay is over.
	 * Without this the download scheduler would busy-loop on downloads which keep failing, e.g.
	 * due to lack of disk space: Their hint is kept and thus would be at the head of the queue
	 * again. Not triggering run() immediately is not enough as other downloads finishing trigger
	 * it. Scheduling run() for when the delay is over is necessary even if many other downloads
	 * are running as they may also be failing.
	 * 
	 * Must be called while synchronized on {@link #mLock}. */
	private void backOffFromRetrying(FreenetURI uri) {
		if(uri != null) {
			long delay = MILLISECONDS.toNanos(TEMPORARY_FAILURE_RETRY_DELAY_MS);
			mTemporarilyFailedDownloads.put(uri, System.nanoTime() + delay);
		}
		mDownloadSchedulerThread.triggerExecution(TEMPORARY_FAILURE_RETRY_DELAY_MS);
	}

	/**
	 * Does not wait for {@link #mWoT} or {@link #mLock}: WoT not being able to start new downloads
	 * while they are held for a long time is one of the things which the statistics shall show.
	 * For the same reason downloads which fred has finished are not included even if
	 * {@link #processFinishedDownloads()} did not notice it yet. */
	private void addDownloadCountSampleTo(DownloadCountHistory history) {
		int finished;
		synchronized(mFinishedDownloads) {
			finished = mFinishedDownloads.size();
		}
		// Can be negative for a moment as the both are not read at once.
		int running = max(0, mDownloads.size() - finished);
		history.add(running, mRunningAfterRefill, getMaxRunningDownloadCount());
	}

	/** Does not need any lock of WoT nor access the database.
	 *  @return A copy whose last sample is of the current time. */
	public DownloadCountHistory getDownloadCounts() {
		DownloadCountHistory result;
		synchronized(mDownloadCounts) {
			result = new DownloadCountHistory(mDownloadCounts);
		}
		addDownloadCountSampleTo(result);
		return result;
	}

	/** Adds a sample to {@link IdentityDownloaderSlow#mDownloadCounts}, executed by
	 *  {@link IdentityDownloaderSlow#mDownloadCountSampler}. Package-private for unit tests. */
	final class DownloadCountSampler implements PrioRunnable {
		@Override public void run() {
			synchronized(mDownloadCounts) {
				addDownloadCountSampleTo(mDownloadCounts);
			}
			mDownloadCountSampler.triggerExecution();
		}

		@Override public int getPriority() {
			return DOWNLOADER_THREAD_PRIORITY;
		}
	}

	private void dequeueNotDownloadableEdition(FreenetURI uri, FetchException e) {
		// deleteEditionHints() only deletes the hints for exactly the failed edition here, not
		// the ones below it: Those are deleted only if a download succeeded, as having acquired
		// a certain edition means we need not try downloading any of them below it. Since this
		// download failed we haven't acquired an edition and thus *must* try the ones below it.
		// There can be more than one hint for the failed edition: Multiple sources can each give
		// a hint for the same edition of the target, see the class-level JavaDoc. All of them
		// are bogus, so all are deleted.
		// There can also be no hint anymore, see the JavaDoc of the return value of
		// deleteEditionHints().
		// (Thus there is no assert(deletedHints <= 1) anymore, it used to fail with 2.)
		int deletedHints = deleteEditionHintsAndCommit(uri, false, e);
		
		if(logMINOR) {
			Logger.minor(this, "dequeueNotDownloadableEdition(): Deleted " + deletedHints
				+ " hints for: " + uri);
		}
	}

	/** @see #deleteEditionHints(FreenetURI, boolean, FetchException) */
	private int deleteEditionHintsAndCommit(
			FreenetURI uri, boolean downloadSucceeded, FetchException failureReason) {
		
		synchronized(mWoT) {
		synchronized(mLock) {
		synchronized(Persistent.transactionLock(mDB)) {
			try {
				if(logMINOR)
					Logger.minor(this, "deleteEditionHintsAndCommit()...");
				
				int deletedHints = deleteEditionHints(uri, downloadSucceeded, failureReason);
				Persistent.checkedCommit(mDB, this);
				return deletedHints;
			} catch(RuntimeException | Error e) {
				Persistent.checkedRollback(mDB, this, e);
				throw e;
			} finally {
				if(logMINOR)
					Logger.minor(this, "deleteEditionHintsAndCommit() finished.");
			}
		}}}
	}

	/**
	 * If downloadSucceeded == false, deletes all {@link EditionHint}s with:
	 *      EditionHint.getTargetIdentity() == WebOfTrust.getIdentityByURI(uri)
	 *   && EditionHint.getEdition() == uri.getEdition()
	 * 
	 * If downloadSucceeded == true, deletes all {@link EditionHint}s with:
	 *      EditionHint.getTargetIdentity() == WebOfTrust.getIdentityByURI(uri)
	 *   && EditionHint.getEdition() <= uri.getEdition() 
	 * 
	 * @return The number of deleted hints.  
	 *     Notice that this can be == 0 even if there was a running download:
	 *     - A new XML of the Identity which provided the hint may have been imported concurrently
	 *       and could have made the hint obsolete.
	 *     - The Identity might become distrusted while we were already downloading it. */
	@NeedsTransaction
	private int deleteEditionHints(
			FreenetURI uri, boolean downloadSucceeded, FetchException failureReason) {
		
		// TODO: failureReason isn't used for anything yet but could be used for punishing the
		// publishers of wrong hints if they do it too often.
		assert(downloadSucceeded ? failureReason == null : failureReason != null);
		
		Identity i = null;
		try {
			i = mWoT.getIdentityByURI(uri);
		} catch (UnknownIdentityException e) {
			Logger.warning(this,
				"deleteEditionHints() called for Identity which doesn't exist anymore!", e);
			
			// No need to delete anything or throw an exception:
			// The hints will already have been deleted when the Identity was deleted.
			return 0;
		}
		
		long edition = uri.getEdition();
		
		if(logMINOR) {
			Logger.minor(this,
				"deleteEditionHints() for edition" + (downloadSucceeded ? " <= " : " == ") 
				+ edition + " of " + i + " ...");
		}
		
		// FIXME: We potentially store multiple EditionHints for each edition, thus this
		// counter is a wrong input for our purpose of increasing mSkippedDownloads:
		// Even if we store multiple hints for an edition we will only try downloading it
		// once as on the first successful download this function here will delete the
		// other hints pointing to it. Thus exclude the duplicates in this counter.
		// EDIT: Our goal behind counting skipped downloads is to judge the efficiency of
		// IdentityDownloaderSlow. Maybe just use a different, more easy to compute metric
		// for that:
		// Inefficiency = (Total number of downloads and download attempts)
		//              / (Total number of identities for which we have downloaded at least
		//                 one XML)
		//              = Number of downloads&attempts we need for each identity
		// Both numbers involved in that calculation can trivially be calculated:
		// - Number of download attempts can be counted by the download scheduler.
		// - Number of IDs is a database query
		// The only downside of this metric is that it is only accurate for fresh
		// databases / bootstrapping: As the database grows older pre-existing identities
		// will continue to publish new editions which we obviously have to download to stay
		// up-to-date, but they will increase the ineffciency anyway.
		// But we can explain this on the StatisticsPage more easily than the issue with
		// mSkippedDownloads.
		// Perhaps just provide both metrics anyway though and add "Notice: Includes
		// duplicates" to the skip counter.
		int deleted = 0;
		for(EditionHint h: getEditionHints(i, edition, downloadSucceeded)) {
			if(logMINOR)
				Logger.minor(this, "deleteEditionHints(): Deleting " + h);
			h.deleteWithoutCommit();
			++deleted;
		}
		// There is intentionally no assert(deleted >= 1) here, 0 is a legitimate result:
		// - onNewEditionImported() is called for *every* imported edition, also for those which
		//   we did not download from a hint: Editions downloaded by the IdentityDownloaderFast,
		//   editions of OwnIdentitys, editions of which the XMLTransformer marks the parsing as
		//   failed, and editions which are imported again. Such an assert() made every one of
		//   those imports fail and be rolled back if assertions were enabled.
		// - dequeueNotDownloadableEdition(): The hints of the failed download may have been
		//   deleted while it was running, e.g. by storeAbortFetchCommandWithoutCommit() if the
		//   source or the target of the hint was distrusted, by
		//   storeNewEditionHintCommandWithoutCommit() if the source published a newer hint, or by
		//   onNewEditionImported() if a different IdentityDownloader fetched the same edition.
		// That the stored hints are eligible is checked instead by the assert()s in the download
		// scheduler loop of run(), for example:
		//     assert(h.getEdition() > h.getTargetIdentity().getLastFetchedEdition());

		if(logMINOR)
			Logger.minor(this, "deleteEditionHints() finished, deleted hints: " + deleted);
		return deleted;
	}

	@Override public void onResume(ClientContext context) throws ResumeFailedException {
		throw new UnsupportedOperationException(
			"onResume() called even though WoT doesn't do persistent requests?");
	}

	@Override public int getPriority() {
		return DOWNLOADER_THREAD_PRIORITY;
	}

	/**
	 * Enqueues {@link EditionHint}s for the given Identity from the
	 * {@link Trust#getTrusteeEdition()} of its received {@link Trust}s.
	 * 
	 * Callers, in addition to the cases specified by the parent interface:
	 * - {@link #storeRefetchCommandWithoutCommit(Identity)}, i.e. for an Identity which already
	 *   was eligible for download, in order to tell us that its
	 *   {@link Identity#getLastFetchedEdition()} was decreased by {@link Identity#markForRefetch()}
	 *   so the current edition is downloaded again. Currently WoT does this whenever the best
	 *   capacity of the Identity among all {@link OwnIdentity}s changes from 0 to > 0
	 *   (Mantis 6471 / GitHub issue #3).
	 * - {@link WebOfTrust#createOwnIdentity(FreenetURI, String, boolean, String)} calls it for the
	 *   new OwnIdentity.
	 * - This class itself calls it to handle {@link #storePostDeleteOwnIdentityCommand(Identity)}
	 *   and {@link #storePostRestoreOwnIdentityCommand(OwnIdentity)}, there is no need for
	 *   outside classes to call it for that purpose directly.
	 * 
	 * Thus this function is idempotent, it may be called any number of times for an Identity
	 * which is eligible for download:
	 * - Existing hints which the Identity has received are kept, an existing hint of a given
	 *   source is only replaced if the source's Trust carries a higher edition. Hints for editions
	 *   <= {@link Identity#getLastFetchedEdition()} are never created. So if the caller did not
	 *   decrease the last fetched edition by markForRefetch() no edition is downloaded again, and
	 *   running downloads are not disturbed.
	 * - Existing hints which the Identity has given to others are kept if it is still allowed to
	 *   give hints ({@link #shouldAcceptHintsOf(Identity)}). If it is not they are deleted, which
	 *   should have happened already by {@link #storeScoresChangedCommandWithoutCommit(Identity)}
	 *   when its capacity dropped. We do not create hints from its given
	 *   Trusts: If it became eligible for giving hints then markForRefetch() was called on it and
	 *   its hints will be imported from its trust list once it was downloaded again.
	 *   (Previously both of these cases were treated as an error and all hints were deleted and
	 *   re-created, which caused an assert(false) and an ERROR per hint, and lost the hints the
	 *   Identity has given.)
	 * 
	 * Hints which an {@link OwnIdentity} gives to itself are only created by
	 * {@link #storePostRestoreOwnIdentityCommand(OwnIdentity)}: We are the authority about the
	 * editions of a created OwnIdentity, there is nothing to download about it. */
	@Override public void storeStartFetchCommandWithoutCommit(final Identity identity) {
		Logger.normal(this, "storeStartFetchCommandWithoutCommit(" + identity + ") ...");
		
		if(!shouldAcceptHintsOf(identity))
			deleteHintsOfSourceWithoutCommit(identity);
		
		int createdHints = 0;
		for(Trust trust : mWoT.getReceivedTrusts(identity)) {
			if(storeEditionHintFromTrustWithoutCommit(trust))
				++createdHints;
		}
		
		// No need to create hints from the given Trusts of the Identity, see the JavaDoc.
		// FIXME: Make the parent interface specification of this function document that it can
		// rely on this behavior.
		
		if(createdHints > 0)
			mDownloadSchedulerThread.triggerExecution();
		
		Logger.normal(this, "storeStartFetchCommandWithoutCommit() finished, created hints: "
			+ createdHints);
	}

	/**
	 * Deletes the {@link EditionHint}s which the given Identity has given, and cancels the
	 * downloads which only they had caused.
	 * 
	 * Must be called while synchronized on {@link #mWoT} and {@link #mLock}, in a transaction. */
	@NeedsTransaction
	private void deleteHintsOfSourceWithoutCommit(Identity identity) {
		ArrayList<EditionHint> withRunningDownload = new ArrayList<>();
		for(EditionHint h : getEditionHintsBySourceIdentity(identity)) {
			Logger.normal(this, "Deleting hint of Identity which isn't allowed to give hints "
				+ "anymore: " + h);
			if(isDownloadInProgress(h))
				withRunningDownload.add(h);
			h.deleteWithoutCommit();
			--mTotalQueuedDownloadsInSession;
		}
		cancelDownloadsOfDeletedHints(withRunningDownload);
	}

	/**
	 * {@link Identity#markForRefetch()} decreased the {@link Identity#getLastFetchedEdition()}, so
	 * hints which were obsolete before are valid now: Re-creates them from the
	 * {@link Trust#getTrusteeEdition()} of the received {@link Trust}s, by
	 * {@link #storeStartFetchCommandWithoutCommit(Identity)}.
	 * Running downloads are kept: We only download hinted editions, which are higher than the
	 * last fetched one. */
	@Override public void storeRefetchCommandWithoutCommit(Identity identity) {
		storeStartFetchCommandWithoutCommit(identity);
	}

	/**
	 * If the Identity isn't allowed to give hints anymore, e.g. because its capacity dropped to 0
	 * while it stays eligible for download, deletes the hints it has given. */
	@Override public void storeScoresChangedCommandWithoutCommit(Identity identity) {
		if(logMINOR)
			Logger.minor(this, "storeScoresChangedCommandWithoutCommit(" + identity + ")");
		
		if(!shouldAcceptHintsOf(identity))
			deleteHintsOfSourceWithoutCommit(identity);
	}

	/**
	 * Creates the {@link EditionHint} which the {@link Trust#getTruster()} of the given
	 * {@link Trust} gives about its {@link Trust#getTrustee()} by {@link Trust#getTrusteeEdition()}
	 * if the hint is eligible for our download queue:
	 * - The edition is > {@link Identity#getLastFetchedEdition()} of the trustee.
	 * - The trustee is eligible for download, see {@link #shouldStoreHintsAbout(Identity)}.
	 * - The truster is allowed to give hints, see {@link #shouldAcceptHintsOf(Identity)}.
	 * 
	 * Idempotent: An existing hint of the truster about the trustee is kept if its edition is
	 * the same or higher, it is only replaced if the Trust carries a higher edition.
	 * 
	 * Must be called while synchronized on {@link #mWoT} and {@link #mLock}, in a transaction.
	 * 
	 * @return True if a hint was stored. */
	@NeedsTransaction
	private boolean storeEditionHintFromTrustWithoutCommit(Trust trust) {
		final long edition = trust.getTrusteeEdition();
		final Identity truster = trust.getTruster();
		final Identity trustee = trust.getTrustee();
		
		if(edition < 0 || edition <= trustee.getLastFetchedEdition())
			return false;
		
		if(!shouldStoreHintsAbout(trustee) || !shouldAcceptHintsOf(truster))
			return false;
		
		try {
			EditionHint existing = getEditionHint(truster, trustee);
			if(existing.getEdition() >= edition)
				return false;
			
			// The Trust and the hint are updated together by the XMLTransformer, so this should
			// not happen, but replacing the lower hint is the right thing to do anyway.
			Logger.warning(this, "Trust has higher edition than its EditionHint: " + trust
				+ "; replacing " + existing);
			existing.deleteWithoutCommit();
			--mTotalQueuedDownloadsInSession;
		} catch(UnknownEditionHintException e) {}
		
		int trusterCapacity;
		int trusterScore;
		try {
			trusterCapacity = mWoT.getBestCapacity(truster);
			trusterScore = mWoT.getBestScore(truster);
		} catch(NotInTrustTreeException e) {
			// shouldAcceptHintsOf() returned true so the truster has a capacity > 0, and thus
			// must have a Score as per the WoT Score computation rules.
			throw new RuntimeException("Illegal State: truster is allowed to give hints but has "
				+ "no Score: " + truster, e);
		}
		
		// We're using data from our database, not from the network, so we can use *Insecure().
		EditionHint h = EditionHint.constructInsecure(
			mWoT,
			truster,
			trustee,
			/* FIXME: Transfer across the network? If yes, validate before storing at Trust
			 * or use constructSecure() above. */
			trust.getDateOfLastChange(),
			trusterCapacity,
			trusterScore,
			edition);
		
		h.storeWithoutCommit();
		++mTotalQueuedDownloadsInSession;
		
		if(logMINOR)
			Logger.minor(this, "Created EditionHint from Trust database: " + h);
		
		return true;
	}

	/**
	 * Creates the hint which a restored {@link OwnIdentity} gives to itself, so the edition
	 * which the user may have provided in the URI when restoring it, which is stored as
	 * {@link Identity#getNextEditionToFetch()}, is downloaded.
	 * Idempotent like {@link #storeEditionHintFromTrustWithoutCommit(Trust)}.
	 * 
	 * Must be called while synchronized on {@link #mWoT} and {@link #mLock}, in a transaction. */
	@NeedsTransaction
	private void storeSelfEditionHintWithoutCommit(final OwnIdentity identity) {
		int sourceCapacity;
		int sourceScore;
		try {
			Score selfScore = mWoT.getScore(identity, identity);
			
			sourceCapacity = selfScore.getCapacity();
			sourceScore = selfScore.getValue();
		} catch (NotInTrustTreeException e) {
			// Non self-trusting OwnIdentitys aren't used by the codebase yet but may be used
			// in the future for purposes such as temporarily disabling an OwnIdentity, so
			// we will obey that by not causing a download if it doesn't trust itself.
			// Log a warning nevertheless so whoever implements the usage of not having a
			// self-assigned Score will notice the places in the code to review for whether they
			// handle it as desired for whatever purpose is then chosen for it.
			Logger.warning(this, "No self-assigned Score found for OwnIdentity: " + identity,
				new RuntimeException("Exception not thrown, for stack trace only."));
			return;
		}
		
		if(sourceCapacity < EditionHint.MIN_CAPACITY)
			return;
		
		long edition = identity.getNextEditionToFetch();
		
		try {
			EditionHint existing = getEditionHint(identity, identity);
			if(existing.getEdition() >= edition)
				return;
			
			existing.deleteWithoutCommit();
			--mTotalQueuedDownloadsInSession;
		} catch(UnknownEditionHintException e) {}
		
		// Don't use identity.getLastChangeDate() because if the restored OwnIdentity
		// replaced a non-own Identity it may be far in the past - the time is the most
		// significant factor in the download priority EditionHint.getPriority() so using
		// the current time is a good idea:
		// Restoring an OwnIdentity is something which the user will like to be fast.
		// Also factually it is correct to use the current time as the user did just provide
		// the hint to us by using restoreOwnIdentity().
		Date hintDate = CurrentTimeUTC.get();
		
		EditionHint h = EditionHint.constructInsecure(mWoT, identity, identity, hintDate,
			sourceCapacity, sourceScore, edition);
		
		h.storeWithoutCommit();
		++mTotalQueuedDownloadsInSession;
		mDownloadSchedulerThread.triggerExecution();
		
		if(logMINOR)
			Logger.minor(this, "Created EditionHint from getNextEditionToFetch(): " + h);
	}

	/**
	 * In addition to the purpose as specified by the parent interface this is also safe to use
	 * for the purpose of preparing the deletion of the given Identity:
	 * It deletes all object references to the Identity in the db4o database table of this
	 * class, i.e. it deletes all {@link EditionHint} objects which point to it by
	 * {@link EditionHint#getSourceIdentity()} or {@link EditionHint#getTargetIdentity()}.
	 * 
	 * Using this function for that purpose is handled by this class itself at
	 * {@link #storePreDeleteOwnIdentityCommand(OwnIdentity)},
	 * {@link #storePreDeleteIdentityCommand(Identity)} and
	 * {@link #storePreRestoreOwnIdentityCommand(Identity)}, there is no need for outside classes to
	 * call it for that purpose directly. */
	@Override public void storeAbortFetchCommandWithoutCommit(Identity identity) {
		Logger.normal(this, "storeAbortFetchCommandWithoutCommit(" + identity + ") ...");
		
		boolean wasQueuedForDownload = false;
		// Remove entries for the Identity from the hint download queue
		for(EditionHint h : getEditionHintsByTargetIdentity(identity)) {
			if(logMINOR)
				Logger.minor(this, "storeAbortFetchCommandWithoutCommit(): Deleting " + h);
			
			h.deleteWithoutCommit();
			// We realized we don't actually need to download the Identity, so the statistics which
			// serve as progress indicator for the UI - comparing getQueue.size() to
			// mTotalQueuedDownloadsInSession - shouldn't include the deleted hints.
			// (There is no variable to update for getQueue.size(), it is computed from a database
			// query.)
			--mTotalQueuedDownloadsInSession;
			
			wasQueuedForDownload = true;
		}
		
		// We now cancel any running downloads of hints about the identity.
		// In theory we shouldn't be doing that because we're inside a transaction which isn't
		// committed yet and may be rolled back if anything we do afterwards throws: We would then
		// have wrongly canceled requests which should still be running as canceling requests at
		// fred isn't transactional and thus not rolled back.
		// But luckily this doesn't matter:
		// We call mDownloadSchedulerThread.triggerExecution() to start new downloads on a different
		// thread of its own, and thus with a transaction of its own, and that thread hence can only
		// execute once this transaction here is finished as we hold the necessary locks currently.
		// If this transaction gets rolled back, the download scheduler thread will see the old,
		// pre-rollback download queue which includes the downloads we wrongly cancelled and will
		// just restart them.
		if(wasQueuedForDownload) {
			FreenetURI identityURI = identity.getRequestURI();
			// To prevent concurrent modification of mDownloads while we iterate over it we must
			// copy it: While we iterate over it we want to call ClientGetter.cancel() on some
			// entries, but that will call this.onFailure() on the same thread, which will remove
			// the relevant entries from mDownloads.
			HashMap<FreenetURI, ClientGetter> downloads = new HashMap<>(mDownloads);
			boolean downloadSchedulingTriggered = false;
			for(Entry<FreenetURI, ClientGetter> download : downloads.entrySet()) {
				if(!download.getKey().equalsKeypair(identityURI))
					continue;
				
				if(logMINOR) {
					Logger.minor(this,
						"storeAbortFetchCommandWithoutCommit(): Cancelling download: "
							+ download.getKey());
				}
				
				if(!downloadSchedulingTriggered) {
					// Must be called before cancel() to ensure the aforementioned assumption about
					// transaction rollback applies!
					mDownloadSchedulerThread.triggerExecution();
					downloadSchedulingTriggered = true;
				}

				download.getValue().cancel(mClientContext);
			}
		}
		
		// Because the Identity isn't trustworthy enough to be fetched anymore we cannot trust
		// its given hints either and thus must delete them.
		// Technically their amount is constant, i.e. O(max number of trusts per Identity), so we
		// would only risk a constant amount of bogus fetches if we didn't do this - but this
		// function is also used for the purpose of handling deletion of an identity so we must
		// delete all object references to it in the db4o database by deleting all its given hints.
		// Running downloads of the deleted hints are cancelled below.
		ArrayList<EditionHint> deletedHintsWithRunningDownload = new ArrayList<>();
		for(EditionHint h : getEditionHintsBySourceIdentity(identity)) {
			if(logMINOR)
				Logger.minor(this, "storeAbortFetchCommandWithoutCommit(): Deleting " + h);
			
			if(isDownloadInProgress(h))
				deletedHintsWithRunningDownload.add(h);
			
			h.deleteWithoutCommit();
			--mTotalQueuedDownloadsInSession;
		}
		
		// Cancel the running downloads of the hints the Identity has given, unless a different
		// source has given a hint for the same edition: Then it is still in the queue and
		// downloading it is still desired.
		// (The download of the given Identity itself, if any, was already cancelled above.)
		cancelDownloadsOfDeletedHints(deletedHintsWithRunningDownload);

		Logger.normal(this, "storeAbortFetchCommandWithoutCommit() finished");
	}

	/**
	 * Cancels the running downloads of the given hints, which must have been deleted from the
	 * database in the current transaction, unless a different hint still exists for the same
	 * edition: Then downloading it is still desired.
	 * 
	 * Like explained in {@link #storeAbortFetchCommandWithoutCommit(Identity)} this is safe even
	 * though the transaction may be rolled back afterwards: We trigger the download scheduler,
	 * which will restart the downloads if their hints still exist after the transaction.
	 * 
	 * Must be called while synchronized on {@link #mWoT} and {@link #mLock}, in a transaction. */
	@NeedsTransaction
	private void cancelDownloadsOfDeletedHints(ArrayList<EditionHint> deletedHints) {
		boolean downloadSchedulingTriggered = false;
		for(EditionHint h : deletedHints) {
			FreenetURI uri = h.getURI();
			ClientGetter download = mDownloads.get(uri);
			if(download == null) // Cancelled already, e.g. two hints with the same URI
				continue;
			
			if(getEditionHints(h.getTargetIdentity(), h.getEdition(), false).size() > 0)
				continue;
			
			if(logMINOR)
				Logger.minor(this, "cancelDownloadsOfDeletedHints(): Cancelling download: " + uri);
			
			if(!downloadSchedulingTriggered) {
				// Must be called before cancel() to ensure the assumption about transaction
				// rollback applies!
				mDownloadSchedulerThread.triggerExecution();
				downloadSchedulingTriggered = true;
			}
			
			download.cancel(mClientContext);
		}
	}

	@Override public void storePreDeleteOwnIdentityCommand(OwnIdentity oldIdentity) {
		// Both stops the download of the Identity by deleting all EditionHint objects it has
		// received as well as deleting all EditionHint objects it has given to other Identitys.
		// Thus complies with our job of deleting all objects in the db4o database which point to
		// the oldIdentity and those induced by the Scores it has given (in our case only by the
		// given Trusts as we don't store anything due to Scores, but Scores are a consequence of
		// Trusts and thus are also dealt with implicitly).
		storeAbortFetchCommandWithoutCommit(oldIdentity);
	}

	@Override public void storePostDeleteOwnIdentityCommand(Identity newIdentity) {
		if(mWoT.shouldFetchIdentity(newIdentity)) {
			// Enqueues EditionHints for the Identity from its received Trusts
			storeStartFetchCommandWithoutCommit(newIdentity);
			
			// Enqueue EditionHints for other Identitys from the given Trusts of the newIdentity.
			// For most of them this won't do anything: An OwnIdentity only updates the edition of
			// its given Trusts when an edition of the trustee was actually downloaded, so those
			// editions have been downloaded locally already.
			// But this doesn't apply to the Trusts which createOwnIdentity() gives to the seed
			// identities: They carry the edition of the seed's URI as hard-coded in WoT, which
			// may not have been downloaded. And while the OwnIdentity existed the seeds were
			// downloaded thanks to the hints it gave about them, which
			// storePreDeleteOwnIdentityCommand() has deleted.
			// storeEditionHintFromTrustWithoutCommit() only stores eligible hints which
			// don't exist yet, so this is safe for all given Trusts.
			// WebOfTrust.deleteOwnIdentity() re-creates the given Trusts with their
			// Trust.getTrusteeEdition() for this.
			if(shouldAcceptHintsOf(newIdentity)) {
				boolean createdHints = false;
				for(Trust trust : mWoT.getGivenTrusts(newIdentity))
					createdHints |= storeEditionHintFromTrustWithoutCommit(trust);
				
				if(createdHints)
					mDownloadSchedulerThread.triggerExecution();
			}
		} else {
			// No need to create any EditionHints: An Identity which is not trustworthy enough for
			// download is also not trustworthy enough for accepting its hints (and we'd have to
			// download it to obtain the hints).
		}
	}

	@Override public void storePreDeleteIdentityCommand(Identity oldIdentity) {
		if(oldIdentity instanceof OwnIdentity) {
			storePreDeleteOwnIdentityCommand((OwnIdentity)oldIdentity);
		} else {
			// Both stops the download of the Identity by deleting all EditionHint objects it has
			// received as well as deleting all EditionHint objects it has given to other Identitys.
			// Thus complies with our job of deleting all objects in the db4o database which point
			// to the oldIdentity and those induced by Trusts/Scores it has given/received (in our
			// case only by the Trusts as we don't store anything due to Scores, but Scores are a
			// consequence of Trusts and thus are also dealt with implicitly).
			storeAbortFetchCommandWithoutCommit(oldIdentity);
		}
	}

	@Override public void storePreRestoreOwnIdentityCommand(Identity oldIdentity) {
		// Deletes all EditionHint objects it has received or given to other Identitys.
		// Thus complies with our job of deleting all objects in the db4o database which point to
		// the oldIdentity, as well as with aborting the download of it.
		storeAbortFetchCommandWithoutCommit(oldIdentity);
	}

	@Override public void storePostRestoreOwnIdentityCommand(OwnIdentity newIdentity) {
		// Enqueues EditionHints for the OwnIdentity from its received Trusts.
		// The Score computation of restoreOwnIdentity() may have called this already, which is
		// fine as it is idempotent.
		storeStartFetchCommandWithoutCommit(newIdentity);
		
		// Store an EditionHint for the newIdentity.getNextEditionToFetch() as that was
		// potentially supplied by the user.
		storeSelfEditionHintWithoutCommit(newIdentity);
	}

	@Override public void storeNewEditionHintCommandWithoutCommit(EditionHint newHint) {
		if(logMINOR)
			Logger.minor(this, "storeNewEditionHintCommandWithoutCommit()...");
		
		try {
		Identity target = newHint.getTargetIdentity();

		if(target.getLastFetchedEdition() >= newHint.getEdition()) {
			if(logMINOR)
				Logger.minor(this, "EditionHint is obsolete, ignoring: " + newHint);
			return;
		}

		// XMLTransformer, our typical caller, does checks whether the source Identity is
		// allowed to store hints and doesn't call us if it is not - but it doesn't check
		// whether the target Identity should be fetched so we must do that on our own.
		// (This is because the primary validation job of the XMLTransformer is to decide
		// whether it should accept input of the Identity which was downloaded - interpreting
		// the input isn't its job, and deciding whether to download the target is
		// interpretation.)
		assert(shouldAcceptHintsOf(newHint.getSourceIdentity()));
		if(!shouldStoreHintsAbout(target)) {
			if(logMINOR) {
				Logger.minor(this, "EditionHint has non-trusted target or is about an "
					+ "OwnIdentity which isn't being restored, ignoring: " + newHint);
			}
			return;
		}
		
		try {
			EditionHint oldHint = getEditionHintByID(newHint.getID());
			assert(oldHint.getSourceIdentity() == newHint.getSourceIdentity());
			assert(oldHint.getTargetIdentity() == newHint.getTargetIdentity());
			
			long oldEdition = oldHint.getEdition();
			long newEdition = newHint.getEdition();
			
			if(newEdition < oldEdition) {
				// FIXME: Track this in a counter and punish hint publishers if they do it too often
				// NOTICE: Don't punish hints for edition 0: Old WoT versions (build0020, build0021
				// and branch "next") publish edition 0 for trustees which they never downloaded.
				// EDIT: It probably can happen due to Identity.markForRefetch() having been called
				// multiple times at our remote peers.
				Logger.warning(this, "Received EditionHint older than current hint, ignoring:");
				Logger.warning(this, "oldHint: " + oldHint);
				Logger.warning(this, "newHint: " + newHint);
				return;
			} else if(newEdition == oldEdition) {
				if(logMINOR)
					Logger.minor(this, "EditionHint hasn't changed, ignoring: " + newHint);
				
				return;
			}
			
			if(logMINOR)
				Logger.minor(this, "Deleting old EditionHint: " + oldHint);
			
			oldHint.deleteWithoutCommit();
			++mSkippedDownloads;
		} catch(UnknownEditionHintException e) {}
		
		if(logMINOR)
			Logger.minor(this, "Storing new EditionHint: " + newHint);
		
		newHint.storeWithoutCommit();
		++mTotalQueuedDownloadsInSession;
		
		mDownloadSchedulerThread.triggerExecution();
		
		} finally {
			if(logMINOR)
				Logger.minor(this, "storeNewEditionHintCommandWithoutCommit() finished.");
		}
	}

	/**
	 * Tests whether the stored {@link EditionHint}s which have the given Identity as source or as
	 * target are allowed by our rules:
	 * - Hints are only stored about Identitys which {@link #shouldDownload(Identity)}.
	 * - Hints are only stored of Identitys which we {@link #shouldAcceptHintsOf(Identity)}.
	 * 
	 * What is not tested:
	 * - Missing hints cannot be detected: Hints are deleted if downloading them fails, and the
	 *   hints of an Identity are only known once its trust list was downloaded, so whether a hint
	 *   is missing cannot be decided from the database. Thus if we are told to start downloading
	 *   an Identity, but don't, this cannot be detected.
	 * - Whether hints are only stored for editions above the
	 *   {@link Identity#getLastFetchedEdition()}: That is not the case while the XMLTransformer
	 *   imports an edition of the target, until it calls {@link #onNewEditionImported(Identity)}
	 *   - but it computes the Scores in between, and thus calls us. {@link #run()} tests it with an
	 *   assert() for each hint it processes. */
	@Override public boolean selfTest(Identity identity) {
		boolean result = true;
		
		if(!shouldDownload(identity)) {
			for(EditionHint h : getEditionHintsByTargetIdentity(identity)) {
				Logger.error(this, "selfTest(): Hint about Identity which shouldn't be downloaded: "
					+ h);
				result = false;
			}
		}
		
		if(!shouldAcceptHintsOf(identity)) {
			for(EditionHint h : getEditionHintsBySourceIdentity(identity)) {
				Logger.error(this, "selfTest(): Hint of Identity which isn't allowed to give hints: "
					+ h);
				result = false;
			}
		}
		
		return result;
	}

	@Override public void deleteAllCommands() {
		synchronized(mWoT) {
		synchronized(mLock) {
		synchronized(Persistent.transactionLock(mDB)) {
			try {
				Logger.warning(this, "deleteAllCommands() (NOTICE: Use only for debugging!)...");
				
				// getQueue() is a better input than getAllEditionHints():
				// getQueue() is the central input for run() to decide what to download().
				// If deletion of all hints returned by getQueue() results in a database leak
				// (remember: we're being called to check for leaks), then what was leaked is
				// likely something which getQueue() failed to supply to the downloading code
				// - and such bugs are the most important to fix as downloading everything we're
				// supposed to download is our main job.
				int deleted = 0;
				for(EditionHint h: getQueue()) {
					if(logMINOR)
						Logger.minor(this, "deleteAllCommands(): Deleting " + h);
					h.deleteWithoutCommit();
					++deleted;
				}
				
				// It doesn't make much sense to try to keep the statistics up to date when a debug
				// function like this one is used, but it makes sense to at least count the
				// downloads as failed to ensure developers may notice on the web interface if this
				// function is being wrongly called in a release which wasn't meant for debugging
				// only.
				mFailedPermanentlyDownloads += deleted;
				
				Persistent.checkedCommit(mDB, this);
			} catch(RuntimeException e) {
				Persistent.checkedRollbackAndThrow(mDB, this, e);
			} finally {
				if(logMINOR)
					Logger.minor(this, "deleteAllCommands() finished.");
			}
		}
		}
		}
	}

	@Override public void scheduleImmediateCommandProcessing() {
		mDownloadSchedulerThread.triggerExecution(0);
	}

	/** You must synchronize upon {@link #mWoT} and {@link #mLock} when using this! */
	private ObjectSet<EditionHint> getAllEditionHints() {
		Query q = mDB.query();
		q.constrain(EditionHint.class);
		return new InitializingObjectSet<>(mWoT, q);
	}

	/**
	 * Convenient frontend for {@link #getEditionHintByID(String)}.
	 * You must synchronize upon {@link #mWoT} and {@link #mLock} when using this! */
	private EditionHint getEditionHint(Identity sourceIdentity, Identity targetIdentity)
			throws UnknownEditionHintException {
		
		String id = new TrustID(sourceIdentity.getID(), targetIdentity.getID()).toString();
		return getEditionHintByID(id);
	}

	/** You must synchronize upon {@link #mWoT} and {@link #mLock} when using this! */
	EditionHint getEditionHintByID(String id) throws UnknownEditionHintException {
		Query query = mDB.query();
		query.constrain(EditionHint.class);
		query.descend("mID").constrain(id);
		ObjectSet<EditionHint> result = new InitializingObjectSet<>(mWoT, query);
		
		switch(result.size()) {
			case 1:
				EditionHint hint = result.next();
				assert(hint.getID().equals(id));
				return hint;
			case 0:  throw new UnknownEditionHintException(id);
			default: throw new DuplicateObjectException(id);
		}
	}

	/** You must synchronize upon {@link #mWoT} and {@link #mLock} when using this! */
	private ObjectSet<EditionHint> getEditionHintsBySourceIdentity(Identity identity) {
		Query q = mDB.query();
		q.constrain(EditionHint.class);
		q.descend("mSourceIdentity").constrain(identity).identity();
		return new InitializingObjectSet<>(mWoT, q);
	}

	/** You must synchronize upon {@link #mWoT} and {@link #mLock} when using this! */
	private ObjectSet<EditionHint> getEditionHintsByTargetIdentity(Identity identity) {
		return getEditionHintsByTargetIdentity(mWoT, identity);
	}

	private static ObjectSet<EditionHint> getEditionHintsByTargetIdentity(WebOfTrustQueries wot,
			Identity identity) {
		
		Query q = wot.getDatabase().query();
		q.constrain(EditionHint.class);
		q.descend("mTargetIdentity").constrain(identity).identity();
		return new InitializingObjectSet<>(wot, q);
	}

	/**
	 * Returns the highest edition of the {@link EditionHint}s which we have about the given
	 * {@link Identity}, i.e. the newest edition which the trust lists of its trusters announce
	 * and which we did not download yet: Hints are deleted once their edition, or a newer one,
	 * was imported. Returns -1 if we have no hint about it, for example if it is up to date.
	 * 
	 * For the web interface. This is the replacement of the legacy
	 * {@link Identity#getLatestEditionHint()}, which is not updated by trust list imports
	 * anymore.
	 * 
	 * You must synchronize upon the given WebOfTrustQueries when using this. That suffices: All
	 * code which changes hints also holds the lock of {@link #mWoT}, not only {@link #mLock}.
	 * 
	 * @param wot Where the Identity was queried from, see {@link WebOfTrust#read}. */
	public long getHighestEditionHint(WebOfTrustQueries wot, Identity identity) {
		long result = -1;
		// Uses the index on EditionHint.mTargetIdentity. There is one hint per truster at most.
		for(EditionHint h : getEditionHintsByTargetIdentity(wot, identity))
			result = Math.max(result, h.getEdition());
		return result;
	}

	/** You must synchronize upon {@link #mWoT} and {@link #mLock} when using this! */
	private ObjectSet<EditionHint> getEditionHints(
			Identity targetIdentity, long edition, boolean includeLowerEditions) {
		
		// TODO: Performance: Once we use a database which supports multi-field indices configure it
		// to have such an index on the fields used here.
		
		Query q = mDB.query();
		q.constrain(EditionHint.class);
		q.descend("mTargetIdentity").constrain(targetIdentity).identity();
		if(includeLowerEditions)
			q.descend("mEdition").constrain(edition).greater().not();
		else
			q.descend("mEdition").constrain(edition);
		
		return new InitializingObjectSet<>(mWoT, q);
	}

	/** You must synchronize upon {@link #mWoT} and {@link #mLock} =
	 *  = {@link WebOfTrust#getIdentityDownloaderController()} while calling this and consuming the
	 *  returned ObjectSet! */
	public ObjectSet<EditionHint> getQueue() {
		Query q = mDB.query();
		q.constrain(EditionHint.class);
		q.descend("mPriority").orderDescending();
		return new InitializingObjectSet<>(mWoT, q);
	}

	/**
	 * Executed at startup if {@link #logDEBUG} is true, i.e. if you configure a log level of
	 * "plugins.WebOfTrust.network.input.IdentityDownloaderSlow:DEBUG" on the fred web interface.
	 * 
	 * NOTICE: Checks which are OK to be executed for each single {@link EditionHint} object
	 * should be placed at {@link EditionHint#startupDatabaseIntegrityTest()}! That function is the
	 * canonical place for putting integrity tests. This one here was merely added to be able to
	 * test things which must not be executed for each single hint. */
	private void testDatabaseIntegrity() {
		Logger.debug(this, "testDatabaseIntegrity() ...");
		
		synchronized(mWoT) {
		synchronized(mLock) {
		// Check whether the download queue is sorted properly
		
		List<EditionHint> queueSortedByDatabase = getQueue().toList();
		List<EditionHint> queueSortedWithReferenceImpl = getAllEditionHints().toList();
		
		sort(queueSortedWithReferenceImpl, new Comparator<EditionHint>() {
			@Override public int compare(EditionHint h1, EditionHint h2) {
				return h1.compareTo_ReferenceImplementation(h2);
			}
		});
		
		// FIXME: This does fail in my test runs, debug the issue behind that!
		if(!queueSortedWithReferenceImpl.equals(queueSortedByDatabase)) {
			Logger.error(this, "Sorting EditionHints by mPriority returns wrong order: ");
			
			for(EditionHint h : queueSortedByDatabase)
				Logger.error(this, h.toString());
		}
		
		// Checking if the download queue only contains eligible hints is not necessary here,
		// EditionHint.startupDatabaseIntegrityTest() does that.
		}
		}
		
		Logger.debug(this, "testDatabaseIntegrity() finished.");
	}

	public final class IdentityDownloaderSlowStatistics {
		public final int mQueuedDownloads;
		
		public final int mTotalQueuedDownloadsInSession;
		
		public final int mRunningDownloads;
		
		public final int mMaxRunningDownloads;

		public final int mSucceededDownloads;

		/**
		 * When choosing which {@link EditionHint} to download first, we sort them in a "smart"
		 * order (see {@link EditionHint#compareTo(EditionHint)}) to hopefully download the latest
		 * editions first so we don't need to try to download many old editions. Once we download an
		 * edition of an Identity which is newer than some pending queued hints they will be
		 * deleted. Deleting each thus spares us a single download which is nice.
		 * 
		 * Notice that this value may be inaccurate if a database transaction which called
		 * {@link IdentityDownloaderSlow#onNewEditionImported(Identity)} is rolled back due to
		 * errors. */
		public final int mSkippedDownloads;

		/** E.g. lack of network connection */
		public final int mFailedTemporarilyDownloads;

		/** E.g. invalid low level file format of the downloaded data, data not found, etc. */
		public final int mFailedPermanentlyDownloads;

		/**
		 * The edition hints which led us to those downloads were fake, or so old that the
		 * data already fell out of the network.
		 * Notice that these are included in {@link #mFailedPermanentlyDownloads}. */
		public final int mDataNotFoundDownloads;


		public IdentityDownloaderSlowStatistics() {
			// WebOfTrust lock: Necessary as we access one of its database tables via getQueue():
			//                  The EditionHints it returns contain references to Identity objects.
			// mLock:           Necessary because we access IdentityDownloaderSlow's database table
			//                  via getQueue(). Also because we access its member variables.
			// transactionLock: Necessary because we access the database.
			synchronized(IdentityDownloaderSlow.this.mWoT) {
			synchronized(IdentityDownloaderSlow.this.mLock) {
			synchronized(Persistent.transactionLock(IdentityDownloaderSlow.this.mDB)) {
				// Include the downloads which have finished but whose results were not applied
				// yet, as if the callbacks of fred had applied them, which they used to do.
				processFinishedDownloads();

				mQueuedDownloads = getQueue().size();
				this.mTotalQueuedDownloadsInSession
					= IdentityDownloaderSlow.this.mTotalQueuedDownloadsInSession;
				mRunningDownloads = getRunningDownloadCount();
				mMaxRunningDownloads = getMaxRunningDownloadCount();
				this.mSucceededDownloads = IdentityDownloaderSlow.this.mSucceededDownloads;
				this.mSkippedDownloads = IdentityDownloaderSlow.this.mSkippedDownloads;
				this.mFailedTemporarilyDownloads
					= IdentityDownloaderSlow.this.mFailedTemporarilyDownloads;
				this.mFailedPermanentlyDownloads
					= IdentityDownloaderSlow.this.mFailedPermanentlyDownloads;
				this.mDataNotFoundDownloads = IdentityDownloaderSlow.this.mDataNotFoundDownloads;
			}}}
		}
	}
}
