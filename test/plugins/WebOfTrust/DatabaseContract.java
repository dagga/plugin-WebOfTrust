/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static java.util.Arrays.asList;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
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

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import plugins.WebOfTrust.Identity.FetchState;
import plugins.WebOfTrust.IdentityFetcher.AbortFetchCommand;
import plugins.WebOfTrust.IdentityFetcher.IdentityFetcherCommand;
import plugins.WebOfTrust.IdentityFetcher.StartFetchCommand;
import plugins.WebOfTrust.SubscriptionManager.Client;
import plugins.WebOfTrust.SubscriptionManager.IdentitiesSubscription;
import plugins.WebOfTrust.SubscriptionManager.IdentityChangedNotification;
import plugins.WebOfTrust.SubscriptionManager.Notification;
import plugins.WebOfTrust.SubscriptionManager.Subscription;
import plugins.WebOfTrust.SubscriptionManager.TrustsSubscription;
import plugins.WebOfTrust.database.Constraint;
import plugins.WebOfTrust.database.Database;
import plugins.WebOfTrust.database.DatabaseListener;
import plugins.WebOfTrust.database.ObjectSet;
import plugins.WebOfTrust.database.Query;
import plugins.WebOfTrust.introduction.IntroductionPuzzle;
import plugins.WebOfTrust.introduction.IntroductionPuzzle.PuzzleType;
import plugins.WebOfTrust.introduction.OwnIntroductionPuzzle;
import plugins.WebOfTrust.network.input.EditionHint;
import plugins.WebOfTrust.network.input.IdentityDownloaderFast.StartDownloadCommand;

/**
 * Tests what the rest of WoT relies on when it uses a {@link Database}. There is a subclass for
 * each implementation, which opens it in {@link #openDatabase(File)}.
 *
 * What db4o does is the contract, because WoT was written for it. Where the JavaDoc of a test says
 * that something is undefined, or that db4o has a bug, an implementation can differ from db4o.
 *
 * The objects are of the classes which WoT stores, since an implementation may only support these.
 * There is no {@link WebOfTrust}, so nothing else accesses the database.
 *
 * The name does not contain "Test" because build.gradle would try to run it then. */
public abstract class DatabaseContract {

	@Rule public final TemporaryFolder mFolder = new TemporaryFolder();

	protected Database mDB;

	private PersistentObjects mObjects;

	/** Opens the database, creates it if there is none in the directory. */
	protected abstract Database openDatabase(File directory);

	@Before public void setUp() {
		final long seed = RandomSeeds.next();
		System.out.println("Random seed: " + seed
			+ " (reproduce with -Ptest.seed=" + seed + ")");
		mObjects = new PersistentObjects(seed);
		mDB = openDatabase(mFolder.getRoot());
	}

	@After public void tearDown() {
		if(mDB != null)
			mDB.close();
	}


	/* Access to the database */

	private Identity identity(String nickname) {
		return mObjects.identity(nickname);
	}

	private OwnIdentity ownIdentity(String nickname) {
		return mObjects.ownIdentity(nickname);
	}

	private void storeAll(Object... objects) {
		for(Object object : objects)
			mDB.store(object);
	}

	/** As {@link Identity#storeWithoutCommit()}. */
	private void storeWithCollections(Identity identity) {
		mDB.storeCollection(identity.mContexts, 1);
		mDB.storeCollection(identity.mProperties, 1);
		mDB.store(identity);
	}

	private void commit() {
		synchronized(Persistent.transactionLock(null)) {
			mDB.commit();
		}
	}

	private void rollback() {
		synchronized(Persistent.transactionLock(null)) {
			mDB.rollback();
		}
	}

	/** Objects which were obtained before must be obtained again, like after a restart. */
	private void reopen() {
		mDB.close();
		mDB = openDatabase(mFolder.getRoot());
	}

	private void commitAndReopen() {
		commit();
		reopen();
	}

	private Query query(Class<?> type) {
		final Query q = mDB.query();
		q.constrain(type);
		return q;
	}

	/** @return A query of the objects of the class whose field equals the value. */
	private Query query(Class<?> type, String field, Object value) {
		final Query q = query(type);
		q.descend(field).constrain(value);
		return q;
	}

	/** @return A query of the objects of the class whose field refers to the object, or is null if
	 *      the object is null. */
	private Query queryReferring(Class<?> type, String field, Object object) {
		final Query q = query(type);
		q.descend(field).constrain(object).identity();
		return q;
	}

	/** @return The only object which the query returns. */
	private static <T> T single(Query q) {
		final ObjectSet<T> result = q.execute();
		assertEquals(1, result.size());
		return initialize(result.next());
	}

	/** @return The only object of the class. */
	private <T> T single(Class<T> type) {
		return DatabaseContract.<T>single(query(type));
	}

	private Identity byNickname(String nickname) {
		return DatabaseContract.<Identity>single(
			query(Identity.class, "mNickname", nickname));
	}

	/** Activates the object to which the field refers, as the getters of WoT do. */
	private <T> T getActive(Object object, String field) {
		@SuppressWarnings("unchecked") final T result = (T)get(object, field);
		initialize(result);
		mDB.activate(result, 1);
		return result;
	}

	private int count(Class<?> type) {
		return query(type).execute().size();
	}

	/** Checks that the query returns exactly the given objects, in any order. */
	private static void assertResult(Query q, Object... expected) {
		final Set<Object> expectedSet
			= Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
		expectedSet.addAll(asList(expected));
		final Set<Object> actualSet
			= Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
		final ObjectSet<Object> result = q.execute();
		for(Object object : result)
			actualSet.add(object);
		assertEquals(expectedSet, actualSet);
		assertEquals(expected.length, result.size());
	}

	/** Checks that the query returns exactly the given objects, in the given order. */
	private static void assertSortedResult(Query q, Object... expected) {
		final ObjectSet<Object> result = q.execute();
		assertEquals(expected.length, result.size());
		int i = 0;
		for(Object object : result) {
			assertSame("Object number " + i, expected[i], object);
			++i;
		}
		assertEquals(expected.length, i);
	}


	/* Queries of classes */

	@Test public void testClassConstraintIncludesSubclasses() {
		final Identity identity = identity("a");
		final OwnIdentity ownIdentity = ownIdentity("b");
		storeAll(identity, ownIdentity);

		assertResult(query(Identity.class), identity, ownIdentity);
		assertResult(query(OwnIdentity.class), ownIdentity);
	}

	@Test public void testAbstractClassConstraint() {
		final Client client = client();
		final IdentitiesSubscription identities
			= subscription(IdentitiesSubscription.class, client);
		final TrustsSubscription trusts = subscription(TrustsSubscription.class, client);
		final Notification notification
			= notification(IdentityChangedNotification.class, identities, 0);
		storeAll(client, identities, trusts, notification);

		assertResult(query(Subscription.class), identities, trusts);
		assertResult(query(TrustsSubscription.class), trusts);
		assertResult(query(Notification.class), notification);
	}

	/** Collections and other values are not included. */
	@Test public void testConstraintOfClassPersistentReturnsAllObjects() {
		final OwnIdentity truster = ownIdentity("a");
		final Identity trustee = identity("b");
		final Trust trust = trust(truster, trustee, 1);
		final Score score = score(truster, trustee, 1);
		final EditionHint hint = editionHint(truster, trustee, 1, "1");
		final IntroductionPuzzle puzzle = puzzle(trustee, new Date(1000), 1);
		final Client client = client();
		final Configuration configuration = configuration();
		storeWithCollections(truster);
		storeWithCollections(trustee);
		storeAll(trust, score, hint, puzzle, client, configuration);

		assertResult(query(Persistent.class), truster, trustee, trust, score, hint, puzzle, client,
			configuration);
	}

	/** As {@link WebOfTrust#checkForDatabaseLeaks()}. Db4o also returns the collections and enums. */
	@Test public void testConstraintOfClassObjectReturnsAllObjects() {
		final Trust trust = trust(identity("a"), identity("b"), 1);
		final Configuration configuration = configuration();
		storeAll(trust, configuration);
		final List<Object> result = query(Object.class).execute().toList();
		assertTrue(result.containsAll(
			asList(trust, trust.getTruster(), trust.getTrustee(), configuration)));
	}

	@Test public void testNegatedClassConstraint() {
		final Identity identity = identity("a");
		final OwnIdentity ownIdentity = ownIdentity("b");
		final IntroductionPuzzle puzzle = puzzle(identity, new Date(1000), 1);
		final OwnIntroductionPuzzle ownPuzzle = ownPuzzle(ownIdentity, 1);
		storeAll(identity, ownIdentity, puzzle, ownPuzzle);

		final Query identities = query(Identity.class);
		identities.constrain(OwnIdentity.class).not();
		assertResult(identities, identity);

		final Query puzzles = query(IntroductionPuzzle.class);
		puzzles.constrain(OwnIntroductionPuzzle.class).not();
		assertResult(puzzles, puzzle);
	}

	/** The constraint of a field can be before the second constraint of the class. As
	 *  {@link WebOfTrust#getNumberOfUnfetchedIdentities()}, which is in the opposite order. */
	@Test public void testNegatedClassConstraintWithFieldConstraint() {
		final Identity a = identity("a");
		final Identity b = identity("b");
		storeAll(a, b, ownIdentity("a"), ownIdentity("b"));

		final Query classFirst = query(Identity.class);
		classFirst.constrain(OwnIdentity.class).not();
		classFirst.descend("mNickname").constrain("a");
		assertResult(classFirst, a);

		final Query fieldFirst = query(Identity.class, "mNickname", "a");
		fieldFirst.constrain(OwnIdentity.class).not();
		assertResult(fieldFirst, a);
	}

	@Test public void testQueryOfClassOfWhichNothingWasStored() {
		for(Class<?> type : asList(Identity.class, OwnIdentity.class, Subscription.class)) {
			final ObjectSet<Object> result = query(type).execute();
			assertEquals(0, result.size());
			assertTrue(result.isEmpty());
			assertFalse(result.hasNext());
			assertFalse(result.iterator().hasNext());
			assertTrue(result.toList().isEmpty());
		}
		assertResult(query(Identity.class, "mNickname", "a"));
		assertResult(queryReferring(Trust.class, "mTruster", null));
	}


	/* Queries of fields: Values */

	/** IDs are Base64, so they can differ by the case only. */
	@Test public void testStringsAreComparedExactly() {
		final String[] nicknames = { "e", "E", "e ", " e", "\u00e9", "e\u0301", "\u4e2d",
			"\ud83d\ude00", "%", "_", "'", "" };
		final Identity[] identities = new Identity[nicknames.length];
		for(int i = 0; i < nicknames.length; ++i)
			mDB.store(identities[i] = identity(nicknames[i]));

		for(int i = 0; i < nicknames.length; ++i)
			assertResult(query(Identity.class, "mNickname", nicknames[i]), identities[i]);
		assertResult(query(Identity.class, "mNickname", "a"));

		commitAndReopen();
		for(String nickname : nicknames)
			assertEquals(nickname, byNickname(nickname).getNickname());
	}

	/** The nickname is null until the identity was fetched. */
	@Test public void testNullString() {
		final Identity withNull = identity(null);
		final Identity withEmpty = identity("");
		final Identity other = identity("a");
		storeAll(withNull, withEmpty, other);

		assertResult(queryReferring(Identity.class, "mNickname", null), withNull);
		assertResult(query(Identity.class, "mNickname", null), withNull);
		assertResult(query(Identity.class, "mNickname", ""), withEmpty);

		Query q = query(Identity.class);
		q.descend("mNickname").constrain(null).identity().not();
		assertResult(q, withEmpty, other);

		q = query(Identity.class);
		q.descend("mNickname").constrain("a").not();
		assertResult(q, withNull, withEmpty);

		commitAndReopen();
		assertNull(get(single(queryReferring(Identity.class, "mNickname", null)), "mNickname"));
		assertEquals("", byNickname("").getNickname());
	}

