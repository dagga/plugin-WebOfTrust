/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import plugins.WebOfTrust.exceptions.UnknownIdentityException;
import plugins.WebOfTrust.network.input.EditionHint;
import plugins.WebOfTrust.network.input.IdentityDownloaderController;
import plugins.WebOfTrust.tnr.ErrorLogRecorder;
import plugins.WebOfTrust.tnr.IdentityXml;
import plugins.WebOfTrust.tnr.Keys;
import plugins.WebOfTrust.util.CurrentTimeUTC;
import freenet.keys.FreenetURI;

/**
 * Tests the parts of {@link IdentityInserter} which do not need the network: The decision
 * whether to insert, its knob for unit tests, and what happens once an insert succeeded.
 * The IdentityInserter can only be constructed with a Freenet node, so this runs one, but its
 * threads are terminated: Nothing is inserted. */
public final class IdentityInserterTest extends AbstractSingleNodeTest {

	private IdentityInserter mInserter;

	private final ErrorLogRecorder mErrors = new ErrorLogRecorder();

	@Before public void setUpInserter() {
		mErrors.install();
		mInserter = mWebOfTrust.getIdentityInserter();
	}

	@After public void uninstallErrorLogRecorder() {
		mErrors.uninstall();
	}

	@Override public String getDetailedLogLevel() {
		return "freenet:NONE";
	}

	private OwnIdentity createOwnIdentity() throws Exception {
		return mWebOfTrust.createOwnIdentity(new FreenetURI(Keys.INSERT_O), "O", true, null);
	}

	/** @return The OwnIdentity with the given ID as stored in the database, not a clone. */
	private OwnIdentity get(OwnIdentity o) throws UnknownIdentityException {
		return mWebOfTrust.getOwnIdentityByID(o.getID());
	}

	/** Pretends that fred reported the success of the insert of the given edition. */
	private void inserted(OwnIdentity o, long edition) throws UnknownIdentityException {
		mInserter.onInserted(o.getRequestURI().setSuggestedEdition(edition));
	}

	/** Errors logged by the classes of WoT which this test uses. */
	private List<String> errors() {
		List<String> result = new ArrayList<String>();
		for(String e : mErrors.takeMessages()) {
			// Mantis 6475 / GitHub issue #11, a bug of the Score computation.
			if(e.contains("markForRefetch() should not be used upon OwnIdentity"))
				continue;
			// insert() cannot pass the exported XML to fred as the IdentityInserter is terminated.
			if(e.equals("IdentityInserter: Error during insert of identity 'O'"))
				continue;
			for(String c : new String[] { "WebOfTrust: ", "OwnIdentity: ", "Identity: ",
					"IdentityInserter: ", "XMLTransformer: ", "IdentityDownloader" }) {
				if(e.startsWith(c)) {
					result.add(e);
					break;
				}
			}
		}
		return result;
	}

	/** A new OwnIdentity is inserted at once, then only once it changed and the change is old
	 *  enough. */
	@Test public void testInsertDelays() throws Exception {
		OwnIdentity o = createOwnIdentity();
		synchronized(mWebOfTrust) {
			assertTrue(get(o).needsInsert());
			assertTrue(IdentityInserter.isInsertDelayExpired(get(o)));
			assertEquals(0, get(o).getNextEditionToInsert());
		}

		inserted(o, 0);
		synchronized(mWebOfTrust) {
			assertFalse(get(o).needsInsert());
			assertTrue(get(o).getLastInsertDate().after(new Date(0)));
		}

		// A change makes it need an insert, which is delayed as the change is recent.
		// The dates are only precise to the millisecond, and H2 needs less than one for this.
		waitUntilCurrentTimeUTCIsAfter(get(o).getLastInsertDate());
		Identity trustee = mWebOfTrust.addIdentity(Keys.REQUEST_B);
		mWebOfTrust.setTrust(o.getID(), trustee.getID(), (byte)50, "Change");
		synchronized(mWebOfTrust) {
			assertTrue(get(o).needsInsert());
			assertFalse(IdentityInserter.isInsertDelayExpired(get(o)));
			assertEquals(1, get(o).getNextEditionToInsert());
		}
		assertEquals(new ArrayList<String>(), errors());
	}

