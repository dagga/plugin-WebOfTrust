/* This code is part of WoT, a plugin for Freenet. It is distributed 
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import plugins.WebOfTrust.Identity.FetchState;
import plugins.WebOfTrust.database.Database;
import plugins.WebOfTrust.database.ObjectSet;
import plugins.WebOfTrust.database.Query;
import plugins.WebOfTrust.introduction.IntroductionPuzzleStore;
import plugins.WebOfTrust.network.input.EditionHint;
import plugins.WebOfTrust.network.input.IdentityDownloader;
import plugins.WebOfTrust.network.input.IdentityDownloaderController;

import freenet.keys.FreenetURI;
import freenet.support.Logger;

/**
 * Upgrades an opened {@link Db4oDatabase} of an older version of WoT to
 * {@link WebOfTrust#DATABASE_FORMAT_VERSION}. {@link Db4oDatabaseFile} has checked before that this
 * is possible, and has copied the database to a backup. */
final class Db4oDatabaseUpgrade {

	private final WebOfTrust mWoT;

	private final Database mDB;

	private final Configuration mConfig;

	private final IntroductionPuzzleStore mPuzzleStore;

	private final IdentityDownloaderController mFetcher;

	private final SubscriptionManager mSubscriptionManager;

	private static transient volatile boolean logDEBUG = false;

	static {
		Logger.registerClass(Db4oDatabaseUpgrade.class);
	}

	/** @param wot Must have created its subsystems but not started them yet. */
	Db4oDatabaseUpgrade(WebOfTrust wot) {
		mWoT = wot;
		mDB = wot.getDatabase();
		mConfig = wot.getConfig();
		mPuzzleStore = wot.getIntroductionPuzzleStore();
		mFetcher = wot.getIdentityDownloaderController();
		mSubscriptionManager = wot.getSubscriptionManager();
	}

	/**
	 * Does nothing if the database has the current format already.
	 *
	 * ATTENTION: Please ensure that no threads are using the IntroductionPuzzleStore / IdentityFetcher / SubscriptionManager while this is executing.
	 * It doesn't synchronize on the IntroductionPuzzleStore / IdentityFetcher / SubscriptionManager because it assumes that they are not being used yet.
	 * (I didn't upgrade this function to do the locking because it would be much work to test the changes for little benefit)
	 * 
	 * ATTENTION: After having written upgrade code, it is a good idea to set the log level to DEBUG (see developer-documentation/Debugging.txt)
	 * and check whether the startup database integrity test {@link WebOfTrust#verifyDatabaseIntegrity()} succeeds.
	 */
	void upgradeIfNecessary() {
		int databaseFormatVersion = mConfig.getDatabaseFormatVersion();
		
		if(databaseFormatVersion == WebOfTrust.DATABASE_FORMAT_VERSION)
			return;
		
		// Db4oDatabaseFile.open() refuses them before, this is only a safety net.
		if(databaseFormatVersion < Db4oDatabaseFile.OLDEST_UPGRADEABLE_DATABASE_FORMAT_VERSION) {
			throw new UnsupportedOperationException(
				Db4oDatabaseFile.getTooOldDatabaseFormatMessage(
					databaseFormatVersion, mWoT.getDatabaseFile()));
		}
	
		Logger.normal(this, "Upgrading database format version " + databaseFormatVersion);
		
		synchronized(mWoT) {
		synchronized(mPuzzleStore) { // For deleteWithoutCommit(Identity) / restoreOwnIdentityWithoutCommit()
		synchronized(mFetcher) { // For deleteWithoutCommit(Identity) / restoreOwnIdentityWithoutCommit()
		synchronized(mSubscriptionManager) { // For deleteWithoutCommit(Identity) / restoreOwnIdentityWithoutCommit()
		synchronized(Persistent.transactionLock(mDB)) {
			try {
				// Initializes Configuration.getConstantRandomPad(), which format 8 added, i.e.
				// it belongs to upgradeDatabaseFormatVersion7(). But it must be done before all
				// upgrade functions: EditionHint objects need it, and
				// upgradeDatabaseFormatVersion4() creates them by restoreOwnIdentityWithoutCommit().
				if(databaseFormatVersion < 8)
					mConfig.upgradeDatabaseFormatVersion7();

                // upgradeDatabaseFormatVersion12345() must be called before the individual upgrade
                // functions. See its JavaDoc.
                // Notice: The below switch() might call it again. That won't break anything.
                if (databaseFormatVersion < 5)
                    upgradeDatabaseFormatVersion12345();

				// Formats 1 to 3 are refused, see Db4oDatabaseFile.OLDEST_UPGRADEABLE_DATABASE_FORMAT_VERSION.
				switch(databaseFormatVersion) {
					case 4: upgradeDatabaseFormatVersion4(); mConfig.setDatabaseFormatVersion(++databaseFormatVersion);
                    case 5: upgradeDatabaseFormatVersion12345(); mConfig.setDatabaseFormatVersion(++databaseFormatVersion);
					case 6: upgradeDatabaseFormatVersion6(); mConfig.setDatabaseFormatVersion(++databaseFormatVersion);
					case 7: upgradeDatabaseFormatVersion7(); mConfig.setDatabaseFormatVersion(++databaseFormatVersion);
					case 8: break;
					default:
						throw new UnsupportedOperationException("Your database is newer than this WOT version! Please upgrade WOT.");
				}

				mConfig.storeAndCommit();
				Logger.normal(this, "Upgraded database to format version " + databaseFormatVersion);
			} catch(RuntimeException e) {
				Persistent.checkedRollbackAndThrow(mDB, this, e);
			}
		}
		}
		}
		}
		}

		if(databaseFormatVersion != WebOfTrust.DATABASE_FORMAT_VERSION)
			throw new RuntimeException("Your database is too outdated to be upgraded automatically, please create a new one by deleting " 
					+ mWoT.getDatabaseFile() + ". Contact the developers if you really need your old data.");
	}
	
