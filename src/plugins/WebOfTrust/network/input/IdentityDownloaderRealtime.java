/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.network.input;

import static java.util.Objects.requireNonNull;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;

import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.Identity.FetchState;
import plugins.WebOfTrust.IdentityFileProcessor;
import plugins.WebOfTrust.IdentityFileQueue;
import plugins.WebOfTrust.IdentityFileQueue.IdentityFileStream;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.XMLTransformer;
import plugins.WebOfTrust.exceptions.UnknownIdentityException;
import plugins.WebOfTrust.util.Daemon;
import plugins.WebOfTrust.util.DetachableClientCallback;
import plugins.WebOfTrust.util.jobs.DelayedBackgroundJob;
import plugins.WebOfTrust.util.jobs.MockDelayedBackgroundJob;
import plugins.WebOfTrust.util.jobs.TickerDelayedBackgroundJob;

import freenet.client.FetchContext;
import freenet.client.FetchException;
import freenet.client.FetchResult;
import freenet.client.HighLevelSimpleClient;
import freenet.client.async.ClientContext;
import freenet.client.async.ClientGetCallback;
import freenet.client.async.ClientGetter;
import freenet.keys.FreenetURI;
import freenet.node.PrioRunnable;
import freenet.node.RequestClient;
import freenet.node.RequestClientBuilder;
import freenet.pluginmanager.PluginRespirator;
import freenet.support.Logger;
import freenet.support.api.Bucket;
import freenet.support.io.Closer;

/**
 * Downloads an {@link Identity} once with realtime priority when the user starts to trust it, so
 * its nickname, contexts and trust list are available in less than a minute if the network finds
 * it. See GitHub issue #15.
 *
 * This is only done once for each time when the user, or a client application on their behalf,
 * gives an Identity a Trust >= 0 which had none or a negative one from the same
 * {@link OwnIdentity}, and for the seed identities which a new OwnIdentity trusts. It is not done
 * for Trusts which other people cause, i.e. by their trust lists or by solving an
 * {@link plugins.WebOfTrust.introduction.IntroductionPuzzle}, and not after a restart.
 *
 * This is in addition to the {@link IdentityDownloaderFast} and {@link IdentityDownloaderSlow},
 * which are not affected and download everything with bulk priority. They need more time because:
 * - they start new downloads after a delay of 1 minute (QUEUE_BATCHING_DELAY_MS).
 * - bulk requests are allowed to be slow.
 * - the {@link IdentityFileProcessor} imports files after a delay of 1 minute
 *   (PROCESSING_DELAY_MILLISECONDS). We skip this as well.
 *
 * <b>What is downloaded:</b>
 * If an {@link EditionHint} or the URI of the Identity tell an edition then this one is requested
 * directly, as it needs only one request. If there is none, or if this fails, fred searches for the
 * latest edition, which needs about a dozen requests. We stop after having found something. Newer
 * editions are found by the USK subscription of the IdentityDownloaderFast.
 *
 * <b>Load on the network:</b>
 * Realtime requests are expensive for the network, so there are never more than
 * {@link #MAX_DOWNLOADS}. Further Identitys are only downloaded in the regular way. All requests
 * have a limited amount of retries.
 *
 * <b>State:</b>
 * Nothing is stored in the database. {@link #onTrustedByUser(Identity)} is called in transactions
 * which might be rolled back, so {@link Scheduler} looks at the database before it starts anything.
 *
 * <b>Locking:</b>
 * The lock of this object guards {@link #mDownloads}. No other lock may be taken while holding it,
 * as fred's threads need it.
 * Only the {@link Scheduler} starts and cancels requests, and without holding any lock. */
final class IdentityDownloaderRealtime implements Daemon {

	/** Maximum amount of downloads at the same time. Is larger than the amount of seed
	 *  identities so all of them can be downloaded for a new user. */
	static final int MAX_DOWNLOADS = 10;

	/** Same as the one for downloading editions which the USK subscriptions have found.
	 *  Also see the file "developer-documentation/RequestClient and priority map.txt" */
	static final short DOWNLOAD_PRIORITY = IdentityDownloaderFast.DOWNLOAD_PRIORITY_PROGRESS;

