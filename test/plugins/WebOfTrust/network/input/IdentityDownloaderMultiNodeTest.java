/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.network.input;

import static java.lang.Thread.sleep;
import static java.util.concurrent.TimeUnit.HOURS;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.MINUTES;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.lang.reflect.Field;
import java.net.MalformedURLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import plugins.WebOfTrust.AbstractMultiNodeTest;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.IdentityInserter;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.Persistent;
import plugins.WebOfTrust.Score;
import plugins.WebOfTrust.Trust;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.exceptions.UnknownIdentityException;
import plugins.WebOfTrust.network.input.IdentityDownloaderFast.IdentityDownloaderFastStatistics;
import plugins.WebOfTrust.network.input.IdentityDownloaderSlow.IdentityDownloaderSlowStatistics;
import plugins.WebOfTrust.tnr.ErrorLogRecorder;
import plugins.WebOfTrust.tnr.XmlSupport;
import plugins.WebOfTrust.util.CurrentTimeUTC;
import plugins.WebOfTrust.util.StopWatch;
import freenet.client.async.ClientContext;
import freenet.client.async.USKManager;
import freenet.client.async.USKRetriever;
import freenet.keys.FreenetURI;
import freenet.node.Node;

/**
 * Tests {@link IdentityDownloaderFast} and {@link IdentityDownloaderSlow} together, with a real
 * small darknet of Freenet {@link Node}s and four {@link WebOfTrust} plugin instances, one
 * {@link OwnIdentity} each, which trust each other in a chain: A → B → C → D.
 * Only A's own WoT is observed; B, C and D are the remote users.
 *
 * This is the multi-node test of Mantis 7047 ("Score stability with the new IdentityDownloaders",
 * GitHub issue #9). Its concern is that "important trust values may be hidden by a flawed order of
 * download": The Scores of a WoT which downloads Identitys in whatever order the downloaders
 * deliver them must equal the Scores of a database rebuilt from the same trust lists.
 *
 * What the test checks:
 * - A downloads B by the USK subscription of the {@link IdentityDownloaderFast} (B is a direct
 *   trustee of an OwnIdentity), and C and D only by the {@link EditionHint}s in the trust lists
 *   of B and C, i.e. by the {@link IdentityDownloaderSlow}: The IdentityDownloaderFast of A must
 *   not subscribe to C and D.
 * - Once converged, A's Scores and Trusts equal those of a fresh database into which the same
 *   identity XMLs were imported in a different order.
 * - A new edition of D with a changed trust list reaches A through hint propagation, within a
 *   bounded time.
 *
 * Hint propagation and re-inserts: The edition hint which an OwnIdentity publishes for a trustee
 * is the last edition of the trustee which its WoT has fetched at the time of the insert
 * (see XMLTransformer.exportOwnIdentity()). Fetching a trustee does not cause the truster to be
 * re-inserted, and the {@link IdentityInserter} re-inserts a changed OwnIdentity only after a
 * delay of 1 hour (3 days if it did not change). Users cannot configure these delays.
 * So for each hop of the chain this test forces the re-insert of the truster once its WoT has
 * fetched the new edition of the trustee: {@link #forceReinsert(int)} uses
 * {@link IdentityInserter#insertNowForUnitTests(String)}. Without that, a new edition of D would
 * reach A only after up to 3 days per hop.
 *
 * Then the test checks that the {@link IdentityDownloaderRandom} finds an edition without hints.
 *
 * Last, the test checks that inserts are recorded without error although the
 * IdentityDownloaderFast usually imports a new edition of an OwnIdentity before the
 * IdentityInserter has noticed the end of its insert, see the end of the test.
 *
 * Every wait of this test is bounded by a timeout, upon which the test fails with a dump of the
 * download state of all WoTs (see {@link #dumpState()}).
 *
 * Determinism: The test used to time out in the full test suite under load, waiting for a USK
 * subscription of an IdentityDownloaderFast to notice a new edition (e.g. "B fetched C@1"), and in
 * earlier versions for the first insert of an OwnIdentity. Both waited for timing-dependent
 * mechanisms of fred, not of WoT:
 * - fred's USK subscriptions learn about a new edition by the ULPRs, i.e. when the insert passes
 *   a node which had requested the key before, or when the node stores the key. If that is missed,
 *   e.g. because the nodes are slow, the subscription polls the next edition only after a random
 *   delay of up to an hour (USKFetcher.sleepTime of fred).
 * - ULPRs also cause "RecentlyFailed": A key which was not found is not requested again for up to
 *   5 minutes, which includes the requests of the insert of edition 0 of a USK, see
 *   {@link #INITIAL_INSERT_TIMEOUT_MS}.
 * So the nodes run without ULPRs (see {@link #isULPRsEnabled()}), and while waiting for a USK
 * subscription to notice an edition the test tells fred of the subscriber's node that the edition
 * exists, see {@link #waitForFetchBySubscription(int, int, long)}. This only replaces fred's
 * polling: The edition reaches WoT only if the IdentityDownloaderFast is subscribed to the USK.
 * The downloads of the IdentityDownloaderSlow do not depend on such timing, they fetch the hinted
 * edition directly, so {@link #waitForFetchByHint(int, int, long)} doesn't help them.
 * What remains timing-dependent is the first insert of the OwnIdentitys, see
 * {@link #INITIAL_INSERT_TIMEOUT_MS}.
 *
 * As explained at {@link AbstractMultiNodeTest}, the Nodes cannot be shut down without killing the
 * JVM, so this class contains a single test. */
