/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

import org.junit.Test;

import freenet.crypt.DummyRandomSource;
import freenet.keys.FreenetURI;
import freenet.keys.InsertableClientSSK;
import freenet.support.Logger.LogLevel;

import plugins.WebOfTrust.Identity.FetchState;
import plugins.WebOfTrust.SubscriptionManager.Notification;
import plugins.WebOfTrust.SubscriptionManager.ObjectChangedNotification;
import plugins.WebOfTrust.database.Query;
import plugins.WebOfTrust.exceptions.InvalidParameterException;
import plugins.WebOfTrust.exceptions.UnknownIdentityException;
import plugins.WebOfTrust.network.input.IdentityDownloader;
import plugins.WebOfTrust.tnr.GoldenFiles;

/**
 * Tests what {@link WebOfTrust#createOwnIdentity(FreenetURI, String, boolean, String)} tells the
 * rest of WoT about the Scores of the new {@link OwnIdentity}: The {@link Score}s, all
 * notifications of the {@link SubscriptionManager} and all commands to the
 * {@link IdentityDownloader}s, each in their order.
 *
 * They must be the same as with {@link WebOfTrust#computeAllScoresWithoutCommit()}, which
 * createOwnIdentity() used before GitHub issue #44.
 *
 * The graphs are a {@link SyntheticTrustGraph} plus:
 * - trusts from and to the seed identities, which every new OwnIdentity trusts,
 * - trusts from the existing OwnIdentitys, and to them,
 * - a chain which has more ranks than there are different capacities,
 * - identities which were downloaded already. If the existing OwnIdentitys gave them no capacity,
 *   they must be downloaded again. */
public final class OwnIdentityCreationTest extends AbstractJUnit4BaseTest {

	private static final String GOLDEN_FILE = "scores/own-identity-creation.txt";

	private static final int RANDOM_GRAPHS = 12;

	private static final int CHAIN_LENGTH = 9;

	private WebOfTrust mWoT;

	private IdentityDownloader[] mDownloaders;

	/** Key = {@link Identity#getID()}. "S0"... are the seed identities, "C0"... the chain, "N" is
	 *  the new OwnIdentity, for the others see {@link SyntheticTrustGraph.Identities}. */
	private Map<String, String> mLabels;

	private int mNotificationsSeen;

	private final List<String> mCommands = new ArrayList<String>();

	/** If not null, the first downloader throws when it receives a command which starts with it. */
	private String mFailingCommand = null;

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	@Test public void testEvents() throws Exception {
		createGraph(44, 25, 2);
		createNewOwnIdentity(44);

		// The databases return the identities, and thus the Scores, in different orders.
		// testSameAsFullComputation() tests the order.
		final List<String> scores = new ArrayList<String>();
		final List<String> others = new ArrayList<String>();
		for(String notification : pollNotifications())
			(notification.startsWith("Score") ? scores : others).add(notification);
		Collections.sort(scores);
		GoldenFiles.assertMatches(GOLDEN_FILE,
			toText(others) + toText(scores) + toText(pollCommands()));
	}

	@Test public void testSameAsFullComputation() throws Exception {
		for(int i = 0; i < RANDOM_GRAPHS; ++i) {
			final long seed = mRandom.nextLong();
			final int ownIdentities = i % 4;
			System.out.println("Graph with seed " + seed + ", OwnIdentitys: " + ownIdentities);
			if(mWoT != null)
				mWoT.terminate();
			createGraph(seed, 60, ownIdentities);
			testSameAsFullComputation(seed);
		}
	}