	/** Exists to allow unit tests to replace fred. */
	interface Fetcher {
		/** @param uri A SSK, or a USK with a negative edition: Then fred searches for the latest
		 *      edition and, if there is one, fails with it as {@link FetchException#newURI}. */
		ClientGetter fetch(FreenetURI uri, ClientGetCallback callback) throws FetchException;

		void cancel(ClientGetter getter);
	}

	private final WebOfTrust mWoT;

	private final IdentityDownloaderController mController;

	private final IdentityFileQueue mOutputQueue;

	/** Is null before {@link #start()}, and in unit tests unless they set it. Then
	 *  {@link #onTrustedByUser(Identity)} does nothing. */
	private volatile Fetcher mFetcher = null;

	private final Scheduler mScheduler = new Scheduler();

	/** Runs {@link #mScheduler}. Stays the default if there is no node, i.e. in unit tests.
	 *  Its delay is 0: The download shall start as soon as the transaction is finished. */
	private volatile DelayedBackgroundJob mJob = MockDelayedBackgroundJob.DEFAULT;

	/** Key = {@link Identity#getID()}. Also contains the ones which were not started yet. */
	private final HashMap<String, Download> mDownloads = new HashMap<>();

	/** fred may still call us after a request was cancelled. But nothing may be added to
	 *  {@link #mOutputQueue} after {@link #terminate()}. Thus this lock is held while checking
	 *  whether the download still is in {@link #mDownloads} and adding its file. */
	private final Object mOutputLock = new Object();


	IdentityDownloaderRealtime(IdentityDownloaderController controller) {
		mController = requireNonNull(controller);
		mWoT = controller.getWebOfTrust();
		mOutputQueue = mWoT.getIdentityFileQueue();
	}

	@Override public void start() {
		PluginRespirator respirator = mWoT.getPluginRespirator();
		if(respirator == null) // Unit test
			return;

		mJob = new TickerDelayedBackgroundJob(mScheduler, "WoT IdentityDownloaderRealtime", 0,
			respirator.getNode().getTicker());
		mFetcher = new FredFetcher(respirator);
	}

	@Override public void terminate() {
		mJob.terminate();
		try {
			mJob.waitForTermination(Long.MAX_VALUE);
		} catch(InterruptedException e) {
			Logger.error(this, "terminate() should not be interrupt()ed.", e);
		}

		// The Scheduler cannot run anymore, so nothing starts a request concurrently.
		ArrayList<Download> downloads;
		synchronized(mOutputLock) {
		synchronized(this) {
			downloads = new ArrayList<>(mDownloads.values());
			mDownloads.clear();
		}}
		for(Download d : downloads)
			d.cancel();
	}

	/**
	 * Must be called when an {@link OwnIdentity} was made to give a Trust >= 0 to the given
	 * Identity by the user, and had given none or a negative one before.
	 * Must be called in the transaction which changes the Trust, while synchronized on
	 * {@link #mWoT}. This guarantees that the {@link Scheduler} only looks at the result of it. */
	void onTrustedByUser(Identity identity) {
		// The files of our OwnIdentitys are created by us.
		if(mFetcher == null || identity instanceof OwnIdentity)
			return;

		synchronized(this) {
			if(mDownloads.containsKey(identity.getID()))
				return;

			if(mDownloads.size() >= MAX_DOWNLOADS) {
				Logger.normal(this, "Too many realtime downloads, using only bulk for: " + identity);
				return;
			}

			mDownloads.put(identity.getID(), new Download(identity.getID()));
		}
		mJob.triggerExecution(0);
	}

	/** Must be called in the transaction whenever an OwnIdentity might have stopped to trust some
	 *  Identity, or one was deleted. Causes the downloads to be stopped which aren't wanted
	 *  anymore. Usually there are none, then this does nothing. */
	void onTrustMayHaveChanged() {
		synchronized(this) {
			if(mDownloads.isEmpty())
				return;
		}
		mJob.triggerExecution(0);
	}

