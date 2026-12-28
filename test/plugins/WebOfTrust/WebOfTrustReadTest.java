/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Before;
import org.junit.Test;

import plugins.WebOfTrust.database.Database;
import plugins.WebOfTrust.database.SnapshotSource;
import plugins.WebOfTrust.database.h2.H2Database;
import plugins.WebOfTrust.exceptions.InvalidParameterException;
import plugins.WebOfTrust.exceptions.UnknownIdentityException;
import plugins.WebOfTrust.tnr.Keys;
import freenet.keys.FreenetURI;

/** Tests {@link WebOfTrust#read(WebOfTrustQueries.Reader)} and {@link WebOfTrustSnapshot}. */
public final class WebOfTrustReadTest extends AbstractJUnit4BaseTest {

	private WebOfTrust mWoT;

	private OwnIdentity mOwn;

	private Identity mTrustee;

	@Before public void setUp() throws Exception {
		mWoT = constructEmptyWebOfTrust();
		mOwn = mWoT.createOwnIdentity(new FreenetURI(Keys.INSERT_O), "Owner", true, "Test");
		mOwn.setProperty("P", "1");
		mTrustee = mWoT.addIdentity(Keys.REQUEST_S);
		mWoT.setTrust(mOwn.getID(), mTrustee.getID(), (byte)10, "Comment");
	}

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	private boolean hasSnapshots() {
		return mWoT.getDatabase() instanceof SnapshotSource;
	}

	private int getOpenSnapshotAmount() {
		return hasSnapshots() ? ((H2Database)mWoT.getDatabase()).getOpenSnapshotAmount() : 0;
	}

	@Test public void testDatabase() {
		mWoT.read(wot -> {
			assertEquals(hasSnapshots(), wot != mWoT);
			assertEquals(hasSnapshots(), wot.getDatabase() != mWoT.getDatabase());
			assertEquals(hasSnapshots() ? 1 : 0, getOpenSnapshotAmount());
			assertEquals(hasSnapshots(),
				wot.getIntroductionPuzzleStore() != mWoT.getIntroductionPuzzleStore());
			assertSame(wot, wot.getIntroductionPuzzleStore().getWebOfTrust());
			return null;
		});
		assertEquals(0, getOpenSnapshotAmount());
	}

	/** The getters of the objects must also use the database from which these were queried. */
	@Test public void testObjects() throws Exception {
		mWoT.read(wot -> {
			OwnIdentity own = wot.getOwnIdentityByID(mOwn.getID());
			Identity trustee = wot.getIdentityByID(mTrustee.getID());
			assertEquals(hasSnapshots(), own != mOwn);
			assertEquals(mOwn, own);

			Trust trust = wot.getTrust(own, trustee);
			assertSame(own, trust.getTruster());
			assertSame(trustee, trust.getTrustee());
			assertSame(wot, trust.getTrustee().getWebOfTrust());
			assertEquals(10, trust.getValue());

			Score score = wot.getScore(own, trustee);
			assertSame(own, score.getTruster());
			assertSame(wot, score.getTruster().getWebOfTrust());
			assertEquals(10, score.getScore());

			assertEquals(1, wot.getGivenTrusts(own).size());
			assertEquals(1, wot.getReceivedTrusts(trustee).size());
			assertEquals(2, wot.getAllIdentities().size());
			assertTrue(wot.shouldFetchIdentity(trustee));
			return null;
		});
	}

	/** The web interface uses clones until its page is complete. */
	@Test public void testCloneCanBeUsedAfterwards() throws Exception {
		OwnIdentity clone = mWoT.read(wot -> wot.getOwnIdentityByID(mOwn.getID()).clone());
		assertEquals(0, getOpenSnapshotAmount());
		assertNotSame(mOwn, clone);
		assertEquals(mOwn, clone);
		assertEquals("Owner", clone.getNickname());
		assertEquals(mOwn.getInsertURI(), clone.getInsertURI());
		assertEquals(mOwn.getContexts(), clone.getContexts());
		assertEquals(mOwn.getProperties(), clone.getProperties());
		assertEquals(mOwn.getLastChangeDate(), clone.getLastChangeDate());
	}

	@Test public void testExceptionsAreThrownAndTheSnapshotIsClosed() throws Exception {
		try {
			mWoT.read(wot -> wot.getIdentityByID("unknown"));
			fail();
		} catch(UnknownIdentityException e) { }
		try {
			mWoT.read(wot -> {
				throw new InvalidParameterException("Test");
			});
			fail();
		} catch(InvalidParameterException e) { }
		assertEquals(0, getOpenSnapshotAmount());
	}

