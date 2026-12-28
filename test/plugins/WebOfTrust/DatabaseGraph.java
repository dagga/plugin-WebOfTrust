/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static plugins.WebOfTrust.PersistentObjects.client;
import static plugins.WebOfTrust.PersistentObjects.configuration;
import static plugins.WebOfTrust.PersistentObjects.editionHint;
import static plugins.WebOfTrust.PersistentObjects.get;
import static plugins.WebOfTrust.PersistentObjects.initialize;
import static plugins.WebOfTrust.PersistentObjects.notification;
import static plugins.WebOfTrust.PersistentObjects.ownPuzzle;
import static plugins.WebOfTrust.PersistentObjects.puzzle;
import static plugins.WebOfTrust.PersistentObjects.score;
import static plugins.WebOfTrust.PersistentObjects.set;
import static plugins.WebOfTrust.PersistentObjects.startDownloadCommand;
import static plugins.WebOfTrust.PersistentObjects.subscription;
import static plugins.WebOfTrust.PersistentObjects.trust;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import plugins.WebOfTrust.SubscriptionManager.Client;
import plugins.WebOfTrust.SubscriptionManager.IdentitiesSubscription;
import plugins.WebOfTrust.SubscriptionManager.IdentityChangedNotification;
import plugins.WebOfTrust.SubscriptionManager.ScoresSubscription;
import plugins.WebOfTrust.SubscriptionManager.Subscription;
import plugins.WebOfTrust.SubscriptionManager.TrustChangedNotification;
import plugins.WebOfTrust.SubscriptionManager.TrustsSubscription;
import plugins.WebOfTrust.database.Database;
import plugins.WebOfTrust.introduction.IntroductionPuzzle;

/**
 * Fills a {@link Database} with objects of all important classes, whose amount and distribution
 * are similar to the ones of a real node at the end of 2026: 21,148 identities, only one of them an
 * own identity, 369,504 trusts, 21,130 Scores and 25,827 edition hints.
 *
 * A few identities give or receive thousands of trusts, most only a few: The ones with a low
 * index are the popular ones. {@link SyntheticTrustGraph} is similar, but has less trusts, and
 * needs a {@link WebOfTrust}.
 *
 * The parameters are the same for each call, so two databases get the same content. */
final class DatabaseGraph {

	static final int REAL_IDENTITIES = 21148;

	static final int REAL_TRUSTS = 369504;

	private static final int REAL_EDITION_HINTS = 25827;

	private static final long SEED = 45;

	final OwnIdentity own;

	/** The non-own identities. */
	final List<Identity> identities;

	final Client client = client();

	final Subscription<?> subscription = subscription(IdentitiesSubscription.class, client);

	/** Number of trusts between the identities, without the ones of {@link #own}. */
	private final int mTrustCount;

	private final Random mRandom = new Random(SEED);

	/** Nothing is stored yet.
	 *
	 * @param identityCount The number of all other objects is proportional to it. */
	DatabaseGraph(int identityCount) {
		mTrustCount = (int)((long)REAL_TRUSTS * identityCount / REAL_IDENTITIES);
		final PersistentObjects objects = new PersistentObjects(SEED);
		own = objects.ownIdentity("own");
		identities = new ArrayList<Identity>(identityCount);
		for(int i = 0; i < identityCount; ++i) {
			// Some were not downloaded yet, so their nickname is not known.
			final Identity identity = objects.identity(i % 10 != 9 ? "nickname" + i : null);
			identity.mLastFetchedDate
				= new Date(i % 10 != 9 ? 1000L * mRandom.nextInt(100 * 1000 * 1000) : 0);
			identities.add(identity);
		}
	}

	/** The identity which receives the most trusts, and also gives many. */
	Identity getPopularIdentity() {
		return identities.get(0);
	}

	/** An identity which only a few others trust. */
	Identity getUnpopularIdentity() {
		return identities.get(identities.size() - 1);
	}