	/** Notifications contain a serialized identity, trust or score, so they can be large. */
	@Test public void testByteArrayIsReadBack() {
		final byte[] large = new byte[200 * 1000];
		for(int i = 0; i < large.length; ++i)
			large[i] = (byte)(i * 31);
		final IdentitiesSubscription subscription
			= subscription(IdentitiesSubscription.class, client());
		final Notification notification
			= notification(IdentityChangedNotification.class, subscription, 0);
		set(notification, "mOldObject", null);
		set(notification, "mNewObject", large);
		final Notification empty
			= notification(IdentityChangedNotification.class, subscription, 1);
		set(empty, "mNewObject", new byte[0]);
		storeAll(notification, empty);

		commitAndReopen();
		final Object read = single(query(Notification.class, "mIndex", 0L));
		assertNull(get(read, "mOldObject"));
		assertArrayEquals(large, (byte[])get(read, "mNewObject"));
		assertArrayEquals(new byte[0],
			(byte[])get(single(query(Notification.class, "mIndex", 1L)), "mNewObject"));
	}

	/** Properties can have up to {@link Identity#MAX_PROPERTY_VALUE_LENGTH} characters, some
	 *  databases have a lower limit for Strings. */
	@Test public void testLongStringIsReadBack() {
		final StringBuilder text = new StringBuilder();
		while(text.length() < 200 * 1000)
			text.append("Line ").append(text.length()).append(" \u00e9 \u4e2d \ud83d\ude00\r\n");
		final Trust trust = trust(identity("a"), identity("b"), 1);
		set(trust, "mComment", text.toString());
		mDB.store(trust);

		commitAndReopen();
		assertEquals(text.toString(), single(Trust.class).getComment());
	}

	@Test public void testLongConstraints() {
		final Identity min = identity("min");
		min.mLatestEditionHint = Long.MIN_VALUE;
		final Identity zero = identity("zero");
		final Identity one = identity("one");
		one.mLatestEditionHint = 1;
		final Identity max = identity("max");
		max.mLatestEditionHint = Long.MAX_VALUE;
		storeAll(max, one, min, zero);

		for(boolean committed : new boolean[] { false, true }) {
			assertResult(query(Identity.class, "mLatestEditionHint", 0L), zero);
			assertResult(query(Identity.class, "mLatestEditionHint", Long.MAX_VALUE), max);
			assertResult(query(Identity.class, "mLatestEditionHint", 2L));

			Query q = query(Identity.class);
			q.descend("mLatestEditionHint").constrain(0L).greater();
			assertResult(q, one, max);

			q = query(Identity.class);
			q.descend("mLatestEditionHint").constrain(1L).smaller();
			assertResult(q, min, zero);

			q = query(Identity.class);
			q.descend("mLatestEditionHint").constrain(0L).greater().not();
			assertResult(q, min, zero);

			q = query(Identity.class);
			q.descend("mLatestEditionHint").constrain(1L).smaller().not();
			assertResult(q, one, max);

			// As WebOfTrust.getGivenTrustsOfDifferentEdition()
			q = query(Identity.class);
			q.descend("mLatestEditionHint").constrain(1L).not();
			assertResult(q, min, zero, max);

			if(!committed)
				commit();
		}
	}

	/** As {@link WebOfTrust#getIdentitiesByScore(OwnIdentity, int)}: 0 counts as positive. */
	@Test public void testIntConstraints() {
		final OwnIdentity truster = ownIdentity("a");
		final Score negative = score(truster, identity("b"), Integer.MIN_VALUE);
		final Score zero = score(truster, identity("c"), 0);
		final Score positive = score(truster, truster, Integer.MAX_VALUE);
		storeAll(positive, negative, zero);

		assertResult(query(Score.class, "mValue", 0), zero);
		assertResult(query(Score.class, "mValue", 1));

		Query q = query(Score.class);
		q.descend("mValue").constrain(0).smaller().not();
		assertResult(q, zero, positive);

		q = query(Score.class);
		q.descend("mValue").constrain(0).smaller();
		assertResult(q, negative);

		q = query(Score.class);
		q.descend("mValue").constrain(0).greater();
		assertResult(q, positive);
	}

	/**
	 * As {@link WebOfTrust#getGivenTrusts(Identity, int)}: The type of the field is byte, the one
	 * of the constraint is Integer. */
	@Test public void testByteFieldIsComparedWithOtherNumbers() {
		final Identity truster = identity("a");
		final Trust min = trust(truster, identity("b"), -100);
		final Trust zero = trust(truster, identity("c"), 0);
		final Trust one = trust(truster, identity("d"), 1);
		final Trust max = trust(truster, identity("e"), 100);
		storeAll(zero, max, min, one);

		for(Object value : new Object[] { 0, (byte)0, 0L }) {
			assertResult(query(Trust.class, "mValue", value), zero);

			Query q = query(Trust.class);
			q.descend("mValue").constrain(value).smaller();
			assertResult(q, min);

			q = query(Trust.class);
			q.descend("mValue").constrain(value).smaller().not();
			assertResult(q, zero, one, max);

			q = query(Trust.class);
			q.descend("mValue").constrain(value).greater();
			assertResult(q, one, max);
		}
	}

	@Test public void testBooleanConstraints() {
		final OwnIdentity inserter = ownIdentity("a");
		final OwnIntroductionPuzzle waiting = ownPuzzle(inserter, 0);
		final OwnIntroductionPuzzle inserted = ownPuzzle(inserter, 1);
		set(inserted, "mWasInserted", true);
		final OwnIntroductionPuzzle solved = ownPuzzle(inserter, 2);
		set(solved, "mWasInserted", true);
		set(solved, "mWasSolved", true);
		storeAll(solved, waiting, inserted);

		assertResult(query(IntroductionPuzzle.class, "mWasInserted", false), waiting);
		assertResult(query(IntroductionPuzzle.class, "mWasInserted", true), inserted, solved);

		final Query q = query(OwnIntroductionPuzzle.class, "mWasInserted", true);
		q.descend("mWasSolved").constrain(false);
		assertResult(q, inserted);
	}

	/** As {@link plugins.WebOfTrust.introduction.IntroductionPuzzleStore}. */
	@Test public void testEnumConstraint() {
		final IntroductionPuzzle captcha = puzzle(identity("a"), new Date(1000), 0);
		final IntroductionPuzzle withoutType = puzzle(identity("b"), new Date(1000), 0);
		set(withoutType, "mType", null);
		storeAll(captcha, withoutType);

		for(boolean committed : new boolean[] { false, true }) {
			assertResult(query(IntroductionPuzzle.class, "mType", PuzzleType.Captcha), captcha);
			if(!committed)
				commit();
		}
	}

	/** new Date(0) means that an identity was never fetched. */
	@Test public void testDateConstraints() {
		final Identity before1970 = identity("a");
		before1970.mLastFetchedDate = new Date(-1);
		final Identity never = identity("b");
		never.mLastFetchedDate = new Date(0);
		final Identity fetched = identity("c");
		fetched.mLastFetchedDate = new Date(1);
		final Identity max = identity("d");
		max.mLastFetchedDate = new Date(Long.MAX_VALUE);
		storeAll(max, fetched, before1970, never);

		assertResult(query(Identity.class, "mLastFetchedDate", new Date(0)), never);

		Query q = query(Identity.class);
		q.descend("mLastFetchedDate").constrain(new Date(0)).greater();
		assertResult(q, fetched, max);

		q = query(Identity.class);
		q.descend("mLastFetchedDate").constrain(new Date(0)).smaller();
		assertResult(q, before1970);

		q = query(Identity.class);
		q.descend("mLastFetchedDate").constrain(new Date(0)).greater().not();
		assertResult(q, before1970, never);

		q = query(Identity.class);
		q.descend("mLastFetchedDate").constrain(new Date(0)).smaller().not();
		assertResult(q, never, fetched, max);

		commitAndReopen();
		assertEquals(new Date(Long.MAX_VALUE), get(
			single(query(Identity.class, "mLastFetchedDate", new Date(Long.MAX_VALUE))),
			"mLastFetchedDate"));
	}

	/** Other than in SQL, not() inverts the result for null, too: greater().not() includes the
	 *  objects whose field is null. For smaller().not() this is undefined. */
	@Test public void testNullIsNeitherGreaterNorSmaller() {
		final Identity withNull = identity("a");
		withNull.mLastFetchedDate = null;
		final Identity early = identity("b");
		early.mLastFetchedDate = new Date(5000);
		final Identity late = identity("c");
		late.mLastFetchedDate = new Date(5001);
		storeAll(withNull, early, late);

		Query q = query(Identity.class);
		q.descend("mLastFetchedDate").constrain(new Date(5000)).greater();
		assertResult(q, late);

		q = query(Identity.class);
		q.descend("mLastFetchedDate").constrain(new Date(5001)).smaller();
		assertResult(q, early);

		q = query(Identity.class);
		q.descend("mLastFetchedDate").constrain(new Date(5000)).greater().not();
		assertResult(q, withNull, early);

		q.descend("mLastFetchedDate").constrain(null).identity().not();
		assertResult(q, early);
	}

	/** As the queries of {@link EditionHint}s by target and edition. */
	@Test public void testAllConstraintsMustMatch() {
		final Identity target = identity("a");
		final Identity otherTarget = identity("b");
		final EditionHint[] hints = new EditionHint[5];
		for(int i = 0; i < hints.length; ++i)
			hints[i] = editionHint(identity("source" + i), target, i, "" + i);
		final EditionHint ofOther = editionHint(identity("source"), otherTarget, 2, "2");
		storeAll((Object[])hints);
		mDB.store(ofOther);

		final Query q = queryReferring(EditionHint.class, "mTargetIdentity", target);
		q.descend("mEdition").constrain(3L).greater().not();
		assertResult(q, hints[0], hints[1], hints[2], hints[3]);
		q.descend("mEdition").constrain(0L).greater();
		assertResult(q, hints[1], hints[2], hints[3]);
		q.descend("mPriority").constrain("2");
		assertResult(q, hints[2]);
		q.descend("mEdition").constrain(3L);
		assertResult(q);
	}


	/* Queries of fields: like() */

	/** As the filter of {@link WebOfTrust#getAllIdentitiesFilteredAndSorted}. */
	@Test public void testLike() {
		final Identity exact = identity("abc");
		final Identity inside = identity("xABCx");
		final Identity other = identity("ab c");
		final Identity empty = identity("");
		final Identity withNull = identity(null);
		storeAll(exact, inside, other, empty, withNull);

		assertLike("abc", exact, inside);
		assertLike("aBC", exact, inside);
		assertLike("b", exact, inside, other);
		assertLike("d");
		assertLike("", exact, inside, other, empty);

		final Query q = query(Identity.class);
		q.descend("mNickname").constrain("abc").like().not();
		assertResult(q, other, empty, withNull);
	}

	/** Users enter the filter, so it can contain the characters which have a meaning in SQL. */
	@Test public void testLikeDoesNotSupportWildcards() {
		final String[] nicknames = { "a%c", "a_c", "a\\c", "a*c", "a.c", "a?c", "a'c", "a[b]c" };
		final Identity[] identities = new Identity[nicknames.length];
		for(int i = 0; i < nicknames.length; ++i)
			mDB.store(identities[i] = identity(nicknames[i]));
		mDB.store(identity("abc"));

		for(int i = 0; i < nicknames.length; ++i) {
			assertLike(nicknames[i], identities[i]);
			assertLike(nicknames[i].substring(1, 2), identities[i]);
		}
		assertLike("a%b");
		assertLike("_b_");
		assertLike("\\%");
		assertLike("\\_");
	}

