/* This code is part of WoT, a plugin for Freenet. It is distributed 
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.network.input;

import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.IdentityFetcher;
import plugins.WebOfTrust.IdentityFile;
import plugins.WebOfTrust.IdentityFileProcessor;
import plugins.WebOfTrust.IdentityFileQueue;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.Persistent.NeedsTransaction;
import plugins.WebOfTrust.Score;
import plugins.WebOfTrust.Trust;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.XMLTransformer;
import plugins.WebOfTrust.network.input.IdentityDownloaderFast.DownloadSchedulerCommand;
import plugins.WebOfTrust.util.Daemon;
import freenet.keys.FreenetURI;

/**
 * Downloads {@link Identity} objects from the P2P network.
 * Strictly all of them are then fed as {@link IdentityFile} to the {@link IdentityFileQueue}, which
 * the {@link IdentityFileProcessor} polls and feeds into the {@link XMLTransformer}.
 * 
 * Implementations must tolerate loss of the output {@link IdentityFileQueue} across restarts of
 * WoT as required by the JavaDoc of that interface!  
 * For how to ensure this see {@link #onNewEditionImported(Identity)}.
 * 
 * Implementations are allowed to and do store pointers to {@link Identity} and {@link OwnIdentity}
 * objects in their database, e.g. as part of {@link EditionHint} objects and
 * {@link DownloadSchedulerCommand}s.
 * They must not store references to any other objects which are not a type managed by their own
 * database, e.g. {@link Trust} or {@link Score} (because this interface only has callbacks for
 * changes to Identity objects).
 * 
 * Synchronization:
 * 
 * Most (but not all!) callbacks are guaranteed to be called while the following locks are being
 * held in the following order for the following purposes:
 * 1. synchronized(Instance of WebOfTrust):
 *      In order to allow them to access the db4o database table of the Identity, Trust and Score
 *      objects. Especially the Score objects, and in some cases the Trust objects, will be
 *      necessary for them to decide whether to download an Identity.
 * 2. synchronized({@link WebOfTrust#getIdentityDownloaderController()}):
 *      To serve as central db4o database "table" lock for all objects which IdentityDownloader
 *      implementations store inside the db4o database. These are e.g {@link EditionHint} and
 *      {@link DownloadSchedulerCommand} objects.
 *      Having the central lock for the implementations be dictated to be the single
 *      {@link IdentityDownloaderController} allows the code which calls the callbacks to provide
 *      thread-safety independent of how multiple IdentityDownloader implementations, which can be
 *      running in parallel, work internally.
 * 3. synchronized(Persistent.transactionLock(WebOfTrust.getDatabase())):
 *      Due to the callbacks being part of a database transaction and hence being allowed to change
 *      the database contents.
 * 
 * Thus any threads which implementations run on their own must use at least locks 2 and 3 to guard
 * access to their own objects in their db4o database. This ensures concurrent calls to the
 * callbacks by WoT threads are thread-safe.
 * If an implementation also stores references to Identity objects inside of its own objects, as
 * allowed above, then it must further take lock 1 before taking the other ones.
 * 
 * TODO: Code quality: Rename the event handlers to "on...()".
 *
 * TODO: Code quality: Sort callbacks in an order which makes their purpose the most easy to
 * understand, also in implementing classes.
 * 
 * TODO: Code quality: Review the whole of class {@link IdentityFetcher}, which is the reference
 * implementation of Identity downloading we had before this one, for any important JavaDoc and add
 * it to this interface.
 *
 * Which callbacks tell implementations what to download:
 * - The Score computation of {@link WebOfTrust} calls, once it has finished changing the
 *   {@link Score}s, for each {@link Identity} whose Scores it changed:
 *   {@link #storeAbortFetchCommandWithoutCommit(Identity)} if
 *   {@link WebOfTrust#shouldFetchIdentity(Identity)} changed to false,
 *   {@link #storeStartFetchCommandWithoutCommit(Identity)} if it changed to true,
 *   {@link #storeRefetchCommandWithoutCommit(Identity)} if {@link Identity#markForRefetch()} was
 *   called, and then {@link #storeScoresChangedCommandWithoutCommit(Identity)}.
 *   Implementations whose decision depends on more than shouldFetchIdentity(), e.g. on the rank or
 *   capacity of the Identity, can and must use the latter to adjust it.
 * - Creating, deleting and restoring {@link OwnIdentity}s, and deleting Identitys, have callbacks
 *   of their own.
 * - {@link #storeTrustChangedCommandWithoutCommit(Trust, Trust)} is not needed by any
 *   implementation as of now, see its JavaDoc.
 * - Whether the implementations obey their own rules about what to download given the current
 *   Score database is tested by {@link #selfTest(Identity)}. */
