/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import plugins.WebOfTrust.Identity.FetchState;
import plugins.WebOfTrust.SubscriptionManager.Client;
import plugins.WebOfTrust.SubscriptionManager.Notification;
import plugins.WebOfTrust.SubscriptionManager.TrustChangedNotification;
import plugins.WebOfTrust.SubscriptionManager.TrustsSubscription;
import plugins.WebOfTrust.database.Database;
import plugins.WebOfTrust.database.ObjectSet;
import plugins.WebOfTrust.database.Query;
import sun.reflect.ReflectionFactory;

/**
 * The content which a database must have after a given number of transactions. It only depends on
 * that number and on the size, so after a crash it can be computed again and compared with the
 * database: This notices each lost, additional or partly written transaction.
 *
 * Transaction 0 fills the database. Each other one is like the import of a trust list: It stores,
 * changes and deletes some hundred {@link Trust}s and {@link Score}s, stores a {@link Notification}
 * for each of them, and deletes the ones of an earlier transaction.
 */
final class CrashModel {

	/** The notifications of so many transactions are kept. */
	private static final int NOTIFIED_TRANSACTIONS = 3;

	private static final long DAY = 24 * 60 * 60 * 1000;

	final int mIdentityCount;

	private final int mInitialTrustCount;

	private final int mChangesPerTransaction;

	/** True if queries must return the objects in the order in which they were created. */
	private final boolean mIsSorted;

	/** The number of the last transaction which is contained, -1 if the database is empty. */
	private int mTransaction = -1;

	/** Key = number of the {@link Identity}. Value = the transaction which stored it the last time. */
	private final int[] mIdentities;

	/** Key = {@link #getKey(int, int)}. */
	private final Map<Long, Version> mTrusts = new HashMap<Long, Version>();

	/** Key = {@link #getKey(int, int)}, the truster is always the own identity 0. */
	private final Map<Long, Version> mScores = new HashMap<Long, Version>();

	/** Key = number of the transaction. Value = the {@link Trust}s which it changed. */
	private final Map<Integer, List<Change>> mNotifications = new HashMap<Integer, List<Change>>();


	/** The transactions which stored an object for the first and for the last time. */
	private static final class Version {
		final int mCreated;
		final int mChanged;

		Version(int created, int changed) {
			mCreated = created;
			mChanged = changed;
		}
	}

	private static final class Change {
		final long mKey;
		final boolean mIsDeletion;

		Change(long key, boolean isDeletion) {
			mKey = key;
			mIsDeletion = isDeletion;
		}
	}

	/** @param size "IDENTITIES,TRUSTS,CHANGES", the latter is the number of {@link Trust}s which each
	 *      transaction changes.
	 * @param isSorted False for a db4o database and for a copy of it: They have the order of the IDs of db4o,
	 *      which is a different one. */
	CrashModel(String size, boolean isSorted) {
		mIsSorted = isSorted;
		final String[] numbers = size.split(",");
		mIdentityCount = Integer.parseInt(numbers[0]);
		mInitialTrustCount = Integer.parseInt(numbers[1]);
		mChangesPerTransaction = Integer.parseInt(numbers[2]);
		mIdentities = new int[mIdentityCount];
	}

	int getTransaction() {
		return mTransaction;
	}

	private static long getKey(int truster, int trustee) {
		return ((long)truster << 32) | trustee;
	}

	private static int getTruster(long key) {
		return (int)(key >> 32);
	}

	private static int getTrustee(long key) {
		return (int)key;
	}

	/** Has the length of real ones. */
	private static String getIdentityID(int number) {
		return String.format("CrashTestIdentityWithTheUsualLengthOf43c%06d", number).substring(3);
	}

	private static String getID(long key) {
		return getIdentityID(getTruster(key)) + "@" + getIdentityID(getTrustee(key));
	}

	private static int getNumber(String identityID) {
		return Integer.parseInt(identityID.substring(identityID.length() - 6));
	}

	/** @return What the transaction changes. Does not depend on what is stored already. */
	private List<Change> getChanges(int transaction) {
		final Random random = new Random(transaction * 7919L);
		final List<Change> result = new ArrayList<Change>();
		final Set<Long> keys = new HashSet<Long>();
		final int count = transaction == 0 ? mInitialTrustCount : mChangesPerTransaction;
		final int truster = random.nextInt(mIdentityCount);
		while(result.size() < count) {
			// An import only changes the Trusts of one truster, but that would soon be all possible ones.
			final long key = getKey(transaction == 0 || random.nextInt(4) == 0 ? random.nextInt(mIdentityCount)
				: truster, random.nextInt(mIdentityCount));
			if(keys.add(key))
				result.add(new Change(key, transaction != 0 && random.nextInt(3) == 0));
		}
		return result;
	}