	@Test public void testLikeIgnoresTheCaseOfAllLanguages() {
		final Identity accents = identity("\u00c9T\u00c9");
		final Identity greek = identity("\u03b1\u03b2");
		storeAll(accents, greek, identity("ete"));

		assertLike("\u00e9t\u00e9", accents);
		assertLike("\u00c9", accents);
		assertLike("\u0391\u0392", greek);
	}

	private void assertLike(String filter, Object... expected) {
		final Query q = query(Identity.class);
		q.descend("mNickname").constrain(filter).like();
		assertResult(q, expected);
	}

	@Test public void testLikeWithOtherConstraintsAndSorting() {
		final Identity a = identity("xa");
		final Identity b = identity("XB");
		final Identity c = identity("xc");
		storeAll(c, a, identity("d"), b, ownIdentity("xe"));

		final Query q = query(Identity.class);
		q.constrain(OwnIdentity.class).not();
		q.descend("mNickname").orderDescending();
		q.descend("mNickname").constrain("X").like();
		assertSortedResult(q, c, a, b); // Sorting does not ignore the case
	}


	/* or() */

	/** As WebOfTrust.deleteOrphanObjects() */
	@Test public void testOrOfNullReferences() {
		final Identity a = identity("a");
		final Identity b = identity("b");
		final Trust valid = trust(a, b, 1);
		final Trust withoutTruster = trust(a, b, 2);
		set(withoutTruster, "mTruster", null);
		final Trust withoutTrustee = trust(a, b, 3);
		set(withoutTrustee, "mTrustee", null);
		final Trust withoutBoth = trust(a, b, 4);
		set(withoutBoth, "mTruster", null);
		set(withoutBoth, "mTrustee", null);
		storeAll(valid, withoutTruster, withoutTrustee, withoutBoth);

		for(boolean committed : new boolean[] { false, true }) {
			assertResult(queryOrphans(), withoutTruster, withoutTrustee, withoutBoth);
			if(!committed)
				commit();
		}

		final Query q = query(Trust.class);
		q.descend("mTruster").constrain(null).identity()
			.or(q.descend("mTrustee").constrain(null).identity()).not();
		assertResult(q, valid);
	}

	private Query queryOrphans() {
		final Query q = query(Trust.class);
		q.descend("mTruster").constrain(null).identity()
			.or(q.descend("mTrustee").constrain(null).identity());
		return q;
	}

	/** After the commit, see {@link #testReferenceToDeletedObjectIsNull()}. */
	@Test public void testOrFindsReferencesToDeletedObjects() {
		final Identity a = identity("a");
		final Identity b = identity("b");
		final Identity c = identity("c");
		final Trust given = trust(a, b, 1);
		final Trust received = trust(c, a, 1);
		final Trust other = trust(b, c, 1);
		storeAll(given, received, other);
		commit();
		assertResult(queryOrphans());

		mDB.delete(a);
		commit();
		assertResult(queryOrphans(), given, received);
	}

	@Test public void testOrIsCombinedWithTheOtherConstraints() {
		final Identity truster = identity("a");
		final Identity b = identity("b");
		final Identity c = identity("c");
		final Identity d = identity("d");
		final Trust toB = trust(truster, b, 1);
		final Trust toC = trust(truster, c, 1);
		final Trust toD = trust(truster, d, 1);
		storeAll(toB, toC, toD, trust(d, b, 1), trust(d, c, 1));

		Query q = queryReferring(Trust.class, "mTruster", truster);
		q.descend("mTrustee").constrain(b).identity()
			.or(q.descend("mTrustee").constrain(c).identity());
		assertResult(q, toB, toC);

		q = queryReferring(Trust.class, "mTruster", truster);
		final Constraint isB = q.descend("mTrustee").constrain(b).identity();
		final Constraint isC = q.descend("mTrustee").constrain(c).identity();
		final Constraint isD = q.descend("mTrustee").constrain(d).identity();
		isB.or(isC).or(isD);
		assertResult(q, toB, toC, toD);
	}


	/* Queries of fields: References */

	/** Only the same object matches, not one with equal fields. */
	@Test public void testReferenceConstraint() {
		final Identity a = identity("a");
		final Identity equal = a.clone();
		final Identity b = identity("b");
		final Trust ofA = trust(a, b, 1);
		final Trust ofEqual = trust(equal, b, 1);
		final Trust ofB = trust(b, a, 1);
		final Trust ofNull = trust(a, b, 1);
		set(ofNull, "mTruster", null);
		storeAll(a, equal, b, ofA, ofEqual, ofB, ofNull);

		assertResult(queryReferring(Trust.class, "mTruster", a), ofA);
		assertResult(queryReferring(Trust.class, "mTruster", equal), ofEqual);
		assertResult(queryReferring(Trust.class, "mTruster", b), ofB);
		assertResult(queryReferring(Trust.class, "mTruster", null), ofNull);

		final Query q = query(Trust.class);
		q.descend("mTruster").constrain(null).identity().not();
		assertResult(q, ofA, ofEqual, ofB);
	}

	/** An exception is allowed too: db4o throws. But it must not be the same as null. */
	@Test public void testReferenceConstraintOfNotStoredObjectMatchesNothing() {
		final Identity deleted = identity("a");
		final Trust withNull = trust(identity("b"), identity("c"), 1);
		set(withNull, "mTruster", null);
		storeAll(deleted, trust(deleted, identity("d"), 1), withNull);
		mDB.delete(deleted);

		for(Identity notStored : asList(identity("e"), deleted)) {
			try {
				assertResult(queryReferring(Trust.class, "mTruster", notStored));
			} catch(RuntimeException e) {
				// Allowed
			}
			assertFalse(mDB.isStored(notStored));
		}
	}

	/** The query itself can be constrained to an object, for example for finding duplicates. */
	@Test public void testConstraintToObjectItself() {
		final Identity identity = identity("a");
		final Identity duplicate = identity.clone();
		storeAll(identity, duplicate, identity("b"));

		final Query q = query(Identity.class, "mID", identity.getID());
		q.constrain(identity).identity().not();
		assertResult(q, duplicate);
	}

	/** As {@link WebOfTrust#getIdentitiesByScore(OwnIdentity, int)}. Null is not an object of the
	 *  class, so not() matches it. */
	@Test public void testClassConstraintOfReferredObject() {
		final OwnIdentity truster = ownIdentity("a");
		final Score own = score(truster, truster, 1);
		final Score ofOther = score(truster, identity("b"), 1);
		final Score withNull = score(truster, identity("c"), 1);
		set(withNull, "mTrustee", null);
		storeAll(own, ofOther, withNull);

		for(boolean committed : new boolean[] { false, true }) {
			Query q = query(Score.class);
			q.descend("mTrustee").constrain(OwnIdentity.class);
			assertResult(q, own);

			q = query(Score.class);
			q.descend("mTrustee").constrain(OwnIdentity.class).not();
			assertResult(q, ofOther, withNull);

			q = queryReferring(Score.class, "mTruster", truster);
			q.descend("mTrustee").constrain(OwnIdentity.class).not();
			q.descend("mValue").constrain(0).smaller().not();
			assertResult(q, ofOther, withNull);

			if(!committed)
				commit();
		}
	}

	/** An object whose reference is null has no value there: No value matches. */
	@Test public void testConstraintOfFieldOfReferredObject() {
		final Identity a = identity("a");
		final Identity b = identity("b");
		final Trust toA = trust(b, a, 1);
		final Trust toB = trust(a, b, 1);
		final Trust toNull = trust(a, b, 1);
		set(toNull, "mTrustee", null);
		storeAll(toA, toB, toNull);

		for(boolean committed : new boolean[] { false, true }) {
			Query q = query(Trust.class);
			q.descend("mTrustee").descend("mNickname").constrain("a");
			assertResult(q, toA);

			q = query(Trust.class);
			q.descend("mTrustee").descend("mDoesPublishTrustList").constrain(true);
			assertResult(q, toA, toB);

			if(!committed)
				commit();
		}
	}


	/* Results which are the referred objects */

	/**
	 * As {@link WebOfTrust#getAllIdentitiesFilteredAndSorted}: The query of a field can be
	 * executed, then the result is the objects to which it refers. The sort order of the query to
	 * which it belongs applies. */
	@Test public void testExecuteOfDescendedQueryReturnsReferredObjects() {
		final OwnIdentity truster = ownIdentity("o");
		final Identity a = identity("xa");
		final Identity b = identity("b");
		final Identity c = identity("Xc");
		storeAll(trust(truster, c, 3), trust(truster, a, 1), trust(truster, b, 2),
			trust(a, b, 9));

		for(boolean committed : new boolean[] { false, true }) {
			Query q = queryReferring(Trust.class, "mTruster", truster);
			q.descend("mValue").orderAscending();
			assertSortedResult(q.descend("mTrustee"), a, b, c);

			q = queryReferring(Trust.class, "mTruster", truster);
			q.descend("mValue").orderDescending();
			assertSortedResult(q.descend("mTrustee"), c, b, a);

			q = queryReferring(Trust.class, "mTruster", truster);
			q.descend("mValue").orderDescending();
			q = q.descend("mTrustee");
			q.descend("mNickname").constrain("x").like();
			assertSortedResult(q, c, a);

			if(!committed)
				commit();
		}
	}

	/** Each object is returned once, even if several objects refer to it. */
	@Test public void testExecuteOfDescendedQueryReturnsNeitherDuplicatesNorNull() {
		final Identity a = identity("a");
		final Identity b = identity("b");
		final Identity c = identity("c");
		final Trust toNull = trust(a, b, 1);
		set(toNull, "mTrustee", null);
		storeAll(trust(a, c, 1), trust(b, c, 1), trust(c, b, 1), toNull);

		assertResult(query(Trust.class).descend("mTrustee"), b, c);
	}


	/* Sorting */

	/**
	 * The order of {@link String#compareTo(String)}, without a language: Characters such as "-"
	 * are not ignored, upper case is before lower case. Only tested for ASCII, db4o uses a strange
	 * order for the other characters.
	 *
	 * The first objects of the queue of {@link EditionHint}s are downloaded first, and their
	 * priority contains Base64. */
	@Test public void testSortByString() {
		final String[] nicknames = { "", "-", "10", "9", "B", "a", "a b", "a-c", "a.b", "a_a", "ab",
			"b", "~" };
		assertEquals(asList(nicknames), sorted(nicknames));
		final Identity[] identities = new Identity[nicknames.length];
		for(int i = 0; i < nicknames.length; ++i)
			identities[i] = identity(nicknames[i]);
		for(int i = 0; i < nicknames.length; ++i)
			mDB.store(identities[(i * 5) % nicknames.length]); // 5 and 13 have no common divisor

		Query q = query(Identity.class);
		q.descend("mNickname").orderAscending();
		assertSortedResult(q, (Object[])identities);

		Collections.reverse(asList(identities));
		q = query(Identity.class);
		q.descend("mNickname").orderDescending();
		assertSortedResult(q, (Object[])identities);
	}

	private static List<String> sorted(String[] strings) {
		final List<String> result = new ArrayList<String>(asList(strings));
		Collections.sort(result);
		return result;
	}

	@Test public void testSortByNumberAndDate() {
		final Identity a = identity("a");
		a.mLatestEditionHint = 2;
		a.mLastFetchedDate = new Date(-1);
		final Identity b = identity("b");
		b.mLatestEditionHint = 10;
		b.mLastFetchedDate = new Date(9000);
		final Identity c = identity("c");
		c.mLatestEditionHint = 1;
		c.mLastFetchedDate = new Date(10000);
		storeAll(b, a, c);

		Query q = query(Identity.class);
		q.descend("mLatestEditionHint").orderAscending();
		assertSortedResult(q, c, a, b);

		q = query(Identity.class);
		q.descend("mLatestEditionHint").orderDescending();
		assertSortedResult(q, b, a, c);

		q = query(Identity.class);
		q.descend("mLastFetchedDate").orderAscending();
		assertSortedResult(q, a, b, c);

		q = query(Identity.class);
		q.descend("mLastFetchedDate").orderDescending();
		assertSortedResult(q, c, b, a);
	}