public interface IdentityDownloader extends Daemon {

	/**
	 * Is called by {@link WebOfTrust#runPlugin(freenet.pluginmanager.PluginRespirator)} at
	 * startup of the plugin / Freenet.
	 * Should schedule starting the downloads of all Identitys which are eligible for download.
	 * This is necessary because:
	 * - IdentityDownloader implementations are not supposed to create persistent downloads at
	 *   the Freenet node, downloads will typically be lost during restart of Freenet.
	 * - WoT will **NOT** initialize the downloader by calling download scheduling callbacks such as
	 *   {@link #storeStartFetchCommandWithoutCommit(Identity)} for eligible Identitys at startup.
	 *   The download scheduling callbacks are only deployed for changes during the runtime!
	 * 
	 * Must be safe against concurrent calls to {@link #terminate()}.
	 * 
	 * Concurrent calls to the download scheduling callbacks are not to be expected as of the
	 * current implementation of runPlugin().
	 * Nevertheless this function should be implemented to be safe against this changing in the
	 * future. This can typically be guaranteed by the following locking pattern:
	 * <code>
	 * synchronized(Instance of WebOfTrust) { // If Identity objects are queried/used
	 * synchronized(WebOfTrust.getIdentityDownloaderController()) {
	 * synchronized(Persistent.transactionLock(WebOfTrust.getDatabase())) {
	 *     try {
	 *        deleteExistingCommands();
	 *        storeStartFetchCommandsForAllEligibleIdentitiys();
	 *        scheduleCommandProcesing();
	 *        Persistent.checkedCommit(database, this);
	 *     } catch(RuntimeException e) {
	 *        Persistent.checkedRollbackAndThrow(database, this, e);
	 *     }
	 * }}}
	 * </code>*/
	@Override public void start();

	/**
	 * Is called by {@link WebOfTrust#terminate()} at shutdown of WoT.
	 * Should stop all downloads which the IdentityDownloader has created at Freenet.
	 * 
	 * Must be safe against concurrent calls to {@link #start()}.
	 * 
	 * Must be safe against concurrent calls to the download scheduling callbacks (such as e.g.
	 * {@link #storeStartFetchCommandWithoutCommit(Identity)}):
	 * {@link WebOfTrust#terminate()} terminates all WoT subsystems concurrently and thus subsystems
	 * which call the download scheduling callbacks may still operate while the IdentityDownloader's
	 * terminate() is running, or even aftwards.
	 * 
	 * This can typically be guaranteed by the following locking pattern:
	 * <code>
	 * synchronized(WebOfTrust.getIdentityDownloaderController()) {
	 *     disableDownloadCommandProcessing();
	 *     abortExistingDownloadsAtFreenet();
	 * }
	 * </code> */
	@Override public void terminate();

	/**
	 * Called by {@link WebOfTrust#deleteOwnIdentity(String)} before any action is taken towards
	 * deleting an {@link OwnIdentity}.
	 * 
	 * After the callback returns the oldIdentity will be deleted from the database.
	 * It will be replaced by a non-own {@link Identity} object. Its given and received
	 * {@link Trust}s, and its received {@link Score}s will keep existing by being replaced with
	 * objects which to point to the replacement Identity.
	 * Any Scores the oldIdentity has given to other Identitys as specified by
	 * {@link WebOfTrust#getGivenScores(OwnIdentity)} will be deleted then.
	 * 
	 * After this callback has returned, and once the replacement Identity has been created and the
	 * {@link Trust} and Score database fully adapted to it, WoT will call
	 * {@link #storePostDeleteOwnIdentityCommand(Identity)} in order to allow implementations to
	 * start download of the replacement Identity if it is eligible for download.
	 * 
	 * Thus implementations have to:
	 * - remove any object references to the oldIdentity object from their db4o database as they
	 *   would otherwise be nulled by the upcoming deletion of it.
	 * - stop downloading of any Identitys who aren't eligible for download anymore because
	 *   they were eligible solely due to one of the to-be-deleted Scores (see the JavaDoc of
	 *   {@link Score} for when Scores justify downloading an Identity).
	 *   Implementations may instead rely on the Score change callbacks which WoT calls for the
	 *   recipients of the deleted Scores after {@link #storePostDeleteOwnIdentityCommand(
	 *   Identity)}.
	 * - stop downloading the oldIdentity (if it was eligible for download due to having received
	 *   a self-assigned Score, see {@link WebOfTrust#initTrustTreeWithoutCommit(OwnIdentity}).
	 * 
	 * ATTENTION: Identitys which had received a Score from the oldIdentity may still be eligible
	 * for download due to a Score received by a different OwnIdentity! Before aborting their
	 * download check their other received Scores using {@link WebOfTrust#getScores(Identity)} and
	 * {@link WebOfTrust#shouldMaybeFetchIdentity(Score)} for whether any of them justifies to keep
	 * downloading the Identity.
	 * 
	 * Implementations can assume that when this function is called:
	 * - the OwnIdentity still is stored in the database, the replacement Identity object has not
	 *   been created yet.
	 * - the Trust and Score database has not been changed yet.
	 * 
	 * Synchronization:
	 * This function is guaranteed to be called while the following locks are being held in the
	 * given order:
	 * synchronized(Instance of WebOfTrust)
	 * synchronized(WebOfTrust.getIdentityDownloaderController())
	 * synchronized(Persistent.transactionLock(WebOfTrust.getDatabase())) */
	@NeedsTransaction void storePreDeleteOwnIdentityCommand(OwnIdentity oldIdentity);

