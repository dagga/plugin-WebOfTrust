/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Before;
import org.junit.Test;

import freenet.keys.FreenetURI;
import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.WebOfTrust;

/** Tests the infrastructure of the non-regression tests: {@link CanonicalDump},
 *  {@link GoldenFiles}, {@link Keys}. */
public final class CanonicalDumpTest extends AbstractJUnit4BaseTest {

	private WebOfTrust mWoT;

	@Before public void setUp() {
		mWoT = constructEmptyWebOfTrust();
	}

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	/** Creates the same small graph, the order of operations depends on the parameter.
	 *  @return The IDs of the OwnIdentity and of identity S. */
	private static String[] populate(WebOfTrust wot, boolean reverseOrder) throws Exception {
		OwnIdentity o = wot.createOwnIdentity(new FreenetURI(Keys.INSERT_O), "O", true, "TNR");
		Identity s, c;
		if(!reverseOrder) {
			s = wot.addIdentity(Keys.REQUEST_S);
			c = wot.addIdentity(Keys.REQUEST_C);
			wot.setTrust(o.getID(), s.getID(), (byte)100, "S is good");
			wot.setTrust(o.getID(), c.getID(), (byte)-5, "C is \"bad\"");
		} else {
			c = wot.addIdentity(Keys.REQUEST_C);
			s = wot.addIdentity(Keys.REQUEST_S);
			wot.setTrust(o.getID(), c.getID(), (byte)-5, "C is \"bad\"");
			wot.setTrust(o.getID(), s.getID(), (byte)100, "S is good");
		}
		return new String[] { o.getID(), s.getID() };
	}

	@Test public void testGolden() throws Exception {
		populate(mWoT, false);
		String dump = new CanonicalDump().dump(mWoT);
		assertTrue(dump.contains("# Identities (3)"));
		assertTrue(dump.contains("# Trusts (2)"));
		GoldenFiles.assertMatches("tnr/canonical-dump-selftest.txt", dump);
	}

	@Test public void testIndependentOfInsertionOrder() throws Exception {
		populate(mWoT, false);
		WebOfTrust other = constructEmptyWebOfTrust();
		try {
			populate(other, true);
			assertEquals(new CanonicalDump().dump(mWoT), new CanonicalDump().dump(other));
		} finally {
			other.terminate();
		}
	}

	@Test public void testDetectsChanges() throws Exception {
		String[] ids = populate(mWoT, false);
		String before = new CanonicalDump().dump(mWoT);
		mWoT.setTrust(ids[0], ids[1], (byte)99, "S is good");
		assertFalse(before.equals(new CanonicalDump().dump(mWoT)));
	}

}