public final class IdentityDownloaderMultiNodeTest extends AbstractMultiNodeTest {

	/** Prefix of the progress messages on stdout. */
	private static final String LOG = "IdentityDownloaderMultiNodeTest: ";

	/**
	 * Timeout of waiting for the {@link IdentityInserter} to insert a new edition of an
	 * {@link OwnIdentity}.
	 * The edition is fetchable after a few seconds, but fred reports the success of the insert only
	 * once all redundant blocks are inserted, which took 10 to 80 seconds. */
	private static final long INSERT_TIMEOUT_MS = MINUTES.toMillis(3);

	/**
	 * Timeout of waiting for the first insert of a new {@link OwnIdentity}.
	 * With ULPRs enabled it took 30 seconds to 6 minutes: Before the IdentityInserter can insert
	 * edition 0, fred's USKInserter looks up the latest edition of the USK. The
	 * IdentityDownloaderFast subscribes to every OwnIdentity, so its USK subscription fetches the
	 * same keys at the same time. If they are not found, fred's RecentlyFailed mechanism blocks
	 * further requests for them for 5 minutes (RECENTLY_FAILED_TIME of FailureTable), which
	 * includes the lookup of the insert. A remote USK subscription to the new OwnIdentity has the
	 * same effect. Restarting the insert does not help.
	 * fred only does RecentlyFailed with ULPRs, which this test disables, see
	 * {@link #isULPRsEnabled()}.
	 * Without ULPRs it usually takes 30 to 50 seconds, but in 3 of 11 runs all requests for the
	 * date hint keys of one or two of the USKs still stalled for 5 minutes 15 seconds, the ones of
	 * the USK subscription and the ones of the lookup of the insert, which waits for them. So the
	 * first insert took 6 to 6.5 minutes twice, and once more than this timeout. This is inside fred's
	 * request layer, the logs of fred's USKFetcher and USKInserter do not show why. Inserting with
	 * fred's InsertContext.ignoreUSKDatehints would avoid the lookup of the date hints, but the
	 * IdentityInserter does not do that in production.
	 * {@link #testChainOfTrustIsDownloadedAndScoresAreStable()} still creates all OwnIdentitys at
	 * once, before any Trust, so the first inserts run in parallel.
	 * Notice: The subscription of the IdentityDownloaderFast to new OwnIdentitys may delay their
	 * first insert in production, where ULPRs are enabled. */
	private static final long INITIAL_INSERT_TIMEOUT_MS = MINUTES.toMillis(7);

	/** Timeout of waiting for a WoT to download a single edition of an {@link Identity}.
	 *  Usually takes seconds. */
	private static final long FETCH_TIMEOUT_MS = MINUTES.toMillis(6);

	/** Upper bound for the whole test method, as safety net in addition to the timeouts above. */
	private static final long TEST_TIMEOUT_MS = 30 * 60 * 1000;

	private static final long POLL_INTERVAL_MS = 250;

	/** Interval in which {@link #waitForFetchBySubscription(int, int, long)} tells fred that the
	 *  awaited edition exists. */
	private static final long NUDGE_INTERVAL_MS = 10 * 1000;

	/** Index of the WoT of each OwnIdentity in {@link #getNodes()}. */
	private static final int A = 0, B = 1, C = 2, D = 3;

	private static final String[] LABELS = { "A", "B", "C", "D" };

	private final WebOfTrust[] mWoTs = new WebOfTrust[LABELS.length];

	/** The OwnIdentity of each WoT, as clone(): Only use it for its ID and URIs. */
	private final OwnIdentity[] mOwnIdentities = new OwnIdentity[LABELS.length];

	/** Labels of all identities by ID, for {@link #dumpState()} and the Score dumps. */
	private final Map<String, String> mLabelsByID = Collections.synchronizedMap(
		new HashMap<String, String>());


	@Override public int getNodeCount() {
		// AbstractMultiNodeTest suggests 10 nodes for networking, but we use one per WoT:
		// - With 4 nodes every insert passes all nodes, so the USK subscriptions of the
		//   IdentityDownloaderFast usually notice a new edition within seconds.
		//   With 10 nodes, in an earlier version of this test, the IdentityDownloaderFast of C did
		//   not find D@0 within 3 minutes after its insert: fred polls USK subscriptions with an
		//   increasing random delay of up to an hour, so the test depended on luck.
		//   waitForFetchBySubscription() now removes that dependency.
		// - Fewer nodes connect faster at startup.
		return LABELS.length;
	}