	/** Clients get the properties in the order of the HashMap, which depends on its size. */
	@Test public void testOrderOfProperties() throws Exception {
		for(int size : new int[] { 2, 16, 64 }) {
			HashMap<String, String> properties = new HashMap<String, String>();
			for(int i = 0; i < size; ++i)
				properties.put("Property" + i * i, "Value" + i);
			synchronized(mWoT) {
			synchronized(Persistent.transactionLock(mWoT.getDatabase())) {
				mTrustee.setProperties(properties);
				mTrustee.storeAndCommit();
			}
			}
			List<String> expected = new ArrayList<String>(mTrustee.getProperties().keySet());
			assertEquals(size, expected.size());
			assertEquals(expected, mWoT.read(wot -> new ArrayList<String>(
				wot.getIdentityByID(mTrustee.getID()).getProperties().keySet())));
		}
	}

	@Test public void testReadingWithinReading() {
		int identities = mWoT.read(wot -> wot.getAllIdentities().size()
			+ mWoT.read(other -> other.getAllIdentities().size()));
		assertEquals(4, identities);
	}

	/** Each snapshot has its own objects. If several clients got all identities at once, the memory would not suffice. */
	@Test(timeout = 60 * 1000) public void testOnlyOneThreadReadsMuch() throws Exception {
		if(!hasSnapshots())
			return;
		final CountDownLatch isReading = new CountDownLatch(1);
		final CountDownLatch mayFinish = new CountDownLatch(1);
		final AtomicInteger finished = new AtomicInteger();
		final Thread first = new Thread(() -> mWoT.readMuch(wot -> {
			isReading.countDown();
			try {
				mayFinish.await();
			} catch(InterruptedException e) { }
			return finished.incrementAndGet();
		}));
		first.start();
		isReading.await();
		final AtomicInteger order = new AtomicInteger();
		final Thread second = new Thread(() -> mWoT.readMuch(wot -> {
			order.set(finished.get());
			return null;
		}));
		second.start();
		while(second.getState() != Thread.State.BLOCKED && second.isAlive())
			Thread.sleep(1);
		assertTrue(second.isAlive());
		assertEquals(1, getOpenSnapshotAmount());

		// Everything else must not wait for it
		assertEquals(2, (int)mWoT.read(wot -> wot.getAllIdentities().size()));
		mWoT.setTrust(mOwn.getID(), mTrustee.getID(), (byte)20, "Comment");

		mayFinish.countDown();
		first.join();
		second.join();
		assertEquals(1, order.get());
	}

	/** Holding the lock of WoT is allowed, uncommitted changes are not. */
	@Test public void testReadingWhileHoldingLocks() {
		synchronized(mWoT) {
			assertEquals(2, (int)mWoT.read(wot -> wot.getAllIdentities().size()));
			synchronized(Persistent.transactionLock(mWoT.getDatabase())) {
				boolean isAllowed = false;
				try {
					mWoT.read(wot -> null);
					isAllowed = true;
				} catch(AssertionError e) { }
				assertFalse(isAllowed);
			}
		}
	}

	/** Clients may send requests while the plugin is unloaded: These may fail, but must not prevent that, or wait forever. */
	@Test(timeout = 60 * 1000) public void testReadingDuringTermination() throws Exception {
		if(!hasSnapshots())
			return;
		final WebOfTrust terminated = constructEmptyWebOfTrust(); // Not mWoT: The superclass terminates it
		for(int i = 0; i < 20; ++i)
			terminated.addIdentity(getRandomRequestURI().toString());
		final Database database = terminated.getDatabase();
		final AtomicInteger reads = new AtomicInteger();
		final Queue<Throwable> errors = new ConcurrentLinkedQueue<Throwable>();
		final List<Thread> threads = new ArrayList<Thread>();
		for(int i = 0; i < 4; ++i) {
			final Thread thread = new Thread(() -> {
				try {
					while(true) {
						terminated.read(wot -> {
							for(Identity identity : wot.getAllIdentities())
								wot.getReceivedTrusts(identity).size();
							return null;
						});
						reads.incrementAndGet();
					}
				} catch(Throwable e) {
					errors.add(e);
				}
			});
			threads.add(thread);
			thread.start();
		}
		while(reads.get() < 100)
			Thread.sleep(1);
		terminated.terminate();
		assertTrue(terminated.isTerminated());
		for(Thread thread : threads)
			thread.join();
		assertEquals(threads.size(), errors.size());
		for(Throwable error : errors) {
			if(!database.isDatabaseFailure(error))
				throw new AssertionError("Unexpected", error);
		}
	}

	/** Only the database is part of a snapshot. */
	@Test public void testWhatIsNotPartOfASnapshot() {
		if(!hasSnapshots())
			return;
		mWoT.read(wot -> {
			Runnable[] functions = { wot::getPluginRespirator, wot::getSubscriptionManager,
				wot::getFCPInterface };
			for(Runnable function : functions) {
				try {
					function.run();
					fail();
				} catch(UnsupportedOperationException e) { }
			}
			return null;
		});
	}

}