	/**
	 * Called by {@link WebOfTrust#deleteOwnIdentity(String)} as the very last step of deleting
	 * an {@link OwnIdentity}.
	 * This implies that:
	 * - the OwnIdentity has been deleted from the the database, the given replacement
	 *   {@link Identity} object has been stored.
	 * - the {@link Trust} and {@link Score} database has been fully updated to reflect the
	 *   necessary changes.
	 *
	 * Implementations have to:
	 * - start the download of the newIdentity if it is eligible for download, e.g. because a
	 *   different OwnIdentity trusts it. {@link #storePreDeleteOwnIdentityCommand(OwnIdentity)} had
	 *   to stop the download of the oldIdentity, and the newIdentity has the same ID.
	 * - recreate any of their objects which point to the newIdentity and which they had deleted in
	 *   storePreDeleteOwnIdentityCommand() because they pointed to the oldIdentity, if they are
	 *   still valid: E.g. {@link EditionHint}s which the newIdentity gives by its {@link Trust}s
	 *   or receives from others.
	 *
	 * After this callback WoT calls the Score change callbacks for the recipients of the deleted
	 * {@link WebOfTrust#getGivenScores(OwnIdentity)} of the oldIdentity, as described at the
	 * class level JavaDoc, i.e. {@link #storeAbortFetchCommandWithoutCommit(Identity)} for those
	 * which are not eligible for download anymore, and
	 * {@link #storeScoresChangedCommandWithoutCommit(Identity)} for all of them.
	 *
	 * Synchronization:
	 * This function is guaranteed to be called while the following locks are being held in the
	 * given order:
	 * synchronized(Instance of WebOfTrust)
	 * synchronized(WebOfTrust.getIdentityDownloaderController())
	 * synchronized(Persistent.transactionLock(WebOfTrust.getDatabase())) */
	@NeedsTransaction void storePostDeleteOwnIdentityCommand(Identity newIdentity);

	/**
	 * Called by {@link WebOfTrust#deleteWithoutCommit(Identity)} before any action is taken towards
	 * deleting an {@link Identity}.
	 * 
	 * After the callback returns the oldIdentity will be deleted from the database.
	 * In opposite to {@link WebOfTrust#deleteOwnIdentity(String)} there will be no replacement
	 * Identity object created for the deleted Identity - even if it was an {@link OwnIdentity}!
	 * Any {@link Trust}s and {@link Score}s it has given or received will be deleted, see:
	 * - {@link WebOfTrust#getGivenTrusts(Identity)}
	 * - {@link WebOfTrust#getReceivedTrusts(Identity)}
	 * - {@link WebOfTrust#getGivenScores(OwnIdentity)} if the Identity was an {@link OwnIdentity}.
	 * - {@link WebOfTrust#getScores(Identity)}
	 * 
	 * After this callback has returned, in opposite to the other callbacks of this interface, no
	 * such callback as "storePostDeleteIdentityCommand()" will be called. This is because:
	 * - there will be no replacement Identity to pass by a callback.
	 * - deletion of an Identity can only cause abortion of downloads, not starting - which would
	 *   typically be the job of a Post-deletion version of this callback with starting the download
	 *   of the replacement Identity if necessary, but there will be none.
	 * 
	 * Thus implementations have to:
	 * - remove any object references to the oldIdentity object from their db4o database as they
	 *   would otherwise be nulled by the upcoming deletion of it.
	 * - stop downloading of any Identitys who aren't eligible for download anymore because
	 *   they were eligible solely due to one of the to-be-deleted Scores (see the JavaDoc of
	 *   {@link Score} for when Scores justify downloading an Identity).
	 *   Implementations may instead rely on the Score change callbacks which WoT calls for the
	 *   recipients of the deleted Scores once the Identity is deleted.
	 * - stop downloading the oldIdentity.
	 * 
	 * ATTENTION: Identitys which had received a Score from the oldIdentity may still be eligible
	 * for download due to a Score received by a different OwnIdentity! Before aborting their
	 * download check their other received Scores using {@link WebOfTrust#getScores(Identity)} and
	 * {@link WebOfTrust#shouldMaybeFetchIdentity(Score)} for whether any of them justifies to keep
	 * downloading the Identity.
	 * 
	 * Implementations can assume that when this function is called:
	 * - the Identity still is stored in the database.
	 * - the Trust and Score database has not been changed yet.
	 * 
	 * Synchronization:
	 * This function is guaranteed to be called while the following locks are being held in the
	 * given order:
	 * synchronized(Instance of WebOfTrust)
	 * synchronized(WebOfTrust.getIdentityDownloaderController())
	 * synchronized(Persistent.transactionLock(WebOfTrust.getDatabase())) */
	@NeedsTransaction void storePreDeleteIdentityCommand(Identity oldIdentity);

