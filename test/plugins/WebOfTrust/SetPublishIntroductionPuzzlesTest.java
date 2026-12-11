/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.List;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import freenet.support.Logger;
import freenet.support.Logger.LogLevel;
import freenet.support.LoggerHook;
import plugins.WebOfTrust.exceptions.InvalidParameterException;
import plugins.WebOfTrust.exceptions.UnknownIdentityException;
import plugins.WebOfTrust.introduction.IntroductionPuzzle;
import plugins.WebOfTrust.introduction.IntroductionServer;

/** Tests {@link WebOfTrust#setPublishIntroductionPuzzles(String, boolean, int)}. */
public final class SetPublishIntroductionPuzzlesTest extends AbstractJUnit4BaseTest {

	private static final String LOG_PREFIX = "Set publishIntroductionPuzzles to ";

	private WebOfTrust mWoT;

	private final List<String> mLogged = new ArrayList<String>();

	private final LoggerHook mHook = new LoggerHook(LogLevel.NORMAL) {
		@Override public void log(Object o, Class<?> source, String message, Throwable e,
				LogLevel priority) {
			if(message != null && message.startsWith(LOG_PREFIX)) {
				synchronized(mLogged) {
					mLogged.add(message.substring(LOG_PREFIX.length(),
						message.indexOf(' ', LOG_PREFIX.length())));
				}
			}
		}
	};

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	@Before public void setUp() {
		mWoT = constructEmptyWebOfTrust();
		Logger.globalAddHook(mHook);
	}

	@After public void tearDown() {
		Logger.globalRemoveHook(mHook);
	}

	private List<String> takeLogged() {
		synchronized(mLogged) {
			List<String> result = new ArrayList<String>(mLogged);
			mLogged.clear();
			return result;
		}
	}

	private static List<String> list(String... s) {
		List<String> result = new ArrayList<String>();
		for(String e : s)
			result.add(e);
		return result;
	}

	@Test public void testEnableAndDisable() throws Exception {
		// createOwnIdentity() enables publishing with the default count.
		String o = mWoT.createOwnIdentity(getRandomInsertURI(), "O", true, null).getID();
		OwnIdentity identity = mWoT.getOwnIdentityByID(o);
		assertTrue(identity.hasContext(IntroductionPuzzle.INTRODUCTION_CONTEXT));
		assertEquals(Integer.toString(IntroductionServer.DEFAULT_PUZZLE_COUNT),
			identity.getProperty(IntroductionServer.PUZZLE_COUNT_PROPERTY));

		mWoT.setPublishIntroductionPuzzles(o, false);
		identity = mWoT.getOwnIdentityByID(o);
		assertFalse(identity.hasContext(IntroductionPuzzle.INTRODUCTION_CONTEXT));
		try {
			identity.getProperty(IntroductionServer.PUZZLE_COUNT_PROPERTY);
			fail("The puzzle count should have been removed");
		} catch(InvalidParameterException e) {}
		// The log message used to always say "true".
		assertEquals(list("false"), takeLogged());

		mWoT.setPublishIntroductionPuzzles(o, true, 3);
		identity = mWoT.getOwnIdentityByID(o);
		assertTrue(identity.hasContext(IntroductionPuzzle.INTRODUCTION_CONTEXT));
		assertEquals("3", identity.getProperty(IntroductionServer.PUZZLE_COUNT_PROPERTY));
		assertEquals(list("true"), takeLogged());

		// Disabling twice is harmless.
		mWoT.setPublishIntroductionPuzzles(o, false);
		mWoT.setPublishIntroductionPuzzles(o, false);
		assertFalse(mWoT.getOwnIdentityByID(o).hasContext(
			IntroductionPuzzle.INTRODUCTION_CONTEXT));
		assertEquals(list("false", "false"), takeLogged());
	}

	/** Puzzles are useless without a trust list, which the solvers want to get into. */
	@Test public void testRequiresTrustList() throws Exception {
		String o = mWoT.createOwnIdentity(getRandomInsertURI(), "O", false, null).getID();
		assertFalse(mWoT.getOwnIdentityByID(o).hasContext(
			IntroductionPuzzle.INTRODUCTION_CONTEXT));
		try {
			mWoT.setPublishIntroductionPuzzles(o, true);
			fail("Should refuse an identity without a trust list");
		} catch(InvalidParameterException e) {}
		assertFalse(mWoT.getOwnIdentityByID(o).hasContext(
			IntroductionPuzzle.INTRODUCTION_CONTEXT));

		// Disabling is allowed.
		mWoT.setPublishIntroductionPuzzles(o, false);
		assertEquals(list("false"), takeLogged());
	}

	@Test public void testUnknownIdentity() throws Exception {
		String x = mWoT.addIdentity(getRandomRequestURI().toString()).getID();
		try {
			mWoT.setPublishIntroductionPuzzles(x, false);
			fail("Should only accept OwnIdentitys");
		} catch(UnknownIdentityException e) {}
		assertEquals(list(), takeLogged());
	}
}