	private void addToModel(List<Change> changes) {
		final int transaction = ++mTransaction;
		mIdentities[0] = transaction;
		for(Change change : changes) {
			update(mTrusts, change.mKey, change.mIsDeletion, transaction);
			update(mScores, getKey(0, getTrustee(change.mKey)), change.mIsDeletion, transaction);
			mIdentities[getTruster(change.mKey)] = transaction;
		}
		if(transaction > 0)
			mNotifications.put(transaction, changes);
		mNotifications.remove(transaction - NOTIFIED_TRANSACTIONS);
	}

	private static void update(Map<Long, Version> versions, long key, boolean isDeletion, int transaction) {
		if(isDeletion)
			versions.remove(key);
		else {
			final Version old = versions.get(key);
			versions.put(key, new Version(old != null ? old.mCreated : transaction, transaction));
		}
	}

	/** Executes the next transaction, without the commit. Must be followed by {@link #addNextTransaction()}
	 *  if the commit was successful. */
	void store(Database database) {
		store(database, mTransaction + 1, getChanges(mTransaction + 1));
	}

	/** Executes another transaction, which must be rolled back by the caller. */
	void storeUnwanted(Database database) {
		store(database, mTransaction + 1, getChanges(mTransaction + 1000000));
	}

	void addNextTransaction() {
		addToModel(getChanges(mTransaction + 1));
	}

	private void store(Database database, int transaction, List<Change> changes) {
		final Identity[] identities = new Identity[mIdentityCount];
		TrustsSubscription subscription = null;
		if(transaction == 0) {
			for(int i = 0; i < mIdentityCount; ++i) {
				identities[i] = i == 0 ? create(OwnIdentity.class) : create(Identity.class);
				set(identities[i], "mID", getIdentityID(i));
				setIdentityFields(identities[i], 0);
				database.store(identities[i]);
			}
			final Client client = create(Client.class);
			set(client, "mFCP_ID", "CrashTest");
			subscription = create(TrustsSubscription.class);
			set(subscription, "mClient", client);
			database.store(subscription);
		} else {
			// Like WebOfTrust, only gets what it needs.
			identities[0] = getOne(database, Identity.class, "mID", getIdentityID(0));
			setIdentityFields(identities[0], transaction);
			database.store(identities[0]);
			subscription = getAll(database, TrustsSubscription.class).iterator().next();
		}

		final Set<Integer> storedTrusters = new HashSet<Integer>();
		final Set<Integer> scoredTrustees = new HashSet<Integer>();
		for(int i = 0; i < changes.size(); ++i) {
			final Change change = changes.get(i);
			final int truster = getTruster(change.mKey);
			final int trustee = getTrustee(change.mKey);
			for(int number : new int[] { truster, trustee }) {
				if(identities[number] == null)
					identities[number] = getOne(database, Identity.class, "mID", getIdentityID(number));
			}

			if(transaction > 0 && storedTrusters.add(truster)) {
				setIdentityFields(identities[truster], transaction);
				database.store(identities[truster]);
			}
			storeTrust(database, change, transaction, identities[truster], identities[trustee]);
			// The last change of a trustee decides, like in addToModel()
			storeScore(database, new Change(getKey(0, trustee), change.mIsDeletion), transaction,
				identities[0], identities[trustee], scoredTrustees.add(trustee) && transaction == 0);
			if(transaction > 0) {
				final Notification notification = create(TrustChangedNotification.class);
				set(notification, "mSubscription", subscription);
				set(notification, "mClient", get(subscription, "mClient"));
				set(notification, "mIndex", getNotificationIndex(transaction, i));
				set(notification, "mOldObject", change.mIsDeletion ? getBytes(transaction, i) : null);
				set(notification, "mNewObject", change.mIsDeletion ? null : getBytes(transaction, i));
				database.store(notification);
			}
		}

		for(Notification notification : getAll(database, Notification.class)) {
			if((Long)get(notification, "mIndex") < getNotificationIndex(transaction - NOTIFIED_TRANSACTIONS + 1, 0))
				database.delete(notification);
		}
	}

