/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr.fcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.Identity.FetchState;
import plugins.WebOfTrust.IdentityFileProcessor;
import plugins.WebOfTrust.IdentityFileQueue.IdentityFileStream;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.XMLTransformer;
import plugins.WebOfTrust.database.Database;
import plugins.WebOfTrust.database.DatabaseListener;
import plugins.WebOfTrust.database.h2.H2Database;
import plugins.WebOfTrust.tnr.IdentityXml;
import plugins.WebOfTrust.tnr.Keys;
import freenet.keys.FreenetURI;

/**
 * Non-regression test (TNR): If the queue of downloaded files is long then WoT imports several of
 * them in one transaction. The result must be the same as with one transaction for each file:
 * identities, trusts, Scores, commands to the downloaders, edition hints, and the notifications of
 * clients, with H2 including their order. This also applies if some of the files cannot be imported, or if a
 * transaction fails. */
public final class BatchImportTest extends AbstractJUnit4BaseTest {

	/** More than are necessary for sharing transactions. */
	private static final int FILES = 30;

	private static final int IDENTITIES = 40;

	private static final int ROUNDS = 6;

	/** A file which was downloaded. */
	private static final class Download {
		final FreenetURI mURI;
		final byte[] mXML;

		Download(NamedNetwork network, String name, long edition, String xml) throws Exception {
			mURI = new FreenetURI(IdentityXml.uriWithEdition(network.requestURI(name), edition));
			mXML = xml.getBytes(StandardCharsets.UTF_8);
		}
	}

	/** A WebOfTrust with a client which is subscribed to everything. */
	private static final class Node {
		final WebOfTrust mWoT;
		final NamedNetwork mNetwork;
		final DownloaderHook mHook;
		final EventRecorder mClient;
		final AtomicInteger mCommits = new AtomicInteger();
		/** See {@link #keepPublishersInMemory()}. */
		final List<Identity> mPublishers = new ArrayList<Identity>();

		Node(WebOfTrust wot) throws Exception {
			mWoT = wot;
			mNetwork = new NamedNetwork(wot);
			mNetwork.createOwn("O", Keys.INSERT_O);
			mNetwork.createOwn("A", Keys.INSERT_A);
			for(int i = 0; i < IDENTITIES; ++i) {
				if(i < IDENTITIES / 2)
					mNetwork.add(List.of("I" + i));
				else
					mNetwork.declare("I" + i); // Will be created by a trust list
			}
			for(int i = 0; i < IDENTITIES / 4; ++i)
				mNetwork.setTrust(i % 3 != 0 ? "O" : "A", "I" + i, 100 - i);
			mHook = new DownloaderHook(wot);
			mClient = new EventRecorder(mNetwork);
			wot.getDatabase().addListener(new DatabaseListener() {
				@Override public void afterCommit() {
					mCommits.incrementAndGet();
				}
			});
		}

		void importSeparately(List<Download> files) {
			for(Download file : files) {
				mWoT.getXMLTransformer().importIdentity(file.mURI,
					new ByteArrayInputStream(file.mXML));
			}
		}

		/** @return The number of transactions. */
		int importFromQueue(List<Download> files) throws Exception {
			for(Download file : files) {
				mWoT.getIdentityFileQueue().add(new IdentityFileStream(file.mURI,
					new ByteArrayInputStream(file.mXML)));
			}
			mCommits.set(0);
			// Not public because only its thread may call it.
			Method process = IdentityFileProcessor.class.getDeclaredMethod("processQueue");
			process.setAccessible(true);
			process.invoke(mWoT.getIdentityFileProcessor());
			assertEquals(0, mWoT.getIdentityFileQueue().getSize());
			return mCommits.get();
		}

		/** A rollback does not revert objects which are in use, so the import must do that. Otherwise
		 *  they would seem to have the new edition already when the file is imported again. */
		void keepPublishersInMemory() throws Exception {
			for(int i = 0; i < IDENTITIES / 4; ++i)
				mPublishers.add(mNetwork.get("I" + i));
		}

		String dump() throws Exception {
			return ImportAtomicityTest.dumpEverything(mNetwork);
		}
	}

	private WebOfTrust mWoT;

	private Node mNode;

	/** Imports each file in a transaction of its own. */
	private Node mReference;

