/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

import com.db4o.ext.ExtObjectContainer;

import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.Persistent;
import plugins.WebOfTrust.Trust;
import plugins.WebOfTrust.WebOfTrust;

/**
 * Gives the non-regression tests (TNR), which live in another package than {@link WebOfTrust},
 * access to the non-public functions which modify {@link Trust}s of non-own {@link Identity}s
 * and which import trust lists, as WoT does when it imports an identity's XML.
 *
 * Uses reflection; the used functions exist with the same parameters on branch "next" and on the
 * IdentityFetcher rewrite branch (the return types may differ, which reflection doesn't care
 * about).
 *
 * Locking follows the order which {@link WebOfTrust} documents:
 * WebOfTrust, IdentityFetcher (or IdentityDownloaderController), SubscriptionManager,
 * transaction lock. */
public final class TrustAccess {

	private TrustAccess() {}

	/** Operations within a trust list import, see {@link TrustAccess#importTrustList}. */
	public interface TrustListImport {
		void run(Batch batch) throws Exception;
	}

	/** Handle to modify trusts during {@link TrustAccess#importTrustList}. */
	public static final class Batch {
		private final WebOfTrust mWoT;

		Batch(WebOfTrust wot) {
			mWoT = wot;
		}

		/** WebOfTrust.setTrustWithoutCommit(Identity, Identity, byte, String) */
		public void setTrust(Identity truster, Identity trustee, byte value, String comment) {
			invoke(mWoT, "setTrustWithoutCommit",
				new Class<?>[] { Identity.class, Identity.class, byte.class, String.class },
				truster, trustee, value, comment);
		}

		/** WebOfTrust.removeTrustWithoutCommit(Trust) */
		public void removeTrust(Identity truster, Identity trustee) throws Exception {
			Trust trust = mWoT.getTrust(truster, trustee);
			invoke(mWoT, "removeTrustWithoutCommit", new Class<?>[] { Trust.class }, trust);
		}

		/** Makes the following trust changes of this import skip the incremental Score
		 *  computation, and the end of the import do a full computation of all Scores instead,
		 *  as when WoT creates an OwnIdentity. (Sets WebOfTrust.mFullScoreComputationNeeded.) */
		public void scheduleFullScoreComputation() {
			try {
				Field f = WebOfTrust.class.getDeclaredField("mFullScoreComputationNeeded");
				f.setAccessible(true);
				f.setBoolean(mWoT, true);
			} catch(NoSuchFieldException e) {
				throw new UnsupportedOperationException(e);
			} catch(IllegalAccessException e) {
				throw new RuntimeException(e);
			}
		}
	}

	/** Sets a trust of any {@link Identity}, also a non-own one, in its own transaction, with an
	 *  incremental Score computation. (WebOfTrust.setTrust(Identity, Identity, byte, String) */
	public static void setTrust(WebOfTrust wot, Identity truster, Identity trustee, byte value,
			String comment) {
		synchronized(wot) {
			invoke(wot, "setTrust",
				new Class<?>[] { Identity.class, Identity.class, byte.class, String.class },
				truster, trustee, value, comment);
		}
	}

	/** Removes a trust of any {@link Identity}, also a non-own one, in its own transaction. */
	public static void removeTrust(WebOfTrust wot, Identity truster, Identity trustee)
			throws Exception {
		wot.removeTrustIncludingNonOwn(truster.getID(), trustee.getID());
	}

	/**
	 * Executes the given operations within beginTrustListImport() / finishTrustListImport() and
	 * commits, like WoT does when importing the XML of an identity: The Score computation is
	 * incremental for each trust, or a full computation at the end if a trust was removed or
	 * decreased to <= 0 (the "distrust" case). Rolls back if the operations throw. */
	public static void importTrustList(WebOfTrust wot, TrustListImport operations)
			throws Exception {
		synchronized(wot) {
		synchronized(getIdentityFetcher(wot)) {
		synchronized(wot.getSubscriptionManager()) {
		ExtObjectContainer db = wot.getDatabase();
		synchronized(Persistent.transactionLock(db)) {
			invoke(wot, "beginTrustListImport", new Class<?>[0]);
			try {
				operations.run(new Batch(wot));
				invoke(wot, "finishTrustListImport", new Class<?>[0]);
				Persistent.checkedCommit(db, wot);
			} catch(Exception e) {
				invoke(wot, "abortTrustListImport", new Class<?>[] { Exception.class }, e);
				throw e;
			} catch(Error e) {
				invoke(wot, "abortTrustListImport", new Class<?>[] { Exception.class },
					new RuntimeException(e));
				throw e;
			}
		}
		}
		}
		}
	}

	/** Identity.storeAndCommit(), for tests which modify an Identity with its public
	 *  force*() setters. */
	public static void storeAndCommit(WebOfTrust wot, Identity identity) {
		synchronized(wot) {
			invoke(identity, Identity.class, "storeAndCommit", new Class<?>[0]);
		}
	}

	/** WebOfTrust.getDatabaseFile(), to reopen the database after terminate(). */
	public static java.io.File getDatabaseFile(WebOfTrust wot) {
		return (java.io.File)invoke(wot, "getDatabaseFile", new Class<?>[0]);
	}

	/** WebOfTrust.getIdentityFetcher(): IdentityFetcher on "next", IdentityDownloaderController
	 *  on the rewrite branch. */
	static Object getIdentityFetcher(WebOfTrust wot) {
		return invoke(wot, "getIdentityFetcher", new Class<?>[0]);
	}

	static Object invoke(WebOfTrust wot, String name, Class<?>[] types, Object... args) {
		return invoke(wot, WebOfTrust.class, name, types, args);
	}

	static Object invoke(Object target, Class<?> clazz, String name, Class<?>[] types,
			Object... args) {
		try {
			Method m = clazz.getDeclaredMethod(name, types);
			m.setAccessible(true);
			return m.invoke(target, args);
		} catch(NoSuchMethodException e) {
			throw new UnsupportedOperationException(e);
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