	// There is no replacement Identity when a non-own Identity is deleted.
	/* @NeedsTransaction void storePostDeleteIdentityCommand(Identity newIdentity); */

	/**
	 * Called by {@link WebOfTrust#restoreOwnIdentity(FreenetURI)} before any action is taken
	 * towards restoring an {@link OwnIdentity}.
	 * 
	 * After the callback returns the non-own oldIdentity will be deleted from the database.
	 * It will be replaced by an {@link OwnIdentity} object. Its given and received
	 * {@link Trust}s, and its received {@link Score}s will keep existing by being replaced with
	 * objects which to point to the replacement OwnIdentity.
	 * (No given Scores could have existed for the oldIdentity because only OwnIdentitys are allowed
	 * to give Scores.)
	 * 
	 * After this callback has returned, and once the replacement OwnIdentity has been created and
	 * the {@link Trust} and Score database fully adapted to it, WoT will call
	 * {@link #storePostRestoreOwnIdentityCommand(OwnIdentity)} in order to allow implementations to
	 * start download of both the replacement OwnIdentity if it is eligible for download as well as
	 * the recipients of its newly created positive {@link WebOfTrust#getGivenScores(OwnIdentity)}.
	 * 
	 * Thus implementations have to:
	 * - remove any object references to the oldIdentity object from their db4o database as they
	 *   would otherwise be nulled by the upcoming deletion of it.
	 * - stop downloading the oldIdentity.
	 * 
	 * Implementations can assume that when this function is called:
	 * - the Identity still is stored in the database, the replacement OwnIdentity object has not
	 *   been created yet.
	 * - the Trust and Score database has not been changed yet.
	 * 
	 * Synchronization:
	 * This function is guaranteed to be called while the following locks are being held in the
	 * given order:
	 * synchronized(Instance of WebOfTrust)
	 * synchronized(WebOfTrust.getIdentityDownloaderController())
	 * synchronized(Persistent.transactionLock(WebOfTrust.getDatabase())) */
	@NeedsTransaction void storePreRestoreOwnIdentityCommand(Identity oldIdentity);

	/**
	 * Called by {@link WebOfTrust#restoreOwnIdentity(FreenetURI)} after an {@link OwnIdentity}
	 * was restored, either by replacing a non-own {@link Identity} with it or by creating it from
	 * scratch.
	 * 
	 * This implies that:
	 * - the non-own Identity has been deleted from the the database, the given replacement
	 *   OwnIdentity object has been stored.
	 * - the {@link Trust} and {@link Score} database has been fully updated to reflect the
	 *   necessary changes.
	 * 
	 * For understanding the surrounding conditions of restoreOwnIdentity() please read the
	 * documentation of {@link #storePreRestoreOwnIdentityCommand(Identity)} which is called before
	 * this callback here.
	 * 
	 * Implementations have to:
	 * - start the download of the given newIdentity.
	 * - If a download is already running adjust the edition to the
	 *   {@link Identity#getNextEditionToFetch()} of the newIdentity:
	 *   The user may have provided a {@link FreenetURI#getSuggestedEdition()} in the
	 *   USK URI when restoring the OwnIdentity.
	 * 
	 * NOTICE: Implementations do NOT have to start the download of the {@link Trust} and
	 * {@link Score} recipients of the OwnIdentity.
	 * This is because for technical reasons the downloads to be started from the given Trusts and
	 * Scores of the newIdentity will have already been started by other callbacks having been
	 * triggered by restoreOwnidentity().
	 * These callbacks might e.g. be:
	 * - {@link #storeStartFetchCommandWithoutCommit(Identity)}
	 * - {@link #storeTrustChangedCommandWithoutCommit(Trust, Trust)}
	 * Implementations of this callback here must be safe against side effects from that.
	 * 
	 * Synchronization:
	 * This function is guaranteed to be called while the following locks are being held in the
	 * given order:
	 * synchronized(Instance of WebOfTrust)
	 * synchronized(WebOfTrust.getIdentityDownloaderController())
	 * synchronized(Persistent.transactionLock(WebOfTrust.getDatabase())) */
	@NeedsTransaction void storePostRestoreOwnIdentityCommand(OwnIdentity newIdentity);