	/** As IntroductionPuzzleStore.deleteExpiredPuzzles(), but with sorting. */
	@Test public void testSortByConstrainedField() {
		final Identity inserter = identity("a");
		final IntroductionPuzzle first = puzzle(inserter, new Date(1000), 0);
		final IntroductionPuzzle second = puzzle(inserter, new Date(2000), 1);
		final IntroductionPuzzle third = puzzle(inserter, new Date(3000), 2);
		storeAll(second, third, first);

		final Query q = query(IntroductionPuzzle.class);
		q.descend("mValidUntilDate").constrain(new Date(3000)).smaller();
		q.descend("mValidUntilDate").orderAscending();
		assertSortedResult(q, first, second);
	}

	/** The order of the objects with equal values is undefined, but none may be missing. */
	@Test public void testSortByEqualValues() {
		final Identity[] identities = new Identity[5];
		for(int i = 0; i < identities.length; ++i)
			mDB.store(identities[i] = identity("a"));

		Query q = query(Identity.class);
		q.descend("mNickname").orderAscending();
		assertResult(q, (Object[])identities);

		q = query(Identity.class);
		q.descend("mNickname").orderDescending();
		assertResult(q, (Object[])identities);
	}

	/** Null is always last, no matter in which order it is sorted. */
	@Test public void testSortByNull() {
		final Identity withNull = identity(null);
		final Identity a = identity("a");
		final Identity b = identity("b");
		storeAll(withNull, b, a);

		Query q = query(Identity.class);
		q.descend("mNickname").orderAscending();
		assertSortedResult(q, a, b, withNull);
		q = query(Identity.class);
		q.descend("mNickname").orderDescending();
		assertSortedResult(q, b, a, withNull);
	}

	@Test public void testSortByDateWhichIsNull() {
		final Identity withNull = identity("a");
		set(withNull, "mLastFetchedDate", null);
		final Identity old = identity("b");
		set(old, "mLastFetchedDate", new Date(1000));
		final Identity recent = identity("c");
		set(recent, "mLastFetchedDate", new Date(2000));
		storeAll(withNull, recent, old);

		Query q = query(Identity.class);
		q.descend("mLastFetchedDate").orderAscending();
		assertSortedResult(q, old, recent, withNull);
		q = query(Identity.class);
		q.descend("mLastFetchedDate").orderDescending();
		assertSortedResult(q, recent, old, withNull);
	}

	/** Neither the field of the referred object nor the reference has a value. */
	@Test public void testSortByFieldOfReferredObjectWhichIsNull() {
		final Trust a = trust(identity("t"), identity("a"), 1);
		final Trust b = trust(identity("t"), identity("b"), 1);
		final Trust nullField = trust(identity("t"), identity(null), 1);
		final Trust nullReference = trust(identity("t"), identity("n"), 1);
		set(nullReference, "mTrustee", null);
		storeAll(nullReference, nullField, b, a);

		Query q = query(Trust.class);
		q.descend("mTrustee").descend("mNickname").orderAscending();
		assertSortedResult(q, a, b, nullReference, nullField);
		q = query(Trust.class);
		q.descend("mTrustee").descend("mNickname").orderDescending();
		assertSortedResult(q, b, a, nullReference, nullField);
	}

	/** Sorted by the field for which the order was set first. */
	@Test public void testSortByTwoFields() {
		final Identity a1 = identity("a");
		a1.mLatestEditionHint = 1;
		final Identity a2 = identity("a");
		a2.mLatestEditionHint = 2;
		final Identity b1 = identity("b");
		b1.mLatestEditionHint = 1;
		final Identity b2 = identity("b");
		b2.mLatestEditionHint = 2;
		storeAll(b1, a2, b2, a1);

		Query q = query(Identity.class);
		q.descend("mNickname").orderAscending();
		q.descend("mLatestEditionHint").orderDescending();
		assertSortedResult(q, a2, a1, b2, b1);

		q = query(Identity.class);
		q.descend("mLatestEditionHint").orderDescending();
		q.descend("mNickname").orderAscending();
		assertSortedResult(q, a2, b2, a1, b1);
	}

	/** As {@link WebOfTrust#getGivenTrustsSortedDescendingByLastSeen(Identity)}. The objects whose
	 *  reference is null must not be missing, their position is undefined. */
	@Test public void testSortByFieldOfReferredObject() {
		final Identity truster = identity("a");
		final Identity[] trustees = new Identity[4];
		final Trust[] trusts = new Trust[4];
		for(int i = 0; i < trustees.length; ++i) {
			trustees[i] = identity("b" + i);
			trustees[i].mLastFetchedDate = new Date(1000 * i);
			trusts[i] = trust(truster, trustees[i], 1);
		}
		storeAll(trustees[2], trustees[0], trustees[3], trustees[1]);
		storeAll(trusts[1], trusts[3], trust(trustees[1], trustees[3], 1), trusts[0], trusts[2]);

		for(boolean committed : new boolean[] { false, true }) {
			Query q = queryReferring(Trust.class, "mTruster", truster);
			q.descend("mTrustee").descend("mLastFetchedDate").orderDescending();
			assertSortedResult(q, trusts[3], trusts[2], trusts[1], trusts[0]);

			q = queryReferring(Trust.class, "mTruster", truster);
			q.descend("mTrustee").descend("mLastFetchedDate").orderAscending();
			assertSortedResult(q, trusts[0], trusts[1], trusts[2], trusts[3]);

			if(!committed)
				commit();
		}

		final Trust withNull = trust(truster, trustees[0], 1);
		set(withNull, "mTrustee", null);
		mDB.store(withNull);
		final Query q = queryReferring(Trust.class, "mTruster", truster);
		q.descend("mTrustee").descend("mLastFetchedDate").orderDescending();
		assertResult(q, trusts[0], trusts[1], trusts[2], trusts[3], withNull);
	}

	/**
	 * Without a sort order the objects are sorted by {@link Database#getID(Object)}, for all kinds
	 * of constraints, no matter which index is used: The order of the trusts, Scores and identities
	 * is visible to clients, and the order of the events which are caused by them, too.
	 *
	 * The IDs are not in the order in which the objects were stored with db4o, which reuses the
	 * ones of deleted objects.
	 *
	 * This does not include queries of {@link Persistent}, only their amount and the content of the
	 * log depend on them. */
	@Test public void testResultIsSortedByIDWithoutSortOrder() {
		final OwnIdentity truster = ownIdentity("a");
		final Identity[] others = new Identity[40];
		for(int i = 0; i < others.length; ++i)
			mDB.store(others[i] = identity("b" + i));
		mDB.store(truster);
		commit();
		for(int i = 0; i < others.length; ++i) {
			final Identity trustee = others[(i * 7) % others.length];
			final Trust trust = trust(truster, trustee, i % 3 - 1);
			storeAll(trust, trust(trustee, others[(i * 7 + 1 + i % 2) % others.length], i % 5));
			mDB.store(score(truster, trustee, i % 3 - 1));
			if(i % 11 == 0)
				commit();
			if(i % 9 == 0)
				mDB.delete(trust);
		}

		for(boolean committed : new boolean[] { false, true }) {
			assertEquals(others.length + 1, assertSortedByID(query(Identity.class)));
			assertEquals(2 * others.length - 5, assertSortedByID(query(Trust.class)));

			Query q = query(Identity.class);
			q.constrain(OwnIdentity.class).not();
			assertEquals(others.length, assertSortedByID(q));

			assertEquals(others.length - 5,
				assertSortedByID(queryReferring(Trust.class, "mTruster", truster)));
			assertSortedByID(query(Trust.class, "mValue", 1));

			int received = 0;
			for(Identity trustee : others)
				received += assertSortedByID(queryReferring(Trust.class, "mTrustee", trustee));
			assertEquals(2 * others.length - 5, received);

			q = queryReferring(Trust.class, "mTruster", truster);
			q.descend("mValue").constrain(0).smaller().not();
			assertSortedByID(q);

			q = queryReferring(Score.class, "mTruster", truster);
			q.descend("mTrustee").constrain(OwnIdentity.class).not();
			q.descend("mValue").constrain(0).smaller();
			assertSortedByID(q);

			q = query(Trust.class);
			q.descend("mTrustee").constrain(others[1]).identity()
				.or(q.descend("mTrustee").constrain(others[0]).identity());
			assertSortedByID(q);

			if(!committed)
				commit();
		}
	}

	/** @return The number of objects. */
	private int assertSortedByID(Query q) {
		final ObjectSet<Object> result = q.execute();
		long lastID = 0;
		for(Object object : result) {
			final long id = mDB.getID(object);
			assertTrue(id + " after " + lastID, id > lastID);
			lastID = id;
		}
		return result.size();
	}


	/* Results of queries */

	private Identity[] storeIdentities(String... nicknames) {
		final Identity[] result = new Identity[nicknames.length];
		for(int i = 0; i < nicknames.length; ++i)
			mDB.store(result[i] = identity(nicknames[i]));
		commit();
		return result;
	}

	private Query sortedByNickname() {
		final Query q = query(Identity.class);
		q.descend("mNickname").orderAscending();
		return q;
	}

	/** An iterator always starts at the first object, and neither it nor get() changes what next()
	 *  returns. */
	@Test public void testIteratorsAndNextAreIndependent() {
		final Identity[] identities = storeIdentities("a", "b", "c");
		final ObjectSet<Identity> result = sortedByNickname().execute();

		assertSame(identities[0], result.next());
		assertSame(identities[2], result.get(2));
		assertSame(identities[0], result.get(0));

		final Iterator<Identity> first = result.iterator();
		final Iterator<Identity> second = result.iterator();
		assertSame(identities[0], first.next());
		assertSame(identities[1], first.next());
		assertSame(identities[0], second.next());
		assertSame(identities[2], first.next());
		assertFalse(first.hasNext());
		assertTrue(second.hasNext());

		assertEquals(asList(identities), result.toList());
		assertSame(identities[1], result.next());
		assertTrue(result.hasNext());
		assertTrue(result.hasNext());
		assertSame(identities[2], result.next());
		assertFalse(result.hasNext());
		assertEquals(3, result.size());
		assertFalse(result.isEmpty());
		assertEquals(asList(identities), result.toList());
	}

	@Test public void testNextAfterTheEndThrows() {
		storeIdentities("a");
		final ObjectSet<Identity> result = sortedByNickname().execute();
		result.next();
		try {
			result.next();
			fail();
		} catch(RuntimeException e) {
			// Expected. db4o does not throw NoSuchElementException.
		}

		final Iterator<Identity> iterator = result.iterator();
		iterator.next();
		try {
			iterator.next();
			fail();
		} catch(RuntimeException e) {
			// Expected
		}

		for(int index : new int[] { -1, 1 }) {
			try {
				result.get(index);
				fail();
			} catch(IndexOutOfBoundsException e) {
				// Expected
			}
		}
	}

	/** The loops over a result change and store the objects, so that they do not match the query
	 *  anymore. */
	@Test public void testResultContainsTheObjectsWhichMatchedAtExecute() {
		final Identity[] identities = storeIdentities("a", "b", "c");
		final ObjectSet<Identity> result = sortedByNickname().execute();

		int i = 0;
		for(Identity identity : result) {
			assertSame(identities[i], identity);
			set(identity, "mNickname", "x" + i);
			mDB.store(identity);
			if(i == 0) {
				set(identities[1], "mNickname", "0");
				mDB.store(identities[1]);
				mDB.store(identity("bb"));
				commit();
			}
			++i;
		}
		assertEquals(3, i);
		assertEquals(3, result.size());
		assertEquals(4, count(Identity.class));
	}