	@Override public int getWoTCount() {
		return LABELS.length;
	}

	/** Disables the ULPRs of fred, see the class-level JavaDoc. */
	@Override public boolean isULPRsEnabled() {
		return false;
	}

	@Override public boolean shouldTerminateAllWoTThreads() {
		// We test the downloaders' own threads.
		return false;
	}

	@Override public String getDetailedLogLevel() {
		// MINOR logging of the downloaders allows debugging failures of this test from its stdout.
		return "freenet:NONE,"
		     + "plugins.WebOfTrust.IdentityInserter:DEBUG,"
		     + "plugins.WebOfTrust.network.input.IdentityDownloaderFast:MINOR,"
		     + "plugins.WebOfTrust.network.input.IdentityDownloaderRandom:MINOR,"
		     + "plugins.WebOfTrust.network.input.IdentityDownloaderSlow:MINOR";
	}

	/** Records the error which {@link OwnIdentity}.onInserted() logs if it fails, see the end of
	 *  {@link #testChainOfTrustIsDownloadedAndScoresAreStable()}. */
	private final ErrorLogRecorder mErrors = new ErrorLogRecorder();

	@After public void uninstallErrorLogRecorder() {
		mErrors.uninstall();
	}

	@Before public void setUp() throws MalformedURLException, UnknownIdentityException {
		mErrors.install();

		// The seed identities would cause downloads unrelated to this test which compete with it
		// for network bandwidth and would also be part of the Scores of A.
		deleteSeedIdentities();

		Node[] nodes = getNodes();
		for(int i = 0; i < mWoTs.length; ++i)
			mWoTs[i] = getWebOfTrust(nodes[i]);
	}

	@Test(timeout = TEST_TIMEOUT_MS)
	public void testChainOfTrustIsDownloadedAndScoresAreStable() throws Exception {
		StopWatch total = new StopWatch();

		// Phase 1: Create the OwnIdentitys without any Trust, so the initial inserts run in parallel
		// and no USK subscription of another WoT delays them. See INITIAL_INSERT_TIMEOUT_MS.
		
		for(int i = 0; i < LABELS.length; ++i)
			createOwnIdentity(i);
		for(int i = 0; i < LABELS.length; ++i)
			waitForInsert(i, 0);
		
		// Phase 2: Set up the Trusts A → B → C → D. The IdentityDownloaderFast of each truster
		// subscribes to its trustee and downloads edition 0, which has no Trusts yet.
		// Subscribing now, while each USK has an edition, is important: The subscriptions then
		// notice new editions within seconds. A subscription started after an edition was looked up
		// in vain can miss it for 5 minutes, see INITIAL_INSERT_TIMEOUT_MS.
		
		setTrust(C, D);
		setTrust(B, C);
		setTrust(A, B);
		waitForFetchBySubscription(C, D, 0);
		waitForFetchBySubscription(B, C, 0);
		waitForFetchBySubscription(A, B, 0);
		
		// Propagate the edition hints to B's trust list: The edition hint for a trustee is only
		// published once the truster's WoT has fetched the trustee, so the truster has to be
		// re-inserted after that.
		long editionOfC = forceReinsert(C); // Now with the hint for D@0
		waitForFetchBySubscription(B, C, editionOfC);
		long editionOfB = forceReinsert(B); // Now with the hint for C@editionOfC
		
		// Phase 3: A must download B by IdentityDownloaderFast, and C and D by
		// IdentityDownloaderSlow, as soon as the edition of B with the hint for C is available.
		
		long convergence = System.nanoTime();
		waitForFetchBySubscription(A, B, editionOfB);
		waitForFetchByHint(A, C, editionOfC);
		waitForFetchByHint(A, D, 0);
		System.out.println(LOG + "A has downloaded B, C and D! Time: "
			+ NANOSECONDS.toMillis(System.nanoTime() - convergence) + " ms");

		assertDownloadedBySlowOnly();
		assertScoresEqualRebuiltDatabase();

		// Phase 4: A new edition of D with a changed trust list must reach A by hint propagation:
		// C fetches D by USK subscription and re-inserts itself with the new hint for D, B fetches
		// C and re-inserts itself with the new hint for C, A fetches B by USK subscription and the
		// new editions of C and D by their hints.

		StopWatch propagation = new StopWatch();
		String idOfE = addTrustOfDToNewIdentityE();
		long editionOfD = forceReinsert(D);
		waitForFetchBySubscription(C, D, editionOfD);
		editionOfC = forceReinsert(C);
		waitForFetchBySubscription(B, C, editionOfC);
		editionOfB = forceReinsert(B);
		waitForFetchBySubscription(A, B, editionOfB);
		waitForFetchByHint(A, C, editionOfC);
		waitForFetchByHint(A, D, editionOfD);
		System.out.println(LOG + "New edition of D has reached A! Time: " + propagation);

		WebOfTrust wotA = mWoTs[A];
		synchronized(wotA) {
			Trust t = wotA.getTrust(mOwnIdentities[D].getID(), idOfE);
			assertEquals("A must have imported the changed trust list of D",
				E_TRUST_VALUE, t.getValue());
		}
		assertDownloadedBySlowOnly();
		assertScoresEqualRebuiltDatabase();

		assertRandomSubscriptionFindsEditionWithoutHint();

		System.out.println(LOG + "Test finished! Total time: " + total);
		printNodeStatistics();

		// The IdentityDownloaderFast subscribes to every OwnIdentity, and its USK subscription
		// usually imports the new edition of the OwnIdentity a few seconds before the insert of
		// all blocks finished and IdentityInserter.onSuccess() calls OwnIdentity.onInserted().
		// onInserted() used to fail then: It logged "onFetched() failed in onInserted()" and its
		// assert(false) prevented the commit of the last insert date. waitForInsert() checks that
		// the insert date was stored, this checks that no error was logged.
		System.out.println(LOG + "Editions imported before the insert finished: "
			+ mFetchedBeforeInserted);
		List<String> insertErrors = new ArrayList<String>();
		for(String e : mErrors.takeMessages()) {
			if(e.startsWith("OwnIdentity: ") || e.startsWith("IdentityInserter: "))
				insertErrors.add(e);
		}
		assertEquals(new ArrayList<String>(), insertErrors);
	}

