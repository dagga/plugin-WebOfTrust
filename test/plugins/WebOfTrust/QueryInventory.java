/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static plugins.WebOfTrust.QueryInventory.Frequency.AT_STARTUP;
import static plugins.WebOfTrust.QueryInventory.Frequency.PERIODICALLY;
import static plugins.WebOfTrust.QueryInventory.Frequency.PER_CHANGED_SCORE;
import static plugins.WebOfTrust.QueryInventory.Frequency.PER_COMMAND;
import static plugins.WebOfTrust.QueryInventory.Frequency.PER_IMPORT;
import static plugins.WebOfTrust.QueryInventory.Frequency.PER_IMPORTED_TRUST;
import static plugins.WebOfTrust.QueryInventory.Frequency.PER_REQUEST;
import static plugins.WebOfTrust.QueryInventory.Frequency.PER_ROW_OF_PAGE;
import static plugins.WebOfTrust.QueryInventory.Frequency.RARELY;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;

import plugins.WebOfTrust.IdentityFetcher.IdentityFetcherCommand;
import plugins.WebOfTrust.IdentityFetcher.StartFetchCommand;
import plugins.WebOfTrust.SubscriptionManager.Client;
import plugins.WebOfTrust.SubscriptionManager.IdentitiesSubscription;
import plugins.WebOfTrust.SubscriptionManager.Notification;
import plugins.WebOfTrust.SubscriptionManager.Subscription;
import plugins.WebOfTrust.Trust.TrustID;
import plugins.WebOfTrust.database.Constraint;
import plugins.WebOfTrust.database.Database;
import plugins.WebOfTrust.database.Query;
import plugins.WebOfTrust.introduction.IntroductionPuzzle;
import plugins.WebOfTrust.introduction.IntroductionPuzzle.PuzzleType;
import plugins.WebOfTrust.introduction.OwnIntroductionPuzzle;
import plugins.WebOfTrust.network.input.EditionHint;
import plugins.WebOfTrust.network.input.IdentityDownloaderFast.DownloadSchedulerCommand;
import plugins.WebOfTrust.network.input.IdentityDownloaderFast.StartDownloadCommand;
import plugins.WebOfTrust.util.CurrentTimeUTC;

/**
 * All queries of WoT: Where they are, how often they are executed, how many rows they return on a
 * real node, and with which index the database must find these rows. {@link H2QueryPlanTest} checks
 * the index, and that no query is missing here.
 *
 * When adding a query to WoT add it here, too: Each function which contains queries needs entries
 * with the same fields. If the test says that the index is not used then the query can need a
 * different {@link Persistent.IndexedField}. */
final class QueryInventory {

	/** The most frequent ones first. */
	enum Frequency {
		/** For each identity which the computation of Scores visits: Thousands for some imports. */
		PER_CHANGED_SCORE,
		/** For each trust of a downloaded trust list, up to {@link
		 *  XMLTransformer#MAX_IDENTITY_XML_TRUSTEE_AMOUNT}. */
		PER_IMPORTED_TRUST,
		/** Once or a few times for each downloaded identity or puzzle. */
		PER_IMPORT,
		/** For each command or event which is processed. */
		PER_COMMAND,
		/** For each row of a page of the web interface. */
		PER_ROW_OF_PAGE,
		/** For each web page or FCP message. */
		PER_REQUEST,
		/** By background threads, every few minutes or hours. */
		PERIODICALLY,
		AT_STARTUP,
		/** For example when the user deletes an identity, or for debugging. */
		RARELY
	}

	/** The value of {@link Entry#index} if all rows are returned: Reading the whole table is the
	 *  fastest way then. */
	static final String ALL_ROWS = "all rows are needed";

	/** The value of {@link Entry#index} if rows may be skipped without an index, because the table
	 *  is small, because most rows are returned, or because no index can help. */
	static final String FULL_SCAN = "full scan is accepted";

	/** The value of {@link Entry#index} for the index on the class of the objects. */
	static final String CLASS = "class";

	/** The value of {@link Entry#index} for the puzzles of one inserter and day: Both fields only
	 *  match a few tens of puzzles. */
	private static final String INSERTER_OR_DAY = "mInserter or mDayOfInsertion";