	/**
	 * Upgrades database format version 4 to version 5.
	 * 
	 * This deletes {@link OwnIdentity} objects which duplicate non-own {@link Identity} objects
	 * and restores a single OwnIdentity from the non-own one by
	 * {@link WebOfTrust#restoreOwnIdentityWithoutCommit(FreenetURI)}.
	 * These could be caused to exist by a bug in {@link WebOfTrust#createOwnIdentity(FreenetURI, String, boolean, String)}: It would not properly check whether
	 * a matching {@link Identity} object already exists when creating an {@link OwnIdentity} object from a certain {@link FreenetURI}.
	 * See <a href="https://bugs.freenetproject.org/view.php?id=6207">the relevant bugtracker entry</a>.
	 * 
	 * The upgrade of format 2, which was removed, did the same to fix the aftermath of
	 * https://bugs.freenetproject.org/view.php?id=6085, which had the same symptoms: That was
	 * caused by restoreOwnIdentity() not detecting that there is a non-own version of the
	 * identity.
	 */
	private void upgradeDatabaseFormatVersion4() {
		// The fix of restoreOwnIdentity() actually happened in Freenet itself: FreenetURI.deriveRequestURIFromInsertURI() was
		// fixed to work with certain SSKs. So we need to make sure that we are actually running on a build which has the fix.
		if(freenet.node.Version.buildNumber() < 1457)
			throw new RuntimeException("You need at least Freenet build 1457 to use this WOT version!");

		Logger.normal(this, "Searching for duplicate OwnIdentity objects...");
		for(final Identity identity : mWoT.getAllNonOwnIdentities()) {
			final Query query = mDB.query();
			query.constrain(OwnIdentity.class);
			query.descend("mID").constrain(identity.getID());
			final ObjectSet<OwnIdentity> duplicates = new Persistent.InitializingObjectSet<OwnIdentity>(mWoT, query);
			
			if(duplicates.size() == 0)
				continue;
			
			FreenetURI insertURI = null;
			try {
				// We need to prevent computeAllScoresWithoutCommit from happening in deleteWithoutCommit(Identity):
				// It might fail if duplicates exist and the user has enabled assertions.
				// beginTrustListImport() would delay it until we call mWoT.finishTrustListImport() after we got rid of the
				// duplicates. But it also contains asserts which fail. So we emulate its behavior:
				assert(!mWoT.mTrustListImportInProgress);
				mWoT.mTrustListImportInProgress = true;
				
				for(final OwnIdentity duplicate : duplicates) {
					Logger.warning(this, "Found duplicate OwnIdentity during database upgrade, deleting it:" + duplicate);
					mWoT.deleteWithoutCommit(duplicate);
					assert (insertURI == null || insertURI.equalsKeypair(duplicate.getInsertURI()));
					insertURI = duplicate.getInsertURI();
				}
				mWoT.finishTrustListImport();
			} catch(RuntimeException e) {
				mWoT.abortTrustListImport(e);
				throw e;
			}
		
			Logger.warning(this, "Restoring a single OwnIdentity for the deleted duplicates...");
			try {
				mWoT.restoreOwnIdentityWithoutCommit(insertURI);
			} catch (Exception e) {
				throw new RuntimeException(e);
			}
		}
	}