	private void testSameAsFullComputation(long seed) throws Exception {
		final Map<String, Object[]> fetchStates = getFetchStates();
		final List<String> otherScores = getScores(null);

		final OwnIdentity identity = createNewOwnIdentity(seed);

		final List<String> scores = getScores(identity);
		final List<String> notifications = pollNotifications();
		final List<String> commands = pollCommands();
		assertEquals(otherScores, getScores(null, identity));

		// It must not find anything to correct, and thus not tell anyone about it.
		assertTrue(mWoT.verifyAndCorrectStoredScores());
		assertEquals(Collections.emptyList(), pollNotifications());
		assertEquals(Collections.emptyList(), pollCommands());

		// What createOwnIdentity() does itself. The remainder is caused by the computation.
		final List<String> creation = new ArrayList<String>();
		creation.add("Identity N: none -> Fetched@1");
		creation.add("Score N@N: none -> value 2147483647, rank 0, capacity 100");
		for(int i = 0; i < WebOfTrustInterface.SEED_IDENTITIES.length; ++i)
			creation.add("Trust N@S" + i + ": none -> 100");
		assertEquals(creation, notifications.subList(0, creation.size()));
		assertEquals("StartFetch N", commands.get(0));

		// Let the full computation do the same: Undo what the creation did, except for the above.
		final IdentityDownloader[] downloaders = mDownloaders.clone();
		synchronized(mWoT) {
		synchronized(mWoT.getIdentityDownloaderController()) {
		synchronized(mWoT.getSubscriptionManager()) {
		synchronized(Persistent.transactionLock(mWoT.getDatabase())) {
			mWoT.beginTrustListImport();
			try {
				for(Score score : mWoT.getGivenScores(identity).toList()) {
					if(score.getTrustee() != identity)
						score.deleteWithoutCommit();
				}
				restoreFetchStates(fetchStates);

				// The downloaders were told about the Scores already.
				Arrays.fill(mDownloaders, recorder(null));
				PersistentObjects.set(mWoT, "mFullScoreComputationNeeded", true);
				assertFalse(mWoT.computeAllScoresWithoutCommit());

				assertEquals(scores, getScores(identity));
				assertEquals(
					toText(notifications.subList(creation.size(), notifications.size())),
					toText(pollNotifications()));
				// Each of the downloaders received them.
				final List<String> expected = new ArrayList<String>();
				for(String command : commands.subList(1, commands.size()))
					expected.addAll(Collections.nCopies(mDownloaders.length, command));
				assertEquals(toText(expected), toText(pollCommands()));
			} finally {
				System.arraycopy(downloaders, 0, mDownloaders, 0, downloaders.length);
				mWoT.abortTrustListImport(new Exception("End of the test"), LogLevel.MINOR);
			}
		}
		}
		}
		}
	}

	/** An {@link Identity} cannot be converted by creating an {@link OwnIdentity}, this needs
	 *  {@link WebOfTrust#restoreOwnIdentity(FreenetURI)}. */
	@Test public void testIdentityExistsAlready() throws Exception {
		createGraph(45, 25, 1);
		final Identity existing
			= mWoT.addIdentity(newOwnIdentity(45).getRequestURI().toString());
		mLabels.put(existing.getID(), "N");
		mWoT.setTrust(getSeedIdentity(0), existing, (byte)100, "");
		testCreationIsRefused(getInsertURI(45));
	}

	@Test public void testOwnIdentityExistsAlready() throws Exception {
		createGraph(46, 25, 1);
		createNewOwnIdentity(46);
		testCreationIsRefused(getInsertURI(46));

		mWoT.deleteOwnIdentity(getNewIdentityID());
		testCreationIsRefused(getInsertURI(46));
	}

	private void testCreationIsRefused(FreenetURI insertURI) throws Exception {
		pollNotifications();
		pollCommands();
		final List<String> scores = getScores(null);
		try {
			mWoT.createOwnIdentity(insertURI, "N", true, null);
			fail("The identity exists already");
		} catch(InvalidParameterException e) {}
		assertEquals(Collections.emptyList(), pollNotifications());
		assertEquals(Collections.emptyList(), pollCommands());
		assertEquals(scores, getScores(null));
		assertTrue(mWoT.verifyAndCorrectStoredScores());
	}

	/** Nothing may remain of a failed creation, also not in memory. */
	@Test public void testRollback() throws Exception {
		createGraph(47, 25, 1);
		final List<String> scores = getScores(null);
		mFailingCommand = "ScoresChanged";
		try {
			createNewOwnIdentity(47);
			fail("The downloader should have thrown");
		} catch(IllegalStateException e) {
			assertEquals(mFailingCommand, e.getMessage());
		}
		mFailingCommand = null;
		assertFalse(pollCommands().isEmpty());
		assertEquals(Collections.emptyList(), pollNotifications());
		assertEquals(scores, getScores(null));
		try {
			mWoT.getIdentityByID(getNewIdentityID());
			fail("The identity should not exist");
		} catch(UnknownIdentityException e) {}

		testSameAsFullComputation(47);
	}