	/**
	 * Phase 5 (GitHub issue #28): A must download a new edition of D although no one publishes a hint
	 * about it: C and B are not inserted again. The {@link IdentityDownloaderRandom} of A must find it
	 * when its first round starts. */
	private void assertRandomSubscriptionFindsEditionWithoutHint() throws Exception {
		long editionOfD = forceReinsert(D);
		waitForFetchBySubscription(C, D, editionOfD);
		IdentityDownloaderRandom random
			= mWoTs[A].getIdentityDownloaderController().getIdentityDownloaderRandom();
		synchronized(mWoTs[A]) {
			assertEquals("There must be no hint which A could have got", editionOfD - 1,
				mWoTs[A].getIdentityByID(mOwnIdentities[D].getID()).getLastFetchedEdition());
		}
		assertEquals(0, random.new IdentityDownloaderRandomStatistics().mRunningDownloads);
		random.startRoundForUnitTests();
		assertEquals("Must subscribe to C and D", 2,
			random.new IdentityDownloaderRandomStatistics().mRunningDownloads);
		// No nudge: The new subscription must find it on its own. It also must get it if fred holds
		// it back, see FoundEditionsChecker, which then takes up to two minutes.
		waitForFetchByHint(A, D, editionOfD);
		IdentityDownloaderRandom.IdentityDownloaderRandomStatistics s
			= random.new IdentityDownloaderRandomStatistics();
		assertTrue(s.mDownloadedEditions >= 1);
		assertEquals(0, s.mDownloadProcessingFailures);
	}

	/** Trust value which D gives to E in phase 4 of the test. */
	private static final byte E_TRUST_VALUE = 50;

	/**
	 * Creates the {@link OwnIdentity} of the WoT with the given index.
	 * Disables publishing of introduction puzzles to keep the network load low.
	 * The {@link IdentityInserter} starts the initial insert at once. */
	private void createOwnIdentity(int wotIndex) throws Exception {
		WebOfTrust wot = mWoTs[wotIndex];
		// synchronized & clone() as workaround for
		// https://bugs.freenetproject.org/view.php?id=6247
		synchronized(wot) {
			OwnIdentity o = wot.createOwnIdentity(LABELS[wotIndex], true, null).clone();
			mOwnIdentities[wotIndex] = o;
			mLabelsByID.put(o.getID(), LABELS[wotIndex]);
			wot.setPublishIntroductionPuzzles(o.getID(), false);
		}
		System.out.println(LOG + "Created OwnIdentity " + LABELS[wotIndex]);
	}

	/** Makes the OwnIdentity of the WoT with index truster trust the OwnIdentity of the WoT with
	 *  index trustee with a value of 100. */
	private void setTrust(int truster, int trustee) throws Exception {
		WebOfTrust wot = mWoTs[truster];
		OwnIdentity t = mOwnIdentities[trustee];
		synchronized(wot) {
			wot.addIdentity(t.getRequestURI().toString());
			wot.setTrust(mOwnIdentities[truster].getID(), t.getID(), (byte)100, "Chain");
		}
		System.out.println(LOG + LABELS[truster] + " trusts " + LABELS[trustee]);
	}

