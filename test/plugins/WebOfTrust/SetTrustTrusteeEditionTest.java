/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static org.junit.Assert.assertEquals;

import java.util.ArrayList;
import java.util.List;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import freenet.keys.FreenetURI;
import freenet.support.Logger;
import freenet.support.Logger.LogLevel;
import freenet.support.LoggerHook;
import plugins.WebOfTrust.tnr.IdentityXml;
import plugins.WebOfTrust.tnr.Keys;

/**
 * Tests how {@link WebOfTrust#setTrust(String, String, byte, String)} and the trust list import
 * of the {@link XMLTransformer} treat {@link Trust#getTrusteeEdition()}:
 * - A trust list import stores the edition hint which the truster published.
 * - A Trust which the user sets locally has no hint: A new Trust gets -1, "unknown", an existing
 *   one keeps its edition. It used to be set to -1, which {@link Trust#setTrusteeEdition(long)}
 *   refused with the warning "Identity is trying to decrease an edition hint", seen on a real node
 *   when Sone re-set an existing Trust of an OwnIdentity whose own trust list had been imported,
 *   and when the user changed the Trust which createOwnIdentity() gives to the seed identities.
 * - A remote truster which publishes a lower hint than before is still refused and logged. */
public final class SetTrustTrusteeEditionTest extends AbstractJUnit4BaseTest {

	private static final String DECREASE_WARNING = "Identity is trying to decrease an edition hint";

	private WebOfTrust mWoT;

	private final List<String> mDecreaseWarnings = new ArrayList<String>();

	private final LoggerHook mWarningHook = new LoggerHook(LogLevel.WARNING) {
		@Override public void log(Object o, Class<?> source, String message, Throwable e,
				LogLevel priority) {
			if(message != null && message.startsWith(DECREASE_WARNING)) {
				synchronized(mDecreaseWarnings) {
					mDecreaseWarnings.add(message);
				}
			}
		}
	};

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	@Before public void setUp() {
		mWoT = constructEmptyWebOfTrust();
		Logger.globalAddHook(mWarningHook);
	}

	@After public void tearDown() {
		Logger.globalRemoveHook(mWarningHook);
	}

	private int decreaseWarnings() {
		synchronized(mDecreaseWarnings) {
			return mDecreaseWarnings.size();
		}
	}

	private long trusteeEdition(String truster, String trustee) throws Exception {
		synchronized(mWoT) {
			return mWoT.getTrust(truster, trustee).getTrusteeEdition();
		}
	}

	private byte trustValue(String truster, String trustee) throws Exception {
		synchronized(mWoT) {
			return mWoT.getTrust(truster, trustee).getValue();
		}
	}

	/** A new Trust set by the user has no hint. */
	@Test public void testNewLocalTrust() throws Exception {
		String o = mWoT.createOwnIdentity(getRandomInsertURI(), "O", true, "Test").getID();
		String x = mWoT.addIdentity(getRandomRequestURI().toString()).getID();
		mWoT.setTrust(o, x, (byte)100, "");
		assertEquals(-1, trusteeEdition(o, x));
		mWoT.setTrust(o, x, (byte)50, "");
		assertEquals(-1, trusteeEdition(o, x));
		assertEquals(50, trustValue(o, x));
		assertEquals(0, decreaseWarnings());
	}

	/** The OwnIdentity's own trust list was downloaded and imported, as happens when it was
	 *  restored or when the IdentityDownloaderFast downloads an edition which it inserted, so its
	 *  Trust carries the hint it published. Setting the Trust again keeps the hint. */
	@Test public void testLocalTrustAfterImportOfOwnTrustList() throws Exception {
		OwnIdentity o = mWoT.createOwnIdentity(new FreenetURI(Keys.INSERT_O), "O", true, null);
		Identity x = mWoT.addIdentity(Keys.REQUEST_A);
		mWoT.setTrust(o.getID(), x.getID(), (byte)100, "");

		new IdentityXml("O", true).trust(Keys.REQUEST_A, 291, 100, "")
			.importAs(mWoT, Keys.REQUEST_O, 1);
		assertEquals(291, trusteeEdition(o.getID(), x.getID()));

		// Same value, e.g. Sone re-setting the Trust.
		mWoT.setTrust(o.getID(), x.getID(), (byte)100, "");
		assertEquals(291, trusteeEdition(o.getID(), x.getID()));
		// Changed value
		mWoT.setTrust(o.getID(), x.getID(), (byte)-5, "Changed");
		assertEquals(291, trusteeEdition(o.getID(), x.getID()));
		assertEquals(-5, trustValue(o.getID(), x.getID()));
		assertEquals(0, decreaseWarnings());
	}

	/** createOwnIdentity() gives Trust to the seed identities with the edition of their
	 *  hard-coded URI. Changing that Trust keeps it. */
	@Test public void testLocalTrustOfSeed() throws Exception {
		FreenetURI seedURI = new FreenetURI(WebOfTrustInterface.SEED_IDENTITIES[0]);
		String seed = mWoT.addIdentity(seedURI.toString()).getID();
		String o = mWoT.createOwnIdentity(getRandomInsertURI(), "O", true, "Test").getID();
		assertEquals(seedURI.getEdition(), trusteeEdition(o, seed));

		mWoT.setTrust(o, seed, (byte)50, "");
		assertEquals(seedURI.getEdition(), trusteeEdition(o, seed));
		assertEquals(50, trustValue(o, seed));
		assertEquals(0, decreaseWarnings());
	}

	/** A remote truster which publishes a lower hint than before, or -1, is refused and logged:
	 *  Unchanged by the fix of the local case. */
	@Test public void testRemoteTrusterDecreasesHint() throws Exception {
		OwnIdentity o = mWoT.createOwnIdentity(new FreenetURI(Keys.INSERT_O), "O", true, null);
		Identity a = mWoT.addIdentity(Keys.REQUEST_A);
		Identity b = mWoT.addIdentity(Keys.REQUEST_B);
		mWoT.setTrust(o.getID(), a.getID(), (byte)100, "");

		new IdentityXml("A", true).trust(Keys.REQUEST_B, 5, 100, "")
			.importAs(mWoT, Keys.REQUEST_A, 1);
		assertEquals(5, trusteeEdition(a.getID(), b.getID()));
		assertEquals(0, decreaseWarnings());

		new IdentityXml("A", true).trust(Keys.REQUEST_B, 3, 100, "")
			.importAs(mWoT, Keys.REQUEST_A, 2);
		assertEquals(5, trusteeEdition(a.getID(), b.getID()));
		assertEquals(1, decreaseWarnings());

		new IdentityXml("A", true).trust(Keys.REQUEST_B, -1, 100, "")
			.importAs(mWoT, Keys.REQUEST_A, 3);
		assertEquals(5, trusteeEdition(a.getID(), b.getID()));
		assertEquals(2, decreaseWarnings());

		new IdentityXml("A", true).trust(Keys.REQUEST_B, 6, 100, "")
			.importAs(mWoT, Keys.REQUEST_A, 4);
		assertEquals(6, trusteeEdition(a.getID(), b.getID()));
		assertEquals(2, decreaseWarnings());
	}
}
