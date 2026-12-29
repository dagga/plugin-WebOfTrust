/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static org.junit.Assert.assertTrue;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

import org.junit.Test;

import freenet.crypt.DummyRandomSource;
import freenet.keys.FreenetURI;
import freenet.keys.InsertableClientSSK;
import freenet.support.HexUtil;
import plugins.WebOfTrust.SubscriptionManager.Notification;
import plugins.WebOfTrust.SubscriptionManager.ObjectChangedNotification;
import plugins.WebOfTrust.database.ObjectSet;
import plugins.WebOfTrust.database.Query;
import plugins.WebOfTrust.database.h2.H2Database;
import plugins.WebOfTrust.exceptions.UnknownIdentityException;
import plugins.WebOfTrust.network.input.EditionHint;
import plugins.WebOfTrust.network.input.IdentityDownloader;
import plugins.WebOfTrust.network.input.IdentityDownloaderController;
import plugins.WebOfTrust.tnr.GoldenFiles;
import plugins.WebOfTrust.tnr.IdentityXml;

/**
 * Checks that a changed implementation of the incremental {@link Score} computation does exactly
 * the same as the one of build0022, see GitHub issue #40: It does random changes to random graphs
 * and writes down everything which others can observe, in its order:
 * - all notifications which the {@link SubscriptionManager} stores for its clients,
 * - all commands for the {@link IdentityDownloader}s,
 * - after each change, all Scores in the order in which the database returns them, because this is
 *   also the order in which clients get them.
 *
 * The changes are: Imports of trust lists with added, removed and changed trusts, also ones which
 * are rolled back because they are invalid, or which are not published anymore. Trusts which an
 * {@link OwnIdentity} sets, changes and removes. Creating, deleting and restoring OwnIdentitys.
 *
 * {@link ScoreIncrementalEventsTest} is similar, but it does not check the order of the
 * notifications about Scores, and only changes one trust at a time.
 *
 * The golden file only contains a checksum for each seed. If one is different, compare the
 * transcripts, which are written to the directory given by the system property
 * wot.equivalence.directory. To compare many other seeds between two versions of the code, set
 * wot.equivalence.seeds to their number: Then the checksums are only written to the directory. */
public final class ScoreUpdateEquivalenceTest extends AbstractJUnit4BaseTest {

	private static final String GOLDEN_FILE = "scores/update-equivalence.txt";

	private static final int GOLDEN_SEEDS = 12;

	private static final int CHANGES = 40;

	private WebOfTrust mWoT;

	private Random mChoices;

	private DummyRandomSource mKeys;

	private StringBuilder mTranscript;

	/** How many of the notifications are in the transcript already. */
	private int mNotificationCount;

	/** Insert URIs of the identities which are or were an {@link OwnIdentity}. */
	private List<FreenetURI> mOwnInsertURIs;

	/** Request URIs of all identities, also ones which are not known to the WebOfTrust yet. */
	private List<String> mRequestURIs;

	private long mEdition;

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	@Test public void testSameEvents() throws Exception {
		final int seeds = Integer.getInteger("wot.equivalence.seeds", 0);
		final String directory = System.getProperty("wot.equivalence.directory");
		final StringBuilder checksums = new StringBuilder();
		for(int seed = 1; seed <= (seeds > 0 ? seeds : GOLDEN_SEEDS); ++seed) {
			final String transcript = run(seed);
			if(directory != null)
				GoldenFiles.write(new File(directory, "seed-" + seed + ".txt"), transcript);
			checksums.append("Seed ").append(seed).append(": ")
				.append(HexUtil.bytesToHex(MessageDigest.getInstance("SHA-256")
					.digest(transcript.getBytes(StandardCharsets.UTF_8)))).append('\n');
		}
		if(directory != null)
			GoldenFiles.write(new File(directory, "checksums.txt"), checksums.toString());

		// db4o returns objects in another order, for which there is no rule.
		if(seeds == 0 && mWoT.getDatabase() instanceof H2Database)
			GoldenFiles.assertMatches(GOLDEN_FILE, checksums.toString());
	}

