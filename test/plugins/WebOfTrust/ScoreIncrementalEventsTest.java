/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.UUID;

import org.junit.Before;
import org.junit.Test;

import com.db4o.query.Query;

import plugins.WebOfTrust.SubscriptionManager.IdentityChangedNotification;
import plugins.WebOfTrust.SubscriptionManager.Notification;
import plugins.WebOfTrust.SubscriptionManager.ObjectChangedNotification;
import plugins.WebOfTrust.SubscriptionManager.ScoreChangedNotification;
import plugins.WebOfTrust.SubscriptionManager.TrustChangedNotification;
import plugins.WebOfTrust.exceptions.NotTrustedException;
import plugins.WebOfTrust.network.input.IdentityDownloader;
import plugins.WebOfTrust.network.input.IdentityDownloaderController;
import plugins.WebOfTrust.tnr.GoldenFiles;

/**
 * Non-regression test of the incremental {@link Score} computation of
 * {@link WebOfTrust#updateScoresWithoutCommit(Trust, Trust)} and of the functions it calls, among
 * them updateScoresAfterDistrustWithoutCommit(): For a fixed sequence of trust changes upon a
 * fixed {@link SyntheticTrustGraph} with three {@link OwnIdentity}s and an identity which gives
 * many trusts, it pins in test/fixtures/scores/incremental-events.txt everything which the
 * computation tells the rest of WoT:
 * - the notifications which the {@link SubscriptionManager} stores for its clients about changed
 *   Trusts, Scores and Identitys (the latter are caused by {@link Identity#markForRefetch()}),
 *   see {@link #appendNotifications()} for which part of them is pinned,
 * - the commands to the {@link IdentityDownloader}s, in their order.
 * After each change it also checks that the incremental computation produced the same Scores as
 * the full computation {@link WebOfTrust#computeAllScoresWithoutCommit()}.
 *
 * Its purpose is to allow optimizing the incremental computation, see GitHub issue #35, without
 * changing any of its results: The other Score tests compare the resulting Scores, this one
 * also compares the notifications and commands. Compare the transcript of all notifications in
 * their order, {@link #STRICT_TRANSCRIPT}, between the old and the new code too.
 *
 * The changes are, in this order (O1, O2, O3 are the OwnIdentitys, X0... the others, H the
 * identity which gives the most trusts):
 * - an OwnIdentity gives a positive trust to H: H gets rank 1, which lowers the rank and raises
 *   the capacity of a large part of the graph (the case of issue #35),
 * - a change of that trust value which keeps it positive,
 * - a second OwnIdentity trusts H, the third one trusts an OwnIdentity,
 * - H trusts an identity which had received no trust,
 * - random changes of trusts of non-own and own identities, including distrust and removal,
 * - an OwnIdentity distrusts H, gives it 0, trusts it again, and removes the trust. */
public final class ScoreIncrementalEventsTest extends AbstractJUnit4BaseTest {

	static final String GOLDEN_FILE = "scores/incremental-events.txt";

	/** File in the current directory to which the test writes the transcript with all
	 *  notifications in their order, see {@link #appendNotifications()}. */
	static final String STRICT_TRANSCRIPT = "incremental-events.strict.txt";

	/** Parameters of the {@link SyntheticTrustGraph}. */
	static final int IDENTITIES = 120;
	static final int MAX_GIVEN_TRUSTS = 50;
	static final long GRAPH_SEED = 35;

	/** Seed of the random changes. */
	static final long CHANGES_SEED = 3535;
	static final int RANDOM_CHANGES = 30;

	private WebOfTrust mWoT;

	private SyntheticTrustGraph mGraph;

	private SyntheticTrustGraph.Identities mIDs;

	/** The transcript which is compared with the golden file, see {@link #appendNotifications()}.
	 */
	private final StringBuilder mTranscript = new StringBuilder();

	/** The transcript with all notifications in their order, see
	 *  {@link #appendNotifications()}. */
	private final StringBuilder mStrictTranscript = new StringBuilder();