	/** The loops which delete the objects of a result can commit after each one, for example
	 *  IntroductionPuzzleStore.deleteExpiredPuzzles(). */
	@Test public void testResultSkipsObjectsWhichWereDeletedMeanwhile() {
		final Identity[] identities = storeIdentities("a", "b", "c", "d");
		final ObjectSet<Identity> result = sortedByNickname().execute();
		final List<Identity> iterated = new ArrayList<Identity>();
		for(Identity identity : result) {
			iterated.add(identity);
			if(identity == identities[0]) {
				mDB.delete(identities[0]);
				mDB.delete(identities[1]);
				mDB.delete(identities[3]);
				commit();
			}
		}
		assertEquals(asList(identities[0], identities[2]), iterated);

		iterated.clear();
		while(result.hasNext())
			iterated.add(result.next());
		assertEquals(asList(identities[2]), iterated);
	}

	@Test public void testQueryCanBeExecutedAgain() {
		final Identity[] identities = storeIdentities("a", "b");
		final Query q = query(Identity.class);
		q.descend("mNickname").constrain("a").greater().not();
		assertResult(q, identities[0]);

		mDB.delete(identities[0]);
		set(identities[1], "mNickname", "a");
		mDB.store(identities[1]);
		assertResult(q, identities[1]);
	}


	/* Identity of the objects in memory */

	/** WoT compares identities with ==. */
	@Test public void testSameInstanceIsReturnedWhileItIsReferenced() {
		final Identity a = identity("a");
		final Identity b = identity("b");
		final Trust trust = trust(a, b, 1);
		storeAll(a, b, trust);
		assertSame(a, byNickname("a"));

		commit();
		mDB.purge();
		assertSame(a, byNickname("a"));
		assertSame(trust, single(Trust.class));

		reopen();
		final Trust readTrust = single(Trust.class);
		final Identity readA = byNickname("a");
		assertNotSame(trust, readTrust);
		assertNotSame(a, readA);
		assertSame(readA, get(readTrust, "mTruster"));
		assertSame(readA, single(query(Identity.class, "mID", a.getID())));
	}

	/** An unused object may be deleted by the garbage collector: Then it is read again, without the
	 *  changes which were not stored. */
	@Test public void testPurgeForgetsObjectsWhichAreNotReferenced() {
		storeIdentities("a");
		set(byNickname("a"), "mNickname", "b");
		mDB.purge();
		assertEquals("a", get(single(Identity.class), "mNickname"));
	}

	@Test public void testPurgeKeepsUncommittedChanges() {
		storeIdentities("a");
		renameWithoutCommit("a", "b");
		mDB.store(identity("c"));
		mDB.purge();
		assertEquals(2, count(Identity.class));
		assertEquals("b", get(byNickname("b"), "mNickname"));
		assertEquals("c", get(byNickname("c"), "mNickname"));
	}

	/** A function of its own so no local variable of the test refers to the identity. */
	private void renameWithoutCommit(String oldNickname, String newNickname) {
		final Identity identity = byNickname(oldNickname);
		set(identity, "mNickname", newNickname);
		mDB.store(identity);
	}

	@Test public void testGetID() {
		final Identity a = identity("a");
		assertEquals(0, mDB.getID(a));
		assertEquals(0, mDB.getID(null));

		mDB.store(a);
		final long id = mDB.getID(a);
		assertTrue(id > 0);
		final Identity b = identity("b");
		mDB.store(b);
		assertTrue(id != mDB.getID(b));

		set(a, "mNickname", "c");
		mDB.store(a);
		commit();
		assertEquals(id, mDB.getID(a));

		mDB.delete(a);
		commit(); // db4o keeps the ID until then
		assertEquals(0, mDB.getID(a));
	}


	/* Activation */

	@Test public void testReferredObjectsAreInactiveUntilActivated() {
		final Identity truster = identity("a");
		truster.mLatestEditionHint = 5;
		storeAll(truster, trust(truster, identity("b"), 1));
		commitAndReopen();

		final Trust trust = single(Trust.class);
		assertEquals((byte)1, get(trust, "mValue")); // Returned by a query, so it is active
		final Identity inactive = (Identity)get(trust, "mTruster");
		assertNotNull(inactive);
		assertNull(get(inactive, "mID"));
		assertNull(get(inactive, "mNickname"));
		assertNull(get(inactive, "mContexts"));
		assertEquals(0L, get(inactive, "mLatestEditionHint"));
		assertEquals(false, get(inactive, "mDoesPublishTrustList"));
		assertTrue(mDB.isStored(inactive));
		assertTrue(mDB.getID(inactive) != 0);

		mDB.activate(trust, 1); // It is active already
		assertNull(get(inactive, "mNickname"));

		mDB.activate(inactive, 1);
		assertEquals("a", get(inactive, "mNickname"));
		assertEquals(truster.getID(), get(inactive, "mID"));
		assertEquals(5L, get(inactive, "mLatestEditionHint"));
		assertEquals(true, get(inactive, "mDoesPublishTrustList"));
	}

	/** Activating deeper than 1 also activates what is behind objects which are active already. */
	@Test public void testActivationDepth() {
		final IdentitiesSubscription subscription
			= subscription(IdentitiesSubscription.class, client());
		mDB.store(notification(IdentityChangedNotification.class, subscription, 0));
		commitAndReopen();

		final Notification notification = single(Notification.class);
		assertNull(get(get(notification, "mSubscription"), "mID"));
		mDB.activate(notification, 2);
		assertEquals(get(subscription, "mID"), get(get(notification, "mSubscription"), "mID"));

		final Subscription<?> read = single(IdentitiesSubscription.class);
		mDB.activate(read, 3);
		assertEquals(get(get(subscription, "mClient"), "mFCP_ID"),
			get(get(read, "mClient"), "mFCP_ID"));
	}

	/** Each getter activates the object, so it must not undo changes which were not stored yet. */
	@Test public void testActivationKeepsChangesWhichWereNotStored() {
		mDB.store(trust(identity("a"), identity("b"), 1));
		commitAndReopen();

		final Trust trust = single(Trust.class);
		final Identity truster = (Identity)get(trust, "mTruster");
		mDB.activate(truster, 1);
		set(truster, "mNickname", "changed");
		set(trust, "mValue", (byte)5);
		mDB.activate(truster, 1);
		mDB.activate(trust, 1);
		mDB.activate(trust, 2);
		assertEquals("changed", get(truster, "mNickname"));
		assertEquals((byte)5, get(trust, "mValue"));
	}

	@Test public void testActivationOfNullAndNotStoredObjects() {
		mDB.activate(null, 1);
		mDB.activate(null, 2);

		final Trust trust = trust(identity("a"), identity("b"), 1);
		mDB.activate(trust, 1);
		mDB.activate(trust, 2);
		assertEquals("a", trust.getTruster().getNickname());
		assertFalse(mDB.isStored(trust));
		assertFalse(mDB.isStored(trust.getTruster()));
	}

	/** The getters of a deleted object are used, for example for logging and for notifications. */
	@Test public void testDeletedObjectKeepsItsFields() {
		final Trust trust = trust(identity("a"), identity("b"), 1);
		mDB.store(trust);
		commit();

		mDB.delete(trust.getTruster());
		mDB.delete(trust);
		for(boolean committed : new boolean[] { false, true }) {
			mDB.activate(trust, 1);
			mDB.activate(trust, 2);
			assertEquals("a", trust.getTruster().getNickname());
			assertFalse(mDB.isStored(trust));
			if(!committed)
				commit();
		}
	}


	/* Storing */

	@Test public void testIsStored() {
		final Identity identity = identity("a");
		assertFalse(mDB.isStored(identity));
		assertFalse(mDB.isStored(null));

		mDB.store(identity);
		assertTrue(mDB.isStored(identity));
		commit();
		assertTrue(mDB.isStored(identity));

		mDB.delete(identity);
		assertFalse(mDB.isStored(identity));
		commit();
		assertFalse(mDB.isStored(identity));
	}

	@Test public void testStoreOfStoredObjectUpdatesIt() {
		final Identity identity = identity("a");
		mDB.store(identity);
		set(identity, "mNickname", "b");
		mDB.store(identity);
		assertResult(query(Identity.class), identity);
		commit();

		set(identity, "mNickname", null);
		identity.mLatestEditionHint = 7;
		mDB.store(identity);
		assertResult(query(Identity.class), identity);

		commitAndReopen();
		assertNull(get(single(Identity.class), "mNickname"));
		assertEquals(7L, get(single(Identity.class), "mLatestEditionHint"));
	}

	/** All fields of a class with a parent class are stored. */
	@Test public void testAllFieldsAreReadBack() {
		final OwnIdentity expected = ownIdentity("a");
		expected.mLatestEditionHint = 3;
		expected.mLastFetchedDate = new Date(1000);
		expected.mLastChangedDate = new Date(2000);
		set(expected, "mCreationDate", new Date(500));
		set(expected, "mLastInsertDate", new Date(3000));
		set(expected, "mVersionID", "version");
		storeWithCollections(expected);

		commitAndReopen();
		final OwnIdentity actual = single(OwnIdentity.class);
		for(String field : asList("mCreationDate", "mID", "mRequestURIString", "mInsertURIString",
				"mCurrentEditionFetchState", "mLatestEditionHint", "mLastFetchedDate",
				"mLastChangedDate", "mNickname", "mDoesPublishTrustList", "mLastInsertDate",
				"mVersionID"))
			assertEquals(field, get(expected, field), get(actual, field));
	}

	/** Queries only know what is stored, but the returned object is the one in memory, with its
	 *  changes. */
	@Test public void testQueriesUseTheStoredValuesNotTheOnesInMemory() {
		final Identity identity = identity("a");
		mDB.store(identity);
		set(identity, "mNickname", "b");

		assertResult(query(Identity.class, "mNickname", "b"));
		assertResult(query(Identity.class, "mNickname", "a"), identity);
		assertEquals("b", identity.getNickname());

		mDB.store(identity);
		assertResult(query(Identity.class, "mNickname", "b"), identity);
		assertResult(query(Identity.class, "mNickname", "a"));
	}

	@Test public void testStoreAlsoStoresReferredObjectsWhichAreNotStored() {
		final IdentitiesSubscription subscription
			= subscription(IdentitiesSubscription.class, client());
		mDB.store(notification(IdentityChangedNotification.class, subscription, 0));
		assertTrue(mDB.isStored(subscription));
		assertTrue(mDB.isStored(get(subscription, "mClient")));

		commitAndReopen();
		assertSame(single(IdentitiesSubscription.class),
			get(single(Notification.class), "mSubscription"));
		assertSame(single(Client.class), get(single(IdentitiesSubscription.class), "mClient"));
		assertSame(single(Client.class), get(single(Notification.class), "mClient"));
	}

	@Test public void testChangedReferenceIsStored() {
		final Identity a = identity("a");
		final Identity b = identity("b");
		final IntroductionPuzzle puzzle = puzzle(a, new Date(1000), 0);
		storeAll(a, b, puzzle);
		assertResult(queryReferring(IntroductionPuzzle.class, "mSolver", null), puzzle);
		set(puzzle, "mSolver", b);
		mDB.store(puzzle);
		assertResult(queryReferring(IntroductionPuzzle.class, "mSolver", b), puzzle);
		assertResult(queryReferring(IntroductionPuzzle.class, "mSolver", null));

		commitAndReopen();
		final IntroductionPuzzle read = single(IntroductionPuzzle.class);
		assertSame(byNickname("b"), get(read, "mSolver"));

		set(read, "mSolver", null);
		mDB.store(read);
		assertResult(queryReferring(IntroductionPuzzle.class, "mSolver", null), read);
		assertEquals(2, count(Identity.class));

		commitAndReopen();
		assertNull(get(single(IntroductionPuzzle.class), "mSolver"));
	}

