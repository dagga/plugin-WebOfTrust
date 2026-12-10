/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static org.junit.Assert.assertEquals;

import org.junit.Before;
import org.junit.Test;

import freenet.keys.FreenetURI;

/**
 * Tests that {@link WebOfTrust#deleteOwnIdentity(String)} and
 * {@link WebOfTrust#restoreOwnIdentity(FreenetURI)} keep the {@link Trust#getTrusteeEdition()} of
 * the {@link Trust}s which they re-create for the converted identity: IdentityDownloaderSlow
 * re-creates its EditionHints from it. */
public final class OwnIdentityConversionTrusteeEditionTest extends AbstractJUnit4BaseTest {

	private WebOfTrust mWoT;

	private FreenetURI mInsertURI;

	/** The OwnIdentity which is deleted and restored. */
	private String mO;

	/** Another OwnIdentity which trusts O. */
	private String mP;

	/** A non-own identity trusted by O. */
	private String mX;

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	@Before public void setUp() throws Exception {
		mWoT = constructEmptyWebOfTrust();
		mInsertURI = getRandomInsertURI();
		mO = mWoT.createOwnIdentity(mInsertURI, "O", true, "Test").getID();
		mP = mWoT.createOwnIdentity(getRandomInsertURI(), "P", true, "Test").getID();
		mX = mWoT.addIdentity(getRandomRequestURI().toString()).getID();
		mWoT.setTrust(mO, mX, (byte)100, "O trusts X");
		mWoT.setTrust(mP, mO, (byte)100, "P trusts O");

		setTrusteeEdition(mO, mX, 7);
		setTrusteeEdition(mP, mO, 9);
	}

	private void setTrusteeEdition(String truster, String trustee, long edition)
			throws Exception {
		synchronized(mWoT) {
		synchronized(Persistent.transactionLock(mWoT.getDatabase())) {
			Trust trust = mWoT.getTrust(truster, trustee);
			trust.setTrusteeEdition(edition);
			trust.storeWithoutCommit();
			// Importing a trust list which contains the edition also raises the legacy edition
			// hint of the trustee, so do that as well to keep the database consistent.
			Identity trusteeIdentity = mWoT.getIdentityByID(trustee);
			trusteeIdentity.forceSetNewEditionHint(edition);
			trusteeIdentity.storeWithoutCommit();
			Persistent.checkedCommit(mWoT.getDatabase(), this);
		}
		}
		assertEquals(edition, trusteeEdition(truster, trustee));
	}

	private long trusteeEdition(String truster, String trustee) throws Exception {
		synchronized(mWoT) {
			return mWoT.getTrust(truster, trustee).getTrusteeEdition();
		}
	}

	@Test public void testDeleteOwnIdentity() throws Exception {
		mWoT.deleteOwnIdentity(mO);
		assertEquals(Identity.class, mWoT.getIdentityByID(mO).getClass());
		assertEquals(9, mWoT.getIdentityByID(mO).getLatestEditionHint());
		// Given Trust of the converted identity
		assertEquals(7, trusteeEdition(mO, mX));
		// Received Trust of the converted identity
		assertEquals(9, trusteeEdition(mP, mO));
	}

	@Test public void testRestoreOwnIdentity() throws Exception {
		mWoT.deleteOwnIdentity(mO);
		mWoT.restoreOwnIdentity(mInsertURI);
		assertEquals(OwnIdentity.class, mWoT.getIdentityByID(mO).getClass());
		// The given Trusts are deleted by restoreOwnIdentity(), they will be re-imported from the
		// trust list of the restored identity. The received Trusts are re-created.
		assertEquals(9, trusteeEdition(mP, mO));
		// The legacy edition hint is kept as well, as by deleteOwnIdentity().
		assertEquals(9, mWoT.getIdentityByID(mO).getLatestEditionHint());
	}
}