	/** Phase 4: Makes D trust a new identity E which is never inserted. Returns the ID of E. */
	private String addTrustOfDToNewIdentityE() throws Exception {
		WebOfTrust wotD = mWoTs[D];
		FreenetURI uriOfE = getRandomRequestURI();
		synchronized(wotD) {
			Identity e = wotD.addIdentity(uriOfE.toString());
			mLabelsByID.put(e.getID(), "E");
			wotD.setTrust(mOwnIdentities[D].getID(), e.getID(), E_TRUST_VALUE, "Phase 4");
			return e.getID();
		}
	}

	/**
	 * Makes the {@link IdentityInserter} of the given WoT insert a new edition of its
	 * {@link OwnIdentity} now, and waits until it is inserted.
	 *
	 * The IdentityInserter re-inserts an OwnIdentity only if it changed and the change is 1 hour
	 * old, or the last insert is 3 days old (see IdentityInserter.iterate() and
	 * {@link OwnIdentity#needsInsert()}), and fetching a trustee does not count as a change.
	 * {@link IdentityInserter#insertNowForUnitTests(String)} pretends that the last insert
	 * happened long enough ago and wakes up the IdentityInserter.
	 * The XML of the insert is exported at the time of the insert, so it contains the edition
	 * hints of all trustees which the WoT has fetched by then.
	 *
	 * Must only be called when no insert of the OwnIdentity is running: IdentityInserter.iterate()
	 * would abort it.
	 *
	 * @return The new edition. */
	private long forceReinsert(int wotIndex) throws Exception {
		WebOfTrust wot = mWoTs[wotIndex];
		String id = mOwnIdentities[wotIndex].getID();
		long newEdition;

		synchronized(wot) {
			OwnIdentity o = wot.getOwnIdentityByID(id);
			assertTrue("The OwnIdentity must have been inserted already",
				o.getLastInsertDate().after(new Date(0)));
			newEdition = o.getLastFetchedEdition() + 1;
		}

		System.out.println(LOG + "Forcing re-insert of " + LABELS[wotIndex] + "@" + newEdition);
		wot.getIdentityInserter().insertNowForUnitTests(id);
		waitForInsert(wotIndex, newEdition);
		return newEdition;
	}

	/** Waits until the {@link OwnIdentity} of the given WoT is inserted at the given edition. */
	private void waitForInsert(final int wotIndex, final long edition) throws Exception {
		final WebOfTrust wot = mWoTs[wotIndex];
		final String id = mOwnIdentities[wotIndex].getID();
		final Date notBefore = new Date(CurrentTimeUTC.getInMillis() - HOURS.toMillis(1));
		waitFor(LABELS[wotIndex] + "@" + edition + " inserted",
			edition == 0 ? INITIAL_INSERT_TIMEOUT_MS : INSERT_TIMEOUT_MS,
			new Condition() { @Override public boolean isTrue() throws Exception {
				synchronized(wot) {
					OwnIdentity o = wot.getOwnIdentityByID(id);
					// The edition of an OwnIdentity is marked as fetched by onInserted(), and
					// also when the IdentityDownloaderFast fetches it before the insert finished.
					// So also check the date, which only onInserted() sets.
					boolean fetched = o.getLastFetchedEdition() >= edition;
					boolean inserted = o.getLastInsertDate().after(notBefore);
					// Edition 0 is marked as fetched since the creation of the OwnIdentity.
					if(fetched && !inserted && edition > 0) {
						String race = LABELS[wotIndex] + "@" + edition;
						if(!mFetchedBeforeInserted.contains(race)) {
							mFetchedBeforeInserted.add(race);
							System.out.println(LOG + "Fetched before inserted: " + race);
						}
					}
					return fetched && inserted;
				}
			}});
	}

	/**
	 * The editions of OwnIdentitys which {@link #waitForInsert(int, long)} observed as imported
	 * from the network before IdentityInserter.onSuccess() called OwnIdentity.onInserted().
	 * See {@link #testChainOfTrustIsDownloadedAndScoresAreStable()}. */
	private final List<String> mFetchedBeforeInserted
		= Collections.synchronizedList(new ArrayList<String>());

	/**
	 * Waits until the WoT with index fetcher has downloaded and successfully imported the given
	 * edition (or a later one) of the OwnIdentity of the WoT with index fetched, which its
	 * IdentityDownloaderSlow downloads by an {@link EditionHint}. */
	private void waitForFetchByHint(int fetcher, int fetched, long edition) throws Exception {
		waitForFetch(fetcher, fetched, edition, null);
	}

