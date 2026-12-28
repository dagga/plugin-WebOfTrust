/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static java.util.Arrays.asList;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static plugins.WebOfTrust.util.DateUtil.waitUntilCurrentTimeUTCIsAfter;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.MalformedURLException;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.junit.Before;
import org.junit.Test;

import freenet.keys.FreenetURI;
import freenet.keys.InsertableClientSSK;
import plugins.WebOfTrust.Identity.FetchState;
import plugins.WebOfTrust.exceptions.InvalidParameterException;

/**
 * Non-regression test (TNR) of {@link Identity#clone()} and {@link OwnIdentity#clone()}:
 * {@link SubscriptionManager} notifications, FCP replies and the return values of many functions
 * of {@link WebOfTrust} are clones, so the clones must stay exactly the same when the
 * implementation of clone() changes.
 *
 * {@link #legacyClone(Identity)} is the implementation of clone() of build0021, which validated
 * and normalized all values again by constructing the clone with the constructor for new
 * identities. The test compares every field of the clone with it, by reflection, for identities
 * of all kinds and states. It fails if a field is added to the classes, so whoever adds it
 * decides whether clone() must copy it, see {@link #COPIED_FIELDS}. */
public final class IdentityCloneEquivalenceTest extends AbstractJUnit4BaseTest {

	/** The fields which clone() copies from the original: The clone has equal values, and
	 *  mutable objects are not shared. */
	private static final Set<String> COPIED_FIELDS = new HashSet<String>(asList(
		"Persistent.mWebOfTrust", "Persistent.mDB", "Persistent.mCreationDate",
		"Identity.mID", "Identity.mRequestURI", "Identity.mRequestURIString",
		"Identity.mCurrentEditionFetchState", "Identity.mLatestEditionHint",
		"Identity.mLastFetchedDate", "Identity.mLastChangedDate", "Identity.mNickname",
		"Identity.mDoesPublishTrustList", "Identity.mContexts", "Identity.mProperties",
		"OwnIdentity.mInsertURI", "OwnIdentity.mInsertURIString", "OwnIdentity.mLastInsertDate"));

	/** The fields which clone() does not copy: Their value is the one of {@link
	 *  #legacyClone(Identity)}, which the test also checks for the copied ones.
	 *  - mVersionID: The {@link SubscriptionManager} sets it on the clone.
	 *  - The state of the activation by db4o. */
	private static final Set<String> NOT_COPIED_FIELDS = new HashSet<String>(asList(
		"Identity.mVersionID", "Persistent.mActivatedUpTo", "Identity.mPropertiesActivated",
		"Persistent.mDatabaseState")); // The clone is not stored in the database

	private WebOfTrust mWoT;

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	@Before public void setUp() {
		mWoT = constructEmptyWebOfTrust();
	}

	/** Identities of all kinds and states, also with values which differ from the ones of a
	 *  newly constructed identity. */
	@Test public void testVariedIdentities() throws Exception {
		createVariedIdentities();
		Set<FetchState> fetchStates = new HashSet<FetchState>();
		for(Identity i : mWoT.getAllIdentities())
			fetchStates.add(i.getCurrentEditionFetchState());
		assertEquals(new HashSet<FetchState>(asList(FetchState.values())), fetchStates);
		assertAllClonesEquivalent(mWoT);

		// Loaded from the database again, i.e. not activated yet.
		File database = mWoT.getDatabaseFile();
		mWoT.terminate();
		mWoT = new WebOfTrust(database.getPath());
		assertAllClonesEquivalent(mWoT);
	}

	/** Random changes of the kinds of {@link #doRandomChangesToWOT(int)}. */
	@Test public void testRandomIdentities() throws Exception {
		addRandomIdentities(5, 20);
		doRandomChangesToWOT(300);
		assertAllClonesEquivalent(mWoT);
	}

	/** A clone of a clone, e.g. the SubscriptionManager clones the clones of Score. */
	@Test public void testCloneOfClone() throws Exception {
		createVariedIdentities();
		for(Identity i : mWoT.getAllIdentities()) {
			Identity clone = i.clone();
			clone.setVersionID(UUID.randomUUID());
			assertCloneEquivalent(clone);
		}
	}