	/** Creates {@link #mWoT}, and starts recording the events. */
	private void createGraph(long seed, int identityCount, int ownIdentityCount)
			throws Exception {

		mWoT = constructEmptyWebOfTrust();
		// WebOfTrust only creates them itself if it runs in a node.
		final Method createSeedIdentities
			= WebOfTrust.class.getDeclaredMethod("createSeedIdentities");
		createSeedIdentities.setAccessible(true);
		createSeedIdentities.invoke(mWoT);

		final Random random = new Random(seed);
		final SyntheticTrustGraph.Identities identities
			= new SyntheticTrustGraph(identityCount, 20, seed).create(mWoT, ownIdentityCount);
		mLabels = identities.labelsByID;
		final List<Identity> all = new ArrayList<Identity>(identities.own);
		all.addAll(identities.others);
		for(int i = 0; i < WebOfTrustInterface.SEED_IDENTITIES.length; ++i) {
			all.add(getSeedIdentity(i));
			mLabels.put(getSeedIdentity(i).getID(), "S" + i);
		}

		for(Identity identity : identities.others) {
			if(random.nextInt(3) == 0)
				continue;
			synchronized(mWoT) {
				identity.onFetched(1 + random.nextInt(9), random.nextInt(4) != 0, null);
				for(Trust trust : mWoT.getGivenTrusts(identity)) {
					trust.trusterEditionUpdated();
					trust.storeWithoutCommit();
				}
				identity.storeAndCommit();
			}
		}

		// The seed identities are the only ones which can make the new OwnIdentity know others.
		for(int i = 0; i < WebOfTrustInterface.SEED_IDENTITIES.length; ++i) {
			for(int j = 0; j < 4; ++j)
				setRandomTrust(random, getSeedIdentity(i), all);
			setRandomTrust(random, identities.others.get(random.nextInt(identityCount)),
				Collections.singletonList(getSeedIdentity(i)));
		}
		for(OwnIdentity own : identities.own) {
			// Otherwise they would know the same identities as the new OwnIdentity.
			for(int i = 0; i < WebOfTrustInterface.SEED_IDENTITIES.length; ++i) {
				if(random.nextInt(4) != 0)
					mWoT.setTrust(own, getSeedIdentity(i), (byte)-random.nextInt(3), "");
			}
			for(int i = 0; i < 6; ++i)
				setRandomTrust(random, own, all);
			setRandomTrust(random, identities.others.get(random.nextInt(identityCount)),
				Collections.<Identity>singletonList(own));
		}

		Identity previous = getSeedIdentity(0);
		for(int i = 0; i < CHAIN_LENGTH; ++i) {
			final Identity next = mWoT.addIdentity(newOwnIdentity(seed + 1 + i).getRequestURI()
				.toString());
			mLabels.put(next.getID(), "C" + i);
			mWoT.setTrust(previous, next, (byte)100, "");
			setRandomTrust(random, next, all);
			previous = next;
		}
		assertTrue(mWoT.verifyAndCorrectStoredScores());

		mDownloaders = (IdentityDownloader[])PersistentObjects.get(
			mWoT.getIdentityDownloaderController(), "mDownloaders");
		mDownloaders[0] = recorder(mDownloaders[0]);
		final SubscriptionManager manager = mWoT.getSubscriptionManager();
		final UUID client = new UUID(44, 44);
		manager.subscribeToIdentities(client);
		manager.subscribeToTrusts(client);
		manager.subscribeToScores(client);
		// Skip the synchronization of the subscriptions.
		mNotificationsSeen = getNotifications().size();
		mCommands.clear();
	}

	private void setRandomTrust(Random random, Identity truster, List<Identity> trustees)
			throws Exception {

		final Identity trustee = trustees.get(random.nextInt(trustees.size()));
		final int value = random.nextInt(8) == 0 ? 0 : -60 + random.nextInt(161);
		if(trustee != truster)
			mWoT.setTrust(truster, trustee, (byte)value, "");
	}

	private Identity getSeedIdentity(int index) throws Exception {
		return mWoT.getIdentityByURI(WebOfTrustInterface.SEED_IDENTITIES[index]);
	}

	private static FreenetURI getInsertURI(long seed) {
		return InsertableClientSSK.createRandom(new DummyRandomSource(seed), "").getInsertURI();
	}

	/** It is not stored in the database. */
	private OwnIdentity newOwnIdentity(long seed) throws Exception {
		return new OwnIdentity(mWoT, getInsertURI(seed), "N", true);
	}

	private OwnIdentity createNewOwnIdentity(long seed) throws Exception {
		mLabels.put(newOwnIdentity(seed).getID(), "N");
		return mWoT.createOwnIdentity(getInsertURI(seed), "N", true, null);
	}

	private String getNewIdentityID() {
		for(Map.Entry<String, String> label : mLabels.entrySet()) {
			if(label.getValue().equals("N"))
				return label.getKey();
		}
		throw new IllegalStateException();
	}

	/** @return Key = {@link Identity#getID()}, value = {@link Identity#getRawEdition()} and
	 *      {@link Identity#getCurrentEditionFetchState()}. */
	private Map<String, Object[]> getFetchStates() {
		final Map<String, Object[]> result = new HashMap<String, Object[]>();
		synchronized(mWoT) {
			for(Identity identity : mWoT.getAllNonOwnIdentities()) {
				result.put(identity.getID(), new Object[] { identity.getRawEdition(),
					identity.getCurrentEditionFetchState() });
			}
		}
		return result;
	}