	/**
	 * Same as {@link #waitForFetchByHint(int, int, long)} for an edition which the
	 * IdentityDownloaderFast of the fetcher downloads by its USK subscription.
	 * Every {@link #NUDGE_INTERVAL_MS} it tells fred of the fetcher's node that the edition exists
	 * by {@link USKManager#hintUpdate(FreenetURI, ClientContext)}, as fred's USK subscriptions
	 * notice new editions only by chance without ULPRs, see the class-level JavaDoc.
	 * The hint makes the node fetch the block of the edition, and the USK subscription is notified
	 * when it is stored.
	 * The hint is only given once the IdentityDownloaderFast is subscribed to a USK edition which
	 * is not newer than the awaited one, so the test still fails if it doesn't subscribe.
	 * Giving it before would even prevent the download: If fred knows an edition already when the
	 * subscription to that same edition starts, it does not pass it to the subscription
	 * (USKManager.subscribe() only calls onFoundEdition() for newer editions). */
	private void waitForFetchBySubscription(final int fetcher, final int fetched,
			final long edition) throws Exception {

		final Node node = getNodes()[fetcher];
		final FreenetURI uri = mOwnIdentities[fetched].getRequestURI().setSuggestedEdition(edition);
		final String id = mOwnIdentities[fetched].getID();
		final IdentityDownloaderController controller
			= mWoTs[fetcher].getIdentityDownloaderController();
		final Field downloadsField = IdentityDownloaderFast.class.getDeclaredField("mDownloads");
		downloadsField.setAccessible(true);
		waitForFetch(fetcher, fetched, edition, new Runnable() { @Override public void run() {
			try {
				USKRetriever subscription;
				synchronized(controller) {
					subscription = (USKRetriever)((Map<?, ?>)downloadsField.get(
						controller.getIdentityDownloaderFast())).get(id);
				}
				if(subscription == null
						|| subscription.getOriginalUSK().suggestedEdition > edition) {
					return;
				}
				node.clientCore.uskManager.hintUpdate(uri, node.clientCore.clientContext);
			} catch(MalformedURLException | IllegalAccessException e) {
				throw new RuntimeException(e);
			}
		}});
	}

	/** @param nudge If non-null, is run at the beginning and then every
	 *      {@link #NUDGE_INTERVAL_MS} while waiting. */
	private void waitForFetch(final int fetcher, final int fetched, final long edition,
			Runnable nudge) throws Exception {

		final WebOfTrust wot = mWoTs[fetcher];
		final String id = mOwnIdentities[fetched].getID();
		waitFor(LABELS[fetcher] + " fetched " + LABELS[fetched] + "@" + edition, FETCH_TIMEOUT_MS,
			nudge, new Condition() { @Override public boolean isTrue() throws Exception {
				synchronized(wot) {
					try {
						return wot.getIdentityByID(id).getLastFetchedMaybeValidEdition()
							>= edition;
					} catch(UnknownIdentityException e) {
						return false;
					}
				}
			}});
	}

	private interface Condition {
		boolean isTrue() throws Exception;
	}

	/** Waits until the given condition is true, and fails with {@link #dumpState()} if that takes
	 *  longer than the given timeout. Does not keep any lock while sleeping. */
	private void waitFor(String what, long timeoutMs, Condition condition) throws Exception {
		waitFor(what, timeoutMs, null, condition);
	}

	/** @param nudge If non-null, is run when starting to wait and then every
	 *      {@link #NUDGE_INTERVAL_MS} while the condition is false. */
	private void waitFor(String what, long timeoutMs, Runnable nudge, Condition condition)
			throws Exception {

		System.out.println(LOG + "Waiting for: " + what + " ...");
		// Not StopWatch: Its getNanos() and toString() stop it.
		long start = System.nanoTime();
		long lastNudge = 0;
		int nudges = 0; // Number of runs of the nudge, which may decide not to do anything.
		while(!condition.isTrue()) {
			if(nudge != null && (nudges == 0
					|| System.nanoTime() - lastNudge > MILLISECONDS.toNanos(NUDGE_INTERVAL_MS))) {
				nudge.run();
				lastNudge = System.nanoTime();
				++nudges;
			}
			if(System.nanoTime() - start > MILLISECONDS.toNanos(timeoutMs)) {
				String state = dumpState();
				System.out.println(LOG + "TIMEOUT waiting for: " + what + "\n" + state);
				fail("Timeout after " + timeoutMs + " ms waiting for: " + what + "\n" + state);
			}
			sleep(POLL_INTERVAL_MS);
		}
		System.out.println(LOG + "Done: " + what + "; Time: "
			+ NANOSECONDS.toMillis(System.nanoTime() - start) + " ms"
			+ (nudge != null ? "; Nudges: " + nudges : ""));
	}

