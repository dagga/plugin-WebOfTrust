/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.net.MalformedURLException;
import java.util.Collections;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import freenet.keys.FreenetURI;
import plugins.WebOfTrust.exceptions.InvalidParameterException;
import plugins.WebOfTrust.tnr.CanonicalDump;
import plugins.WebOfTrust.tnr.ErrorLogRecorder;

/**
 * Tests that {@link WebOfTrust#restoreOwnIdentity(FreenetURI)} throws the checked exceptions of
 * its interface unwrapped when it fails due to invalid input, rolls back the transaction so the
 * database stays unchanged, and doesn't log an ERROR.
 * The integrity of the database is checked by {@link #testDatabaseIntegrityAfterTermination()}. */
public final class RestoreOwnIdentityRollbackTest extends AbstractJUnit4BaseTest {

	private WebOfTrust mWoT;

	private ErrorLogRecorder mErrors;

	private OwnIdentity mOwn;

	private Identity mOther;

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	@Before public void setUp() throws Exception {
		mWoT = constructEmptyWebOfTrust();
		// The unit test WebOfTrust has no seed identities, createOwnIdentity() logs that for each.
		mErrors = new ErrorLogRecorder().ignore("SHOULD NOT HAPPEN: Seed identity not known")
			.install();
		mOwn = mWoT.createOwnIdentity(getRandomInsertURI(), "Own", true, "Test");
		mOther = mWoT.addIdentity(getRandomRequestURI().toString());
		mWoT.setTrust(mOwn.getID(), mOther.getID(), (byte)50, "Other");
		assertEquals(Collections.emptyList(), mErrors.takeMessages());
	}

	@After public void tearDown() {
		mErrors.uninstall();
	}

	private String dump() {
		return new CanonicalDump().dump(mWoT);
	}

	/** Restoring an identity which already is an OwnIdentity. */
	@Test public void testOwnIdentityExistsAlready() throws Exception {
		String before = dump();
		try {
			mWoT.restoreOwnIdentity(mOwn.getInsertURI());
			fail("Restoring an existing OwnIdentity should throw");
		} catch(InvalidParameterException e) {
			// Expected. It used to be wrapped in a RuntimeException.
		}
		assertEquals(before, dump());
		assertEquals(Collections.emptyList(), mErrors.takeMessages());
	}

	/** Restoring with a request URI, which doesn't contain the private key. */
	@Test public void testRequestURIInsteadOfInsertURI() throws Exception {
		String before = dump();
		FreenetURI requestURI = getRandomRequestURI();
		try {
			mWoT.restoreOwnIdentity(requestURI);
			fail("Restoring from a request URI should throw");
		} catch(MalformedURLException | InvalidParameterException e) {
			// Expected
		}
		assertEquals(before, dump());
		assertEquals(Collections.emptyList(), mErrors.takeMessages());
	}

	/** Restoring with the request URI of an identity which is known as non-own identity: The
	 *  conversion to an OwnIdentity must not be committed partially. */
	@Test public void testRequestURIOfKnownNonOwnIdentity() throws Exception {
		String before = dump();
		try {
			mWoT.restoreOwnIdentity(mOther.getRequestURI());
			fail("Restoring from a request URI should throw");
		} catch(MalformedURLException | InvalidParameterException e) {
			// Expected
		}
		assertEquals(before, dump());
		assertEquals(Identity.class, mWoT.getIdentityByID(mOther.getID()).getClass());
		assertEquals(Collections.emptyList(), mErrors.takeMessages());
	}

	/** After a failed restore, a valid restore works, i.e. no state of the failed one remains. */
	@Test public void testValidRestoreAfterFailedOne() throws Exception {
		try {
			mWoT.restoreOwnIdentity(mOwn.getInsertURI());
			fail("Restoring an existing OwnIdentity should throw");
		} catch(InvalidParameterException e) {
			// Expected
		}
		FreenetURI insertURI = getRandomInsertURI();
		OwnIdentity restored = mWoT.restoreOwnIdentity(insertURI);
		assertTrue(mWoT.getOwnIdentityByID(restored.getID()).isRestoreInProgress());
		assertEquals(2, mWoT.getAllOwnIdentities().size());
		assertEquals(Collections.emptyList(), mErrors.takeMessages());
	}
}
