/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.introduction;

import static java.util.Collections.emptyList;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Date;
import java.util.List;
import java.util.UUID;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import freenet.client.InsertException;
import freenet.client.InsertException.InsertExceptionMode;
import freenet.client.async.BaseClientPutter;
import freenet.client.async.ClientPutter;
import freenet.keys.FreenetURI;
import freenet.node.RequestStarter;
import freenet.support.CurrentTimeUTC;
import freenet.support.io.ArrayBucket;
import plugins.WebOfTrust.AbstractSingleNodeTest;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.introduction.IntroductionPuzzle.PuzzleType;
import plugins.WebOfTrust.tnr.ErrorLogRecorder;
import plugins.WebOfTrust.tnr.Keys;

/**
 * Tests how {@link IntroductionClient#onFailure(InsertException, BaseClientPutter)} handles the
 * failure of the insert of a puzzle solution:
 * - A collision means that the solution was inserted already, so the puzzle is marked as
 *   inserted and the solution is not inserted again.
 * - A cancelled insert, for example when WoT terminates, is not an error.
 * - Other fatal failures are logged as errors, the puzzle stays uninserted.
 *
 * The IntroductionClient needs a Freenet node, so this runs one, but its threads are terminated:
 * The insert is a fake which is never started, the test calls the callback on its own. */
public final class IntroductionClientInsertFailureTest extends AbstractSingleNodeTest {

	private IntroductionClient mClient;

	private IntroductionPuzzleStore mPuzzleStore;

	private final ErrorLogRecorder mErrors = new ErrorLogRecorder();

	@Before public void setUpClient() {
		mErrors.install();
		mClient = mWebOfTrust.getIntroductionClient();
		mPuzzleStore = mWebOfTrust.getIntroductionPuzzleStore();
	}

	@After public void uninstallErrorLogRecorder() {
		mErrors.uninstall();
	}

	@Override public String getDetailedLogLevel() {
		return "freenet:NONE";
	}

	/** @return A puzzle of a remote identity, solved by an OwnIdentity, stored in the database,
	 *          whose solution was not inserted yet. */
	private IntroductionPuzzle storeSolvedPuzzle() throws Exception {
		OwnIdentity solver = mWebOfTrust.createOwnIdentity(new FreenetURI(Keys.INSERT_O), "O",
			true, null);
		Identity inserter = mWebOfTrust.addIdentity(Keys.REQUEST_A);
		// Only needed by the constructor of the puzzle, so it isn't stored.
		inserter.addContext(IntroductionPuzzle.INTRODUCTION_CONTEXT);
		Date expiration = new Date(CurrentTimeUTC.getInMillis() + 24 * 60 * 60 * 1000);
		Date insertion = new Date(expiration.getTime()
			- IntroductionServer.PUZZLE_INVALID_AFTER_DAYS * 24 * 60 * 60 * 1000);
		IntroductionPuzzle puzzle = new IntroductionPuzzle(mWebOfTrust, inserter,
			UUID.randomUUID().toString() + "@" + inserter.getID(), PuzzleType.Captcha,
			"image/jpeg", new byte[] { 0 }, insertion, expiration,
			mPuzzleStore.getFreeIndex(inserter, insertion));
		puzzle.setSolved(solver, "solution");
		synchronized(mWebOfTrust) {
		synchronized(mPuzzleStore) {
			mPuzzleStore.storeAndCommit(puzzle);
		}
		}
		assertFalse(puzzle.wasInserted());
		return puzzle;
	}

	/** Calls onFailure() for an insert of the solution of the given puzzle which is never
	 *  started, like fred does once the insert failed. */
	private void failInsert(IntroductionPuzzle puzzle, InsertExceptionMode mode) throws Exception {
		ClientPutter putter = new ClientPutter(mClient,
			new ArrayBucket("Not a valid file".getBytes()), puzzle.getSolutionURI(), null, null,
			RequestStarter.INTERACTIVE_PRIORITY_CLASS, false, null, false, null, null, 0);
		// Not added to the running inserts: The threads of the IntroductionClient are terminated,
		// which addInsert() doesn't allow. onFailure() still removes it, which is harmless.
		mClient.onFailure(new InsertException(mode), putter);
	}

	private boolean wasInserted(IntroductionPuzzle puzzle) throws Exception {
		synchronized(mPuzzleStore) {
			return mPuzzleStore.getByID(puzzle.getID()).wasInserted();
		}
	}

	/** A collision means the solution was inserted already: The puzzle is marked as inserted,
	 *  so the solution is not inserted again. */
	@Test public void testCollisionMarksSolutionAsInserted() throws Exception {
		IntroductionPuzzle puzzle = storeSolvedPuzzle();
		failInsert(puzzle, InsertExceptionMode.COLLISION);
		assertTrue(wasInserted(puzzle));
		assertEquals(emptyList(), mErrors.takeMessages());
	}

	/** Cancelling the insert, for example because WoT terminates, does not log an error. */
	@Test public void testCancelIsNotAnError() throws Exception {
		IntroductionPuzzle puzzle = storeSolvedPuzzle();
		failInsert(puzzle, InsertExceptionMode.CANCELLED);
		assertFalse(wasInserted(puzzle));
		assertEquals(emptyList(), mErrors.takeMessages());
	}

	/** Other fatal failures are errors. The puzzle stays uninserted. */
	@Test public void testFatalFailureIsLoggedAsError() throws Exception {
		IntroductionPuzzle puzzle = storeSolvedPuzzle();
		failInsert(puzzle, InsertExceptionMode.INTERNAL_ERROR);
		assertFalse(wasInserted(puzzle));
		List<String> errors = mErrors.takeMessages();
		assertEquals(errors.toString(), 1, errors.size());
		assertTrue(errors.get(0),
			errors.get(0).startsWith("IntroductionClient: Insert of puzzle solution failed"));
	}

	/** Non-fatal failures are not errors. The puzzle stays uninserted. */
	@Test public void testNonFatalFailureIsNotAnError() throws Exception {
		IntroductionPuzzle puzzle = storeSolvedPuzzle();
		failInsert(puzzle, InsertExceptionMode.REJECTED_OVERLOAD);
		assertFalse(wasInserted(puzzle));
		assertEquals(emptyList(), mErrors.takeMessages());
	}
}