	/** Commits only once: On a disk, db4o needs 10 times longer with a commit per 50,000 objects. */
	void store(Database db) {
		db.store(configuration());
		storeIdentity(db, own);
		for(Identity identity : identities)
			storeIdentity(db, identity);

		db.store(score(own, own, Integer.MAX_VALUE));
		for(Identity trustee : identities)
			db.store(score(own, trustee, mRandom.nextInt(200) - 50));

		for(int i = 0; i < 30; ++i)
			db.store(trust(own, identities.get(i * identities.size() / 30), 100));
		for(int[] pair : getRandomPairs(mTrustCount)) {
			final Trust trust
				= trust(identities.get(pair[0]), identities.get(pair[1]), getTrustValue());
			set(trust, "mTrusterTrustListEdition", 7L);
			db.store(trust);
		}

		final int hints
			= (int)((long)REAL_EDITION_HINTS * identities.size() / REAL_IDENTITIES);
		for(int[] pair : getRandomPairs(hints)) {
			final int edition = mRandom.nextInt(3000);
			db.store(editionHint(identities.get(pair[0]), identities.get(pair[1]), edition,
				"20261228" + "0401" + get(identities.get(pair[1]), "mID")
				+ String.format("%019d", edition)));
		}

		storePuzzles(db);
		storeQueues(db);
		db.commit();
	}

	private static void storeIdentity(Database db, Identity identity) {
		db.storeCollection(identity.mContexts, 1);
		db.storeCollection(identity.mProperties, 1);
		db.store(identity);
	}

	/** @return Pairs of indices of {@link #identities}: truster and trustee, without duplicates.
	 *      Sorted by the ID of the truster, as WoT stores a trust list at once, and then by the one
	 *      of the trustee. In a random order, the file of an H2 database with the real number of
	 *      objects needs more than 2 GB instead of 600 MB, because each object changes other pages
	 *      of the indices. */
	private List<int[]> getRandomPairs(int count) {
		final int size = identities.size();
		final List<int[]> result = new ArrayList<int[]>(count);
		final Set<Long> existing = new HashSet<Long>();
		while(result.size() < count) {
			// Power laws: P(truster < k) = (k / size)^0.5, P(trustee < k) = (k / size)^0.4
			final int truster = (int)(size * Math.pow(mRandom.nextDouble(), 2));
			final int trustee = (int)(size * Math.pow(mRandom.nextDouble(), 2.5));
			if(truster != trustee && existing.add((long)truster * size + trustee))
				result.add(new int[] { truster, trustee });
		}
		result.sort(Comparator.<int[], String>comparing(pair -> identities.get(pair[0]).getID())
			.thenComparing(pair -> identities.get(pair[1]).getID()));
		return result;
	}

	/** Most values are positive. */
	private int getTrustValue() {
		final int random = mRandom.nextInt(100);
		return random < 8 ? -1 - mRandom.nextInt(100) : random < 12 ? 0 : 1 + mRandom.nextInt(100);
	}

	/** Their number does not depend on the size of the graph. */
	private void storePuzzles(Database db) {
		for(int i = 0; i < 100; ++i) {
			final IntroductionPuzzle puzzle = puzzle(identities.get(i / 3),
				new Date(1000L * (2 * 1000 * 1000 * 1000 + i)), i % 3);
			set(puzzle, "mWasSolved", i % 5 == 0);
			set(puzzle, "mWasInserted", i % 10 == 0);
			if(i % 5 == 0)
				set(puzzle, "mSolver", own);
			db.store(puzzle);
		}
		for(int i = 0; i < 30; ++i)
			db.store(ownPuzzle(own, i));
	}

	/** Commands and notifications which are waiting for being processed. */
	private void storeQueues(Database db) {
		db.store(client);
		db.store(subscription);
		db.store(subscription(TrustsSubscription.class, client));
		db.store(subscription(ScoresSubscription.class, client));
		final Client otherClient = client();
		db.store(otherClient);
		final Subscription<?> otherSubscription
			= subscription(TrustsSubscription.class, otherClient);
		db.store(otherSubscription);
		for(int i = 0; i < 1000; ++i) {
			db.store(i % 2 == 0
				? notification(IdentityChangedNotification.class, subscription, i)
				: notification(TrustChangedNotification.class, otherSubscription, i));
			final Identity identity = identities.get(i % identities.size());
			if(i < identities.size())
				db.store(startDownloadCommand(identity));
		}
		for(int i = 0; i < 10; ++i)
			db.store(initialize(new IdentityFetcher.StartFetchCommand(identities.get(i))));
	}

}