	/**
	 * Called by {@link WebOfTrust}:
	 * - as soon as {@link WebOfTrust#shouldFetchIdentity(Identity)} changes from false to true for
	 *   the given {@link Identity}. This is usually the case when *any* {@link OwnIdentity} has
	 *   rated it as trustworthy enough for us to download it.
	 *   The {@link Trust} and {@link Score} database is guaranteed to be up to date when this
	 *   function is called and thus can be used by it.
	 * - when an OwnIdentity is created (but not when it is deleted/restored, see the other
	 *   callbacks for that).
	 * - May also be called for an Identity which was already eligible for fetching before, to
	 *   notify the IdentityDownloader that {@link Identity#getNextEditionToFetch()} was increased
	 *   by something else than a download, e.g. by WebOfTrust.createSeedIdentities() for an
	 *   updated seed identity. Implementations must thus be idempotent, and may discard what they
	 *   know about editions below the new one.
	 *   For a decreased edition, i.e. {@link Identity#markForRefetch()},
	 *   {@link #storeRefetchCommandWithoutCommit(Identity)} is called instead.
	 * 
	 * Synchronization:
	 * This function is guaranteed to be called while the following locks are being held in the
	 * given order:
	 * synchronized(Instance of WebOfTrust)
	 * synchronized(WebOfTrust.getIdentityDownloaderController())
	 * synchronized(Persistent.transactionLock(WebOfTrust.getDatabase())) */
	void storeStartFetchCommandWithoutCommit(Identity identity);

	/**
	 * Called by {@link WebOfTrust}:
	 * - as soon as {@link WebOfTrust#shouldFetchIdentity(Identity)} changes from true to false for
	 *   the given {@link Identity}. This is usually the case when not even one {@link OwnIdentity}
	 *   has rated it as trustworthy enough for us to download it.
	 *   The {@link Trust} and {@link Score} database is guaranteed to be up to date when this
	 *   function is called and thus can be used by it.
	 * - but is not called upon deletion/restoring of an OwnIdentity, see the other callbacks for
	 *   that.
	 * 
	 * Synchronization:
	 * This function is guaranteed to be called while the following locks are being held in the
	 * given order:
	 * synchronized(Instance of WebOfTrust)
	 * synchronized(WebOfTrust.getIdentityDownloaderController())
	 * synchronized(Persistent.transactionLock(WebOfTrust.getDatabase())) */
	void storeAbortFetchCommandWithoutCommit(Identity identity);

	/**
	 * Called by the Score computation of {@link WebOfTrust} if it has called
	 * {@link Identity#markForRefetch()} on an {@link Identity} which was eligible for fetching
	 * before and still is, i.e. {@link WebOfTrust#shouldFetchIdentity(Identity)} did not change.
	 * (If it changed from false to true {@link #storeStartFetchCommandWithoutCommit(Identity)} is
	 * called instead, it must use the current {@link Identity#getNextEditionToFetch()} anyway.)
	 * 
	 * markForRefetch() is called if the best capacity of the Identity among all
	 * {@link OwnIdentity}s changed from 0 to &gt; 0, i.e. if it became allowed to introduce other
	 * Identitys by its trust list. It decreases the {@link Identity#getNextEditionToFetch()} to the
	 * {@link Identity#getLastFetchedEdition()} (unless that edition was not fetched yet) to have
	 * the latest trust list imported again: It was imported while the Identity had no capacity, so
	 * its trustees were not created.
	 * 
	 * Implementations have to ensure that the edition getNextEditionToFetch() is downloaded
	 * again, or a newer one, even if they had downloaded it already, e.g. by restarting a running
	 * download which is past that edition. They may keep a running download if it has found a
	 * newer edition meanwhile, i.e. if {@link Identity#getCurrentEditionFetchState()} is not
	 * {@link Identity.FetchState#NotFetched} anymore when they process the command: Importing the
	 * newer trust list serves the purpose of markForRefetch() just as well.
	 * 
	 * Never called for an {@link OwnIdentity}, see https://bugs.freenetproject.org/view.php?id=6475
	 * 
	 * The {@link Trust} and {@link Score} database is guaranteed to be up to date when this
	 * function is called and thus can be used by it.
	 * 
	 * Synchronization:
	 * This function is guaranteed to be called while the following locks are being held in the
	 * given order:
	 * synchronized(Instance of WebOfTrust)
	 * synchronized(WebOfTrust.getIdentityDownloaderController())
	 * synchronized(Persistent.transactionLock(WebOfTrust.getDatabase())) */
	void storeRefetchCommandWithoutCommit(Identity identity);