	/**
	 * Requirement of Mantis 7047 / issue #9: A must download its direct trustee B by the
	 * {@link IdentityDownloaderFast}, and the identities C, D and E of rank >= 2 only by
	 * {@link EditionHint}s, i.e. by the {@link IdentityDownloaderSlow}.
	 * The IdentityDownloaderFast subscribes to the OwnIdentity A (for
	 * {@link WebOfTrust#restoreOwnIdentity(FreenetURI)}) and its direct trustee B only. */
	private void assertDownloadedBySlowOnly() {
		IdentityDownloaderController controller = mWoTs[A].getIdentityDownloaderController();
		IdentityDownloaderFastStatistics fast
			= controller.getIdentityDownloaderFast().new IdentityDownloaderFastStatistics();
		IdentityDownloaderSlowStatistics slow
			= controller.getIdentityDownloaderSlow().new IdentityDownloaderSlowStatistics();

		System.out.println(LOG + "Statistics of A: " + toString(fast) + "; " + toString(slow));

		assertEquals("IdentityDownloaderFast of A must only subscribe to A and B",
			2, fast.mRunningDownloads + fast.mScheduledForStartingDownloads);
		// C and D at least once each. A cannot get them in another way as the above shows.
		assertTrue("IdentityDownloaderSlow of A must have downloaded C and D",
			slow.mSucceededDownloads >= 2);
	}

	/**
	 * Requirement of Mantis 7047 / issue #9: The Scores (and Trusts) of A must equal those of a
	 * database rebuilt from the same trust lists, imported in a different order.
	 *
	 * The rebuilt databases are offline WoTs which contain the OwnIdentity A with the same keys and
	 * its Trust to B. The current XMLs of B, C and D are exported from their own WoTs: They differ
	 * from the editions which A has downloaded at most in the edition hints, which do not affect
	 * Scores; this is ensured by checking that A has the current trust lists.
	 * They are imported in forward and in reverse order: The import of an XML is only possible
	 * once the identity is known, so the reverse order needs three passes.
	 *
	 * Also checks {@link WebOfTrust#verifyAndCorrectStoredScores()} upon A's live database. */
	private void assertScoresEqualRebuiltDatabase() throws Exception {
		WebOfTrust wotA = mWoTs[A];
		OwnIdentity a = mOwnIdentities[A];

		List<Integer> order = new ArrayList<Integer>(Arrays.asList(B, C, D));
		Map<Integer, String> xmls = new HashMap<Integer, String>();
		Map<Integer, Long> editions = new HashMap<Integer, Long>();
		for(int i : order) {
			WebOfTrust wot = mWoTs[i];
			String givenTrusts;
			synchronized(wot) {
				OwnIdentity o = wot.getOwnIdentityByID(mOwnIdentities[i].getID());
				System.out.println(LOG + LABELS[i] + ": edition " + o.getRawEdition()
					+ " " + o.getCurrentEditionFetchState()
					+ ", last change " + o.getLastChangeDate().getTime()
					+ ", last insert " + o.getLastInsertDate().getTime()
					+ ", last fetched " + o.getLastFetchedDate().getTime()
					+ ", needsInsert " + o.needsInsert());
				xmls.put(i, XmlSupport.exportOwnIdentity(wot, o));
				editions.put(i, o.getLastFetchedEdition());
				givenTrusts = dumpGivenTrusts(wot, o);
			}
			synchronized(wotA) {
				Identity remote = wotA.getIdentityByID(mOwnIdentities[i].getID());
				assertEquals("A must have the latest edition of " + LABELS[i],
					(long)editions.get(i), remote.getLastFetchedMaybeValidEdition());
				// Ensures the exported XML equals the downloaded one in what matters for Scores.
				assertEquals("A must have the current trust list of " + LABELS[i],
					givenTrusts, dumpGivenTrusts(wotA, remote));
			}
		}

		String expectedScores;
		String expectedTrusts;
		synchronized(wotA) {
			expectedScores = dumpScores(wotA);
			expectedTrusts = dumpTrusts(wotA);
		}
		System.out.println(LOG + "Scores of A:\n" + expectedScores);
		assertTrue("Stored Scores of A must be correct", wotA.verifyAndCorrectStoredScores());

		for(boolean reverse : new boolean[] { false, true }) {
			List<Integer> o = new ArrayList<Integer>(order);
			if(reverse)
				Collections.reverse(o);

			WebOfTrust rebuilt = constructEmptyWebOfTrust();
			try {
				rebuilt.createOwnIdentity(a.getInsertURI(), LABELS[A], true, null);
				rebuilt.addIdentity(mOwnIdentities[B].getRequestURI().toString());
				rebuilt.setTrust(a.getID(), mOwnIdentities[B].getID(), (byte)100, "Chain");

				Set<Integer> imported = new HashSet<Integer>();
				int passes = 0;
				boolean progress;
				do {
					++passes;
					progress = false;
					for(int i : o) {
						if(imported.contains(i))
							continue;
						String id = mOwnIdentities[i].getID();
						Identity identity;
						try {
							identity = rebuilt.getIdentityByID(id);
						} catch(UnknownIdentityException e) {
							continue; // Not known yet, the XML of its truster comes later.
						}
						if(!rebuilt.shouldFetchIdentity(identity))
							continue;

						FreenetURI uri = mOwnIdentities[i].getRequestURI()
							.setSuggestedEdition(editions.get(i));
						XmlSupport.importIdentity(rebuilt, uri, xmls.get(i));
						imported.add(i);
						progress = true;
					}
				} while(progress);

				assertEquals("All XMLs must be importable, order: " + o, order.size(),
					imported.size());
				List<String> labels = new ArrayList<String>();
				for(int i : o)
					labels.add(LABELS[i]);
				System.out.println(LOG + "Rebuilt database in order " + labels + " with " + passes
					+ " passes");
				synchronized(rebuilt) {
					assertEquals("Scores must not depend on the order of download, order: " + o,
						expectedScores, dumpScores(rebuilt));
					assertEquals("Trusts must not depend on the order of download, order: " + o,
						expectedTrusts, dumpTrusts(rebuilt));
				}
			} finally {
				rebuilt.terminate();
			}
		}
	}