	/** The value of {@link Entry#index} if the query only exists for db4o, because it is about the
	 *  file, or about a format which only db4o files have. */
	static final String ONLY_DB4O = "db4o";

	/** The objects with which the values in the constraints are compared. Must be stored. */
	static final class Parameters {
		private final Database db;
		private final OwnIdentity own;
		private final Identity truster;
		private final Identity trustee;
		private final Client client;
		private final Subscription<?> subscription;

		Parameters(Database db, OwnIdentity own, Identity truster, Identity trustee,
				Subscription<?> subscription) {
			this.db = db;
			this.own = own;
			this.truster = truster;
			this.trustee = trustee;
			this.subscription = subscription;
			this.client = PersistentObjects.initialize(
				(Client)PersistentObjects.get(subscription, "mClient"));
		}

		private Query query(Class<?> type) {
			final Query result = db.query();
			result.constrain(type);
			return result;
		}

		private Query query(Class<?> type, Class<?> excluded) {
			final Query result = query(type);
			result.constrain(excluded).not();
			return result;
		}

		private Query query(Class<?> type, String field, Object value) {
			final Query result = query(type);
			result.descend(field).constrain(value);
			return result;
		}

		private Query referring(Class<?> type, String field, Object object) {
			final Query result = query(type);
			result.descend(field).constrain(object).identity();
			return result;
		}

		private String getTrustID(Identity truster, Identity trustee) {
			return new TrustID(truster, trustee).toString();
		}
	}

	interface QueryBuilder {
		/** @return The query on which execute() is called. */
		Query build(Parameters p);
	}

	static final class Entry {
		/** Class and function which contains the query. */
		final String location;

		final Frequency frequency;

		/** How many rows are returned on a real node, see {@link DatabaseGraph}. */
		final String rows;

		/** The field on whose index the rows must be found ("x or y" if both are good), or
		 *  {@link #CLASS}, {@link #ALL_ROWS}, {@link #FULL_SCAN} or {@link #ONLY_DB4O}. */
		final String index;

		/** Null for {@link #ONLY_DB4O}. */
		final QueryBuilder query;

		private Entry(String location, Frequency frequency, String rows, String index,
				QueryBuilder query) {
			this.location = location;
			this.frequency = frequency;
			this.rows = rows;
			this.index = index;
			this.query = query;
		}
	}

	private static final List<Entry> sEntries = new ArrayList<Entry>();

	static final List<Entry> ENTRIES = Collections.unmodifiableList(sEntries);

	private QueryInventory() { }

	private static void add(String location, Frequency frequency, String rows, String index,
			QueryBuilder query) {
		sEntries.add(new Entry(location, frequency, rows, index, query));
	}

