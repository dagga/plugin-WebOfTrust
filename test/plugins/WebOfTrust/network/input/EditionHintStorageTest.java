/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.network.input;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import freenet.keys.FreenetURI;
import freenet.support.Logger;
import freenet.support.Logger.LogLevel;
import freenet.support.LoggerHook;
import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.exceptions.UnknownIdentityException;
import plugins.WebOfTrust.tnr.IdentityXml;
import plugins.WebOfTrust.tnr.Keys;

/**
 * GitHub issue #4 (Mantis 6470): "Logic of storing and processing edition hints stores them when
 * it shouldn't". The legacy IdentityFetcher got an UpdateEditionHintCommand from
 * XMLTransformer.importIdentity() for every trustee in a trust list, without checking whether the
 * trustee should be downloaded, and logged the error "Update edition hint command is useless, an
 * abort fetch command is queued!".
 *
 * Pins which {@link EditionHint}s the rewrite stores when the {@link XMLTransformer} imports a
 * trust list:
 * - The XMLTransformer only passes hints of a source with a capacity of at least
 *   {@link EditionHint#MIN_CAPACITY}, and only non-negative ones.
 * - {@link IdentityDownloaderSlow} only stores hints about targets which
 *   {@link WebOfTrust#shouldFetchIdentity(Identity)}, i.e. with a Score >= 0 or a capacity > 0,
 *   and above their last fetched edition. It ignores the others silently.
 * - The {@link IdentityDownloaderFast} ignores hints.
 * Nothing is logged at {@link LogLevel#ERROR}, and {@link IdentityDownloader#selfTest(Identity)}
 * passes for every Identity.
 *
 * The identities: OwnIdentity O trusts A with 100 (rank 1, capacity 40) and Z with 0 (Score 0,
 * capacity 0: eligible for download, but may not give hints). */
public final class EditionHintStorageTest extends AbstractJUnit4BaseTest {

	private static final String URI_A = Keys.REQUEST_S;
	private static final String URI_Z = Keys.REQUEST_M1;
	private static final String URI_B = Keys.REQUEST_C;
	private static final String URI_C = Keys.REQUEST_M2;
	private static final String URI_D = Keys.REQUEST_M3;

	private WebOfTrust mWoT;

	private IdentityDownloaderController mController;

	private IdentityDownloaderSlow mSlow;

	private OwnIdentity mO;

	private final List<String> mErrors = Collections.synchronizedList(new ArrayList<String>());

	private final LoggerHook mErrorHook = new LoggerHook(LogLevel.ERROR) {
		@Override public void log(Object o, Class<?> source, String message, Throwable e,
				LogLevel priority) {
			if(priority != LogLevel.ERROR)
				return;
			// createOwnIdentity() logs this in unit tests as the seeds don't exist there.
			if(message.startsWith("SHOULD NOT HAPPEN: Seed identity not known"))
				return;
			mErrors.add(message);
		}
	};

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	@Before public void setUp() throws Exception {
		Logger.globalAddHook(mErrorHook);
		mWoT = constructEmptyWebOfTrust();
		mController = mWoT.getIdentityDownloaderController();
		mSlow = mController.getIdentityDownloaderSlow();
		mO = mWoT.createOwnIdentity(new FreenetURI(Keys.INSERT_O), "O", true, null);
		mWoT.setTrust(mO.getID(), mWoT.addIdentity(URI_A).getID(), (byte)100, "");
		mWoT.setTrust(mO.getID(), mWoT.addIdentity(URI_Z).getID(), (byte)0, "");
	}

	@After public void tearDown() {
		Logger.globalRemoveHook(mErrorHook);
	}

	private Identity identity(String uri) throws UnknownIdentityException,
			java.net.MalformedURLException {
		synchronized(mWoT) {
			return mWoT.getIdentityByURI(uri);
		}
	}

	private String nameOf(Identity i) {
		String[] names = { "O", "A", "Z", "B", "C", "D" };
		String[] uris = { Keys.REQUEST_O, URI_A, URI_Z, URI_B, URI_C, URI_D };
		for(int n = 0; n < names.length; ++n) {
			try {
				if(i.getID().equals(Identity.IdentityID.constructAndValidateFromURI(
						new FreenetURI(uris[n])).toString()))
					return names[n];
			} catch(Exception e) {
				throw new RuntimeException(e);
			}
		}
		return i.getID();
	}

	/** @return The stored hints as sorted list of "source->target@edition". */
	private List<String> hints() {
		ArrayList<String> result = new ArrayList<String>();
		synchronized(mWoT) {
		synchronized(mController) {
			for(EditionHint h : mSlow.getQueue()) {
				result.add(nameOf(h.getSourceIdentity()) + "->" + nameOf(h.getTargetIdentity())
					+ "@" + h.getEdition());
			}
		}}
		Collections.sort(result);
		return result;
	}

	private static List<String> list(String... s) {
		ArrayList<String> result = new ArrayList<String>();
		Collections.addAll(result, s);
		Collections.sort(result);
		return result;
	}