	private void createVariedIdentities() throws Exception {
		// Created OwnIdentitys, one with contexts and properties.
		OwnIdentity o = mWoT.createOwnIdentity(getRandomInsertURI(), "O", true, "Context1");
		mWoT.addContext(o.getID(), "Context2");
		mWoT.setProperty(o.getID(), "Property1", "Value 1");
		mWoT.setProperty(o.getID(), "Property.Two", "Value 2");
		OwnIdentity e = mWoT.createOwnIdentity(getRandomInsertURI(), "E", false, null);

		// An OwnIdentity which was inserted and then fetched.
		OwnIdentity inserted = mWoT.createOwnIdentity(getRandomInsertURI(), "Inserted", true,
			null);
		synchronized(mWoT) {
			inserted = mWoT.getOwnIdentityByID(inserted.getID());
			waitUntilCurrentTimeUTCIsAfter(inserted.getLastChangeDate());
			inserted.onInserted(9);
			waitUntilCurrentTimeUTCIsAfter(inserted.getLastInsertDate());
			inserted.onFetchedAndParsedSuccessfully(10);
			inserted.storeAndCommit();
		}

		// Restored OwnIdentitys: Unknown, so without nickname, and known as non-own Identity.
		mWoT.restoreOwnIdentity(toUSK(getRandomInsertURI()).setSuggestedEdition(7));
		InsertableClientSSK known = InsertableClientSSK.createRandom(mRandom, "");
		Identity knownIdentity = mWoT.addIdentity(known.getURI().toString());
		mWoT.setTrust(o.getID(), knownIdentity.getID(), (byte)50, "Known");
		fetch(knownIdentity, 3, true);
		mWoT.restoreOwnIdentity(toUSK(known.getInsertURI()).setSuggestedEdition(5));

		// A deleted OwnIdentity, which becomes a non-own Identity.
		OwnIdentity deleted = mWoT.createOwnIdentity(getRandomInsertURI(), "Deleted", true,
			"Context3");
		mWoT.setTrust(o.getID(), deleted.getID(), (byte)70, "Deleted");
		mWoT.deleteOwnIdentity(deleted.getID());

		// Non-own Identitys: Not fetched, fetched, parsing failed, marked for refetch, with an
		// edition hint, with contexts and properties.
		List<Identity> others = addRandomIdentities(6);
		for(Identity i : others)
			mWoT.setTrust(e.getID(), i.getID(), (byte)30, "");
		fetch(others.get(1), 4, true);
		fetch(others.get(2), 2, false);
		fetch(others.get(3), 6, true);
		synchronized(mWoT) {
			Identity i = mWoT.getIdentityByID(others.get(3).getID());
			i.markForRefetch();
			i.storeAndCommit();

			i = mWoT.getIdentityByID(others.get(4).getID());
			i.setNewEditionHint(12);
			i.setNickname("Other");
			i.setPublishTrustList(true);
			i.addContext("Context4");
			i.setProperty("Property3", "Value 3");
			i.storeAndCommit();

			i = mWoT.getIdentityByID(others.get(5).getID());
			i.setVersionID(UUID.randomUUID());
			i.storeAndCommit();
		}
	}

	private void fetch(Identity identity, long edition, boolean parsingSucceeded)
			throws Exception {
		synchronized(mWoT) {
			Identity i = mWoT.getIdentityByID(identity.getID());
			waitUntilCurrentTimeUTCIsAfter(i.getLastChangeDate());
			if(parsingSucceeded)
				i.onFetchedAndParsedSuccessfully(edition);
			else
				i.onFetchedAndParsingFailed(edition);
			i.storeAndCommit();
		}
	}

	private static FreenetURI toUSK(FreenetURI ssk) throws MalformedURLException {
		return ssk.setKeyType("USK").setDocName(WebOfTrustInterface.WOT_NAME);
	}

	private void assertAllClonesEquivalent(WebOfTrust wot) throws Exception {
		int own = 0;
		int nonOwn = 0;
		synchronized(wot) {
			for(Identity i : wot.getAllIdentities()) {
				assertCloneEquivalent(i);
				if(i instanceof OwnIdentity)
					++own;
				else
					++nonOwn;
			}
		}
		assertTrue(own > 0);
		assertTrue(nonOwn > 0);
	}