	private String run(int seed) throws Exception {
		if(mWoT != null)
			mWoT.terminate();
		mWoT = constructEmptyWebOfTrust();
		mChoices = new Random(seed);
		mKeys = new DummyRandomSource(seed);
		mTranscript = new StringBuilder();
		mNotificationCount = 0;
		mOwnInsertURIs = new ArrayList<FreenetURI>();
		mRequestURIs = new ArrayList<String>();
		mEdition = 1;

		// Small and large, sparse and dense graphs
		final int identities = 12 + mChoices.nextInt(50);
		final SyntheticTrustGraph graph
			= new SyntheticTrustGraph(identities, 5 + mChoices.nextInt(identities), seed);
		final int own = 1 + mChoices.nextInt(3);
		final int[][] ownTrusts = new int[own * 3][];
		for(int i = 0; i < ownTrusts.length; ++i)
			ownTrusts[i] = new int[] { 1 + i / 3, mChoices.nextInt(6) + (i % 3) * 3, 100 };
		graph.create(mWoT, own, ownTrusts);
		for(OwnIdentity identity : mWoT.getAllOwnIdentities())
			mOwnInsertURIs.add(identity.getInsertURI());
		for(Identity identity : mWoT.getAllIdentities()) {
			mRequestURIs.add(identity.getRequestURI().toString());
			// Otherwise XMLTransformer would not remove the trusts once it isn't published anymore.
			identity.setPublishTrustList(true);
			identity.storeAndCommit();
		}
		for(int i = 0; i < 5; ++i) // Will be created by an import
			mRequestURIs.add(newKey().getURI().toString());

		recordDownloaderCommands();
		final SubscriptionManager manager = mWoT.getSubscriptionManager();
		final UUID client = UUID.nameUUIDFromBytes(new byte[] { 40 });
		manager.subscribeToIdentities(client);
		manager.subscribeToTrusts(client);
		manager.subscribeToScores(client);
		appendNotifications();

		for(int i = 0; i < CHANGES; ++i) {
			change();
			appendNotifications();
			for(Score score : mWoT.getAllScores())
				mTranscript.append("  ").append(format(score)).append('\n');
			assertTrue("Seed " + seed + ", change " + i, mWoT.verifyAndCorrectStoredScores());
		}
		return mTranscript.toString();
	}

	private InsertableClientSSK newKey() {
		return InsertableClientSSK.createRandom(mKeys, WebOfTrustInterface.WOT_NAME);
	}

	private void change() throws Exception {
		final int kind = mChoices.nextInt(100);
		if(kind < 60)
			importTrustList();
		else if(kind < 92)
			changeOwnTrust();
		else {
			final FreenetURI insertURI = mChoices.nextInt(3) == 0 ? newKey().getInsertURI()
				: mOwnInsertURIs.get(mChoices.nextInt(mOwnInsertURIs.size()));
			changeOwnIdentity(insertURI);
		}
	}

	private void importTrustList() throws Exception {
		// Most identities with a low index are trusted.
		final int index
			= (int)(mWoT.getAllIdentities().size() * Math.pow(mChoices.nextDouble(), 2));
		final Identity truster = mWoT.getAllIdentities().get(index);
		final Map<String, Integer> trusts = new LinkedHashMap<String, Integer>();
		for(Trust trust : mWoT.getGivenTrusts(truster))
			trusts.put(trust.getTrustee().getRequestURI().toString(), (int)trust.getValue());

		final boolean publish = mChoices.nextInt(12) != 0;
		final boolean valid = mChoices.nextInt(10) != 0;
		if(mChoices.nextInt(3) != 0) { // Remove some
			final int percent = mChoices.nextInt(100);
			trusts.keySet().removeIf(uri -> mChoices.nextInt(100) < percent);
		}
		if(mChoices.nextInt(3) != 0) { // Change some
			for(Map.Entry<String, Integer> trust : trusts.entrySet()) {
				if(mChoices.nextInt(3) == 0)
					trust.setValue(newTrustValue());
			}
		}
		if(mChoices.nextInt(2) != 0) {
			for(int i = mChoices.nextInt(8); i > 0; --i) {
				final String uri = mRequestURIs.get(mChoices.nextInt(mRequestURIs.size()));
				if(!mWoT.getIdentityByURI(truster.getRequestURI()).getID().equals(
						Identity.IdentityID.constructAndValidateFromURI(new FreenetURI(uri))
							.toString())
						&& !containsKeyOf(trusts, uri))
					trusts.put(uri, newTrustValue());
			}
		}

		mTranscript.append("# ").append(truster.getID()).append(" publishes ")
			.append(publish ? trusts.toString() : "no trust list").append(valid ? "" : " invalid")
			.append('\n');
		final IdentityXml xml
			= new IdentityXml(truster.getNickname() != null ? truster.getNickname() : "x", publish);
		if(publish) {
			for(Map.Entry<String, Integer> trust : trusts.entrySet())
				xml.trust(trust.getKey(), mChoices.nextInt(3), trust.getValue(), "");
			if(!valid)
				xml.trust(newKey().getURI().toString(), 0, 101, "");
		}
		xml.importAs(mWoT, truster.getRequestURI().toString(),
			Math.max(++mEdition, truster.getNextEditionToFetch()));
	}

	/** The edition in the URIs can be different. */
	private static boolean containsKeyOf(Map<String, Integer> trusts, String uri) {
		final String key = uri.substring(0, uri.indexOf('/'));
		return trusts.keySet().stream().anyMatch(other -> other.startsWith(key));
	}

	private int newTrustValue() {
		final int kind = mChoices.nextInt(10);
		return kind < 3 ? -1 - mChoices.nextInt(100) : kind == 3 ? 0 : 1 + mChoices.nextInt(100);
	}