	private void assertSelfTestAndNoErrors() {
		synchronized(mWoT) {
		synchronized(mController) {
			for(Identity i : mWoT.getAllIdentities())
				assertTrue(i.toString(), mController.selfTest(i));
		}}
		assertEquals(new ArrayList<String>(), new ArrayList<String>(mErrors));
	}

	/** The issue's case: Hints about trustees which should not be downloaded are not stored. */
	@Test public void testHintsAboutNonEligibleTargets() throws Exception {
		// B is distrusted by O directly, A's positive Trust doesn't make it eligible.
		mWoT.setTrust(mO.getID(), mWoT.addIdentity(URI_B).getID(), (byte)-100, "");
		// C is new and distrusted by A, so it gets a negative Score.
		new IdentityXml("A", true).trust(URI_B, 3, 100, "").trust(URI_C, 4, -100, "")
			.importAs(mWoT, URI_A, 1);
		assertFalse(mWoT.shouldFetchIdentity(identity(URI_B)));
		assertFalse(mWoT.shouldFetchIdentity(identity(URI_C)));
		assertEquals(list(), hints());
		assertSelfTestAndNoErrors();
	}

	/** Hints about trustees with a Score of 0 and no capacity are stored: They are eligible for
	 *  download like in {@link WebOfTrust#shouldFetchIdentity(Identity)}, a positive Score is not
	 *  required. */
	@Test public void testHintAboutZeroScoreTarget() throws Exception {
		new IdentityXml("A", true).trust(URI_B, 2, 0, "").importAs(mWoT, URI_A, 1);
		synchronized(mWoT) {
			assertEquals(0, mWoT.getBestScore(identity(URI_B)));
			assertEquals(0, mWoT.getBestCapacity(identity(URI_B)));
		}
		assertTrue(mWoT.shouldFetchIdentity(identity(URI_B)));
		assertEquals(list("A->B@2"), hints());
		assertSelfTestAndNoErrors();
	}

	/** A source without capacity, here Z, is eligible for download but may not give hints, see
	 *  {@link EditionHint#MIN_CAPACITY}: Its trust list is imported, but neither its hints nor
	 *  new trustees are. */
	@Test public void testSourceWithoutCapacity() throws Exception {
		// B and C are eligible thanks to A, which gives no hint about them.
		new IdentityXml("A", true).trust(URI_B, -1, 100, "").trust(URI_C, -1, 100, "")
			.importAs(mWoT, URI_A, 1);
		assertEquals(list(), hints());

		new IdentityXml("Z", true).trust(URI_B, 5, 100, "").trust(URI_C, 6, 100, "")
			.trust(URI_D, 7, 100, "").importAs(mWoT, URI_Z, 1);
		synchronized(mWoT) {
			assertEquals(0, mWoT.getBestCapacity(identity(URI_Z)));
			assertEquals(1, identity(URI_Z).getLastFetchedEdition());
			// Z's Trusts to existing identities are imported, D is not created.
			assertEquals(100, mWoT.getTrust(identity(URI_Z), identity(URI_B)).getValue());
		}
		try {
			identity(URI_D);
			throw new AssertionError("D should not have been created");
		} catch(UnknownIdentityException e) {}
		assertEquals(list(), hints());
		assertSelfTestAndNoErrors();
	}

	/** Hints for an edition which was already fetched, or negative hints, are not stored. */
	@Test public void testObsoleteAndNegativeHints() throws Exception {
		new IdentityXml("A", true).trust(URI_B, 3, 100, "").importAs(mWoT, URI_A, 1);
		new IdentityXml("B", true).importAs(mWoT, URI_B, 3);
		assertEquals(list(), hints());

		new IdentityXml("A", true).trust(URI_B, 3, 100, "").trust(URI_C, -1, 100, "")
			.importAs(mWoT, URI_A, 2);
		assertEquals(list(), hints());
		assertSelfTestAndNoErrors();
	}

	/** If the target becomes non-eligible later on its hints are deleted, and new ones are not
	 *  stored; once it becomes eligible again they are re-created from
	 *  {@link plugins.WebOfTrust.Trust#getTrusteeEdition()}. */
	@Test public void testTargetBecomesNonEligible() throws Exception {
		new IdentityXml("A", true).trust(URI_B, 3, 100, "").importAs(mWoT, URI_A, 1);
		assertEquals(list("A->B@3"), hints());

		mWoT.setTrust(mO.getID(), identity(URI_B).getID(), (byte)-100, "");
		assertEquals(list(), hints());
		new IdentityXml("A", true).trust(URI_B, 4, 100, "").importAs(mWoT, URI_A, 2);
		assertEquals(list(), hints());
		assertSelfTestAndNoErrors();

		mWoT.removeTrust(mO.getID(), identity(URI_B).getID());
		assertTrue(mWoT.shouldFetchIdentity(identity(URI_B)));
		assertEquals(list("A->B@4"), hints());
		assertSelfTestAndNoErrors();
	}
}