	/** Starts new downloads, continues those which need another request and cancels those which
	 *  aren't needed anymore. */
	private final class Scheduler implements PrioRunnable {
		@Override public void run() {
			ArrayList<Download> cancel = new ArrayList<>();
			ArrayList<Download> start = new ArrayList<>();

			synchronized(mWoT) {
			synchronized(mController) {
				ArrayList<Download> downloads;
				synchronized(IdentityDownloaderRealtime.this) {
					downloads = new ArrayList<>(mDownloads.values());
				}
				for(Download d : downloads) {
					try {
						Identity i = mWoT.getIdentityByID(d.mIdentityID);
						if(!mController.getIdentityDownloaderFast().shouldDownload(i))
							cancel.add(d);
						else if(d.mGetter == null) {
							d.initialize(i);
							start.add(d);
						} else if(d.mNext != null) {
							// Another downloader may have been faster.
							if(i.getNextEditionToFetch() > d.mMinEdition)
								cancel.add(d);
							else
								start.add(d);
						}
					} catch(UnknownIdentityException e) {
						cancel.add(d);
					}
				}
			}}

			for(Download d : cancel) {
				d.remove();
				d.cancel();
			}

			for(Download d : start)
				d.fetchNext();
		}

		@Override public int getPriority() {
			return IdentityDownloaderFast.DOWNLOADER_THREAD_PRIORITY;
		}
	}

	private final class Download implements ClientGetCallback {
		final String mIdentityID;

		private final long mStartTime = System.nanoTime();

		/** Lower ones have been downloaded already. */
		private long mMinEdition;

		/** The USK with negative edition for making fred search. Null if that was done already. */
		private FreenetURI mSearch;

		/** What the {@link Scheduler} shall request next. Null while a request is running.
		 *  Volatile as it is set by the thread of the previous request. */
		volatile FreenetURI mNext;

		/** What is being requested or was requested last. */
		private volatile FreenetURI mCurrent;

		/** The latest request, null before the first one. Only for the {@link Scheduler}. */
		ClientGetter mGetter;

		/** The callback of {@link #mGetter}. Must be detached when it isn't needed anymore. */
		private DetachableClientCallback mCallback;

		Download(String identityID) {
			mIdentityID = identityID;
		}

		/** Must be called while synchronized on {@link #mWoT} and {@link #mController}. */
		void initialize(Identity i) {
			mMinEdition = i.getNextEditionToFetch();
			// Edition 0 can be a placeholder for "unknown", and the search covers it. It must not
			// be passed as 0 as the minus is what makes fred do a complete search.
			mSearch = i.getRequestURI().setSuggestedEdition(-Math.max(1, mMinEdition));

			long known = mController.getIdentityDownloaderSlow().getHighestEditionHint(mWoT, i);
			if(known < mMinEdition && i.getCurrentEditionFetchState() == FetchState.NotFetched) {
				// addIdentity() stores the edition of the URI which the user has entered only as
				// latest hint, and the edition is 0.
				known = Math.max(mMinEdition, i.getLatestEditionHint());
			}

			if(known >= Math.max(1, mMinEdition))
				mNext = i.getRequestURI().setSuggestedEdition(known).sskForUSK();
			else {
				mNext = mSearch;
				mSearch = null;
			}
		}

		/** Only for the {@link Scheduler}. */
		void fetchNext() {
			mCurrent = mNext;
			mNext = null;
			Logger.normal(this, "Downloading with realtime priority: " + mCurrent);
			mCallback = new DetachableClientCallback(this);
			try {
				mGetter = mFetcher.fetch(mCurrent, mCallback);
			} catch(FetchException | RuntimeException e) {
				remove();
				Logger.error(this, "Cannot start download of: " + mCurrent, e);
			}
		}

		/** Only for the {@link Scheduler}, or after it was terminated.
		 *  Must be called after {@link #remove()}. */
		void cancel() {
			if(mGetter == null)
				return;

			Logger.normal(this, "Cancelling download of: " + mCurrent);
			mCallback.detach();
			mFetcher.cancel(mGetter);
		}

