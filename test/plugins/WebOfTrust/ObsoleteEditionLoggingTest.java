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
 * Tests the log level of the message "Fetched obsolete edition!" of
 * {@link XMLTransformer#importIdentity(FreenetURI, java.io.InputStream)}:
 * - For an own identity it is normal: WoT downloads the editions which it inserted itself, so
 *   it is logged at {@link LogLevel#MINOR}.
 * - For other identities it stays a {@link LogLevel#WARNING}. */
public final class ObsoleteEditionLoggingTest extends AbstractJUnit4BaseTest {

	private static final String MESSAGE = "Fetched obsolete edition!";

	private WebOfTrust mWoT;

	/** Records the level of the messages which start with {@link #MESSAGE}. */
	private final class Recorder extends LoggerHook {
		final List<LogLevel> mLevels = new ArrayList<LogLevel>();

		Recorder() {
			super(LogLevel.MINOR);
		}

		@Override public void log(Object o, Class<?> source, String message, Throwable e,
				LogLevel priority) {
			if(message != null && message.startsWith(MESSAGE)) {
				synchronized(mLevels) {
					mLevels.add(priority);
				}
			}
		}

		List<LogLevel> take() {
			synchronized(mLevels) {
				List<LogLevel> result = new ArrayList<LogLevel>(mLevels);
				mLevels.clear();
				return result;
			}
		}
	}

	private final Recorder mRecorder = new Recorder();

	private LogLevel mOldThreshold;

	@Before public void setUp() {
		mWoT = constructEmptyWebOfTrust();
		Logger.globalAddHook(mRecorder);
		// Otherwise the global logger doesn't pass MINOR messages to the hooks.
		mOldThreshold = Logger.getChain().getThresholdNew();
		Logger.getChain().setThreshold(LogLevel.MINOR);
	}

	@After public void uninstallRecorder() {
		Logger.getChain().setThreshold(mOldThreshold);
		Logger.globalRemoveHook(mRecorder);
	}

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	@Test public void testOwnIdentityIsMinor() throws Exception {
		OwnIdentity o = mWoT.createOwnIdentity(new FreenetURI(Keys.INSERT_O), "O", true, null);
		new IdentityXml("O", true).importAs(mWoT, o.getRequestURI().toString(), 5);
		assertEquals(new ArrayList<LogLevel>(), mRecorder.take());

		new IdentityXml("O", true).importAs(mWoT, o.getRequestURI().toString(), 4);
		List<LogLevel> expected = new ArrayList<LogLevel>();
		expected.add(LogLevel.MINOR);
		assertEquals(expected, mRecorder.take());
	}

	@Test public void testOtherIdentityIsWarning() throws Exception {
		OwnIdentity o = mWoT.createOwnIdentity(new FreenetURI(Keys.INSERT_O), "O", true, null);
		Identity a = mWoT.addIdentity(Keys.REQUEST_A);
		mWoT.setTrust(o.getID(), a.getID(), (byte)100, "");
		new IdentityXml("A", true).importAs(mWoT, Keys.REQUEST_A, 5);
		assertEquals(new ArrayList<LogLevel>(), mRecorder.take());

		new IdentityXml("A", true).importAs(mWoT, Keys.REQUEST_A, 4);
		List<LogLevel> expected = new ArrayList<LogLevel>();
		expected.add(LogLevel.WARNING);
		assertEquals(expected, mRecorder.take());
	}
}
