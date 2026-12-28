/* This code is part of WoT, a plugin for Freenet. It is distributed 
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static java.util.concurrent.TimeUnit.DAYS;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import plugins.WebOfTrust.Identity.FetchState;
import plugins.WebOfTrust.exceptions.UnknownIdentityException;
import plugins.WebOfTrust.network.input.IdentityDownloader;
import plugins.WebOfTrust.network.input.IdentityDownloaderController;
import plugins.WebOfTrust.util.Daemon;
import plugins.WebOfTrust.util.RunningInserts;
import plugins.WebOfTrust.util.TransferThread;
import plugins.WebOfTrust.database.Database;

import freenet.client.FetchException;
import freenet.client.FetchResult;
import freenet.client.InsertBlock;
import freenet.client.InsertContext;
import freenet.client.InsertException;
import freenet.client.InsertException.InsertExceptionMode;
import freenet.client.async.BaseClientPutter;
import freenet.client.async.ClientContext;
import freenet.client.async.ClientGetter;
import freenet.client.async.ClientPutter;
import freenet.keys.FreenetURI;
import freenet.node.RequestClient;
import freenet.node.RequestStarter;
import plugins.WebOfTrust.util.CurrentTimeUTC;
import freenet.support.Logger;
import freenet.support.api.Bucket;
import freenet.support.api.RandomAccessBucket;
import freenet.support.io.Closer;
import freenet.support.io.NativeThread;
import freenet.support.io.ResumeFailedException;

/**
 * Inserts OwnIdentities to Freenet when they need it.
 * 
 * @author xor (xor@freenetproject.org)
 * @author Julien Cornuwel (batosai@freenetproject.org)
 */
public final class IdentityInserter extends TransferThread implements Daemon {
	
	private static final int STARTUP_DELAY = 1 * 60 * 1000;
	
	/**
	 * The minimal time for which an identity must not have changed before we insert it.
	 * TODO: Convert this and users to long to be able to then use {@link TimeUnit#HOURS}. */
    private static final int MIN_DELAY_BEFORE_INSERT = 1 /* hours */ * 60 * 60 * 1000;
	
	/**
	 * The maximal delay for which an identity insert can be delayed (relative to the last insert) due to continuous changes.
	 * TODO: Convert this and users to long to be able to then use {@link TimeUnit#HOURS}. */
    private static final int MAX_DELAY_BEFORE_INSERT = 3 /* hours */ * 60 * 60 * 1000;

    private static final int THREAD_PERIOD = MAX_DELAY_BEFORE_INSERT / 2;
	
	/**
	 * The amount of time after which we insert a new edition of an identity even though it did not change.
	 * TODO: Code quality: Make this and the above values configurable. */
	public static final long MAX_UNCHANGED_TIME_BEFORE_REINSERT = DAYS.toMillis(3);
	
	
	private WebOfTrust mWoT;
	
	private SubscriptionManager mSubscriptionManager;
	
	private Database mDB;

	/** Random number generator */
	private Random mRandom;
	
	/* These booleans are used for preventing the construction of log-strings if logging is disabled (for saving some cpu cycles) */
	
	private static transient volatile boolean logDEBUG = false;
	private static transient volatile boolean logMINOR = false;
	
	static {
		Logger.registerClass(IdentityInserter.class);
	}
	
	
	/**
	 * Creates an IdentityInserter.
	 * 
	 * @param myWoT reference to an {@link WebOfTrust} to perform inserts
	 */
	public IdentityInserter(WebOfTrust myWoT) {
		super(myWoT.getPluginRespirator().getNode(), myWoT.getPluginRespirator().getHLSimpleClient(), "WoT Identity Inserter");
		mWoT = myWoT;
		mSubscriptionManager = mWoT.getSubscriptionManager();
		mDB = mWoT.getDatabase();
		mRandom = mWoT.getPluginRespirator().getNode().fastWeakRandom;
	}
	
	@Override
	protected Collection<ClientGetter> createFetchStorage() {
		return null;
	}

	@Override
	protected Collection<BaseClientPutter> createInsertStorage() {
		return new ArrayList<BaseClientPutter>(10); /* 10 identities should be much */
	}

	@Override
	public int getPriority() {
		return NativeThread.LOW_PRIORITY;
	}

	/** @return {@link WebOfTrust#getRequestClient()} */
    @Override public RequestClient getRequestClient() {
        return mWoT.getRequestClient();
    }

	@Override
	protected long getStartupDelay() {
		return STARTUP_DELAY/2 + mRandom.nextInt(STARTUP_DELAY);
	}
	
	@Override
	protected long getSleepTime() {
		return THREAD_PERIOD/2 + mRandom.nextInt(THREAD_PERIOD);
	}