		void remove() {
			synchronized(IdentityDownloaderRealtime.this) {
				mDownloads.remove(mIdentityID, this);
			}
		}

		private boolean isRemoved() {
			synchronized(IdentityDownloaderRealtime.this) {
				return mDownloads.get(mIdentityID) != this;
			}
		}

		@Override public void onSuccess(FetchResult result, ClientGetter state) {
			Bucket bucket = null;
			InputStream inputStream = null;

			try {
				bucket = result.asBucket();
				inputStream = bucket.getInputStream();

				synchronized(mOutputLock) {
					if(isRemoved())
						return;

					mOutputQueue.add(new IdentityFileStream(mCurrent, inputStream));
				}
				// The queue has scheduled it with a delay which exists for bulk downloads.
				mWoT.getIdentityFileProcessor().triggerExecution(0);
				Logger.normal(this, "Downloaded within "
					+ (System.nanoTime() - mStartTime) / 1000000 + " ms: " + mCurrent);
			} catch(IOException | RuntimeException | Error e) {
				Logger.error(this, "onSuccess(): Failed for: " + mCurrent, e);
			} finally {
				Closer.close(inputStream);
				Closer.close(bucket);
				remove();
				mCallback.detach();
			}
		}

		@Override public void onFailure(FetchException e, ClientGetter state) {
			FreenetURI next = null;
			if(mCurrent.isUSK()) {
				// The search was successful if there is a newURI.
				if(e.newURI != null && e.newURI.getEdition() >= mMinEdition)
					next = e.newURI.sskForUSK();
			} else {
				// The hint may be wrong or the edition too old to be still available.
				next = mSearch;
				mSearch = null;
			}

			Logger.normal(this, "Failed: " + mCurrent + "; Reason: " + e.getMessage()
				+ "; Next: " + next);

			mCallback.detach();

			if(next != null) {
				// Must be last: The Scheduler may be running already because of something else. Once
				// it sees this it starts the next request, which replaces mCurrent and mCallback.
				mNext = next;
				mJob.triggerExecution(0);
			} else
				remove();
		}

		@Override public void onResume(ClientContext context) {
			throw new UnsupportedOperationException("Requests are not persistent.");
		}

		@Override public RequestClient getRequestClient() {
			return REQUEST_CLIENT;
		}
	}

	/** Has no reference to WoT: fred keeps it for long after the request has finished. */
	private static final RequestClient REQUEST_CLIENT
		= new RequestClientBuilder().realTime().build();

	private static final class FredFetcher implements Fetcher {
		private final HighLevelSimpleClient mClient;

		private final ClientContext mContext;

		FredFetcher(PluginRespirator respirator) {
			mClient = respirator.getHLSimpleClient();
			mContext = respirator.getNode().clientCore.clientContext;
		}

		@Override public ClientGetter fetch(FreenetURI uri, ClientGetCallback callback)
				throws FetchException {

			// By default there are 2 retries. More would cause fred to wait for 30 minutes.
			FetchContext fetchContext = mClient.getFetchContext();
			// Because archives can become huge and WoT does not use them, we should disallow them.
			fetchContext.maxArchiveLevels = 0;
			return mClient.fetch(uri, XMLTransformer.MAX_IDENTITY_XML_BYTE_SIZE, callback,
				fetchContext, DOWNLOAD_PRIORITY);
		}

		@Override public void cancel(ClientGetter getter) {
			getter.cancel(mContext);
		}
	}

	/** ATTENTION: For unit test purposes only! Replaces what {@link #start()} obtains from fred.
	 *  @return The Runnable which the job must run once it is triggered. */
	Runnable startForUnitTests(Fetcher fetcher, DelayedBackgroundJob job) {
		mJob = requireNonNull(job);
		mFetcher = requireNonNull(fetcher);
		return mScheduler;
	}

	/** Amount of downloads which are running or about to be started. For unit tests. */
	synchronized int getDownloadCount() {
		return mDownloads.size();
	}
}