	/** Number of {@link Notification}s which {@link #appendNotifications()} has processed. */
	private int mNotificationsSeen = 0;

	/** The commands which the {@link IdentityDownloader}s received since the last call of
	 *  {@link #appendCommands()}. */
	private final List<String> mCommands = new ArrayList<String>();

	@Before public void setUp() throws Exception {
		mWoT = constructEmptyWebOfTrust();
		mGraph = new SyntheticTrustGraph(IDENTITIES, MAX_GIVEN_TRUSTS, GRAPH_SEED);
		mIDs = mGraph.create(mWoT, 3);

		// Like the seed identities: the OwnIdentitys trust some of the most popular identities.
		setTrust(own(1), other(0), 100);
		setTrust(own(1), other(1), 100);
		setTrust(own(1), other(2), 75);
		setTrust(own(2), other(0), 100);
		setTrust(own(2), other(3), 50);
		setTrust(own(3), other(4), 100);
		assertTrue(mWoT.verifyAndCorrectStoredScores());

		recordDownloaderCommands();
		SubscriptionManager sm = mWoT.getSubscriptionManager();
		UUID client = UUID.nameUUIDFromBytes(new byte[] { 35 });
		sm.subscribeToIdentities(client);
		sm.subscribeToTrusts(client);
		sm.subscribeToScores(client);
		// Skip the synchronization of the subscriptions.
		mNotificationsSeen = getNotifications().size();
		mCommands.clear();
	}

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	private OwnIdentity own(int number) {
		return mIDs.own.get(number - 1);
	}

	private Identity other(int index) {
		return mIDs.others.get(index);
	}

	private void setTrust(Identity truster, Identity trustee, int value) throws Exception {
		mWoT.setTrust(truster, trustee, (byte)value, "");
	}

	@Test public void testIncrementalEvents() throws Exception {
		final Identity hub = other(mGraph.hub);
		final String h = mIDs.label(hub);
		assertTrue(mWoT.getGivenTrusts(hub).size() >= MAX_GIVEN_TRUSTS / 2);

		change("O1 trusts the hub " + h + " with 100", own(1), hub, 100);
		change("O1 changes its trust to " + h + " to 10", own(1), hub, 10);
		change("O2 trusts " + h + " with 75", own(2), hub, 75);
		change("O3 trusts O1 with 100", own(3), own(1), 100);

		Identity untrusted = null;
		for(Identity i : mIDs.others) {
			if(mWoT.getReceivedTrusts(i).size() == 0 && i != hub) {
				untrusted = i;
				break;
			}
		}
		change(h + " trusts " + mIDs.label(untrusted) + " which had received no trust",
			hub, untrusted, 80);

		final Random random = new Random(CHANGES_SEED);
		for(int i = 0; i < RANDOM_CHANGES; ++i)
			randomChange(random, i);

		change("O1 distrusts " + h + " with -50", own(1), hub, -50);
		change("O1 changes its trust to " + h + " to 0", own(1), hub, 0);
		change("O1 trusts " + h + " again with 100", own(1), hub, 100);
		remove("O1 removes its trust to " + h, own(1), hub);

		GoldenFiles.write(new File(STRICT_TRANSCRIPT).getAbsoluteFile(),
			mStrictTranscript.toString());
		GoldenFiles.assertMatches(GOLDEN_FILE, mTranscript.toString());
	}