	/**
	 * The database keeps the time, not the object: Changing the date afterwards has no effect on
	 * what is stored.
	 *
	 * Not tested with a query of an {@link Persistent.IndexedField}: db4o does not find the object
	 * anymore then. No code changes a date. */
	@Test public void testDateIsCopied() {
		final Date date = new Date(5000);
		final Identity identity = identity("a");
		identity.mLastChangedDate = date;
		mDB.store(identity);
		date.setTime(6000);
		assertResult(query(Identity.class, "mLastChangedDate", new Date(5000)), identity);
		assertResult(query(Identity.class, "mLastChangedDate", new Date(6000)));

		commitAndReopen();
		assertEquals(new Date(5000), get(single(Identity.class), "mLastChangedDate"));
	}

	@Test public void testEnumIsReadBackAsTheConstant() {
		final Identity identity = identity("a");
		identity.mCurrentEditionFetchState = FetchState.ParsingFailed;
		mDB.store(identity);
		commitAndReopen();
		assertSame(FetchState.ParsingFailed,
			get(single(Identity.class), "mCurrentEditionFetchState"));
	}


	/* Collections */

	/** @return The collection after activating it like {@link Identity#activateProperties()}. */
	private Object getCollection(Object object, String field) {
		final Object result = get(object, field);
		assertNotNull(result);
		mDB.activate(result, 3);
		return result;
	}

	private static Map<String, String> map(String... keysAndValues) {
		final Map<String, String> result = new HashMap<String, String>();
		for(int i = 0; i < keysAndValues.length; i += 2)
			result.put(keysAndValues[i], keysAndValues[i + 1]);
		return result;
	}

	@Test public void testCollectionsAreReadBack() {
		final Identity identity = identity("a");
		identity.mContexts.clear();
		identity.mContexts.addAll(asList("z", "a", "", "\u4e2d", "a"));
		final StringBuilder large = new StringBuilder();
		while(large.length() < 100 * 1000)
			large.append(large.length());
		final Map<String, String> properties
			= map("z", "1", "a", "", "", "2", "\u4e2d", "'\u00e9'", "large", large.toString());
		identity.mProperties.putAll(properties);
		storeWithCollections(identity);
		final Identity empty = identity("b");
		empty.mContexts.clear();
		storeWithCollections(empty);

		commitAndReopen();
		final Identity read = byNickname("a");
		assertEquals(asList("z", "a", "", "\u4e2d", "a"), getCollection(read, "mContexts"));
		assertEquals(properties, getCollection(read, "mProperties"));
		assertSame(HashMap.class, get(read, "mProperties").getClass());
		assertSame(ArrayList.class, get(read, "mContexts").getClass());
		final Identity readEmpty = byNickname("b");
		assertEquals(asList(), getCollection(readEmpty, "mContexts"));
		assertEquals(map(), getCollection(readEmpty, "mProperties"));
	}

	/**
	 * Only the object is activated before the map. If the object was activated deeper before, then
	 * db4o has a bug: The map is empty, and activating it again does not help. The workaround in
	 * {@link Identity} and {@link Configuration} is to deactivate it. */
	@Test public void testMapOfReferredObject() {
		final Identity truster = identity("a");
		truster.mProperties.putAll(map("key", "value"));
		storeWithCollections(truster);
		mDB.store(trust(truster, identity("b"), 1));

		commitAndReopen();
		final Identity read = getActive(single(Trust.class), "mTruster");
		assertEquals(map("key", "value"), getCollection(read, "mProperties"));
	}

	/** FCP replies contain the properties in the order of the HashMap. For entries in the same bucket, that is the order in which they were
	 *  added, so the database must keep it. */
	@Test public void testOrderOfMapIsKept() {
		final String[][] keysInSameBucket = {
			{ "IntroductionPuzzleCount", "Freetalk.Version" }, { "Freetalk.Version", "IntroductionPuzzleCount" },
			{ "c3", "Sone.Name" }, { "Sone.Name", "c3" } };
		final List<List<String>> expected = new ArrayList<List<String>>();
		for(String[] keys : keysInSameBucket) {
			final Identity identity = identity("identity" + expected.size());
			final Map<String, String> properties = map(keys[0], "1", keys[1], "2");
			assertEquals("Not in the same bucket", asList(keys), new ArrayList<String>(properties.keySet()));
			set(identity, "mProperties", properties);
			mDB.store(identity);
			storeWithCollections(identity);
			expected.add(asList(keys));
		}

		commitAndReopen();
		for(int i = 0; i < expected.size(); ++i) {
			final Map<?, ?> read = (Map<?, ?>)getCollection(byNickname("identity" + i), "mProperties");
			assertEquals(expected.get(i), new ArrayList<Object>(read.keySet()));
		}
	}

	@Test public void testChangedCollectionsAreStored() {
		final Identity identity = identity("a");
		identity.mContexts.clear();
		identity.mContexts.addAll(asList("a", "b"));
		identity.mProperties.putAll(map("a", "1", "b", "2"));
		storeWithCollections(identity);
		commitAndReopen();

		final Identity read = single(Identity.class);
		getCollection(read, "mContexts");
		getCollection(read, "mProperties");
		read.mContexts.remove("a");
		read.mContexts.add("c");
		read.mProperties.remove("a");
		read.mProperties.putAll(map("b", "3", "c", "4"));
		storeWithCollections(read);

		commitAndReopen();
		assertEquals(asList("b", "c"), getCollection(single(Identity.class), "mContexts"));
		assertEquals(map("b", "3", "c", "4"),
			getCollection(single(Identity.class), "mProperties"));
	}

	/** As {@link Identity#setProperties(HashMap)}: The field refers to a new map. */
	@Test public void testReplacedCollectionIsStored() {
		final Identity identity = identity("a");
		identity.mProperties.putAll(map("a", "1"));
		storeWithCollections(identity);
		commit();
		mDB.deleteCollection(identity.mProperties);
		identity.mProperties = new HashMap<String, String>(map("b", "2"));
		storeWithCollections(identity);

		commitAndReopen();
		assertEquals(map("b", "2"), getCollection(single(Identity.class), "mProperties"));
	}

	/** Each getter activates the collection again before it is stored. */
	@Test public void testActivationOfCollectionsKeepsChangesWhichWereNotStored() {
		final Identity identity = identity("a");
		identity.mContexts.clear();
		identity.mContexts.add("a");
		identity.mProperties.putAll(map("a", "1"));
		storeWithCollections(identity);
		commitAndReopen();

		final Identity read = single(Identity.class);
		getCollection(read, "mContexts");
		getCollection(read, "mProperties");
		read.mContexts.add("b");
		read.mProperties.put("b", "2");
		mDB.activate(read, 1);
		assertEquals(asList("a", "b"), getCollection(read, "mContexts"));
		assertEquals(map("a", "1", "b", "2"), getCollection(read, "mProperties"));
	}

	/** As {@link Identity#deleteWithoutCommit()}. */
	@Test public void testDeleteOfObjectWithCollections() {
		final Identity identity = identity("a");
		identity.mProperties.putAll(map("a", "1"));
		storeWithCollections(identity);
		commitAndReopen();

		final Identity read = single(Identity.class);
		getCollection(read, "mContexts");
		getCollection(read, "mProperties");
		mDB.deleteCollection(read.mContexts);
		mDB.deleteCollection(read.mProperties);
		mDB.delete(read);
		assertEquals(0, count(Identity.class));

		commitAndReopen();
		assertEquals(0, count(Identity.class));
		assertEquals(0, count(Persistent.class));
	}

	/** As {@link Configuration#storeWithoutCommit()}: One of the maps contains Integers. */
	@Test public void testConfiguration() {
		final Configuration configuration = configuration();
		@SuppressWarnings("unchecked") final Map<String, String> strings
			= (Map<String, String>)get(configuration, "mStringParams");
		strings.putAll(map("string", "value", "empty", ""));
		@SuppressWarnings("unchecked") final Map<String, Integer> ints
			= (Map<String, Integer>)get(configuration, "mIntParams");
		ints.put("max", Integer.MAX_VALUE);
		ints.put("min", Integer.MIN_VALUE);
		set(configuration, "mDatabaseFormatVersion", 8);
		set(configuration, "mConstantRandomPad", new byte[] { 0, -1, 127, -128 });
		mDB.storeCollection(strings, 1);
		mDB.storeCollection(ints, 1);
		mDB.store(configuration);

		commitAndReopen();
		final Configuration read = single(Configuration.class);
		assertEquals(8, get(read, "mDatabaseFormatVersion"));
		assertArrayEquals(new byte[] { 0, -1, 127, -128 },
			(byte[])get(read, "mConstantRandomPad"));
		assertEquals(strings, getCollection(read, "mStringParams"));
		assertEquals(ints, getCollection(read, "mIntParams"));
	}


	/* refresh() */

	/** @return A stored and committed identity with the given nickname, whose only property is
	 *      "key" with the given value. */
	private Identity storeIdentityWithProperty(String nickname, String value) {
		final Identity result = identity(nickname);
		result.mProperties.putAll(map("key", value));
		storeWithCollections(result);
		commit();
		return result;
	}

	@Test public void testRefreshUndoesChangesWhichWereNotStored() {
		final Identity identity = storeIdentityWithProperty("a", "1");
		final List<?> contexts = new ArrayList<Object>(identity.mContexts);
		set(identity, "mNickname", "b");
		identity.mContexts.add("added");
		identity.mProperties.put("key", "2");
		mDB.refresh(identity);

		assertEquals("a", get(identity, "mNickname"));
		assertEquals(contexts, getCollection(identity, "mContexts"));
		assertEquals(map("key", "1"), getCollection(identity, "mProperties"));
		assertSame(identity, byNickname("a"));
	}

	/** Other threads do not see the difference: The object already had these values. */
	@Test public void testRefreshReadsUncommittedChanges() {
		final Identity identity = storeIdentities("a")[0];
		set(identity, "mNickname", "b");
		mDB.store(identity);
		set(identity, "mNickname", "c");
		mDB.refresh(identity);
		assertEquals("b", get(identity, "mNickname"));
	}

	/** As {@link XMLTransformer} if the import of a trust list fails: The identity must not keep the
	 *  values of the import, because it can be stored again later. */
	@Test public void testRefreshAfterRollback() {
		final Identity identity = storeIdentityWithProperty("a", "1");
		final Identity trustee = storeIdentities("b")[0];
		final Trust trust = trust(identity, trustee, 1);
		mDB.store(trust);
		commit();

		set(identity, "mNickname", "c");
		identity.mProperties.put("key", "2");
		storeWithCollections(identity);
		set(trust, "mTruster", trustee);
		set(trust, "mValue", (byte)2);
		mDB.store(trust);
		rollback();
		mDB.refresh(identity);
		mDB.refresh(trust);

		assertEquals("a", get(identity, "mNickname"));
		assertEquals(map("key", "1"), getCollection(identity, "mProperties"));
		assertSame(identity, get(trust, "mTruster"));
		assertEquals((byte)1, get(trust, "mValue"));

		storeWithCollections(identity);
		commitAndReopen();
		assertEquals(map("key", "1"), getCollection(byNickname("a"), "mProperties"));
	}