	/** Must be called while synchronized on the wot. */
	private String dumpScores(WebOfTrust wot) {
		List<String> lines = new ArrayList<String>();
		for(Score s : wot.getAllScores()) {
			lines.add(label(s.getTruster()) + " -> " + label(s.getTrustee())
				+ ": value " + s.getValue() + ", rank " + s.getRank()
				+ ", capacity " + s.getCapacity());
		}
		Collections.sort(lines);
		return join(lines);
	}

	/** Must be called while synchronized on the wot. */
	private String dumpTrusts(WebOfTrust wot) {
		List<String> lines = new ArrayList<String>();
		for(Trust t : wot.getAllTrusts())
			lines.add(label(t.getTruster()) + " -> " + label(t.getTrustee()) + ": " + t.getValue());
		Collections.sort(lines);
		return join(lines);
	}

	/** Must be called while synchronized on the wot. */
	private String dumpGivenTrusts(WebOfTrust wot, Identity truster) {
		List<String> lines = new ArrayList<String>();
		for(Trust t : wot.getGivenTrusts(truster))
			lines.add(label(t.getTrustee()) + ": " + t.getValue());
		Collections.sort(lines);
		return join(lines);
	}

	private String label(Identity i) {
		String label = mLabelsByID.get(i.getID());
		return label != null ? label : ("unknown " + i.getID());
	}

	private static String join(List<String> lines) {
		StringBuilder sb = new StringBuilder();
		for(String line : lines)
			sb.append(line).append('\n');
		return sb.toString();
	}

	/**
	 * For debugging timeouts: The edition and fetch state of all identities of all WoTs, the
	 * pending {@link EditionHint}s, and the statistics of the downloaders. */
	private String dumpState() {
		StringBuilder sb = new StringBuilder();
		for(int w = 0; w < mWoTs.length; ++w) {
			WebOfTrust wot = mWoTs[w];
			IdentityDownloaderController controller = wot.getIdentityDownloaderController();
			IdentityDownloaderSlow slowDownloader = controller.getIdentityDownloaderSlow();
			sb.append("WoT ").append(LABELS[w]).append(":\n");
			synchronized(wot) {
				for(Identity i : wot.getAllIdentities()) {
					sb.append("    ").append(label(i))
					  .append(": edition ").append(i.getRawEdition())
					  .append(" ").append(i.getCurrentEditionFetchState())
					  .append(", latest hint ").append(i.getLatestEditionHint());
					if(i instanceof OwnIdentity) {
						sb.append(", last insert ")
						  .append(((OwnIdentity)i).getLastInsertDate().getTime());
					}
					sb.append('\n');
				}
				synchronized(controller) {
				synchronized(Persistent.transactionLock(wot.getDatabase())) {
					for(EditionHint h : slowDownloader.getQueue()) {
						sb.append("    Hint: ").append(label(h.getSourceIdentity())).append(" -> ")
						  .append(label(h.getTargetIdentity())).append("@").append(h.getEdition())
						  .append('\n');
					}
				}}
			}
			sb.append("    ").append(
				toString(controller.getIdentityDownloaderFast().new IdentityDownloaderFastStatistics()))
			  .append('\n');
			sb.append("    ").append(
				toString(slowDownloader.new IdentityDownloaderSlowStatistics()))
			  .append('\n');
		}
		return sb.toString();
	}

	private static String toString(IdentityDownloaderFastStatistics s) {
		return "Fast: running " + s.mRunningDownloads
		     + ", to start " + s.mScheduledForStartingDownloads
		     + ", to stop " + s.mScheduledForStoppingDownloads
		     + ", downloaded editions " + s.mDownloadedEditions
		     + ", processing failures " + s.mDownloadProcessingFailures;
	}

	private static String toString(IdentityDownloaderSlowStatistics s) {
		return "Slow: queued " + s.mQueuedDownloads
		     + ", running " + s.mRunningDownloads
		     + ", succeeded " + s.mSucceededDownloads
		     + ", skipped " + s.mSkippedDownloads
		     + ", failed temporarily " + s.mFailedTemporarilyDownloads
		     + ", failed permanently " + s.mFailedPermanentlyDownloads
		     + ", data not found " + s.mDataNotFoundDownloads;
	}
}