	/** Changes a random trust, see the class JavaDoc. */
	private void randomChange(Random random, int number) throws Exception {
		final int kind = random.nextInt(100);
		final String prefix = "Random change " + number + ": ";

		if(kind < 25) {
			// Remove or change an existing trust. Sorted by label for a stable choice.
			List<String> trusts = new ArrayList<String>();
			for(Trust t : mWoT.getAllTrusts())
				trusts.add(mIDs.label(t.getTruster()) + " " + mIDs.label(t.getTrustee()));
			Collections.sort(trusts);
			String[] pair = trusts.get(random.nextInt(trusts.size())).split(" ");
			Identity truster = byLabel(pair[0]);
			Identity trustee = byLabel(pair[1]);
			if(kind < 10) {
				remove(prefix + pair[0] + " removes its trust to " + pair[1], truster, trustee);
			} else {
				int value = -100 + random.nextInt(201);
				change(prefix + pair[0] + " changes its trust to " + pair[1] + " to " + value,
					truster, trustee, value);
			}
			return;
		}

		// A new or changed trust. The truster is an OwnIdentity or one of the 30 most popular
		// identities, which usually have a capacity, so the change affects Scores.
		Identity truster = kind < 40 ? own(1 + random.nextInt(3)) : other(random.nextInt(30));
		Identity trustee;
		do {
			trustee = other(random.nextInt(IDENTITIES));
		} while(trustee == truster);
		int value = kind < 80 ? 1 + random.nextInt(100) : -100 + random.nextInt(101);
		change(prefix + mIDs.label(truster) + " trusts " + mIDs.label(trustee) + " with " + value,
			truster, trustee, value);
	}

	private Identity byLabel(String label) {
		int number = Integer.parseInt(label.substring(1));
		return label.charAt(0) == 'O' ? own(number) : other(number);
	}

	private void change(String title, Identity truster, Identity trustee, int value)
			throws Exception {
		mTranscript.append("# ").append(title).append('\n');
		mStrictTranscript.append("# ").append(title).append('\n');
		setTrust(truster, trustee, value);
		appendEvents();
	}

	private void remove(String title, Identity truster, Identity trustee) throws Exception {
		mTranscript.append("# ").append(title).append('\n');
		mStrictTranscript.append("# ").append(title).append('\n');
		mWoT.removeTrustIncludingNonOwn(truster.getID(), trustee.getID());
		appendEvents();
	}

	private void appendEvents() throws NotTrustedException {
		appendNotifications();
		appendCommands();
		mTranscript.append('\n');
		mStrictTranscript.append('\n');
		// The incremental computation must have produced the same Scores as the full one.
		assertTrue(mWoT.verifyAndCorrectStoredScores());
		assertEquals(mNotificationsSeen, getNotifications().size());
		mCommands.clear();
	}

	private List<Notification> getNotifications() {
		synchronized(mWoT) {
			Query q = mWoT.getDatabase().query();
			q.constrain(Notification.class);
			q.descend("mIndex").orderAscending();
			return new ArrayList<Notification>(
				new Persistent.InitializingObjectSet<Notification>(mWoT, q));
		}
	}

	/**
	 * Appends the notifications which the {@link SubscriptionManager} stored since the last call.
	 * 
	 * To {@link #mStrictTranscript} all of them in their order. The incremental computation may
	 * change a Score several times during a single trust change, e.g. if it computes it before
	 * one of the trusters of its identity changes, so clients receive the intermediate values
	 * too. These depend on the order of the database queries, which differs between Java
	 * versions (but not between runs on the same Java version), so this transcript is not
	 * compared with a golden file but written to {@link #STRICT_TRANSCRIPT}, to compare it
	 * between two versions of the code on the same Java version.
	 * 
	 * To {@link #mTranscript} the Trust and Identity notifications in their order, then the
	 * net change of each Score (its value before the first and after the last of its
	 * notifications), sorted, without the Scores whose net change is none. */
	private void appendNotifications() {
		List<Notification> notifications = getNotifications();
		// Key = Score name, value = { before the first notification, after the last one }
		TreeMap<String, String[]> scores = new TreeMap<String, String[]>();
		for(Notification n : notifications.subList(mNotificationsSeen, notifications.size())) {
			ObjectChangedNotification c = (ObjectChangedNotification)n;
			String type = n instanceof ScoreChangedNotification ? "Score"
				: n instanceof TrustChangedNotification ? "Trust"
				: n instanceof IdentityChangedNotification ? "Identity" : n.getClass().getName();
			Persistent oldObject = c.getOldObject();
			Persistent newObject = c.getNewObject();
			String name = name(oldObject != null ? oldObject : newObject);
			String line = type + " " + name + ": " + format(oldObject) + " -> "
				+ format(newObject) + "\n";
			mStrictTranscript.append(line);
			if(n instanceof ScoreChangedNotification) {
				String[] change = scores.get(name);
				if(change == null)
					scores.put(name, new String[] { format(oldObject), format(newObject) });
				else
					change[1] = format(newObject);
			} else
				mTranscript.append(line);
		}
		for(Map.Entry<String, String[]> e : scores.entrySet()) {
			String[] change = e.getValue();
			if(!change[0].equals(change[1])) {
				mTranscript.append("Score ").append(e.getKey()).append(": ").append(change[0])
					.append(" -> ").append(change[1]).append('\n');
			}
		}
		mNotificationsSeen = notifications.size();
	}