	/**
	 * Called by the Score computation of {@link WebOfTrust} once it has finished changing the
	 * {@link Score}s, for every {@link Identity} of which it has changed, created or deleted at
	 * least one Score, and which still exists. It is called after
	 * {@link #storeAbortFetchCommandWithoutCommit(Identity)},
	 * {@link #storeStartFetchCommandWithoutCommit(Identity)} and
	 * {@link #storeRefetchCommandWithoutCommit(Identity)}, if any of those is called for the
	 * Identity, so implementations can ignore it if those already told them all they need.
	 * 
	 * It exists for implementations which decide what to download by more than
	 * {@link WebOfTrust#shouldFetchIdentity(Identity)}, which the other callbacks are about:
	 * - IdentityDownloaderFast only downloads Identitys which are directly trusted by an
	 *   {@link OwnIdentity}, i.e. whose rank is 1. The rank can change while shouldFetchIdentity()
	 *   stays true.
	 * - IdentityDownloaderSlow only accepts {@link EditionHint}s of Identitys whose capacity is
	 *   high enough. The capacity can drop to 0 while shouldFetchIdentity() stays true.
	 * 
	 * In opposite to {@link #storeTrustChangedCommandWithoutCommit(Trust, Trust)} this is
	 * guaranteed to be called when the Score database is valid: WoT may defer the Score
	 * computation of a changed {@link Trust}, e.g. while a trust list is imported, and then only
	 * this callback is called with valid Scores for the Identitys which are affected by the Trust.
	 * 
	 * Not called for Score changes caused by creating, deleting and restoring OwnIdentitys, which
	 * have callbacks of their own, except for the Scores which a deleted OwnIdentity had given,
	 * see {@link #storePostDeleteOwnIdentityCommand(Identity)}.
	 * 
	 * Synchronization:
	 * This function is guaranteed to be called while the following locks are being held in the
	 * given order:
	 * synchronized(Instance of WebOfTrust)
	 * synchronized(WebOfTrust.getIdentityDownloaderController())
	 * synchronized(Persistent.transactionLock(WebOfTrust.getDatabase())) */
	void storeScoresChangedCommandWithoutCommit(Identity identity);

	/**
	 * Called by {@link WebOfTrust} when a {@link Trust} is created or deleted or its
	 * {@link Trust#getValue()} changes, after the {@link Score} computation for it, which may
	 * however have been deferred: While a trust list is imported, e.g. by
	 * WebOfTrust.createOwnIdentity() for the Trusts to the seed identities, the Scores are only
	 * computed once all Trusts are stored, so the Score database is NOT guaranteed to be up to
	 * date when this is called.
	 * 
	 * Is NOT called if the {@link Trust#getTruster()} / {@link Trust#getTrustee()} is deleted,
	 * {@link #storePreDeleteIdentityCommand(Identity)} is called for that case.
	 * For the truster / trustee changing their type due to deleting / restoring an
	 * {@link OwnIdentity} there are also separate callbacks.
	 * 
	 * ATTENTION: The passed {@link Trust} objects may be {@link Trust#clone()}s of the original
	 * objects, oldTrust always is. Hence when you want to do database queries using e.g. them,
	 * their {@link Trust#getTruster()} or {@link Trust#getTrustee()} you need to first re-query
	 * those objects from the database by their ID as the clones are unknown to the database.
	 * 
	 * No implementation uses this callback as of now: IdentityDownloaderFast, which used it to
	 * notice changes of the Trusts of OwnIdentitys, uses
	 * {@link #storeScoresChangedCommandWithoutCommit(Identity)} instead as that is called when the
	 * Score database is valid. (Deciding on the Trust alone was wrong, e.g. an OwnIdentity whose
	 * trust tree was not initialized does not give Scores to its trustees, and deciding on the
	 * Scores here was wrong as they may not have been computed yet.)
	 * TODO: Code quality: Remove this callback, and its calls in WebOfTrust.setTrustWithoutCommit()
	 * and WebOfTrust.removeTrustWithoutCommit(), unless a new implementation needs it.
	 * 
	 * Synchronization:
	 * This function is guaranteed to be called while the following locks are being held in the
	 * given order:
	 * synchronized(Instance of WebOfTrust)
	 * synchronized(WebOfTrust.getIdentityDownloaderController())
	 * synchronized(Persistent.transactionLock(WebOfTrust.getDatabase())) */
	void storeTrustChangedCommandWithoutCommit(Trust oldTrust, Trust newTrust);

