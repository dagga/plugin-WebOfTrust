/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr;

import static org.junit.Assert.assertEquals;

import java.io.File;

import org.junit.Before;
import org.junit.Ignore;

import freenet.keys.FreenetURI;
import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.WebOfTrust;

/**
 * Deterministic receiving {@link WebOfTrust} for the identity XML import non-regression tests
 * (TNR). Not named "...Test..." because the build runs every class matching that pattern.
 *
 * Content after {@link #setUpReceiver()} (keys from {@link Keys}):
 * - O: the OwnIdentity "TNRReceiver" (publishes a trust list, so it has the context
 *   "Introduction").
 * - A: trusted 100 by O, i.e. score 100, rank 1, capacity 40. The usual publisher of the XML.
 * - B: trusted 0 by O, i.e. score 0, capacity 0: it is fetched (score >= 0) but may neither
 *   create new identities nor propagate edition hints.
 * - S: trusted 100 by O, never fetched.
 * - M2: known (e.g. added manually) but without any trust, thus without score: never fetched.
 * - C, M1, M3: unknown. */
@Ignore("Base class")
public abstract class XmlReceiverBase extends AbstractJUnit4BaseTest {

	protected WebOfTrust mWoT;

	/** Like {@link #constructEmptyWebOfTrust()}, but we need to know the file to reopen it. */
	protected File mDatabaseFile;

	protected String mO, mA, mB, mS, mM2;

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	@Before public void setUpReceiver() throws Exception {
		File dataDir = mTempFolder.newFolder();
		mDatabaseFile = new File(dataDir, dataDir.getName() + ".db4o");
		mWoT = new WebOfTrust(mDatabaseFile.toString());
		OwnIdentity o = mWoT.createOwnIdentity(new FreenetURI(Keys.INSERT_O), "TNRReceiver", true,
			"TNR");
		mO = o.getID();
		mA = mWoT.addIdentity(Keys.REQUEST_A).getID();
		mB = mWoT.addIdentity(Keys.REQUEST_B).getID();
		mS = mWoT.addIdentity(Keys.REQUEST_S).getID();
		mM2 = mWoT.addIdentity(Keys.REQUEST_M2).getID();
		mWoT.setTrust(mO, mA, (byte)100, "publisher");
		mWoT.setTrust(mO, mB, (byte)0, "publisher without capacity");
		mWoT.setTrust(mO, mS, (byte)100, "known trustee");
	}

	protected Identity identity(String id) throws Exception {
		return mWoT.getIdentityByID(id);
	}

	/** Imports the fixture test/fixtures/xml/import/&lt;fixture&gt; as edition {@code edition}
	 *  of the identity with the given request URI. */
	protected void importFixture(String requestURI, long edition, String fixture) {
		importXML(requestURI, edition, XmlSupport.readFixture("import/" + fixture));
	}

	protected void importXML(String requestURI, long edition, String xml) {
		XmlSupport.importIdentity(mWoT, XmlSupport.uri(requestURI, edition), xml);
	}

	protected String dump() {
		return new CanonicalDump().dump(mWoT);
	}

	/**
	 * Terminates the WoT, reopens its database and returns the {@link CanonicalDump} of the
	 * reopened database. Asserts that it is equal to the dump of the objects in memory before
	 * reopening: Otherwise something was changed in memory but not stored, or the other way
	 * around. */
	protected String dumpPersisted() {
		String live = dump();
		mWoT.terminate();
		mWoT = new WebOfTrust(mDatabaseFile.toString());
		String persisted = dump();
		assertEquals("The objects in memory differ from the database", live, persisted);
		return persisted;
	}

	/** Compares {@link #dumpPersisted()} with the golden file
	 *  test/fixtures/xml/import-results/&lt;name&gt;.next.txt. */
	protected void assertGolden(String name) {
		GoldenFiles.assertMatches("xml/import-results/" + name + ".next.txt", dumpPersisted());
	}

}