	private void appendCommands() {
		for(String command : mCommands) {
			mTranscript.append(command).append('\n');
			mStrictTranscript.append(command).append('\n');
		}
	}

	/** @return The labels of the identities of the given Score, Trust or Identity. */
	private String name(Persistent object) {
		if(object instanceof Score || object instanceof Trust) {
			String[] ids = object.getID().split("@");
			return label(ids[0]) + "@" + label(ids[1]);
		}
		return label(object.getID());
	}

	private String label(String identityID) {
		String label = mIDs.labelsByID.get(identityID);
		if(label == null)
			throw new IllegalArgumentException("Unknown identity: " + identityID);
		return label;
	}

	private static String format(Persistent object) {
		if(object == null)
			return "none";
		if(object instanceof Score) {
			Score s = (Score)object;
			return "value " + s.getScore() + ", rank " + s.getRank()
				+ ", capacity " + s.getCapacity();
		}
		if(object instanceof Trust)
			return Byte.toString(((Trust)object).getValue());
		Identity i = (Identity)object;
		return i.getCurrentEditionFetchState() + "@" + i.getNextEditionToFetch();
	}

	/**
	 * Replaces the first {@link IdentityDownloader} of the {@link IdentityDownloaderController}
	 * with a proxy which records the commands it receives in {@link #mCommands} and passes them
	 * on. All downloaders receive the same commands, so recording one suffices. */
	private void recordDownloaderCommands() throws Exception {
		final IdentityDownloaderController controller = mWoT.getIdentityDownloaderController();
		final Field f = IdentityDownloaderController.class.getDeclaredField("mDownloaders");
		f.setAccessible(true);
		final IdentityDownloader[] downloaders = (IdentityDownloader[])f.get(controller);
		final IdentityDownloader original = downloaders[0];
		downloaders[0] = (IdentityDownloader)Proxy.newProxyInstance(
			IdentityDownloader.class.getClassLoader(),
			new Class<?>[] { IdentityDownloader.class },
			new InvocationHandler() {
				@Override public Object invoke(Object proxy, Method method, Object[] args)
						throws Throwable {

					String name = method.getName();
					if(name.startsWith("store") && name.endsWith("CommandWithoutCommit"))
						mCommands.add(formatCommand(name, args));
					try {
						return method.invoke(original, args);
					} catch(InvocationTargetException e) {
						throw e.getCause();
					}
				}
			});
	}

	private String formatCommand(String method, Object[] args) {
		StringBuilder result = new StringBuilder("Command ").append(method
			.substring("store".length(), method.length() - "CommandWithoutCommit".length()));
		for(Object arg : args) {
			result.append(' ');
			if(arg == null)
				result.append("none");
			else if(arg instanceof Trust) {
				Trust t = (Trust)arg;
				result.append(label(t.getTruster().getID())).append('@')
					.append(label(t.getTrustee().getID())).append(':').append(t.getValue());
			} else if(arg instanceof Identity)
				result.append(label(((Identity)arg).getID()));
			else
				result.append(arg);
		}
		return result.toString();
	}
}