	private static void storeTrust(Database database, Change change, int transaction, Identity truster, Identity trustee) {
		Trust trust = transaction == 0 ? null : CrashModel.<Trust>getOne(database, Trust.class, "mID", getID(change.mKey));
		if(change.mIsDeletion) {
			if(trust != null)
				database.delete(trust);
			return;
		}
		if(trust == null) {
			trust = create(Trust.class);
			set(trust, "mTruster", truster);
			set(trust, "mTrustee", trustee);
			set(trust, "mID", getID(change.mKey));
		}
		set(trust, "mValue", getTrustValue(change.mKey, transaction));
		set(trust, "mComment", getComment(change.mKey, transaction));
		set(trust, "mLastChangedDate", getDate(transaction));
		set(trust, "mTrusterTrustListEdition", (long)transaction);
		database.store(trust);
	}

	private static void storeScore(Database database, Change change, int transaction, Identity truster, Identity trustee, boolean isNew) {
		Score score = isNew ? null : CrashModel.<Score>getOne(database, Score.class, "mID", getID(change.mKey));
		if(change.mIsDeletion) {
			if(score != null)
				database.delete(score);
			return;
		}
		if(score == null) {
			score = create(Score.class);
			set(score, "mTruster", truster);
			set(score, "mTrustee", trustee);
			set(score, "mID", getID(change.mKey));
		}
		set(score, "mValue", getHash(change.mKey, transaction));
		set(score, "mRank", transaction % 7);
		set(score, "mCapacity", transaction % 101);
		set(score, "mLastChangedDate", getDate(transaction));
		database.store(score);
	}

	private static void setIdentityFields(Identity identity, int transaction) {
		final int number = getNumber((String)get(identity, "mID"));
		set(identity, "mLatestEditionHint", (long)transaction);
		set(identity, "mNickname", getNickname(number, transaction));
		set(identity, "mLastChangedDate", getDate(transaction));
		set(identity, "mCurrentEditionFetchState", getFetchState(transaction));
		set(identity, "mContexts", getContexts(transaction));
		set(identity, "mProperties", getProperties(transaction));
	}

	private static int getHash(long key, int transaction) {
		return Long.hashCode((key * 31 + transaction) * 0x9E3779B97F4A7C15L);
	}

	private static byte getTrustValue(long key, int transaction) {
		return (byte)(Math.floorMod(getHash(key, transaction), 201) - 100);
	}

	/** Most real ones are short, some are long. */
	private static String getComment(long key, int transaction) {
		final int length = Math.floorMod(getHash(key, transaction), 10) == 0 ? 200 : 15;
		final char[] result = new char[length];
		Arrays.fill(result, (char)('a' + Math.floorMod(getHash(key, transaction), 26)));
		return transaction + " " + new String(result);
	}

	private static Date getDate(int transaction) {
		return new Date(20000 * DAY + transaction * DAY);
	}

	private static String getNickname(int number, int transaction) {
		return number % 50 == 1 ? null : "Nickname" + number + "-" + transaction;
	}

	private static FetchState getFetchState(int transaction) {
		return FetchState.values()[transaction % FetchState.values().length];
	}

	private static ArrayList<String> getContexts(int transaction) {
		return new ArrayList<String>(Arrays.asList("Context" + transaction, "Introduction"));
	}

	private static HashMap<String, String> getProperties(int transaction) {
		final HashMap<String, String> result = new HashMap<String, String>();
		result.put("Property" + transaction, "Value");
		return result;
	}

	private static long getNotificationIndex(int transaction, int number) {
		return transaction * 1000000L + number;
	}

	private static byte[] getBytes(int transaction, int number) {
		final byte[] result = new byte[300 + number % 400];
		new Random(getNotificationIndex(transaction, number)).nextBytes(result);
		return result;
	}

	/**
	 * Sets this to the transaction up to which the database is, and compares everything.
	 *
	 * @return {@link #getTransaction()}
	 * @throws IllegalStateException If the database contains anything else than the result of complete transactions.
	 */
	int read(Database database) {
		final ObjectSet<Identity> identities = getAll(database, Identity.class);
		int transaction = -1;
		for(Identity identity : identities) {
			if(getNumber((String)get(identity, "mID")) == 0)
				transaction = ((Long)get(identity, "mLatestEditionHint")).intValue();
		}
		if(transaction < mTransaction)
			throw new IllegalStateException("The database went back from transaction " + mTransaction + " to " + transaction);
		while(mTransaction < transaction)
			addNextTransaction();
		compare(database, identities);
		return mTransaction;
	}