	private void changeOwnTrust() throws Exception {
		final List<OwnIdentity> owns = mWoT.getAllOwnIdentities().toList();
		if(owns.isEmpty())
			return;
		final OwnIdentity truster = owns.get(mChoices.nextInt(owns.size()));
		final List<Trust> trusts = mWoT.getGivenTrusts(truster).toList();
		if(!trusts.isEmpty() && mChoices.nextInt(3) == 0) {
			final Identity trustee = trusts.get(mChoices.nextInt(trusts.size())).getTrustee();
			mTranscript.append("# ").append(truster.getID()).append(" removes the trust to ")
				.append(trustee.getID()).append('\n');
			mWoT.removeTrust(truster.getID(), trustee.getID());
			return;
		}
		final List<Identity> identities = mWoT.getAllIdentities().toList();
		final Identity trustee = identities.get(mChoices.nextInt(identities.size()));
		if(trustee == truster)
			return;
		final int value = newTrustValue();
		mTranscript.append("# ").append(truster.getID()).append(" trusts ").append(trustee.getID())
			.append(" with ").append(value).append('\n');
		mWoT.setTrust(truster.getID(), trustee.getID(), (byte)value, "");
	}

	/** Creates, deletes or restores it. */
	private void changeOwnIdentity(FreenetURI insertURI) throws Exception {
		final Identity identity = getIdentity(insertURI);
		mTranscript.append("# Change OwnIdentity ").append(insertURI.toString()).append('\n');
		if(identity instanceof OwnIdentity)
			mWoT.deleteOwnIdentity(identity.getID());
		else if(identity != null)
			mWoT.restoreOwnIdentity(insertURI);
		else {
			final OwnIdentity created = mWoT.createOwnIdentity(insertURI, "new", true, null);
			mOwnInsertURIs.add(insertURI);
			mRequestURIs.add(created.getRequestURI().toString());
		}
	}

	private Identity getIdentity(FreenetURI insertURI) throws Exception {
		try {
			return mWoT.getIdentityByURI(insertURI);
		} catch(UnknownIdentityException e) {
			return null;
		}
	}

	private void appendNotifications() {
		synchronized(mWoT) {
			final Query query = mWoT.getDatabase().query();
			query.constrain(Notification.class);
			query.descend("mIndex").orderAscending();
			final ObjectSet<Notification> notifications
				= new Persistent.InitializingObjectSet<Notification>(mWoT, query);
			while(mNotificationCount < notifications.size()) {
				final Notification notification = notifications.get(mNotificationCount++);
				mTranscript.append(notification.getClass().getSimpleName());
				if(notification instanceof ObjectChangedNotification) {
					final ObjectChangedNotification change = (ObjectChangedNotification)notification;
					mTranscript.append(' ').append(format(change.getOldObject())).append(" -> ")
						.append(format(change.getNewObject()));
				}
				mTranscript.append('\n');
			}
		}
	}

	private static String format(Object object) {
		if(object == null)
			return "none";
		if(object instanceof Score) {
			final Score score = (Score)object;
			return score.getID() + " value " + score.getScore() + " rank " + score.getRank()
				+ " capacity " + score.getCapacity();
		}
		if(object instanceof Trust) {
			final Trust trust = (Trust)object;
			return trust.getID() + ' ' + trust.getValue() + " edition " + trust.getTrusteeEdition();
		}
		if(object instanceof EditionHint) {
			final EditionHint hint = (EditionHint)object;
			return hint.getSourceIdentity().getID() + '>' + hint.getTargetIdentity().getID() + '@'
				+ hint.getEdition();
		}
		final Identity identity = (Identity)object;
		return identity.getClass().getSimpleName() + ' ' + identity.getID() + ' '
			+ identity.getCurrentEditionFetchState() + '@' + identity.getNextEditionToFetch()
			+ ' ' + identity.getNickname() + ' ' + identity.doesPublishTrustList();
	}

	/** Replaces the first {@link IdentityDownloader} with a proxy which writes the commands to the
	 *  transcript. All downloaders receive the same ones. */
	private void recordDownloaderCommands() throws Exception {
		final Field field = IdentityDownloaderController.class.getDeclaredField("mDownloaders");
		field.setAccessible(true);
		final IdentityDownloader[] downloaders
			= (IdentityDownloader[])field.get(mWoT.getIdentityDownloaderController());
		final IdentityDownloader original = downloaders[0];
		final List<String> hints = new ArrayList<String>();
		downloaders[0] = (IdentityDownloader)Proxy.newProxyInstance(
			IdentityDownloader.class.getClassLoader(), new Class<?>[] { IdentityDownloader.class },
			(proxy, method, args) -> {
				final String name = method.getName();
				if(name.equals("storeNewEditionHintCommandWithoutCommit"))
					hints.add(format(args[0]));
				else {
					// XMLTransformer sends the hints of a trust list in a random order.
					Collections.sort(hints);
					for(String hint : hints)
						mTranscript.append("NewEditionHint ").append(hint).append('\n');
					hints.clear();
					if(name.startsWith("store") || name.startsWith("on")) {
						mTranscript.append(name).append(' ')
							.append(args != null ? format(args[0]) : "").append('\n');
					}
				}
				try {
					return method.invoke(original, args);
				} catch(InvocationTargetException e) {
					throw e.getCause();
				}
			});
	}

}