	/** Undoes {@link Identity#markForRefetch()}. */
	private void restoreFetchStates(Map<String, Object[]> states) throws Exception {
		for(Map.Entry<String, Object[]> entry : states.entrySet()) {
			final Identity identity = mWoT.getIdentityByID(entry.getKey());
			identity.forceSetEdition((Long)entry.getValue()[0]);
			identity.forceSetCurrentEditionFetchState((FetchState)entry.getValue()[1]);
			identity.storeWithoutCommit();
		}
	}

	/** @param truster Null for the Scores of all OwnIdentitys. */
	private List<String> getScores(OwnIdentity truster) {
		return getScores(truster, null);
	}

	private List<String> getScores(OwnIdentity truster, OwnIdentity excludedTruster) {
		final List<String> result = new ArrayList<String>();
		synchronized(mWoT) {
			for(Score score : truster != null ? mWoT.getGivenScores(truster)
					: mWoT.getAllScores()) {
				if(score.getTruster() != excludedTruster)
					result.add(getName(score) + ": " + format(score));
			}
		}
		Collections.sort(result);
		return result;
	}

	private List<Notification> getNotifications() {
		synchronized(mWoT) {
			final Query query = mWoT.getDatabase().query();
			query.constrain(Notification.class);
			query.descend("mIndex").orderAscending();
			return new Persistent.InitializingObjectSet<Notification>(mWoT, query).toList();
		}
	}

	/** @return Those which were stored since the last call, in their order. */
	private List<String> pollNotifications() {
		final List<Notification> all = getNotifications();
		final List<String> result = new ArrayList<String>();
		for(Notification n : all.subList(mNotificationsSeen, all.size())) {
			final ObjectChangedNotification notification = (ObjectChangedNotification)n;
			final Persistent before = notification.getOldObject();
			final Persistent after = notification.getNewObject();
			final Persistent any = before != null ? before : after;
			result.add((any instanceof Identity ? "Identity" : any.getClass().getSimpleName())
				+ ' ' + getName(any) + ": " + format(before) + " -> " + format(after));
		}
		mNotificationsSeen = all.size();
		return result;
	}

	/** @return Those which were received since the last call, in their order. */
	private List<String> pollCommands() {
		final List<String> result = new ArrayList<String>(mCommands);
		mCommands.clear();
		return result;
	}

	private static String toText(List<String> events) {
		return String.join("\n", events) + '\n';
	}

	private String getName(Persistent object) {
		final StringBuilder result = new StringBuilder();
		for(String id : object.getID().split("@")) {
			final String label = mLabels.get(id);
			assertTrue("Unknown identity: " + id, label != null);
			result.append(result.length() != 0 ? "@" : "").append(label);
		}
		return result.toString();
	}

	private static String format(Persistent object) {
		if(object == null)
			return "none";
		if(object instanceof Score) {
			final Score score = (Score)object;
			return "value " + score.getValue() + ", rank " + score.getRank() + ", capacity "
				+ score.getCapacity();
		}
		if(object instanceof Trust)
			return Byte.toString(((Trust)object).getValue());
		final Identity identity = (Identity)object;
		return identity.getCurrentEditionFetchState() + "@" + identity.getNextEditionToFetch();
	}

	/**
	 * All downloaders receive the same commands, so it is sufficient to record one of them.
	 *
	 * @param original Receives all calls. If null, nobody does. */
	private IdentityDownloader recorder(final IdentityDownloader original) {
		return (IdentityDownloader)Proxy.newProxyInstance(
			IdentityDownloader.class.getClassLoader(), new Class<?>[] { IdentityDownloader.class },
			new InvocationHandler() {
				@Override public Object invoke(Object proxy, Method method, Object[] args)
						throws Throwable {

					final String name = method.getName();
					if(name.startsWith("store") && name.endsWith("CommandWithoutCommit")) {
						final String command = name.substring("store".length(),
							name.length() - "CommandWithoutCommit".length());
						mCommands.add(command + ' ' + getName((Identity)args[0]));
						if(command.equals(mFailingCommand))
							throw new IllegalStateException(command);
					}
					if(original == null) // The boolean is the one of selfTest()
						return method.getReturnType() == boolean.class ? true : null;
					try {
						return method.invoke(original, args);
					} catch(InvocationTargetException e) {
						throw e.getCause();
					}
				}
			});
	}
}