	static {
		/* Identities: 21,148, one or a few own ones */

		add("WebOfTrust.getIdentityByID", PER_IMPORTED_TRUST, "0 to 1", "mID",
			p -> p.query(Identity.class, "mID", p.trustee.getID()));
		add("WebOfTrust.getOwnIdentityByID", PER_REQUEST, "0 to 1", "mID",
			p -> p.query(OwnIdentity.class, "mID", p.own.getID()));
		add("WebOfTrust.getAllOwnIdentities", PER_IMPORTED_TRUST, "1", CLASS,
			p -> p.query(OwnIdentity.class));
		add("WebOfTrust.getAllIdentities", AT_STARTUP, "21,148", ALL_ROWS,
			p -> p.query(Identity.class));
		add("WebOfTrust.getAllNonOwnIdentities", PER_REQUEST, "21,147", FULL_SCAN,
			p -> p.query(Identity.class, OwnIdentity.class));
		add("WebOfTrust.getAllNonOwnIdentitiesSortedByModification", PERIODICALLY, "21,147",
			FULL_SCAN, p -> {
				final Query q = p.query(Identity.class, OwnIdentity.class);
				q.descend("mLastFetchedDate").orderDescending();
				return q;
			});
		add("WebOfTrust.getNumberOfUnfetchedIdentities", PER_REQUEST, "hundreds to thousands",
			"mLastFetchedDate", p -> {
				final Query q = p.query(Identity.class, OwnIdentity.class);
				q.descend("mLastFetchedDate").constrain(new Date(0));
				return q;
			});
		add("WebOfTrust.upgradeDatabaseFormatVersion4", RARELY, "0", "mID",
			p -> p.query(OwnIdentity.class, "mID", p.trustee.getID()));

		// KnownIdentitiesPage. The filter is a part of the nickname, so no index helps.
		for(String filter : new String[] { null, "name1" }) {
			for(boolean ascending : new boolean[] { false, true }) {
				addFilteredAndSorted(filter, "21,148", filter == null ? ALL_ROWS : FULL_SCAN, p ->
					sort(p.query(Identity.class), "mNickname", ascending));
				addFilteredAndSorted(filter, "21,130", FULL_SCAN, p ->
					sort(p.referring(Score.class, "mTruster", p.own), "mValue", ascending)
						.descend("mTrustee"));
				addFilteredAndSorted(filter, "tens to hundreds", "mTruster", p ->
					sort(p.referring(Trust.class, "mTruster", p.own), "mValue", ascending)
						.descend("mTrustee"));
			}
		}


		/* Trusts: 369,504 */

		add("WebOfTrust.getTrust", PER_CHANGED_SCORE, "0 to 1", "mID",
			p -> p.query(Trust.class, "mID", p.getTrustID(p.truster, p.trustee)));
		add("WebOfTrust.getGivenTrusts", PER_CHANGED_SCORE, "17 on average, up to thousands",
			"mTruster", p -> p.referring(Trust.class, "mTruster", p.truster));
		add("WebOfTrust.getReceivedTrusts", PER_CHANGED_SCORE, "17 on average, up to thousands",
			"mTrustee", p -> p.referring(Trust.class, "mTrustee", p.trustee));
		// FCP requests the number of these.
		addForEachSign("WebOfTrust.getGivenTrusts", PER_REQUEST, "0 to thousands", "mTruster",
			p -> p.referring(Trust.class, "mTruster", p.truster));
		addForEachSign("WebOfTrust.getReceivedTrusts", PER_REQUEST, "0 to thousands", "mTrustee",
			p -> p.referring(Trust.class, "mTrustee", p.trustee));
		// XML export of the own identities
		add("WebOfTrust.getGivenTrustsSortedDescendingByLastSeen", PERIODICALLY,
			"tens to hundreds", "mTruster", p -> {
				final Query q = p.referring(Trust.class, "mTruster", p.truster);
				q.descend("mTrustee").descend("mLastFetchedDate").orderDescending();
				return q;
			});
		add("WebOfTrust.getGivenTrustsOfDifferentEdition", PER_IMPORT, "0 to hundreds",
			"mTruster", p -> {
				final Query q = p.referring(Trust.class, "mTruster", p.truster);
				q.descend("mTrusterTrustListEdition").constrain(7L).not();
				return q;
			});
		add("WebOfTrust.getAllTrusts", AT_STARTUP, "369,504", ALL_ROWS,
			p -> p.query(Trust.class));


		/* Scores: 21,130 for each own identity */

		add("WebOfTrust.getScore", PER_CHANGED_SCORE, "0 to 1", "mID",
			p -> p.query(Score.class, "mID", p.getTrustID(p.own, p.trustee)));
		add("WebOfTrust.getScores", PER_CHANGED_SCORE, "0 to 1 for each own identity", "mTrustee",
			p -> p.referring(Score.class, "mTrustee", p.trustee));
		// All Scores with one own identity. With several ones the index is better.
		add("WebOfTrust.getGivenScores", RARELY, "21,130", FULL_SCAN,
			p -> p.referring(Score.class, "mTruster", p.own));
		add("WebOfTrust.getAllScores", AT_STARTUP, "21,130", ALL_ROWS, p -> p.query(Score.class));
		// Freetalk and Sone request these periodically.
		addForEachSign("WebOfTrust.getIdentitiesByScore", PER_REQUEST, "tens to 21,130", FULL_SCAN,
			p -> {
				final Query q = p.referring(Score.class, "mTruster", p.own);
				q.descend("mTrustee").constrain(OwnIdentity.class).not();
				return q;
			});
		addForEachSign("WebOfTrust.getIdentitiesByScore", PER_REQUEST, "tens to 21,130", FULL_SCAN,
			p -> {
				final Query q = p.query(Score.class);
				q.descend("mTrustee").constrain(OwnIdentity.class).not();
				return q;
			});


		/* Edition hints: 25,827 */

		add("IdentityDownloaderSlow.getEditionHintByID", PER_IMPORTED_TRUST, "0 to 1", "mID",
			p -> p.query(EditionHint.class, "mID", p.getTrustID(p.truster, p.trustee)));
		add("IdentityDownloaderSlow.getEditionHintsBySourceIdentity", PER_CHANGED_SCORE,
			"0 to hundreds", "mSourceIdentity",
			p -> p.referring(EditionHint.class, "mSourceIdentity", p.truster));
		add("IdentityDownloaderSlow.getEditionHintsByTargetIdentity", PER_ROW_OF_PAGE,
			"0 to hundreds", "mTargetIdentity",
			p -> p.referring(EditionHint.class, "mTargetIdentity", p.trustee));
		add("IdentityDownloaderSlow.getEditionHints", PER_IMPORT, "0 to hundreds",
			"mTargetIdentity", p -> {
				final Query q = p.referring(EditionHint.class, "mTargetIdentity", p.trustee);
				q.descend("mEdition").constrain(1000L).greater().not();
				return q;
			});
		add("IdentityDownloaderSlow.getEditionHints", PER_COMMAND, "0 to tens", "mTargetIdentity",
			p -> {
				final Query q = p.referring(EditionHint.class, "mTargetIdentity", p.trustee);
				q.descend("mEdition").constrain(1000L);
				return q;
			});
		// The loops stop after a few hints, but the query returns all of them.
		add("IdentityDownloaderSlow.getQueue", PERIODICALLY, "25,827", ALL_ROWS,
			p -> sort(p.query(EditionHint.class), "mPriority", false));
		add("IdentityDownloaderSlow.getAllEditionHints", RARELY, "25,827", ALL_ROWS,
			p -> p.query(EditionHint.class));


		/* Queues of commands: Usually short, up to all identities after an upgrade */

		add("IdentityDownloaderFast.getQueuedCommand", PER_CHANGED_SCORE, "0 to 1", "mIdentityID",
			p -> p.query(DownloadSchedulerCommand.class, "mIdentityID", p.trustee.getID()));
		add("IdentityDownloaderFast.getQueuedCommands", PER_COMMAND, "0 to thousands", CLASS,
			p -> p.query(StartDownloadCommand.class));
		// The old downloader, which is not used by default
		add("IdentityFetcher.getCommand", RARELY, "0 to 1", "mIdentityID",
			p -> p.query(StartFetchCommand.class, "mIdentityID", p.trustee.getID()));
		add("IdentityFetcher.getCommands", RARELY, "0 to thousands", CLASS,
			p -> p.query(StartFetchCommand.class));
		add("IdentityFetcher.getCommands", RARELY, "0 to thousands", ALL_ROWS,
			p -> p.query(IdentityFetcherCommand.class));


		/* Clients: One for each connected plugin, each has up to three subscriptions. Notifications
		 * can be many if a client is slow, or was disconnected. */

		add("SubscriptionManager.getAllClients", PER_COMMAND, "0 to 10", ALL_ROWS,
			p -> p.query(Client.class));
		add("SubscriptionManager.getClient", PER_REQUEST, "0 to 1", "mFCP_ID",
			p -> p.query(Client.class, "mFCP_ID", p.client.getFCP_ID().toString()));
		add("SubscriptionManager.getAllSubscriptions", AT_STARTUP, "0 to 30", ALL_ROWS,
			p -> p.query(Subscription.class));
		add("SubscriptionManager.getSubscriptions", PER_REQUEST, "0 to 3", "mClient",
			p -> p.referring(Subscription.class, "mClient", p.client));
		add("SubscriptionManager.getSubscriptions", PER_CHANGED_SCORE, "0 to 10", CLASS,
			p -> p.query(IdentitiesSubscription.class));
		add("SubscriptionManager.getSubscription", PER_REQUEST, "0 to 1", "mID",
			p -> p.query(Subscription.class, "mID", p.subscription.getID()));
		add("SubscriptionManager.getSubscription", PER_REQUEST, "0 to 1", "mClient",
			p -> p.referring(IdentitiesSubscription.class, "mClient", p.client));
		add("SubscriptionManager.getAllNotifications", AT_STARTUP, "0 to thousands", ALL_ROWS,
			p -> p.query(Notification.class));
		add("SubscriptionManager.getNotifications", PER_REQUEST, "0 to thousands",
			"mSubscription", p -> p.referring(Notification.class, "mSubscription", p.subscription));
		add("SubscriptionManager.getNotifications", PER_COMMAND, "0 to thousands", "mClient",
			p -> sort(p.referring(Notification.class, "mClient", p.client), "mIndex", true));


		/* Introduction puzzles: Up to 40 unsolved ones of others, 10 per day of each own identity,
		 * and the solved ones until they expire */

		add("IntroductionPuzzleStore.deleteExpiredPuzzles", PERIODICALLY, "0 to tens",
			"mValidUntilDate", p -> {
				final Query q = p.query(IntroductionPuzzle.class);
				q.descend("mValidUntilDate").constrain(CurrentTimeUTC.get()).smaller();
				return q;
			});
		add("IntroductionPuzzleStore.deleteOldestUnsolvedPuzzles", PERIODICALLY, "0 to 40",
			FULL_SCAN, p -> {
				final Query q = p.query(IntroductionPuzzle.class, OwnIntroductionPuzzle.class);
				sort(q, "mValidUntilDate", true);
				q.descend("mWasSolved").constrain(false);
				return q;
			});
		add("IntroductionPuzzleStore.getByID", PER_IMPORT, "0 to 1", "mID",
			p -> p.query(IntroductionPuzzle.class, "mID", "none"));
		add("IntroductionPuzzleStore.getFreeIndex", PERIODICALLY, "0 to 10", INSERTER_OR_DAY,
			p -> sort(ofToday(p, IntroductionPuzzle.class), "mIndex", false));
		add("IntroductionPuzzleStore.getUninsertedOwnPuzzlesByInserter", PERIODICALLY, "0 to 10",
			"mInserter", p -> {
				final Query q = p.referring(OwnIntroductionPuzzle.class, "mInserter", p.own);
				q.descend("mWasInserted").constrain(false);
				return q;
			});
		add("IntroductionPuzzleStore.getUnsolvedByInserter", PERIODICALLY, "0 to 30", "mInserter",
			p -> {
				final Query q = p.referring(OwnIntroductionPuzzle.class, "mInserter", p.own);
				q.descend("mWasSolved").constrain(false);
				return q;
			});
		add("IntroductionPuzzleStore.getOfTodayByInserter", PER_IMPORT, "0 to 10",
			INSERTER_OR_DAY, p -> ofToday(p, IntroductionPuzzle.class));
		add("IntroductionPuzzleStore.getByInserter", RARELY, "0 to 30", "mInserter",
			p -> p.referring(IntroductionPuzzle.class, "mInserter", p.trustee));
		add("IntroductionPuzzleStore.getByInserterDateIndex", PERIODICALLY, "0 to 1",
			INSERTER_OR_DAY, p -> {
				final Query q = ofToday(p, IntroductionPuzzle.class);
				q.descend("mIndex").constrain(1);
				return q;
			});
		add("IntroductionPuzzleStore.getOwnPuzzleByInserterDateIndex", RARELY, "0 to 1",
			INSERTER_OR_DAY, p -> {
				final Query q = ofToday(p, OwnIntroductionPuzzle.class);
				q.descend("mIndex").constrain(1);
				return q;
			});
		add("IntroductionPuzzleStore.getBySolver", RARELY, "0 to tens", FULL_SCAN,
			p -> p.referring(IntroductionPuzzle.class, "mSolver", p.trustee));
		add("IntroductionPuzzleStore.getUnsolvedPuzzles", PER_REQUEST, "0 to 40", FULL_SCAN, p -> {
			final Query q = p.query(IntroductionPuzzle.class, OwnIntroductionPuzzle.class);
			sort(q, "mValidUntilDate", false);
			q.descend("mWasSolved").constrain(false);
			q.descend("mType").constrain(PuzzleType.Captcha);
			return q;
		});
		add("IntroductionPuzzleStore.getUninsertedSolvedPuzzles", PERIODICALLY, "0 to tens",
			FULL_SCAN, p -> {
				final Query q = p.query(IntroductionPuzzle.class, OwnIntroductionPuzzle.class);
				q.descend("mWasSolved").constrain(true);
				q.descend("mWasInserted").constrain(false);
				return q;
			});
		for(boolean solved : new boolean[] { false, true }) {
			add("IntroductionPuzzleStore.getOwnCatpchaAmount", PER_REQUEST, "0 to 30", FULL_SCAN,
				p -> p.query(OwnIntroductionPuzzle.class, "mWasSolved", solved));
			add("IntroductionPuzzleStore.getNonOwnCaptchaAmount", PER_REQUEST, "0 to 40",
				FULL_SCAN, p -> {
					final Query q = p.query(IntroductionPuzzle.class, OwnIntroductionPuzzle.class);
					q.descend("mWasSolved").constrain(solved);
					return q;
				});
		}
		add("IntroductionPuzzleStore.getTotalPuzzleAmount", RARELY, "0 to 100", ALL_ROWS,
			p -> p.query(IntroductionPuzzle.class));


		/* The whole database */

		add("WebOfTrust.getOrCreateConfig", AT_STARTUP, "1", ALL_ROWS,
			p -> p.query(Configuration.class));
		// The condition is that one of two referred objects does not exist, see Constraint.or().
		add("WebOfTrust.deleteOrphanObjects", AT_STARTUP, "0", FULL_SCAN,
			p -> orphans(p, Trust.class));
		add("WebOfTrust.deleteOrphanObjects", AT_STARTUP, "0", FULL_SCAN,
			p -> orphans(p, Score.class));
		add("WebOfTrust.verifyDatabaseIntegrity", AT_STARTUP, "all", ALL_ROWS,
			p -> p.query(Persistent.class));
		add("WebOfTrust.checkForDatabaseLeaks", RARELY, "all", ONLY_DB4O, null);
		add("WebOfTrust.upgradeDatabaseFormatVersion12345", RARELY, "0", ONLY_DB4O, null);
		add("WebOfTrust.peekDatabaseFormatVersion", AT_STARTUP, "1", ONLY_DB4O, null);
		add("WebOfTrust.peekTrustCount", RARELY, "369,504", ONLY_DB4O, null);
		add("WebOfTrust.tryUpdateLastDefragDate", AT_STARTUP, "1", ONLY_DB4O, null);
	}