	/** @param identities The result of a query for all. */
	private void compare(Database database, ObjectSet<Identity> identities) {
		if(mTransaction == -1) {
			checkEqual("Number of objects", 0, getAll(database, Persistent.class).size());
			return;
		}

		checkEqual("Number of identities", mIdentityCount, identities.size());
		final Identity[] identitiesByNumber = new Identity[mIdentityCount];
		for(int position = 0; position < mIdentityCount; ++position) {
			final Identity identity = identities.get(position);
			final int i = getNumber((String)get(identity, "mID"));
			checkEqual("Identity of the same ID", null, identitiesByNumber[i]);
			identitiesByNumber[i] = identity;
			if(mIsSorted)
				checkEqual("Position of an identity", i, position);
			final int transaction = mIdentities[i];
			checkEqual("ID", getIdentityID(i), get(identity, "mID"));
			checkEqual("Class", i == 0 ? OwnIdentity.class : Identity.class, identity.getClass());
			checkEqual("Edition", (long)transaction, get(identity, "mLatestEditionHint"));
			checkEqual("Nickname", getNickname(i, transaction), get(identity, "mNickname"));
			checkEqual("Date", getDate(transaction), get(identity, "mLastChangedDate"));
			checkEqual("FetchState", getFetchState(transaction), get(identity, "mCurrentEditionFetchState"));
			database.activate(get(identity, "mContexts"), 3); // Only needed by db4o
			database.activate(get(identity, "mProperties"), 3);
			checkEqual("Contexts", getContexts(transaction), get(identity, "mContexts"));
			checkEqual("Properties", getProperties(transaction), get(identity, "mProperties"));
		}

		final int[] trustsOfTruster = new int[mIdentityCount];
		final int[] trustsOfTrustee = new int[mIdentityCount];
		final Set<Long> found = new HashSet<Long>();
		final int[] lastCreated = new int[1];
		for(Trust trust : getAll(database, Trust.class)) {
			final long key = checkObject(database, trust, mTrusts, found, lastCreated);
			final int transaction = mTrusts.get(key).mChanged;
			checkEqual("Trust value", getTrustValue(key, transaction), get(trust, "mValue"));
			checkEqual("Comment", getComment(key, transaction), get(trust, "mComment"));
			checkEqual("Date", getDate(transaction), get(trust, "mLastChangedDate"));
			checkEqual("Edition", (long)transaction, get(trust, "mTrusterTrustListEdition"));
			++trustsOfTruster[getTruster(key)];
			++trustsOfTrustee[getTrustee(key)];
		}
		checkEqual("Number of trusts", mTrusts.size(), found.size());

		found.clear();
		lastCreated[0] = 0;
		for(Score score : getAll(database, Score.class)) {
			final long key = checkObject(database, score, mScores, found, lastCreated);
			final int transaction = mScores.get(key).mChanged;
			checkEqual("Score value", getHash(key, transaction), get(score, "mValue"));
			checkEqual("Rank", transaction % 7, get(score, "mRank"));
			checkEqual("Capacity", transaction % 101, get(score, "mCapacity"));
			checkEqual("Date", getDate(transaction), get(score, "mLastChangedDate"));
		}
		checkEqual("Number of scores", mScores.size(), found.size());

		int notificationCount = 0;
		for(List<Change> changes : mNotifications.values())
			notificationCount += changes.size();
		long lastIndex = -1;
		final ObjectSet<Notification> notifications = getAll(database, Notification.class);
		checkEqual("Number of notifications", notificationCount, notifications.size());
		for(Notification notification : notifications) {
			final long index = (Long)get(notification, "mIndex");
			if(mIsSorted && index <= lastIndex)
				throw new IllegalStateException("Notification " + index + " follows " + lastIndex);
			lastIndex = index;
			final int transaction = (int)(index / 1000000);
			final int number = (int)(index % 1000000);
			final List<Change> changes = mNotifications.get(transaction);
			if(changes == null || number >= changes.size())
				throw new IllegalStateException("Notification " + index + " must not exist");
			final boolean isDeletion = changes.get(number).mIsDeletion;
			checkBytes(isDeletion ? getBytes(transaction, number) : null, (byte[])get(notification, "mOldObject"));
			checkBytes(isDeletion ? null : getBytes(transaction, number), (byte[])get(notification, "mNewObject"));
		}

		// Uses the indices. Not for all identities of a large database, that would take too long.
		for(int i = 0; i < mIdentityCount; i += 1 + mIdentityCount / 300) {
			checkEqual("Trusts given by " + i, trustsOfTruster[i], count(database, Trust.class, "mTruster", identitiesByNumber[i]));
			checkEqual("Trusts received by " + i, trustsOfTrustee[i], count(database, Trust.class, "mTrustee", identitiesByNumber[i]));
			checkEqual("Scores of " + i, mScores.containsKey(getKey(0, i)) ? 1 : 0, count(database, Score.class, "mTrustee", identitiesByNumber[i]));
			checkEqual("Identities with ID " + i, 1, count(database, Identity.class, "mID", getIdentityID(i)));
		}
	}