	/** {@link IdentityInserter#insertNowForUnitTests(String)} makes an unchanged OwnIdentity due
	 *  for its next edition without delay. */
	@Test public void testInsertNowForUnitTests() throws Exception {
		OwnIdentity o = createOwnIdentity();
		inserted(o, 0);
		synchronized(mWebOfTrust) {
			assertFalse(get(o).needsInsert());
		}

		mInserter.insertNowForUnitTests(o.getID());
		synchronized(mWebOfTrust) {
			OwnIdentity stored = get(o);
			assertTrue(stored.needsInsert());
			assertTrue(IdentityInserter.isInsertDelayExpired(stored));
			assertEquals(1, stored.getNextEditionToInsert());
			// Only the date of the last insert is changed.
			assertEquals(0, stored.getLastFetchedEdition());
		}

		// Recording the insert makes it not due anymore.
		inserted(o, 1);
		synchronized(mWebOfTrust) {
			assertFalse(get(o).needsInsert());
			assertEquals(1, get(o).getLastFetchedEdition());
		}
		assertTrue(mWebOfTrust.verifyDatabaseIntegrity());
		assertEquals(new ArrayList<String>(), errors());
	}

	/** Pretending that the first insert happened would make the first edition be skipped. */
	@Test public void testInsertNowForUnitTestsBeforeFirstInsert() throws Exception {
		OwnIdentity o = createOwnIdentity();
		try {
			mInserter.insertNowForUnitTests(o.getID());
			fail("Should throw");
		} catch(IllegalStateException e) {}
		synchronized(mWebOfTrust) {
			assertEquals(new Date(0), get(o).getLastInsertDate());
			assertEquals(0, get(o).getNextEditionToInsert());
		}

		try {
			mInserter.insertNowForUnitTests(Keys.REQUEST_B);
			fail("Should throw");
		} catch(UnknownIdentityException e) {}
	}

	/** @return The editions of the {@link EditionHint}s of the IdentityDownloaderSlow about the
	 *  given Identity, sorted. */
	private List<Long> hintsAbout(Identity target) {
		IdentityDownloaderController c = mWebOfTrust.getIdentityDownloaderController();
		List<Long> result = new ArrayList<Long>();
		synchronized(mWebOfTrust) {
		synchronized(c) {
			for(EditionHint h : c.getIdentityDownloaderSlow().getQueue()) {
				if(h.getTargetIdentityID().equals(target.getID()))
					result.add(h.getEdition());
			}
		}}
		Collections.sort(result);
		return result;
	}

	/**
	 * The IdentityDownloaderSlow stores {@link EditionHint}s about an OwnIdentity while it is
	 * being restored. Once its edition is inserted they must be deleted like for an imported
	 * edition: Otherwise the IdentityDownloaderSlow downloads the edition which we inserted
	 * ourselves, and fails the assert() in its run() which checks that hints are only stored
	 * for editions above the last fetched one. */
	@Test public void testInsertDeletesEditionHintsOfRestore() throws Exception {
		// O trusts S, so S can give hints.
		OwnIdentity o = createOwnIdentity();
		Identity s = mWebOfTrust.addIdentity(Keys.REQUEST_S);
		mWebOfTrust.setTrust(o.getID(), s.getID(), (byte)100, "");

		// R is restored from edition 2, and S announces edition 3 of it.
		OwnIdentity r = mWebOfTrust.restoreOwnIdentity(
			new FreenetURI(IdentityXml.uriWithEdition(Keys.INSERT_A, 2)));
		new IdentityXml("S", true).trust(Keys.REQUEST_A, 3, 100, "").importAs(mWebOfTrust,
			Keys.REQUEST_S, 1);
		assertEquals(Arrays.asList(2L, 3L), hintsAbout(r));

		// The restore downloads edition 2. The hint for 3 is kept: The user may have provided an
		// outdated edition.
		new IdentityXml("A", true).importAs(mWebOfTrust, Keys.REQUEST_A, 2);
		synchronized(mWebOfTrust) {
			assertFalse(get(r).isRestoreInProgress());
			assertEquals(2, get(r).getLastFetchedEdition());
		}
		assertEquals(Arrays.asList(3L), hintsAbout(r));

		// We insert edition 3 ourselves.
		inserted(r, 3);
		synchronized(mWebOfTrust) {
			assertEquals(3, get(r).getLastFetchedEdition());
			assertTrue(mWebOfTrust.getIdentityDownloaderController().selfTest(get(r)));
		}
		assertEquals(new ArrayList<Long>(), hintsAbout(r));

		// The IdentityDownloaderFast imported the edition before fred reported the success of the
		// insert: The XMLTransformer has already deleted the hints, recording the insert must not
		// fail.
		new IdentityXml("S", true).trust(Keys.REQUEST_A, 4, 100, "").importAs(mWebOfTrust,
			Keys.REQUEST_S, 2);
		// No hint is stored about an OwnIdentity which isn't being restored.
		assertEquals(new ArrayList<Long>(), hintsAbout(r));
		new IdentityXml("A", true).importAs(mWebOfTrust, Keys.REQUEST_A, 4);
		inserted(r, 4);
		synchronized(mWebOfTrust) {
			assertEquals(4, get(r).getLastFetchedEdition());
		}

		assertTrue(mWebOfTrust.verifyDatabaseIntegrity());
		assertEquals(new ArrayList<String>(), errors());
	}

