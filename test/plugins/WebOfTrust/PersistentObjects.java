/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.Random;
import java.util.UUID;

import freenet.crypt.DummyRandomSource;
import freenet.keys.InsertableClientSSK;
import freenet.support.Base64;
import plugins.WebOfTrust.SubscriptionManager.Client;
import plugins.WebOfTrust.SubscriptionManager.Notification;
import plugins.WebOfTrust.SubscriptionManager.Subscription;
import plugins.WebOfTrust.Trust.TrustID;
import plugins.WebOfTrust.database.Database;
import plugins.WebOfTrust.introduction.IntroductionPuzzle;
import plugins.WebOfTrust.introduction.IntroductionPuzzle.PuzzleType;
import plugins.WebOfTrust.introduction.OwnIntroductionPuzzle;
import plugins.WebOfTrust.network.input.EditionHint;
import plugins.WebOfTrust.network.input.IdentityDownloaderFast.StartDownloadCommand;
import plugins.WebOfTrust.util.CurrentTimeUTC;

/**
 * Creates objects of the {@link PersistentClasses} for tests of a {@link Database}, without a
 * {@link WebOfTrust}: They belong to a {@link MockWebOfTrust}, so their getters work, but do not
 * activate them. Nothing is stored.
 * 
 * Fields without a setter, and the fields of objects which may be inactive, are accessed with
 * {@link #get(Object, String)} and {@link #set(Object, String, Object)}. */
final class PersistentObjects {

	static final MockWebOfTrust WOT = new MockWebOfTrust();

	private final Random mRandom;

	private final DummyRandomSource mKeyRandom;

	/** The same seed results in the same IDs and keys, except for the ones which are an
	 *  {@link UUID}. */
	PersistentObjects(long seed) {
		mRandom = new Random(seed);
		mKeyRandom = new DummyRandomSource(seed);
	}

	/** @param nickname Not validated, so it can be any String, and null. */
	Identity identity(String nickname) {
		final byte[] key = new byte[32];
		mRandom.nextBytes(key);
		final String routingKey = Base64.encode(key);
		mRandom.nextBytes(key);
		try {
			final Identity result = new Identity(WOT, "USK@" + routingKey + "," + Base64.encode(key)
				+ ",AQACAAE/" + WebOfTrustInterface.WOT_NAME + "/0", null, true);
			result.addContext(IntroductionPuzzle.INTRODUCTION_CONTEXT);
			set(result, "mNickname", nickname);
			return result;
		} catch(Exception e) {
			throw new RuntimeException(e);
		}
	}

	/** @param nickname See {@link #identity(String)}. */
	OwnIdentity ownIdentity(String nickname) {
		try {
			final OwnIdentity result = new OwnIdentity(WOT,
				InsertableClientSSK.createRandom(mKeyRandom, "").getInsertURI(), null, true);
			result.addContext(IntroductionPuzzle.INTRODUCTION_CONTEXT);
			set(result, "mNickname", nickname);
			return result;
		} catch(Exception e) {
			throw new RuntimeException(e);
		}
	}

	static Trust trust(Identity truster, Identity trustee, int value) {
		try {
			return new Trust(WOT, truster, trustee, (byte)value, "comment");
		} catch(Exception e) {
			throw new RuntimeException(e);
		}
	}

	static Score score(OwnIdentity truster, Identity trustee, int value) {
		return new Score(WOT, truster, trustee, value, 1, 40);
	}

	/** Its constructor needs a {@link WebOfTrust}, because the priority depends on the
	 *  configuration. */
	static EditionHint editionHint(Identity source, Identity target, long edition,
			String priority) {
		
		final EditionHint result = allocate(EditionHint.class);
		set(result, "mSourceIdentity", source);
		set(result, "mTargetIdentity", target);
		set(result, "mID", new TrustID(source, target).toString());
		set(result, "mDate", new Date(0));
		set(result, "mSourceCapacity", (byte)40);
		set(result, "mSourceScore", (byte)1);
		set(result, "mEdition", edition);
		set(result, "mPriority", priority);
		return result;
	}