	/**
	 * Called by {@link WebOfTrust} when we've downloaded the list of {@link Trust} values of a
	 * remote {@link Identity} and as a bonus payload have received an {@link EditionHint} for
	 * another {@link Identity} it has assigned a {@link Trust} to. An edition hint is the number of
	 * the latest {@link FreenetURI#getEdition()} of the given {@link Identity} as claimed by a
	 * remote identity. We can try to download the hint and if it is indeed downloadable, we are
	 * lucky - but it may very well be a lie. In that case, to avoid DoS, we must discard it and try
	 * the next lower hint we received from someone else.
	 * 
	 * NOTICE: EditionHints are almost passed as-is without much sanity checking. Thus:
	 * - Implementations MUST on their own check {@link WebOfTrust#shouldFetchIdentity(Identity)}
	 *   for the recipient of the hint.
	 * - Implementations MUST also decide on their own whether it is safe to use the given hints
	 *   with regards to their rules of the required trustworthiness of the hint's provider:  
	 *   The callers of this callback only check if the provider's
	 *   {@link WebOfTrust#getBestCapacity(Identity)} is >= {@link EditionHint#MIN_CAPACITY}
	 *   (because the EditionHint constructor would throw otherwise), the
	 *   {@link WebOfTrust#getBestScore(Identity)} is not checked, so even hints of distrusted
	 *   providers are passed.    
	 *   But it is advisable to stick to accepting all those hints when taking the concept of
	 *   "stability" of Score computation into consideration. For an explanation of this concept see
	 *   the documentation inside {@link XMLTransformer#importIdentity(FreenetURI,
	 *   java.io.InputStream)}.
	 * 
	 * The {@link Trust} and {@link Score} database is guaranteed to be up to date when this
	 * function is called and thus can be used by it for the aforementioned purposes.
	 * 
	 * Synchronization:
	 * This function is guaranteed to be called while the following locks are being held in the
	 * given order:
	 * synchronized(Instance of WebOfTrust)
	 * synchronized(WebOfTrust.getIdentityDownloaderController())
	 * synchronized(Persistent.transactionLock(WebOfTrust.getDatabase())) */
	void storeNewEditionHintCommandWithoutCommit(EditionHint hint);

	/**
	 * Called by the {@link XMLTransformer} after it has imported a new edition of an
	 * {@link Identity} from the {@link IdentityFileQueue} (which has been added to the queue by an
	 * IdentityDownloader before).  
	 * The edition can be obtained from {@link Identity#getLastFetchedEdition()}.
	 * FIXME: The IdentityInserter should call this for an {@link OwnIdentity} after
	 * OwnIdentity.onInserted() has marked the inserted edition as fetched: IdentityDownloaderFast
	 * subscribes to the USKs of OwnIdentitys (for restoreOwnIdentity()) and thus downloads every
	 * inserted edition, which the XMLTransformer then ignores as it is fetched already - that is
	 * harmless. But {@link EditionHint}s about an OwnIdentity which were stored while it was being
	 * restored are only deleted by this callback, so a hint for an edition which is inserted
	 * later stays in the download queue of IdentityDownloaderSlow, which then downloads the
	 * edition needlessly, and fails the assert() in IdentityDownloaderSlow.run() which checks
	 * that hints are only stored for editions above the last fetched one.
	 * 
	 * The {@link IdentityDownloader} interface JavaDoc requires IdentityDownloader implementations
	 * as a whole to be safe against loss of the output {@link IdentityFileQueue} upon restarts of
	 * WoT. This callback here exists to guarantee that as follows:  
	 * IdentityDownloader implementations should **not** change the
	 * {@link Identity#getLastFetchedEdition()} (and/or their own database which keep track of it)
	 * in the "onSuccess()" callbacks of fred (which are called when a download finishes, they then
	 * typically hand it to the IdentityFileQueue).  
	 * Instead, onSuccess() shall only be used to store the IdentityFile to the IdentityFileQueue,
	 * and the database update to mark an edition as downloaded shall be deferred to this callback
	 * here.  
	 * Then loss of the queue contents will keep the {@link Identity#getLastFetchedEdition()}
	 * (and/or the downloader's database) in a state which shows that the edition wasn't downloaded
	 * yet and thus the IdentityDownloader will download it again.
	 * To ensure already downloaded editions are not downloaded again in between onSuccess() and
	 * onNewEditionImported() implementations should use
	 * {@link IdentityFileQueue#containsAnyEditionOf(FreenetURI)} in their download scheduler to not
	 * start a download for an Identity if that function returns true and thereby indicates that
	 * they've already downloaded an edition of that Identity.   
	 * See the large documentation inside of {@link IdentityDownloaderSlow#onSuccess(
	 * freenet.client.FetchResult, freenet.client.async.ClientGetter)} for why this whole design
	 * pattern is a good idea.
	 * As a side effect this design pattern also ensures collaboration among IdentityDownloaders:  
	 * If one implementation downloads an edition, other implementations running in parallel may
	 * avoid trying to download the same edition again.
	 * 
	 * Synchronization:
	 * This function is guaranteed to be called while the following locks are being held in the
	 * given order:
	 * synchronized(Instance of WebOfTrust)
	 * synchronized(WebOfTrust.getIdentityDownloaderController())
	 * synchronized(Persistent.transactionLock(WebOfTrust.getDatabase())) */
	@NeedsTransaction void onNewEditionImported(Identity identity);