	private static void waitUntilCurrentTimeUTCIsAfter(Date date) throws InterruptedException {
		while(!CurrentTimeUTC.get().after(date))
			Thread.sleep(1);
	}

	/** Prepares an own identity which has published edition 0, trusts B with 10, and whose edition
	 *  1 is now being inserted. */
	private OwnIdentity startInsertOfEdition1() throws Exception {
		OwnIdentity o = createOwnIdentity();
		inserted(o, 0);
		waitUntilCurrentTimeUTCIsAfter(get(o).getLastInsertDate());
		Identity b = mWebOfTrust.addIdentity(Keys.REQUEST_B);
		mWebOfTrust.setTrust(o.getID(), b.getID(), (byte)10, "Before the insert");
		waitUntilCurrentTimeUTCIsAfter(get(o).getLastChangeDate());
		synchronized(mWebOfTrust) {
			assertEquals(1, get(o).getNextEditionToInsert());
			mInserter.insert(get(o));
		}
		waitUntilCurrentTimeUTCIsAfter(CurrentTimeUTC.get());
		return o;
	}

	/** The edition 1 as it was exported by {@link #startInsertOfEdition1()}. */
	private void downloadEdition1(OwnIdentity o) throws Exception {
		new IdentityXml("O", true).trust(Keys.REQUEST_B, 0, 10, "Before the insert")
			.importAs(mWebOfTrust, Keys.REQUEST_O, 1);
		synchronized(mWebOfTrust) {
			assertEquals(1, get(o).getLastFetchedEdition());
		}
	}

	private void changeTrust(OwnIdentity o) throws Exception {
		mWebOfTrust.setTrust(o.getID(), mWebOfTrust.getIdentityByURI(Keys.REQUEST_B).getID(),
			(byte)20, "During the insert");
		waitUntilCurrentTimeUTCIsAfter(get(o).getLastChangeDate());
	}

	/** Checks that the change of {@link #changeTrust(OwnIdentity)} is there and will be inserted
	 *  as edition 2, with the usual delay, and only once. */
	private void assertChangeIsKeptAndInserted(OwnIdentity o) throws Exception {
		synchronized(mWebOfTrust) {
			Trust t = mWebOfTrust.getTrust(get(o), mWebOfTrust.getIdentityByURI(Keys.REQUEST_B));
			assertEquals(20, t.getValue());
			assertEquals("During the insert", t.getComment());
			assertTrue(get(o).needsInsert());
			assertFalse(IdentityInserter.isInsertDelayExpired(get(o)));
			assertEquals(1, get(o).getLastFetchedEdition());
			assertEquals(2, get(o).getNextEditionToInsert());
			assertTrue(get(o).getLastInsertDate().before(get(o).getLastChangeDate()));
			// Also checks that the dates fit to each other.
			get(o).startupDatabaseIntegrityTest();
			assertTrue(mWebOfTrust.verifyDatabaseIntegrity());
			mInserter.insert(get(o));
		}
		waitUntilCurrentTimeUTCIsAfter(CurrentTimeUTC.get());
		inserted(o, 2);
		assertUnchanged(o, 2);
	}