	@Before public void setUp() throws Exception {
		mWoT = constructEmptyWebOfTrust();
		mNode = new Node(mWoT);
		mReference = new Node(constructEmptyWebOfTrust());
	}

	@After public void tearDown() {
		mReference.mWoT.terminate();
	}

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	private void assertSameResult(String message) throws Exception {
		assertEquals(message, mReference.dump(), mNode.dump());
		List<String> expected = mReference.mClient.takeEvents();
		List<String> events = mNode.mClient.takeEvents();
		if(!(mWoT.getDatabase() instanceof H2Database)) {
			// The order in which db4o returns the trusts of an identity depends on the addresses in
			// its file, see ReplyOrderTest. So even two nodes which both import each file separately
			// send the events of a file in a different order.
			expected = netChanges(expected);
			events = netChanges(events);
		}
		assertEquals(message, String.join("\n", expected), String.join("\n", events));
		assertTrue(message, mWoT.verifyAndCorrectStoredScores());
	}

	/** @return For each object the state before its first event and the one after its last event. */
	private static List<String> netChanges(List<String> events) {
		final Map<String, String> before = new TreeMap<String, String>();
		final Map<String, String> after = new HashMap<String, String>();
		for(String event : events) {
			final int endOfObject = event.indexOf(": ");
			final int arrow = event.lastIndexOf(" -> ");
			final String object = event.substring(0, endOfObject);
			before.putIfAbsent(object, event.substring(endOfObject, arrow));
			after.put(object, event.substring(arrow));
		}
		final List<String> result = new ArrayList<String>();
		for(String object : before.keySet())
			result.add(object + before.get(object) + after.get(object));
		return result;
	}

	private Download randomDownload(Random random, long edition, boolean allowBroken)
			throws Exception {
		final int publisher = random.nextInt(IDENTITIES + 1) - 1;
		final boolean isOwn = publisher == -1;
		// Sometimes an obsolete edition.
		final long fileEdition = random.nextInt(10) != 0 ? edition : edition / 2;
		final int kind = random.nextInt(allowBroken ? 20 : 17);
		final IdentityXml xml = new IdentityXml("Publisher", isOwn || kind != 0);
		xml.context("Context" + random.nextInt(3));
		xml.property("Property", "" + random.nextInt(3));
		if(kind != 0) {
			final List<Integer> trustees = new ArrayList<Integer>();
			for(int i = 0; i < IDENTITIES; ++i)
				trustees.add(i);
			Collections.shuffle(trustees, random);
			for(int trustee : trustees.subList(0, random.nextInt(8))) {
				if(trustee == publisher)
					continue;
				// Mostly positive, otherwise nothing would be imported soon.
				final int value = random.nextInt(6) == 0 ? -random.nextInt(101) : random.nextInt(101);
				xml.trust(mNode.mNetwork.requestURI("I" + trustee), random.nextInt(100) - 1, value,
					"Comment " + random.nextInt(2));
			}
			if(kind == 17) // Only noticed after the previous trusts were imported
				xml.trust(mNode.mNetwork.requestURI("I" + (publisher + 1) % IDENTITIES), 0, 101, "");
		}
		String text = xml.toXml();
		if(kind == 18)
			text = text.substring(0, text.length() / 2);
		if(kind == 19)
			text = text.replace("<Identity ", "<Identit ");
		return new Download(mNode.mNetwork, isOwn ? "O" : "I" + publisher, fileEdition, text);
	}

	private void testRandomFiles(boolean allowBroken) throws Exception {
		final Random random = new Random(mRandom.nextLong());
		int transactions = 0;
		for(int round = 1; round <= ROUNDS; ++round) {
			final List<Download> files = new ArrayList<Download>();
			for(int i = 0; i < FILES; ++i)
				files.add(randomDownload(random, 100 * round + i, allowBroken));
			mReference.importSeparately(files);
			transactions += mNode.importFromQueue(files);
			assertSameResult("Round " + round);
		}
		assertTrue("" + transactions, transactions < mReference.mCommits.get());
	}

	@Test public void testRandomFiles() throws Exception {
		testRandomFiles(false);
	}

	@Test public void testRandomFilesOfWhichSomeAreBroken() throws Exception {
		testRandomFiles(true);
	}