    /**
     * Upgrades necessary for all database format versions up to 5.<br>
     * ATTENTION: Must be called before any further database format upgrade code, see the second
     * to next section for an explanation.<br><br>
     * 
     * The {@link FreenetURI} functions for storing {@link FreenetURI} inside of db4o were removed
     * from fred recently. Thus, we must store {@link FreenetURI} as {@link String} instead.<br>
     * This function copies the {@link FreenetURI} members of stored {@link Identity} and
     * {@link OwnIdentity} objects to the new String equivalents.<br><br>
     * 
     * This function must be called before all other database upgrade code because the
     * {@link Identity} and {@link OwnIdentity} classes have been changed to only use the String
     * field of their URIs. Thus, if we did not convert the FreenetURI to String before calling
     * further database upgrade code, there would be {@link NullPointerException}s if the other
     * database upgrade code used Identity/OwnIdentity functions which try to access the String URI.
     * <br><br>
     * 
     * It is safe to call this function multiple times, as
     * {@link Identity#upgradeDatabaseFormatVersion12345WithoutCommit()} is idempotent.<br><br>
     * 
     * TODO: When removing this upgrade code path, remove the following deprecated code as well:<br>
     * - {@link Identity#mRequestURI}<br>
     * - {@link Identity#upgradeDatabaseFormatVersion12345WithoutCommit()}<br>
     * - {@link OwnIdentity#mInsertURI}<br>
     * - {@link OwnIdentity#upgradeDatabaseFormatVersion12345WithoutCommit()}
     */
    private void upgradeDatabaseFormatVersion12345() {
        Logger.normal(this, "Converting FreenetURI to String...");
        for(Identity identity : mWoT.getAllIdentities()) {
            identity.upgradeDatabaseFormatVersion12345WithoutCommit();
        }
        
        if(logDEBUG) {
            // Since nothing should store FreenetURI inside the database anymore after the
            // format upgrade of this function, it is quite easy to test whether the function works:
            // Query the database for FreenetURI objects. We do this now...
            Logger.debug(this, "Checking database for leaked FreenetURI objects...");
            
            final Query query = mDB.query();
            query.constrain(FreenetURI.class);
            
            int leakCounter = 0;
            for(FreenetURI uri : query.<FreenetURI>execute()) {
                Logger.error(this, "Found leaked FreenetURI: " + uri);
                ++leakCounter;
                // Don't delete it: If this happens, there is a bug in this database format upgrade
                // function, and it should be fixed. Also, this code only gets executed if DEBUG
                // logging is enabled, so there wouldn't be any use in deleting it here.
            }
            
            Logger.debug(this, "Count of leaked FreenetURI: " + leakCounter);
        }
        Logger.normal(this, "Finished converting FreenetURI to String.");
    }

	/**
	 * Upgrades database format version 6 to version 7.<br><br>
	 *
	 * Initializes values of:<br>
	 * {@link Configuration#getLastDefragDate()}<br>
	 * {@link Configuration#getLastVerificationOfScoresDate()} */
	private void upgradeDatabaseFormatVersion6() {
		Logger.normal(this, "Setting dates of last defrag / score verification to 'now'...");

		// We default to pretend that defrag/verification were just run: Old versions of WoT ran
		// them at *every* startup, so we can safely assume they were just run.
		mConfig.updateLastDefragDate();
		mConfig.updateLastVerificationOfScoresDate();
		mConfig.storeWithoutCommit();
	}