	/** Its constructor needs a {@link WebOfTrust}, but does not use it. */
	static StartDownloadCommand startDownloadCommand(Identity identity) {
		final StartDownloadCommand result = allocate(StartDownloadCommand.class);
		set(result, "mIdentityID", identity.getID());
		set(result, "mIdentity", identity);
		return result;
	}

	static IntroductionPuzzle puzzle(Identity inserter, Date validUntil, int index) {
		final Date now = CurrentTimeUTC.get();
		final IntroductionPuzzle result = new IntroductionPuzzle(WOT, inserter,
			UUID.randomUUID() + "@" + inserter.getID(), PuzzleType.Captcha, "image/jpeg",
			new byte[] { 1, 2, 3 }, now, new Date(now.getTime() + 1000 * 1000), index);
		set(result, "mValidUntilDate", validUntil);
		return result;
	}

	static OwnIntroductionPuzzle ownPuzzle(OwnIdentity inserter, int index) {
		return new OwnIntroductionPuzzle(WOT, inserter, PuzzleType.Captcha, "image/jpeg",
			new byte[] { 1, 2, 3 }, "solution", CurrentTimeUTC.get(), index);
	}

	static Client client() {
		return initialize(new Client(UUID.randomUUID()));
	}

	/** @param type The class of a {@link Subscription} which is not abstract. */
	static <T extends Subscription<?>> T subscription(Class<T> type, Client client) {
		final T result = allocate(type);
		set(result, "mClient", client);
		set(result, "mID", UUID.randomUUID().toString());
		return result;
	}

	/** @param type The class of a {@link Notification} which is not abstract. */
	static <T extends Notification> T notification(Class<T> type, Subscription<?> subscription,
			long index) {
		
		final T result = allocate(type);
		set(result, "mClient", get(subscription, "mClient"));
		set(result, "mSubscription", subscription);
		set(result, "mIndex", index);
		return result;
	}

	/** A Configuration which only contains what is needed for storing it. */
	static Configuration configuration() {
		final Configuration result = allocate(Configuration.class);
		set(result, "mStringParams", new HashMap<String, String>());
		set(result, "mIntParams", new HashMap<String, Integer>());
		return result;
	}

	/** Must be called for objects obtained from the database before using their getters. */
	static <T> T initialize(T object) {
		((Persistent)object).initializeTransient(WOT);
		return object;
	}

	/** Creates an object without calling a constructor of its class, like db4o does. */
	private static <T extends Persistent> T allocate(Class<T> type) {
		try {
			// The compiler hides sun.reflect because of "--release".
			final Class<?> factory = Class.forName("sun.reflect.ReflectionFactory");
			final Constructor<?> constructor = (Constructor<?>)factory
				.getMethod("newConstructorForSerialization", Class.class, Constructor.class)
				.invoke(factory.getMethod("getReflectionFactory").invoke(null), type,
					Object.class.getDeclaredConstructor());
			final T result = type.cast(constructor.newInstance());
			set(result, "mCreationDate", CurrentTimeUTC.get());
			return initialize(result);
		} catch(ReflectiveOperationException e) {
			throw new RuntimeException(e);
		}
	}


	private static Field field(Object object, String name) {
		for(Class<?> c = object.getClass(); c != null; c = c.getSuperclass()) {
			for(Field field : c.getDeclaredFields()) {
				if(field.getName().equals(name)) {
					field.setAccessible(true);
					return field;
				}
			}
		}
		throw new IllegalArgumentException(object.getClass() + " has no field " + name
			+ ", only " + Arrays.toString(object.getClass().getDeclaredFields()));
	}

	/** @return The value of the field, without activating the object. */
	static Object get(Object object, String field) {
		try {
			return field(object, field).get(object);
		} catch(IllegalAccessException e) {
			throw new RuntimeException(e);
		}
	}

	static void set(Object object, String field, Object value) {
		try {
			field(object, field).set(object, value);
		} catch(IllegalAccessException e) {
			throw new RuntimeException(e);
		}
	}

}