	/** Each identity which has a Score publishes a trust list with two trustees. */
	private List<Download> validFiles(long edition) throws Exception {
		final List<Download> result = new ArrayList<Download>();
		for(int i = 0; i < FILES; ++i) {
			final int publisher = i % (IDENTITIES / 4);
			final IdentityXml xml = new IdentityXml("Publisher", true);
			for(int j = 1; j <= 2; ++j) { // FILES + 2 < IDENTITIES, so it does not trust itself
				xml.trust(mNode.mNetwork.requestURI("I" + (publisher + j + i) % IDENTITIES),
					edition, (i * 13 + j) % 100, "");
			}
			result.add(new Download(mNode.mNetwork, "I" + publisher, edition + i, xml.toXml()));
		}
		return result;
	}

	/** Files which are valid, but their first transaction fails in the middle for another reason, at
	 *  any call of a downloader: As the reason is gone when they are imported again, nothing is
	 *  lost. */
	@Test public void testTransactionWhichFailsOnce() throws Exception {
		mReference.importSeparately(validFiles(100));
		mNode.importFromQueue(validFiles(100));
		assertSameResult("Without failure");
		mNode.keepPublishersInMemory();

		int failures = 0;
		for(int failAt = 1; ; failAt = failAt * 2 + 1) {
			final AtomicInteger calls = new AtomicInteger();
			final int finalFailAt = failAt;
			mNode.mHook.set(function -> {
				if(mNode.mCommits.get() == 0 && calls.incrementAndGet() == finalFailAt)
					throw new RuntimeException("Test: Failure at call " + finalFailAt);
			});
			final long edition = 1000 * failAt;
			mReference.importSeparately(validFiles(edition));
			mNode.importFromQueue(validFiles(edition));
			mNode.mHook.set(null);
			assertSameResult("Failure at call " + failAt);
			if(calls.get() < failAt)
				break; // It did not fail anymore.
			++failures;
		}
		assertTrue("" + failures, failures >= 4);
	}

	/** Same if everything was imported, but the commit fails. */
	@Test public void testCommitWhichFailsOnce() throws Exception {
		mNode.keepPublishersInMemory();
		final Field field = XMLTransformer.class.getDeclaredField("mDB");
		field.setAccessible(true);
		final Database original = mWoT.getDatabase();
		final AtomicInteger commits = new AtomicInteger();
		field.set(mWoT.getXMLTransformer(), Proxy.newProxyInstance(
			Database.class.getClassLoader(), new Class<?>[] { Database.class },
			(proxy, method, arguments) -> {
				if(method.getName().equals("commit") && commits.incrementAndGet() == 1)
					throw new RuntimeException("Test: Commit failed");
				try {
					return method.invoke(original, arguments);
				} catch(InvocationTargetException e) {
					throw e.getCause();
				}
			}));

		mReference.importSeparately(validFiles(100));
		mNode.importFromQueue(validFiles(100));
		assertTrue("" + commits.get(), commits.get() > 2);
		assertSameResult("After the failure");
		mReference.importSeparately(validFiles(200));
		mNode.importFromQueue(validFiles(200));
		assertSameResult("Later");
	}

	/** Only the edition of the broken file is marked as such. */
	@Test public void testBrokenFileDoesNotAffectOthers() throws Exception {
		final List<Download> files = validFiles(100).subList(0, IDENTITIES / 4);
		final String broken = "I5";
		final IdentityXml xml = new IdentityXml("Publisher", true);
		xml.trust(mNode.mNetwork.requestURI("I30"), 0, 50, "");
		xml.trust(mNode.mNetwork.requestURI("I31"), 0, 101, "");
		files.set(5, new Download(mNode.mNetwork, broken, 105, xml.toXml()));
		// Obsolete ones, so there are enough files.
		while(files.size() < FILES)
			files.add(files.get(0));

		mReference.importSeparately(files);
		mNode.importFromQueue(files);
		for(int i = 0; i < IDENTITIES / 4; ++i) {
			assertEquals("I" + i, i == 5 ? FetchState.ParsingFailed : FetchState.Fetched,
				mNode.mNetwork.get("I" + i).getCurrentEditionFetchState());
			assertEquals(100 + i, mNode.mNetwork.get("I" + i).getLastFetchedEdition());
		}
		assertSameResult("Broken");
	}

}