	/** Checks what {@link Trust} and {@link Score} have in common.
	 *  @param lastCreated Contains when the previous object of the query was created. The order of the results
	 *      must be the one in which the objects were created.
	 *  @return The key of the object, which is contained in the versions. */
	private long checkObject(Database database, Persistent object, Map<Long, Version> versions, Set<Long> found, int[] lastCreated) {
		final Identity truster = (Identity)get(object, "mTruster");
		final Identity trustee = (Identity)get(object, "mTrustee");
		database.activate(truster, 1);
		database.activate(trustee, 1);
		final long key = getKey(getNumber((String)get(truster, "mID")), getNumber((String)get(trustee, "mID")));
		final String name = object.getClass().getSimpleName() + " " + getTruster(key) + "@" + getTrustee(key);
		final Version version = versions.get(key);
		if(version == null)
			throw new IllegalStateException(name + " must not exist");
		if(!found.add(key))
			throw new IllegalStateException(name + " exists twice");
		checkEqual("ID of " + name, getID(key), get(object, "mID"));
		if(mIsSorted && version.mCreated < lastCreated[0])
			throw new IllegalStateException(name + " is not in the order of the creation");
		lastCreated[0] = version.mCreated;
		return key;
	}

	private static void checkEqual(String name, Object expected, Object actual) {
		if(expected == null ? actual != null : !expected.equals(actual))
			throw new IllegalStateException(name + " is " + actual + " instead of " + expected);
	}

	private static void checkBytes(byte[] expected, byte[] actual) {
		if(!Arrays.equals(expected, actual))
			throw new IllegalStateException("The content of a notification is wrong");
	}

	static <T> ObjectSet<T> getAll(Database database, Class<T> clazz) {
		final Query query = database.query();
		query.constrain(clazz);
		return query.execute();
	}

	private static <T> ObjectSet<T> find(Database database, Class<?> clazz, String field, Object value) {
		final Query query = database.query();
		query.constrain(clazz);
		if(value instanceof Persistent)
			query.descend(field).constrain(value).identity();
		else
			query.descend(field).constrain(value);
		return query.execute();
	}

	private static int count(Database database, Class<?> clazz, String field, Object value) {
		return find(database, clazz, field, value).size();
	}

	private static <T> T getOne(Database database, Class<?> clazz, String field, Object value) {
		final ObjectSet<T> result = find(database, clazz, field, value);
		if(result.size() > 1)
			throw new IllegalStateException(result.size() + " objects have the " + field + " " + value);
		return result.isEmpty() ? null : result.iterator().next();
	}

	/** Not by a constructor: They need a {@link WebOfTrust}. */
	private static <T> T create(Class<T> clazz) {
		try {
			return clazz.cast(ReflectionFactory.getReflectionFactory().newConstructorForSerialization(clazz,
				Object.class.getDeclaredConstructor()).newInstance());
		} catch(ReflectiveOperationException e) {
			throw new RuntimeException(e);
		}
	}

	private static final Map<String, Field> FIELDS = new ConcurrentHashMap<String, Field>();

	private static Field getField(Class<?> clazz, String name) {
		return FIELDS.computeIfAbsent(clazz.getName() + "." + name, key -> {
			for(Class<?> c = clazz; c != null; c = c.getSuperclass()) {
				for(Field field : c.getDeclaredFields()) {
					if(field.getName().equals(name)) {
						field.setAccessible(true);
						return field;
					}
				}
			}
			throw new IllegalArgumentException("No such field: " + key);
		});
	}

	private static void set(Object object, String field, Object value) {
		try {
			getField(object.getClass(), field).set(object, value);
		} catch(IllegalAccessException e) {
			throw new RuntimeException(e);
		}
	}

	private static Object get(Object object, String field) {
		try {
			return getField(object.getClass(), field).get(object);
		} catch(IllegalAccessException e) {
			throw new RuntimeException(e);
		}
	}

}