	/**
	 * ATTENTION: For debugging purposes only.
	 * 
	 * Tests whether the state of this downloader about the given {@link Identity} is consistent
	 * with its own rules of what to download given the current {@link Trust} and {@link Score}
	 * database, considering the commands which it has stored but not processed yet as processed.
	 * E.g. whether it is downloading an Identity which it shouldn't download, or whether it is not
	 * downloading one which it should.
	 * Each implementation decides on its own what it can test, as not every implementation
	 * downloads every Identity. Implementations should log the reason if they return false.
	 * 
	 * Called by WebOfTrust.computeAllScoresWithoutCommit() for every Identity once it has computed
	 * all Scores and called the Score change callbacks, i.e. when the state of the downloaders
	 * should be up to date. If this returns false, the Score computation (or whoever else changed
	 * what should be downloaded) forgot to call the callbacks, or the downloader did not process
	 * them correctly. WoT then calls {@link #storeStartFetchCommandWithoutCommit(Identity)} or
	 * {@link #storeAbortFetchCommandWithoutCommit(Identity)}, and
	 * {@link #storeScoresChangedCommandWithoutCommit(Identity)}, to repair it.
	 * 
	 * This replaces the former function getShouldFetchState(), which returned whether a
	 * downloader would download the Identity and was compared to
	 * {@link WebOfTrust#shouldFetchIdentity(Identity)} by the caller: That could not detect missing
	 * downloads as IdentityDownloaderSlow had to return true for every eligible Identity, and it
	 * could not detect an IdentityDownloaderFast download of an Identity which only
	 * IdentityDownloaderSlow should download.
	 * 
	 * Must not change anything.
	 * 
	 * Synchronization:
	 * This function is guaranteed to be called while the following locks are being held in the
	 * given order:
	 * synchronized(Instance of WebOfTrust)
	 * synchronized(WebOfTrust.getIdentityDownloaderController())
	 * synchronized(Persistent.transactionLock(WebOfTrust.getDatabase()))
	 * 
	 * @return False if an inconsistency was found. */
	boolean selfTest(Identity identity);

	/**
	 * ATTENTION: For debugging purposes only.
	 * 
	 * Should delete all queued commands about starting/stopping downloads.
	 * I.e. it should delete the whole db4o database table of the implementation.
	 * TODO: Code quality: Hence rename to e.g. deleteDatabaseContents().
	 * 
	 * This is to allow {@link WebOfTrust#checkForDatabaseLeaks()} to test for whether there are
	 * any database leaks in the subsystems of WoT.
	 * 
	 * Synchronization:
	 * This function is NOT called with any locks held! It has to create a database transaction of
	 * its own as follows, while taking the thereby listed locks:
	 * <code>
	 * synchronized(Instance of WebOfTrust) {
	 * synchronized(WebOfTrust.getIdentityDownloaderController()) {
	 * synchronized(Persistent.transactionLock(WebOfTrust.getDatabase())) {
	 *     try {
	 *        deleteTheCommands();
	 *        Persistent.checkedCommit(database, this);
	 *     } catch(RuntimeException e) {
	 *        Persistent.checkedRollbackAndThrow(database, this, e);
	 *     }
	 * }}}
	 * </code> */
	void deleteAllCommands();

	/**
	 * Schedules processing of any commands which have been enqueued using the store...() functions,
	 * with a delay of 0.
	 * This is useful because normally commands are enqueued for batch processing with a delay of
	 * e.g. 1 minute (to ensure multiple commands enqueued in a short timespan get processed at once
	 * to keep overhead low) but certain actions in the user interface should be processed ASAP.
	 * 
	 * NOTICE: You do **not** need to call any function to trigger regular, non-immediate command
	 * processing. All functions for storing commands do that on their own. */
	public void scheduleImmediateCommandProcessing();

}
