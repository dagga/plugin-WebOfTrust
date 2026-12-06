/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

import plugins.WebOfTrust.Identity;

/**
 * Adapter for the API differences between branch "next" and the IdentityFetcher rewrite branch
 * of issue 3816, so the non-regression tests (TNR) can be identical on both branches.
 *
 * Only add functions here for APIs which differ, and resolve them by reflection so this class
 * compiles on both branches. */
public final class Compat {

	private Compat() {}

	/** The edition stored in the {@link Identity}'s request URI.
	 *  "next": {@code Identity.getEdition()}, rewrite: {@code Identity.getRawEdition()}. */
	public static long getRawEdition(Identity identity) {
		return (Long) invokeFirstExisting(identity, "getRawEdition", "getEdition");
	}

	private static Object invokeFirstExisting(Object target, String... methodNames) {
		for(String name : methodNames) {
			Method m;
			try {
				m = target.getClass().getMethod(name);
			} catch(NoSuchMethodException e) {
				continue;
			}
			try {
				return m.invoke(target);
			} catch(IllegalAccessException e) {
				throw new RuntimeException(e);
			} catch(InvocationTargetException e) {
				Throwable cause = e.getCause();
				if(cause instanceof RuntimeException)
					throw (RuntimeException)cause;
				throw new RuntimeException(cause);
			}
		}
		throw new UnsupportedOperationException("None of the functions exists: "
			+ java.util.Arrays.toString(methodNames) + " in " + target.getClass());
	}

}