	private static void assertCloneEquivalent(Identity original) throws Exception {
		Identity legacy = legacyClone(original);
		Identity clone = original.clone();

		assertNotSame(original, clone);
		assertSame(original.getClass(), clone.getClass());
		assertEquals(original, clone);

		for(Field f : getAllFields(original.getClass())) {
			String name = f.getDeclaringClass().getSimpleName() + "." + f.getName();
			boolean copied = COPIED_FIELDS.contains(name);
			if(!copied && !NOT_COPIED_FIELDS.contains(name)) {
				fail("Unknown field " + name + ": Decide whether Identity.clone() must copy it, "
				   + "then add it to IdentityCloneEquivalenceTest.COPIED_FIELDS or "
				   + "NOT_COPIED_FIELDS.");
			}

			f.setAccessible(true);
			Object legacyValue = f.get(legacy);
			Object value = f.get(clone);
			assertSameValue(name, legacyValue, value);
			if(copied)
				assertSameValue(name, f.get(original), value);

			// Mutable objects must not be shared with the original.
			if(value != null && !f.getType().isPrimitive() && !f.getType().isEnum()
					&& f.getType() != String.class && !Modifier.isTransient(f.getModifiers()))
				assertNotSame(name, f.get(original), value);
		}
	}

	private static void assertSameValue(String name, Object expected, Object actual) {
		if(expected == null) {
			assertNull(name, actual);
			return;
		}
		assertNotNull(name, actual);
		assertSame(name, expected.getClass(), actual.getClass());
		assertEquals(name, expected, actual);
		if(expected instanceof Date)
			assertEquals(name, ((Date)expected).getTime(), ((Date)actual).getTime());
	}

	/** @return All non-static fields of the class and its superclasses up to Persistent. */
	private static List<Field> getAllFields(Class<?> c) {
		List<Field> result = new ArrayList<Field>();
		for(; c != Object.class; c = c.getSuperclass()) {
			for(Field f : c.getDeclaredFields()) {
				if(!Modifier.isStatic(f.getModifiers()) && !f.isSynthetic())
					result.add(f);
			}
		}
		return result;
	}

	/** The implementation of {@link Identity#clone()} and {@link OwnIdentity#clone()} of
	 *  build0021. */
	@SuppressWarnings("deprecation")
	static Identity legacyClone(Identity original) {
		try {
			Identity clone;
			if(original instanceof OwnIdentity) {
				OwnIdentity o = (OwnIdentity)original;
				OwnIdentity c = new OwnIdentity(o.mWebOfTrust, o.getInsertURI(),
					o.getNickname(), o.doesPublishTrustList());
				o.activateFully();
				c.forceSetEdition(o.getRawEdition());
				c.setNewEditionHint(o.getLatestEditionHint());
				c.setCreationDate(o.getCreationDate());
				c.mCurrentEditionFetchState = o.getCurrentEditionFetchState();
				c.mLastInsertDate = (Date)o.mLastInsertDate.clone();
				clone = c;
			} else {
				clone = new Identity(original.mWebOfTrust, original.getRequestURI(),
					original.getNickname(), original.doesPublishTrustList());
				original.activateFully();
				clone.forceSetEdition(original.getRawEdition());
				clone.setNewEditionHint(original.getLatestEditionHint());
				clone.setCreationDate(original.getCreationDate());
				clone.mCurrentEditionFetchState = original.getCurrentEditionFetchState();
			}
			clone.mLastFetchedDate = (Date)original.mLastFetchedDate.clone();
			clone.mLatestEditionHint = original.getLatestEditionHint();
			clone.setContexts(original.getContexts());
			clone.setProperties(original.getProperties());
			clone.mLastChangedDate = (Date)original.mLastChangedDate.clone();
			return clone;
		} catch(InvalidParameterException e) {
			throw new RuntimeException(e);
		} catch(MalformedURLException e) {
			throw new IllegalStateException(e);
		}
	}
}