	/** @param filter Null for no filter. */
	private static void addFilteredAndSorted(String filter, String rows, String index,
			QueryBuilder query) {
		
		add("WebOfTrust.getAllIdentitiesFilteredAndSorted", PER_REQUEST, rows, index, p -> {
			final Query result = query.build(p);
			if(filter != null)
				result.descend("mNickname").constrain(filter).like();
			return result;
		});
	}

	/** Adds the queries for the values above or equal to 0, below 0, and equal to 0. */
	private static void addForEachSign(String location, Frequency frequency, String rows,
			String index, QueryBuilder query) {
		
		for(int select = -1; select <= 1; ++select) {
			final int sign = select;
			add(location, frequency, rows, index, p -> {
				final Query result = query.build(p);
				final Constraint value = result.descend("mValue").constrain(0);
				if(sign > 0)
					value.smaller().not();
				else if(sign < 0)
					value.smaller();
				return result;
			});
		}
	}

	/** @return The given query. */
	private static Query sort(Query query, String field, boolean ascending) {
		if(ascending)
			query.descend(field).orderAscending();
		else
			query.descend(field).orderDescending();
		return query;
	}

	private static Query ofToday(Parameters p, Class<?> type) {
		final Query result = p.referring(type, "mInserter", p.own);
		result.descend("mDayOfInsertion").constrain(20000L * 24 * 60 * 60 * 1000);
		return result;
	}

	private static Query orphans(Parameters p, Class<?> type) {
		final Query result = p.query(type);
		result.descend("mTruster").constrain(null).identity()
			.or(result.descend("mTrustee").constrain(null).identity());
		return result;
	}

}