	@Override
	protected void iterate() {
		abortInserts();
		
		synchronized(mWoT) {
			for(OwnIdentity identity : mWoT.getAllOwnIdentities()) {
				if(identity.needsInsert()) {
					try {
						if(isInsertDelayExpired(identity)) {
							insert(identity);
						} else {
							long lastChangeBefore = (CurrentTimeUTC.getInMillis() - identity.getLastChangeDate().getTime()) / (60*1000);
							long lastInsertBefore = (CurrentTimeUTC.getInMillis() - identity.getLastInsertDate().getTime()) / (60*1000); 
							
							if(logDEBUG) Logger.debug(this, "Delaying insert of identity '" + identity.getNickname() + "', " +
									"last change: " + lastChangeBefore + "min ago, last insert: " + lastInsertBefore + "min ago");
						}
					} catch (Exception e) {
						Logger.error(this, "Identity insert failed: " + e.getMessage(), e);
					}
				}
			}
		}
	}

	/**
	 * Returns true if an {@link OwnIdentity} for which {@link OwnIdentity#needsInsert()} is true
	 * shall be inserted now: If it has not changed for {@link #MIN_DELAY_BEFORE_INSERT}, or if
	 * its last insert is {@link #MAX_DELAY_BEFORE_INSERT} ago, so continuous changes cannot delay
	 * the insert forever.
	 * 
	 * You have to synchronize on the WebOfTrust when calling this function. */
	static boolean isInsertDelayExpired(OwnIdentity identity) {
		long minDelayedInsertTime = identity.getLastChangeDate().getTime() + MIN_DELAY_BEFORE_INSERT;
		long maxDelayedInsertTime = identity.getLastInsertDate().getTime() + MAX_DELAY_BEFORE_INSERT;
		
		return CurrentTimeUTC.getInMillis() > Math.min(minDelayedInsertTime, maxDelayedInsertTime);
	}

	/**
	 * ATTENTION: For unit tests only! Users cannot trigger it, neither on the web interface nor
	 * by FCP.
	 * 
	 * Makes the IdentityInserter insert a new edition of the given {@link OwnIdentity} now
	 * instead of waiting for the delays which apply in production: It inserts an OwnIdentity
	 * only if it has changed and the change is {@link #MIN_DELAY_BEFORE_INSERT} old, or if the
	 * last insert is {@link #MAX_UNCHANGED_TIME_BEFORE_REINSERT} old, see {@link #iterate()} and
	 * {@link OwnIdentity#needsInsert()}. Fetching a trustee does not count as a change.
	 * This pretends that the last insert happened that long ago, by
	 * {@link OwnIdentity#makeInsertDueForUnitTests()}, and wakes up the IdentityInserter.
	 * The XML is exported when the insert starts, so it contains the edition hints of all
	 * trustees which have been fetched by then.
	 * 
	 * Must only be called when the OwnIdentity was inserted before, and when no insert of it is
	 * running: {@link #iterate()} would abort it.
	 * 
	 * @throws UnknownIdentityException If there is no OwnIdentity with the given ID.
	 * @throws IllegalStateException If the OwnIdentity was not inserted yet. */
	public void insertNowForUnitTests(String ownIdentityID) throws UnknownIdentityException {
		synchronized(mWoT) {
		synchronized(Persistent.transactionLock(mDB)) {
			OwnIdentity identity = mWoT.getOwnIdentityByID(ownIdentityID);
			try {
				identity.makeInsertDueForUnitTests();
				identity.storeAndCommit();
			} catch(RuntimeException e) {
				Persistent.checkedRollbackAndThrow(mDB, this, e);
			}
		}
		}
		
		nextIteration();
	}

	/**
	 * Inserts an OwnIdentity.
	 * 
	 * You have to synchronize on the WebOfTrust when calling this function.
	 * 
	 * Package-private for unit tests.
	 * 
	 * @throws IOException 
	 */
	void insert(OwnIdentity identity) throws IOException {
		RandomAccessBucket tempB = null;
		OutputStream os = null;

		try {
			tempB = mTBF.makeBucket(XMLTransformer.MAX_IDENTITY_XML_BYTE_SIZE + 1);
			os = tempB.getOutputStream();
			mWoT.getXMLTransformer().exportOwnIdentity(identity, os);
			os.close(); os = null;
			tempB.setReadOnly();
		
			long edition = identity.getNextEditionToInsert();
			InsertBlock ib = new InsertBlock(tempB, null, identity.getInsertURI().setSuggestedEdition(edition));
			InsertContext ictx = mClient.getInsertContext(true);
			
			mWoT.getRunningInserts().onExported(
				identity.getID(), edition, identity.getLastChangeDate());
			
			ClientPutter pu = mClient.insert(
			    ib, null, false, ictx, mCallback, RequestStarter.IMMEDIATE_SPLITFILE_PRIORITY_CLASS);
			addInsert(pu);
			tempB = null;
			
			if(logDEBUG) {
				Logger.debug(this, "Started insert of identity '" + identity.getNickname() + "' to "
					+ ib.desiredURI.deriveRequestURIFromInsertURI());
			}
		}
		catch(Exception e) {
			Logger.error(this, "Error during insert of identity '" + identity.getNickname() + "'", e);
		}
		finally {
			Closer.close(os);
			Closer.close(tempB);
		}
	}
	