	@Test public void testRefreshOfMap() {
		final Identity identity = storeIdentityWithProperty("a", "1");
		identity.mProperties.put("key", "2");
		identity.mProperties.put("added", "3");
		mDB.refresh(identity.mProperties);
		assertEquals(map("key", "1"), identity.mProperties);

		// Must also work for an object which was obtained from the database
		commitAndReopen();
		final Identity read = single(Identity.class);
		mDB.refresh(read.mProperties);
		assertEquals(map("key", "1"), read.mProperties);
		read.mProperties.clear();
		mDB.refresh(read.mProperties);
		assertEquals(map("key", "1"), read.mProperties);
	}

	@Test public void testRefreshOfMapAfterRollback() {
		final Identity identity = storeIdentityWithProperty("a", "1");
		identity.mProperties.put("key", "2");
		storeWithCollections(identity);
		rollback();
		mDB.refresh(identity.mProperties);
		assertEquals(map("key", "1"), identity.mProperties);
	}

	/** This is why {@link Identity} and {@link Configuration} call it: See {@link
	 *  #testMapOfReferredObject()}. */
	@Test public void testRefreshOfMapWhichWasActivatedWithItsObject() {
		final Identity truster = storeIdentityWithProperty("a", "1");
		mDB.store(trust(truster, identity("b"), 1));
		commitAndReopen();

		final Trust trust = single(Trust.class);
		mDB.activate(trust, 3);
		final Identity read = initialize((Identity)get(trust, "mTruster"));
		mDB.refresh(read.mProperties);
		assertEquals(map("key", "1"), read.mProperties);
	}

	@Test public void testRefreshOfNullAndNotStoredObjects() {
		mDB.refresh(null);

		final Identity notStored = identity("a");
		notStored.mProperties.put("key", "1");
		mDB.refresh(notStored);
		mDB.refresh(notStored.mProperties);
		assertEquals("a", notStored.getNickname());
		assertEquals(map("key", "1"), notStored.mProperties);

		final Identity deleted = storeIdentities("b")[0];
		mDB.delete(deleted);
		mDB.refresh(deleted);
		assertEquals("b", get(deleted, "mNickname"));
		commit();
		mDB.refresh(deleted);
		assertEquals("b", get(deleted, "mNickname"));
	}


	/* Deletion */

	/**
	 * Before the commit it is undefined whether queries still find the reference: With db4o this
	 * depends on whether the deleted object had been committed. */
	@Test public void testReferenceToDeletedObjectIsNull() {
		final Identity a = identity("a");
		final Identity b = identity("b");
		final StartDownloadCommand ofA = startDownloadCommand(a);
		final StartDownloadCommand ofB = startDownloadCommand(b);
		storeAll(a, b, ofA, ofB);
		commit();

		mDB.delete(a);
		assertTrue(mDB.isStored(ofA));
		commit();
		assertSame("The object in memory is not changed", a, get(ofA, "mIdentity"));
		assertResult(queryReferring(StartDownloadCommand.class, "mIdentity", null), ofA);

		commitAndReopen();
		final Object read = single(queryReferring(StartDownloadCommand.class, "mIdentity", null));
		assertNull(get(read, "mIdentity"));
		assertEquals(a.getID(), get(read, "mIdentityID"));
		final Query q = query(StartDownloadCommand.class);
		q.descend("mIdentity").constrain(null).identity().not();
		assertSame(byNickname("b"), get(single(q), "mIdentity"));
	}

	@Test public void testDeleteDoesNotDeleteReferredObjects() {
		final Identity a = identity("a");
		final Identity b = identity("b");
		final Trust trust = trust(a, b, 1);
		mDB.store(trust);
		mDB.delete(trust);
		assertEquals(0, count(Trust.class));
		assertResult(query(Identity.class), a, b);
	}

	@Test public void testDeletedObjectCanBeStoredAgain() {
		final Trust trust = trust(identity("a"), identity("b"), 1);
		mDB.store(trust);
		commit();

		mDB.delete(trust);
		assertEquals(0, count(Trust.class));
		mDB.store(trust);
		assertTrue(mDB.isStored(trust));
		set(trust, "mValue", (byte)2);
		mDB.store(trust);
		assertResult(query(Trust.class), trust);
		commit();

		mDB.delete(trust);
		commit();
		mDB.store(trust);
		assertResult(query(Trust.class), trust);

		commitAndReopen();
		assertEquals((byte)2, get(single(Trust.class), "mValue"));
	}


	/* Transactions */

	@Test public void testQueriesReturnUncommittedChanges() {
		final Identity[] identities = storeIdentities("a", "b");
		final Identity stored = identity("c");
		mDB.store(stored);
		set(identities[0], "mNickname", "d");
		mDB.store(identities[0]);
		mDB.delete(identities[1]);

		assertResult(query(Identity.class), identities[0], stored);
		assertResult(query(Identity.class, "mNickname", "d"), identities[0]);
		assertResult(query(Identity.class, "mNickname", "a"));
		assertResult(query(Identity.class, "mNickname", "b"));
		assertSortedResult(sortedByNickname(), stored, identities[0]);
	}

	/** The object can be stored again, as a new one. */
	@Test public void testRollbackOfNewObject() {
		final Trust trust = trust(identity("a"), identity("b"), 1);
		mDB.store(trust);
		rollback();
		assertFalse(mDB.isStored(trust));
		assertFalse(mDB.isStored(trust.getTruster()));
		assertEquals(0, mDB.getID(trust));
		assertEquals(0, count(Trust.class));
		assertEquals(0, count(Identity.class));
		assertEquals("a", trust.getTruster().getNickname());

		mDB.store(trust);
		commitAndReopen();
		assertSame(byNickname("a"), get(single(Trust.class), "mTruster"));
	}

	/** The object in memory is still the same. It is undefined which values it has, so its fields
	 *  are set again before it is stored again. */
	@Test public void testRollbackOfUpdate() {
		final Identity identity = storeIdentities("a")[0];
		final long id = mDB.getID(identity);
		set(identity, "mNickname", "b");
		mDB.store(identity);
		rollback();

		assertTrue(mDB.isStored(identity));
		assertEquals(id, mDB.getID(identity));
		assertResult(query(Identity.class, "mNickname", "a"), identity);
		assertResult(query(Identity.class, "mNickname", "b"));
		assertTrue(asList("a", "b").contains(identity.getNickname()));

		mDB.activate(identity, 1);
		set(identity, "mNickname", "b");
		mDB.store(identity);
		assertResult(query(Identity.class, "mNickname", "b"), identity);
		commitAndReopen();
		assertEquals("b", get(single(Identity.class), "mNickname"));
	}

	/** Without calling {@link Database#purge()}: The code which tries a transaction again gets the
	 *  objects with the values before it. */
	@Test public void testRollbackOfUpdateOfObjectWhichIsNotReferenced() {
		storeIdentities("a");
		renameWithoutCommit("a", "b");
		rollback();
		assertEquals("a", get(single(Identity.class), "mNickname"));
	}

	/** Other threads may have changed an object, but not stored it yet, when a transaction is
	 *  rolled back. */
	@Test public void testRollbackKeepsChangesWhichWereNotStored() {
		final Identity[] identities = storeIdentities("a", "b");
		set(identities[0], "mNickname", "c");
		mDB.delete(identities[1]);
		rollback();
		assertEquals("c", get(identities[0], "mNickname"));
		assertSame(identities[0], byNickname("a"));
	}

	/** WebOfTrust changes objects before it stores them. If something else fails between that, nobody
	 *  may get the changed values from the database afterwards. */
	@Test public void testChangesWhichWereNotStoredAreGoneAfterRollback() {
		mDB.store(trust(identity("a"), identity("b"), 1));
		commit();
		changeWithoutStoring();
		rollback();

		final Trust trust = getOnly(Trust.class);
		assertEquals((byte)1, get(trust, "mValue"));
		final Identity truster = (Identity)get(trust, "mTruster");
		mDB.activate(truster, 1);
		assertEquals("a", get(truster, "mNickname"));
	}

	/** This is a function so nothing refers to the objects anymore when it returns. */
	private void changeWithoutStoring() {
		final Trust trust = getOnly(Trust.class);
		set(trust, "mValue", (byte)2);
		final Identity truster = (Identity)get(trust, "mTruster");
		mDB.activate(truster, 1);
		set(truster, "mNickname", "c");
	}

	private <Type> Type getOnly(Class<Type> type) {
		final ObjectSet<Type> result = query(type).execute();
		assertEquals(1, result.size());
		return result.next();
	}

	/** IntroductionServer.onSuccess() does this: If the import of the identity which solved a puzzle
	 *  fails, it marks the puzzle as solved after the rollback. Before that is stored,
	 *  IntroductionPuzzleStore.storeAndCommit() executes a query which returns the puzzle. */
	@Test public void testQueryKeepsChangesOfObjectWhichWasInUseDuringRollback() {
		final Identity[] identities = storeIdentities("a", "b");
		mDB.delete(identities[1]);
		set(identities[0], "mNickname", "c");
		rollback();
		set(identities[0], "mLatestEditionHint", 7L);

		assertSame(identities[0], byNickname("a"));
		assertEquals("c", get(identities[0], "mNickname"));
		assertEquals(7L, get(identities[0], "mLatestEditionHint"));
		mDB.store(identities[0]);
		commitAndReopen();
		assertEquals(7L, get(byNickname("c"), "mLatestEditionHint"));
	}

	/** Threads can use an object for longer than a transaction, for example the client of a
	 *  subscription. If they change it after a rollback, nothing may undo that before they store it,
	 *  no matter whether the object was part of the transaction. */
	@Test public void testChangesAfterRollbackOfObjectsInUse() {
		final Trust trust = trust(identity("a"), identity("b"), 1);
		mDB.store(trust);
		commit();
		final Identity truster = trust.getTruster();
		final Identity trustee = trust.getTrustee();
		set(truster, "mNickname", "rolled back");
		getContexts(truster).add("rolled back");
		mDB.store(truster);
		set(trust, "mValue", (byte)2);
		mDB.store(trust);
		rollback();

		// The setters of WoT do not always activate the object first, but its getters and
		// storeWithoutCommit() do.
		for(Identity identity : asList(truster, trustee)) {
			set(identity, "mNickname", "new");
			getContexts(identity).clear();
			getContexts(identity).add("new");
			mDB.activate(identity, 1);
			mDB.activate(get(identity, "mContexts"), 2);
		}
		assertSame(trust, getOnly(Trust.class));
		mDB.activate(trust, 5);
		assertEquals(2, query(Identity.class).execute().toList().size());
		for(Identity identity : asList(truster, trustee)) {
			assertEquals("new", get(identity, "mNickname"));
			assertEquals(asList("new"), getContexts(identity));
			mDB.storeCollection(get(identity, "mContexts"), 1);
			mDB.store(identity);
		}

		commitAndReopen();
		int count = 0;
		for(Identity identity : query(Identity.class).<Identity>execute()) {
			assertEquals("new", get(identity, "mNickname"));
			mDB.activate(get(identity, "mContexts"), 2);
			assertEquals(asList("new"), getContexts(identity));
			++count;
		}
		assertEquals(2, count);
		assertEquals((byte)1, get(getOnly(Trust.class), "mValue"));
	}

	@SuppressWarnings("unchecked")
	private static List<String> getContexts(Identity identity) {
		return (List<String>)get(identity, "mContexts");
	}

	@Test public void testRollbackOfDelete() {
		final Trust trust = trust(identity("a"), identity("b"), 1);
		mDB.store(trust);
		commit();
		final Identity truster = trust.getTruster();
		final long id = mDB.getID(truster);

		mDB.delete(truster);
		rollback();
		assertTrue(mDB.isStored(truster));
		assertEquals(id, mDB.getID(truster));
		assertSame(truster, byNickname("a"));
		assertResult(queryReferring(Trust.class, "mTruster", truster), trust);
	}