	/**
	 * Upgrades database format version 7, the format of release build0021, to version 8, the
	 * format of the new {@link IdentityDownloader} implementations of
	 * https://bugs.freenetproject.org/view.php?id=3816<br><br>
	 *
	 * - Deletes the commands of the legacy {@link IdentityFetcher}.<br>
	 * - {@link Configuration#getConstantRandomPad()} is initialized by {@link #upgradeIfNecessary()}
	 *   before this is called, see there.<br>
	 * - Schedules a defragmentation of the database at the next startup.<br>
	 * - Sets the missing {@link Identity#getLastFetchedDate()} of fetched Identitys, see
	 *   {@link Identity#upgradeDatabaseFormatVersion7WithoutCommit()}.<br>
	 * - Calls {@link Identity#markForRefetch()} upon non-own Identitys whose current edition
	 *   failed parsing, to fix the leftovers of a bug.<br>
	 * - Initializes {@link Trust#getTrusteeEdition()} to -1, "unknown", for all Trusts.<br><br>
	 * 
	 * It does not create any {@link EditionHint} objects, see the comment at the end of the
	 * function for why.<br>
	 * It does not need to notify the {@link IdentityDownloader}s about anything: It is called
	 * by {@link #upgradeIfNecessary()} before {@link IdentityDownloaderController#start()}, and the
	 * downloaders compute their initial state from the database at start(), see the comment at
	 * the ParsingFailed loop.<br><br>
	 * 
	 * ATTENTION: The upgrade only works in one direction, WoT of format 7 refuses a database of
	 * format 8. {@link Db4oDatabaseFile#open(WebOfTrust, java.io.File, boolean)} copies the database to a backup before, see
	 * {@link Db4oDatabaseFile#backupDatabaseBeforeUpgrade(java.io.File, int)}. */
	private void upgradeDatabaseFormatVersion7() {
		// IdentityFetcher is not being used during normal operation anymore, its only ever used
		// for debugging (see IdentityDownloaderController.USE_LEGACY_REFERENCE_IMPLEMENTATION).
		// As the IdentityFetcher only deletes its commands at startup, not at shutdown, old
		// databases may contain stale IdentityFetcherCommand objects which wouldn't get deleted
		// without starting the legacy IdentityFetcher.
		// Thus we delete them manually now.
		Logger.normal(this, "Deleting commands of the legacy IdentityFetcher ...");
		IdentityFetcher f = new IdentityFetcher(mWoT, null, null, mFetcher);
		f.deleteAllCommandsWithoutCommit();
		Logger.normal(this, "Deleting commands of the legacy IdentityFetcher finished.");
		
		// Configuration.upgradeDatabaseFormatVersion7() was already called by upgradeIfNecessary().
		// New fields were added to classes, e.g. Trust.mTrusteeTrustListEdition, and the
		// commands of the legacy IdentityFetcher were deleted. So compact the database by
		// defragmenting it. This must happen at the next startup, not now:
		// Defragmenting only works upon a closed database whose format version is current,
		// and it will be current once upgradeIfNecessary() has committed.
		// This overrides the "defragmentation was just done" set by upgradeDatabaseFormatVersion6()
		// for even older databases.
		mConfig.scheduleDefragmentationWithoutCommit();
		mConfig.storeWithoutCommit();
		
		Logger.normal(this, "Initializing missing dates of last fetch ...");
		int fixedDates = 0;
		for(Identity i : mWoT.getAllIdentities()) {
			if(i.upgradeDatabaseFormatVersion7WithoutCommit()) {
				i.storeWithoutCommit();
				++fixedDates;
			}
		}
		Logger.normal(this, "Initialized missing dates of last fetch: " + fixedDates);
		
		Logger.normal(this, "Fixing leftovers from markForRefetch() bug ...");
		for(Identity i : mWoT.getAllIdentities()) {
			if(i.getCurrentEditionFetchState() != FetchState.ParsingFailed)
				continue;
			
			// OwnIdentity.markForRefetch() does nothing but log an error: The edition of an
			// OwnIdentity is managed by the IdentityInserter and restoreOwnIdentity(), and
			// IdentityDownloaderFast downloads all OwnIdentitys anyway.
			if(i instanceof OwnIdentity)
				continue;
			
			// Fix for bug in previous version of Identity.markForRefetch():
			// It would not trigger a refetch upon ParsingFailed.
			// See commit fb04bb371ad82ddfa786891936ee04b8922d7a48
			// (Calling markForRefetch() again instead of manually correcting the FetchState
			// will refetch one more edition than necessary, though that doesn't hurt because
			// very few Identitys will be affected.)
			// markForRefetch() demands that the IdentityDownloader is notified, i.e. that
			// IdentityDownloader.storeRefetchCommandWithoutCommit() is called. That is not
			// necessary here, and would have no effect, as the IdentityDownloaders aren't started
			// yet and build their state from the database at start():
			// - IdentityDownloaderFast.start() deletes all its commands of the previous session,
			//   which would include the refetch command, and schedules the download of all
			//   OwnIdentitys and their direct trustees at their getNextEditionToFetch(). So if it
			//   downloads the Identity it starts at the decreased edition.
			// - IdentityDownloaderSlow only downloads editions for which it has an EditionHint.
			//   Its refetch command would only create them from Trust.getTrusteeEdition(), which
			//   is unknown (-1) for all Trusts after this upgrade. It accepts the hints of the
			//   trust lists downloaded after the upgrade for every edition above the decreased
			//   getLastFetchedEdition(), so the Identity is downloaded again once one of its
			//   trusters publishes a new trust list.
			// tnr.DatabaseUpgradeFromFormat7Test.testParsingFailedIdentityIsRefetched() tests both.
			Logger.normal(this, "Calling markForRefetch() upon: " + i);
			i.markForRefetch();
			i.storeWithoutCommit();
		}
		Logger.normal(this, "Finished fixing leftovers from markForRefetch() bug.");
		
		// The new IdentityDownloaderSlow only downloads editions of Identitys for which it has
		// EditionHint objects. An EditionHint is the edition of an Identity which a single
		// truster has published in its trust list, and Trust.getTrusteeEdition() keeps a copy of
		// it. The old database doesn't contain this "truster -> trustee edition" information: We
		// only stored the highest edition hint of all trusters, Identity.getLatestEditionHint(),
		// which can be used for DoS by publishing a too high one. So we cannot create any
		// EditionHint objects, and initialize Trust.getTrusteeEdition() to -1, "unknown".
		// 
		// The former FIXME here proposed to bootstrap the EditionHints by re-downloading all
		// Identitys by Identity.markForRefetch(). We intentionally do NOT do that (decided in
		// https://bugs.freenetproject.org/view.php?id=3816, "option A"):
		// - Re-downloading all n Identitys on every upgraded node would be a one-time O(n^2)
		//   burst of network-wide downloads during the adoption of the release, i.e. exactly
		//   the load the new IdentityDownloaders are meant to avoid.
		// - It wouldn't even work: IdentityDownloaderSlow downloads nothing without EditionHints,
		//   so we would need to create synthetic hints, e.g. from the untrusted
		//   Identity.getLatestEditionHint().
		// - The existing data stays valid: All Identitys, Trusts and Scores of the old database
		//   are kept, so nothing needs to be downloaded again to be usable.
		// Instead the database converges organically:
		// - IdentityDownloaderFast subscribes to the USKs of all OwnIdentitys and of the
		//   Identitys they trust directly, e.g. the seed identities, at every start(). So
		//   their new editions are downloaded as before.
		// - Downloading a new edition of a trust list stores EditionHints for the trustees, so
		//   IdentityDownloaderSlow then downloads the new editions of the Identitys further away,
		//   hop by hop. Every Identity re-inserts its trust list at least every
		//   IdentityInserter.MAX_UNCHANGED_TIME_BEFORE_REINSERT (3 days), so each hop takes at
		//   most about that long until a new edition is noticed.
		// Until then an Identity which isn't directly trusted by an OwnIdentity stays at the
		// edition which the old database knew.
		for(Trust t : mWoT.getAllTrusts()) {
			t.upgradeDatabaseFormatVersion7();
			t.storeWithoutCommit();
		}
	}

}
