/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import plugins.WebOfTrust.database.Database;
import plugins.WebOfTrust.database.ObjectSet;
import plugins.WebOfTrust.database.Query;

import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.WebOfTrust;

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

	/** The edition which the fetcher will try to download next.
	 *  "next": IdentityFetcher fetches the raw edition if it is
	 *  {@link Identity.FetchState#NotFetched}, otherwise the one after it (IdentityFetcher.java
	 *  613-616). Rewrite: {@code Identity.getNextEditionToFetch()}. */
	public static long getNextEditionToFetch(Identity identity) {
		try {
			identity.getClass().getMethod("getNextEditionToFetch");
		} catch(NoSuchMethodException e) {
			long raw = getRawEdition(identity);
			return identity.getCurrentEditionFetchState() == Identity.FetchState.NotFetched
				? raw : raw + 1;
		}
		return (Long) invokeFirstExisting(identity, "getNextEditionToFetch");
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


	// --- OwnIdentity lifecycle and edition hint tests (T5 / T6) ---------------------------------

	/** Stores the given {@link Identity} and commits the transaction.
	 *  Both branches: protected {@code Identity.storeAndCommit()}. */
	public static void storeAndCommit(Identity identity) {
		invokeDeclared(identity, "storeAndCommit", new Class<?>[0]);
	}

	/**
	 * Simulates that the IdentityInserter has successfully inserted the given edition of the
	 * {@link OwnIdentity}, and commits.
	 * "next": {@code OwnIdentity.setEdition(long)} (which also sets the FetchState to Fetched) and
	 * {@code updateLastInsertDate()}, like IdentityInserter.onSuccess().
	 * Rewrite: {@code OwnIdentity.onInserted(long)}. */
	public static void simulateInsert(OwnIdentity identity, long edition) {
		if(findMethod(identity.getClass(), "onInserted", long.class) != null) {
			invokeDeclared(identity, "onInserted", new Class<?>[] { long.class }, edition);
		} else {
			invokeDeclared(identity, "setEdition", new Class<?>[] { long.class }, edition);
			invokeDeclared(identity, "updateLastInsertDate", new Class<?>[0]);
		}
		storeAndCommit(identity);
	}

	/**
	 * The simple class names of the IdentityFetcher commands which are stored in the database for
	 * the given identity ID, sorted, e.g. [AbortFetchCommand].
	 * In unit tests the IdentityFetcher never processes its commands, so they accumulate.
	 * Both branches have class IdentityFetcher.IdentityFetcherCommand with field mIdentityID.
	 * @return null if the class does not exist. */
	public static List<String> getIdentityFetcherCommands(WebOfTrust wot, String identityID) {
		Class<?> commandClass;
		try {
			commandClass
				= Class.forName("plugins.WebOfTrust.IdentityFetcher$IdentityFetcherCommand");
		} catch(ClassNotFoundException e) {
			return null;
		}
		try {
			Field idField = commandClass.getDeclaredField("mIdentityID");
			idField.setAccessible(true);
			List<String> result = new ArrayList<String>();
			synchronized(wot) {
				Database db = wot.getDatabase();
				Query q = db.query();
				q.constrain(commandClass);
				ObjectSet<?> commands = q.execute();
				while(commands.hasNext()) {
					Object command = commands.next();
					db.activate(command, 1);
					if(identityID.equals(idField.get(command)))
						result.add(command.getClass().getSimpleName());
				}
			}
			Collections.sort(result);
			return result;
		} catch(NoSuchFieldException e) {
			throw new RuntimeException(e);
		} catch(IllegalAccessException e) {
			throw new RuntimeException(e);
		}
	}

	private static Method findMethod(Class<?> clazz, String name, Class<?>... parameterTypes) {
		for(Class<?> c = clazz; c != null; c = c.getSuperclass()) {
			try {
				return c.getDeclaredMethod(name, parameterTypes);
			} catch(NoSuchMethodException e) {
				continue;
			}
		}
		return null;
	}

	/** Invokes a possibly non-public function declared in the class of the target or a parent. */
	private static Object invokeDeclared(Object target, String name, Class<?>[] parameterTypes,
			Object... args) {
		Method m = findMethod(target.getClass(), name, parameterTypes);
		if(m == null) {
			throw new UnsupportedOperationException("Function does not exist: " + name + " in "
				+ target.getClass());
		}
		try {
			m.setAccessible(true);
			return m.invoke(target, args);
		} catch(IllegalAccessException e) {
			throw new RuntimeException(e);
		} catch(InvocationTargetException e) {
			Throwable cause = e.getCause();
			if(cause instanceof RuntimeException)
				throw (RuntimeException)cause;
			if(cause instanceof Error)
				throw (Error)cause;
			throw new RuntimeException(cause);
		}
	}

}