	/** An object which was read while the deletion was not committed must not lose its reference to
	 *  the deleted object. */
	@Test public void testRollbackOfDeleteKeepsReferences() {
		mDB.store(trust(identity("a"), identity("b"), 1));
		commitAndReopen();

		final Identity truster = byNickname("a");
		mDB.delete(truster);
		final Trust trust = single(Trust.class);
		mDB.activate(trust, 1);
		rollback();
		assertSame(truster, get(trust, "mTruster"));

		mDB.store(trust);
		commitAndReopen();
		assertNotNull(get(single(Trust.class), "mTruster"));
	}

	/** This must keep the old object, not store a second one. */
	@Test public void testRollbackOfDeletedAndStoredAgain() {
		final Trust trust = trust(identity("a"), identity("b"), 1);
		mDB.store(trust);
		commit();
		final long id = mDB.getID(trust);

		mDB.delete(trust);
		assertEquals(0, count(Trust.class));
		set(trust, "mValue", (byte)2);
		mDB.store(trust);
		rollback();
		assertTrue(mDB.isStored(trust));
		assertEquals(id, mDB.getID(trust));
		assertResult(query(Trust.class, "mValue", 1), trust);

		mDB.activate(trust, 1);
		set(trust, "mValue", (byte)2);
		mDB.store(trust);
		assertResult(query(Trust.class), trust);
		commitAndReopen();
		assertEquals((byte)2, get(single(Trust.class), "mValue"));
	}

	@Test public void testRollbackOfCollections() {
		final Identity identity = identity("a");
		identity.mProperties.putAll(map("a", "1"));
		storeWithCollections(identity);
		commitAndReopen();
		changePropertiesWithoutCommit();
		rollback();
		assertEquals(map("a", "1"), getCollection(single(Identity.class), "mProperties"));
	}

	/** A function of its own so no local variable of the test refers to the identity. */
	private void changePropertiesWithoutCommit() {
		final Identity identity = single(Identity.class);
		getCollection(identity, "mContexts");
		getCollection(identity, "mProperties");
		identity.mProperties.put("b", "2");
		storeWithCollections(identity);
	}

	@Test public void testRollbackOnlyUndoesTheChangesSinceTheLastCommit() {
		final Identity[] identities = storeIdentities("a", "b");
		set(identities[0], "mNickname", "c");
		mDB.store(identities[0]);
		mDB.delete(identities[1]);
		commit();
		rollback();
		assertResult(query(Identity.class), identities[0]);

		mDB.store(identity("d"));
		rollback();
		assertResult(query(Identity.class), identities[0]);
		reopen();
		assertEquals("c", get(single(Identity.class), "mNickname"));
	}

	@Test public void testCloseDoesNotCommit() {
		final Identity[] identities = storeIdentities("a", "b");
		mDB.store(identity("c"));
		mDB.delete(identities[0]);
		set(identities[1], "mNickname", "d");
		mDB.store(identities[1]);
		reopen();
		assertEquals(2, count(Identity.class));
		assertNotNull(byNickname("a"));
		assertNotNull(byNickname("b"));
	}

	@Test public void testClosedDatabase() {
		assertFalse(mDB.isClosed());
		mDB.close();
		assertTrue(mDB.isClosed());
		mDB.close(); // Does nothing
		assertTrue(mDB.isClosed());

		try {
			query(Identity.class).execute();
			fail();
		} catch(RuntimeException e) {
			assertTrue(mDB.isDatabaseFailure(e));
		}
	}

	/** The bugs of WoT itself, and the exceptions which it throws on purpose, are no failures of the
	 *  database: The download of an identity continues after them. */
	@Test public void testOtherExceptionsAreNoDatabaseFailures() {
		assertFalse(mDB.isDatabaseFailure(new RuntimeException()));
		assertFalse(mDB.isDatabaseFailure(new NullPointerException()));
		assertFalse(mDB.isDatabaseFailure(new AssertionError()));
	}


	/* Reading fields without creating the objects */

	private List<List<Object>> readFields(Class<? extends Persistent> type, String... fields) {
		final List<List<Object>> result = new ArrayList<List<Object>>();
		mDB.readFields(type, values -> result.add(asList(values)), fields);
		return result;
	}

	@Test public void testReadFields() {
		assertEquals(0, readFields(Trust.class, "mValue").size());

		final OwnIdentity a = ownIdentity("a");
		final Identity b = identity(null);
		final Trust trust = trust(a, b, -5);
		final Trust reverse = trust(b, a, 100);
		final Score score = score(a, b, 123456);
		storeAll(a, b, trust, reverse, score);

		for(int i = 0; i < 2; ++i) { // Also without a commit
			assertEquals(asList(
					asList(a.getID(), "a", a.doesPublishTrustList()),
					asList(b.getID(), null, b.doesPublishTrustList())),
				readFields(Identity.class, "mID", "mNickname", "mDoesPublishTrustList"));
			assertEquals(asList(
					asList((byte)-5, trust.getID()), asList((byte)100, reverse.getID())),
				readFields(Trust.class, "mValue", "mID"));
			assertEquals(asList(asList(123456, 40)),
				readFields(Score.class, "mValue", "mCapacity"));
			commit();
		}

		set(trust, "mValue", (byte)7);
		assertEquals((byte)-5, readFields(Trust.class, "mValue").get(0).get(0)); // Not stored
		mDB.store(trust);
		mDB.delete(reverse);
		assertEquals(asList(asList((byte)7)), readFields(Trust.class, "mValue"));
		rollback();
		assertEquals(2, readFields(Trust.class, "mValue").size());
		assertEquals((byte)-5, readFields(Trust.class, "mValue").get(0).get(0));
	}

	/** The database may read them in several parts. */
	@Test public void testReadFieldsOfManyObjects() {
		final int count = 20 * 1000;
		for(int i = 0; i <= count; ++i)
			mDB.store(client());
		mDB.delete(query(Client.class).execute().get(count / 4));
		commit();
		final List<Object> expected = new ArrayList<Object>();
		for(Object client : query(Client.class).execute())
			expected.add(asList(get(client, "mFCP_ID")));
		assertEquals(count, expected.size());
		assertEquals(expected, readFields(Client.class, "mFCP_ID"));
	}

	@Test public void testReadFieldsWithWrongField() {
		for(String field : asList("mDoesNotExist", "mTruster")) {
			try {
				readFields(Trust.class, field);
				fail();
			} catch(IllegalArgumentException e) { }
		}
	}


	/* DatabaseListener */

	@Test public void testListener() {
		final List<Object> stored = new ArrayList<Object>();
		final List<Object> deleted = new ArrayList<Object>();
		final int[] commits = { 0 };
		final int[] rollbacks = { 0 };
		mDB.addListener(new DatabaseListener() {
			@Override public void beforeStore(Object object) {
				stored.add(object);
			}

			@Override public void beforeDelete(Object object) {
				assertTrue(mDB.isStored(object));
				deleted.add(object);
			}

			@Override public void afterCommit() {
				++commits[0];
			}

			@Override public void afterRollback() {
				// The listener can read the restored content.
				assertEquals(1, count(Identity.class));
				++rollbacks[0];
			}
		});

		mDB.delete(identity("not stored"));
		assertEquals(0, deleted.size());

		final Identity identity = identity("a");
		mDB.store(identity);
		assertEquals(asList(identity), stored);
		assertEquals(0, commits[0]);
		mDB.store(identity);
		assertEquals(asList(identity, identity), stored);
		commit();
		assertEquals(1, commits[0]);
		mDB.delete(identity);
		assertEquals(asList(identity), deleted);
		mDB.delete(identity); // Does nothing
		assertEquals(1, deleted.size());
		assertEquals(0, rollbacks[0]);
		rollback();
		assertEquals(1, rollbacks[0]);
		assertEquals(2, stored.size());
		assertEquals(1, commits[0]);
	}

	/** Tests use this to make a transaction fail. */
	@Test public void testListenerWhichThrows() {
		final Identity[] identities = storeIdentities("a");
		final Identity notStored = identity("b");
		final IllegalStateException exception = new IllegalStateException();
		mDB.addListener(new DatabaseListener() {
			@Override public void beforeStore(Object object) {
				throw exception;
			}
		});

		set(identities[0], "mNickname", "c");
		for(Identity identity : asList(identities[0], notStored)) {
			try {
				mDB.store(identity);
				fail();
			} catch(IllegalStateException e) {
				assertSame(exception, e);
			}
		}
		assertFalse(mDB.isStored(notStored));
		assertResult(query(Identity.class, "mNickname", "a"), identities[0]);
		assertEquals(1, count(Identity.class));
	}


	/* Threads */

	private static <T> T callInOtherThread(Callable<T> function) throws Exception {
		final FutureTask<T> task = new FutureTask<T>(function);
		new Thread(task).start();
		return task.get();
	}

	/** There is only one transaction, and one object in memory for each stored object, for all
	 *  threads. */
	@Test public void testThreadsShareTheTransaction() throws Exception {
		final Identity identity = storeIdentities("a")[0];
		set(identity, "mNickname", "b");
		mDB.store(identity);

		callInOtherThread(() -> {
			assertResult(query(Identity.class, "mNickname", "b"), identity);
			assertTrue(mDB.isStored(identity));
			mDB.store(identity("c"));
			return null;
		});
		assertEquals(2, count(Identity.class));

		callInOtherThread(() -> {
			rollback();
			return null;
		});
		assertResult(query(Identity.class, "mNickname", "a"), identity);
		assertEquals(1, count(Identity.class));
	}

	/** Most code only holds the lock of the objects which it reads, not the one of the database. */
	@Test public void testReadingWhileAnotherThreadStores() throws Exception {
		final int transactions = 30;
		storeIdentities("a");
		final boolean[] finished = { false };
		final List<FutureTask<Void>> readers = new ArrayList<FutureTask<Void>>();
		for(int i = 0; i < 2; ++i) {
			final FutureTask<Void> reader = new FutureTask<Void>(() -> {
				boolean last;
				do {
					synchronized(finished) {
						last = finished[0];
					}
					int read = 0;
					for(Trust trust : query(Trust.class).<Trust>execute()) {
						mDB.activate(trust, 1);
						final Object truster = get(trust, "mTruster");
						mDB.activate(truster, 1);
						assertNotNull(get(truster, "mNickname"));
						++read;
					}
					assertTrue(count(Trust.class) >= read);
					assertEquals("a", get(byNickname("a"), "mNickname"));
				} while(!last);
				return null;
			});
			readers.add(reader);
			new Thread(reader).start();
		}

		try {
			for(int i = 0; i < transactions; ++i) {
				synchronized(Persistent.transactionLock(null)) {
					mDB.store(trust(identity("b" + i), identity("c" + i), 1));
					mDB.commit();
				}
			}
		} finally {
			synchronized(finished) {
				finished[0] = true;
			}
		}
		for(FutureTask<Void> reader : readers)
			reader.get();
		assertEquals(transactions, count(Trust.class));
		assertEquals(2 * transactions + 1, count(Identity.class));
	}


	/* Queues of commands */

	/** The commands of {@link IdentityFetcher} have no fields of their own, only their class
	 *  differs. */
	@Test public void testClassesWithoutOwnFields() {
		final IdentityFetcherCommand start = initialize(new StartFetchCommand("a"));
		final IdentityFetcherCommand abort = initialize(new AbortFetchCommand(identity("b")));
		storeAll(start, abort);

		commitAndReopen();
		assertEquals(2, count(IdentityFetcherCommand.class));
		assertEquals("a", get(single(StartFetchCommand.class), "mIdentityID"));
		assertSame(single(StartFetchCommand.class),
			single(query(IdentityFetcherCommand.class, "mIdentityID", "a")));
		assertResult(query(AbortFetchCommand.class, "mIdentityID", "a"));
	}

}
