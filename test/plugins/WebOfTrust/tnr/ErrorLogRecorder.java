/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr;

import java.util.ArrayList;
import java.util.List;

import freenet.support.Logger;
import freenet.support.Logger.LogLevel;
import freenet.support.LoggerHook;

/**
 * Records the messages which WoT logs at {@link LogLevel#ERROR} so the non-regression tests (TNR)
 * can pin them, e.g. "markForRefetch() should not be used upon OwnIdentity" (Mantis 6475).
 *
 * Only the first line of the message is recorded, prefixed with the simple name of the class of
 * the logging object, so the recorded text is deterministic as long as the message is.
 *
 * Usage: {@link #install()} in a @Before function, {@link #uninstall()} in an @After one. */
public final class ErrorLogRecorder extends LoggerHook {

	private final List<String> mMessages = new ArrayList<String>();

	private final List<String> mIgnoredPrefixes = new ArrayList<String>();

	public ErrorLogRecorder() {
		super(LogLevel.ERROR);
	}

	public ErrorLogRecorder install() {
		Logger.globalAddHook(this);
		return this;
	}

	/** Do not record messages starting with the given text. */
	public ErrorLogRecorder ignore(String messagePrefix) {
		synchronized(mMessages) {
			mIgnoredPrefixes.add(messagePrefix);
		}
		return this;
	}

	public void uninstall() {
		Logger.globalRemoveHook(this);
	}

	@Override public void log(Object o, Class<?> source, String message, Throwable e,
			LogLevel priority) {
		if(priority != LogLevel.ERROR)
			return;
		String sourceName = o != null ? o.getClass().getSimpleName()
			: (source != null ? source.getSimpleName() : "null");
		String line = String.valueOf(message);
		int newline = line.indexOf('\n');
		if(newline >= 0)
			line = line.substring(0, newline);
		synchronized(mMessages) {
			for(String prefix : mIgnoredPrefixes) {
				if(line.startsWith(prefix))
					return;
			}
			mMessages.add(sourceName + ": " + line);
		}
	}

	/** @return The messages recorded since the previous call, and forgets them. */
	public List<String> takeMessages() {
		synchronized(mMessages) {
			List<String> result = new ArrayList<String>(mMessages);
			mMessages.clear();
			return result;
		}
	}

}