	private void assertUnchanged(OwnIdentity o, long edition) throws Exception {
		synchronized(mWebOfTrust) {
			assertFalse(get(o).needsInsert());
			assertEquals(edition, get(o).getLastFetchedEdition());
			assertEquals(get(o).getLastInsertDate(), get(o).getLastChangeDate());
			assertEquals(get(o).getLastInsertDate(), get(o).getLastFetchedDate());
		}
		assertTrue(mWebOfTrust.verifyDatabaseIntegrity());
		assertTrue(mWebOfTrust.verifyAndCorrectStoredScores());
		assertEquals(new ArrayList<String>(), errors());
	}

	/** GitHub issue #43: The inserted edition doesn't contain a change which was made after it was
	 *  exported, so another edition must be inserted. */
	@Test public void testChangeDuringInsert() throws Exception {
		OwnIdentity o = startInsertOfEdition1();
		changeTrust(o);
		inserted(o, 1);
		assertChangeIsKeptAndInserted(o);
	}

	@Test public void testNoChangeDuringInsert() throws Exception {
		OwnIdentity o = startInsertOfEdition1();
		inserted(o, 1);
		assertUnchanged(o, 1);
	}

	/** The IdentityDownloaderFast may download our edition before fred reports the success of the
	 *  insert. This must not undo the change. */
	@Test public void testChangeDuringInsert_DownloadedBeforeInsertFinished() throws Exception {
		OwnIdentity o = startInsertOfEdition1();
		changeTrust(o);
		downloadEdition1(o);
		inserted(o, 1);
		assertChangeIsKeptAndInserted(o);
	}

	/** Same, but the change is made after the download. */
	@Test public void testChangeAfterDownloadDuringInsert() throws Exception {
		OwnIdentity o = startInsertOfEdition1();
		downloadEdition1(o);
		waitUntilCurrentTimeUTCIsAfter(get(o).getLastChangeDate());
		changeTrust(o);
		inserted(o, 1);
		assertChangeIsKeptAndInserted(o);
	}

	@Test public void testNoChangeDuringInsert_DownloadedBeforeInsertFinished() throws Exception {
		OwnIdentity o = startInsertOfEdition1();
		downloadEdition1(o);
		inserted(o, 1);
		assertUnchanged(o, 1);
	}

	/** The insert was aborted, but the edition has reached the network nevertheless. The same
	 *  edition was exported again with the change. */
	@Test public void testChangeDuringAbortedInsert() throws Exception {
		OwnIdentity o = startInsertOfEdition1();
		changeTrust(o);
		synchronized(mWebOfTrust) {
			mInserter.insert(get(o));
		}
		downloadEdition1(o);
		assertChangeIsKeptAndInserted(o);
	}

	/** Restoring an own identity must import the edition from the network even if we were
	 *  inserting that edition before the identity was deleted. */
	@Test public void testRestoreAfterChangeDuringInsert() throws Exception {
		OwnIdentity o = startInsertOfEdition1();
		changeTrust(o);
		mWebOfTrust.deleteOwnIdentity(o.getID());
		mWebOfTrust.restoreOwnIdentity(new FreenetURI(IdentityXml.uriWithEdition(
			Keys.INSERT_O, 1)));
		downloadEdition1(o);
		synchronized(mWebOfTrust) {
			assertFalse(get(o).isRestoreInProgress());
			assertEquals(10, mWebOfTrust.getTrust(get(o),
				mWebOfTrust.getIdentityByURI(Keys.REQUEST_B)).getValue());
		}
		assertTrue(mWebOfTrust.verifyDatabaseIntegrity());
		assertTrue(mWebOfTrust.verifyAndCorrectStoredScores());
	}

	/** Removing a trust value must be published like changing it. */
	@Test public void testRemoveTrustNeedsInsert() throws Exception {
		OwnIdentity o = startInsertOfEdition1();
		inserted(o, 1);
		waitUntilCurrentTimeUTCIsAfter(get(o).getLastInsertDate());
		mWebOfTrust.removeTrust(o.getID(),
			mWebOfTrust.getIdentityByURI(Keys.REQUEST_B).getID());
		synchronized(mWebOfTrust) {
			assertTrue(get(o).needsInsert());
			assertFalse(IdentityInserter.isInsertDelayExpired(get(o)));
			assertEquals(2, get(o).getNextEditionToInsert());
		}
		assertTrue(mWebOfTrust.verifyDatabaseIntegrity());
	}
}