	@Override
    public void onSuccess(BaseClientPutter state)
	{
		FreenetURI uri = state.getURI();
		Logger.normal(this, "Successful insert of identity: " + uri);
		
		try {
			onInserted(uri);
		}
		catch(Exception e)
		{
			Logger.error(this, "Error", e);
		}
		finally {
			removeInsert(state);
			Closer.close(((ClientPutter)state).getData());
		}
	}

	/**
	 * Called by {@link #onSuccess(BaseClientPutter)} with the URI of the inserted edition: Marks
	 * it as fetched by {@link OwnIdentity#onInserted(long)} and notifies the
	 * {@link SubscriptionManager} and the {@link IdentityDownloader}s, in one transaction which
	 * it commits.
	 * 
	 * Package-private for unit tests, which cannot easily construct the BaseClientPutter of
	 * onSuccess().
	 * 
	 * @throws UnknownIdentityException If the OwnIdentity was deleted meanwhile. */
	void onInserted(FreenetURI uri) throws UnknownIdentityException {
		IdentityDownloaderController downloaders = mWoT.getIdentityDownloaderController();
		
		synchronized(mWoT) {
		synchronized(downloaders) {
		synchronized(mSubscriptionManager) {
		synchronized(Persistent.transactionLock(mDB)) {
			OwnIdentity identity = mWoT.getOwnIdentityByURI(uri);
			final OwnIdentity oldIdentity = identity.clone();
			try {
				RunningInserts inserts = mWoT.getRunningInserts();
				// The inserted edition doesn't contain changes which were made after its export,
				// so they must cause another insert.
				Date exportDate = inserts.getExportDateIfChangedSince(
					identity.getID(), uri.getEdition(), identity.getLastChangeDate());
				if(exportDate != null && !identity.isRestoreInProgress())
					identity.onInsertedBeforeLastChange(uri.getEdition(), exportDate);
				else
					identity.onInserted(uri.getEdition());
				mSubscriptionManager.storeIdentityChangedNotificationWithoutCommit(oldIdentity, identity);
				// onInserted() has marked the edition as fetched, like the XMLTransformer does when
				// it imports an edition, so the IdentityDownloaders must be told the same as for
				// an import: The IdentityDownloaderSlow may hold EditionHints for the edition,
				// which it would otherwise download needlessly. They were stored while the
				// OwnIdentity was being restored, see IdentityDownloaderSlow
				// .shouldStoreHintsAbout(), and are only deleted by this callback.
				// If the IdentityDownloaderFast imported the edition before the insert finished
				// then the XMLTransformer has called it already, calling it again is harmless.
				// If onInserted() failed because the OwnIdentity was deleted and restored
				// meanwhile then the edition of its URI is not fetched yet: Telling the
				// downloaders that it was would delete the EditionHints of the restore.
				if(identity.getCurrentEditionFetchState() != FetchState.NotFetched)
					downloaders.onNewEditionImported(identity);
				identity.storeAndCommit();
				inserts.forget(identity.getID());
			} catch(RuntimeException e) {
				Persistent.checkedRollbackAndThrow(mDB, this, e);
			}
		}
		}
		}
		}
	}

	@Override
    public void onFailure(InsertException e, BaseClientPutter state) 
	{
		try {
			if(e.getMode() == InsertExceptionMode.CANCELLED) {
				if(logDEBUG) Logger.debug(this, "Insert cancelled: " + state.getURI());
			}
			else {
				if(e.isFatal())
					Logger.error(this, "Error during insert of identity: " + state.getURI(), e);
				else
					Logger.warning(this, "Error during insert of identity, isFatal()==false: " + state.getURI(), e);
				/* We do not increase the edition of the identity if there is a collision because the fetcher will fetch the new edition
				 * and the Inserter will insert it with that edition in the next run. */
			}
		}
		finally {
			removeInsert(state);
			Closer.close(((ClientPutter)state).getData());
		}
	}
	
	/* Not needed functions from the ClientCallback interface */
	
	@Override
    public void onFailure(FetchException e, ClientGetter state) { }

	@Override
    public void onFetchable(BaseClientPutter state) { }
	
	@Override
    public void onGeneratedURI(FreenetURI uri, BaseClientPutter state) { }

    /**
     * Should not be called since this class does not create persistent requests.<br>
     * Will throw an exception since the interface specification requires it to do some stuff,
     * which it does not do.<br>
     * Parent interface JavaDoc follows:<br><br>
     * {@inheritDoc}
     */
    @Override public void onResume(final ClientContext context) throws ResumeFailedException {
        final ResumeFailedException error = new ResumeFailedException(
            "onResume() called even though this class does not create persistent requests");
        Logger.error(this, error.getMessage(), error /* Add exception for logging stack trace */);
        throw error;
    }

	@Override
    public void onSuccess(FetchResult result, ClientGetter state) { }

	@Override
	public void onGeneratedMetadata(Bucket metadata, BaseClientPutter state) {
		metadata.free();
		throw new UnsupportedOperationException();
	}

}

