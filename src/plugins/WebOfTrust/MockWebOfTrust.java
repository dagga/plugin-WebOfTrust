package plugins.WebOfTrust;

/* This code is part of WoT, a plugin for Freenet. It is distributed 
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
import java.util.function.Consumer;

import plugins.WebOfTrust.database.Database;
import plugins.WebOfTrust.database.DatabaseListener;
import plugins.WebOfTrust.database.ObjectSet;
import plugins.WebOfTrust.database.Query;
import plugins.WebOfTrust.ui.fcp.FCPClientReferenceImplementation;
import plugins.WebOfTrust.ui.fcp.FCPInterface;

import freenet.pluginmanager.PluginRespirator;

/**
 * This is a minimal implementor of the abstract base class {@link WebOfTrustInterface}.
 * It basically does nothing - it won't maintain a database, it won't store anything, it won't do any processing.
 * The purpose of this implementor is to allow you to easily copy-paste the core-classes into your own plugin WITHOUT copying the main
 * class {@link WebOfTrust}.
 * This will be necessary when copy-pasting the reference implementation of a WOT client {@link FCPClientReferenceImplementation}.
 * 
 * An implementor of the {@link WebOfTrustInterface} is needed by constructors and functions of the core classes which represent a WOT:
 * - {@link Persistent}
 * - {@link Identity} & {@link OwnIdentity}
 * - {@link Trust}
 * - {@link Score}
 *
 * @seee WebOfTrustInterface
 * @author xor (xor@freenetproject.org)
 */
public final class MockWebOfTrust extends WebOfTrustInterface {

	private final Database mDatabase = new MockDatabase();
	
    @Override public ObjectSet<Identity> getAllIdentities() {
        throw new UnsupportedOperationException("Not implemented.");
    }

    @Override public ObjectSet<Trust> getAllTrusts() {
        throw new UnsupportedOperationException("Not implemented.");
    }

    @Override public ObjectSet<Score> getAllScores() {
        throw new UnsupportedOperationException("Not implemented.");
    }
	
	@Override
	protected PluginRespirator getPluginRespirator() {
		throw new UnsupportedOperationException("Not implemented.");
	}

	@Override
	protected Database getDatabase() {
		return mDatabase;
	}

	@Override
	protected SubscriptionManager getSubscriptionManager() {
		throw new UnsupportedOperationException("Not implemented.");
	}

	@Override
	protected FCPInterface getFCPInterface() {
		throw new UnsupportedOperationException("Not implemented.");
	}

	/**
	 * The main goal of this fake {@link Database} is to allow {@link Identity}/{@link Trust}/{@link Score} objects to
	 * work. I've implemented all functions which are necessary for this.
	 * 
	 * I've made all other functions throw {@link UnsupportedOperationException} to ensure that people don't accidentally try to
	 * use this database as a real one. 
	 */
	private static final class MockDatabase implements Database {
		@Override public Query query() {
			throw new UnsupportedOperationException("Not implemented.");
		}

		@Override public void readFields(Class<? extends Persistent> type, Consumer<Object[]> reader,
				String... fields) {
			throw new UnsupportedOperationException("Not implemented.");
		}

		@Override public void store(Object object) { }

		@Override public void storeCollection(Object collection, int depth) { }

		@Override public void delete(Object object) { }

		@Override public void deleteCollection(Object collection) { }

		/** It is safe to do nothing: Objects which are not stored in a real database are always active. */
		@Override public void activate(Object object, int depth) { }

		/** See {@link #activate(Object, int)}. */
		@Override public void refresh(Object object) { }

		@Override public boolean isStored(Object object) {
			// This function is typically used to detect whether we have to delete() something from the database so it would be safe to
			// return false. But SubscriptionManager also uses it to detect whether we have to send stuff to the Client: If the Client
			// is stored, it shall send things. So it is better to return true. Notice I don't plan to ever shove a MockWebOfTrust into the
			// SubscriptionManager but I would like to assume that people might do it by accident in the future.
			return true;
		}

		/** Used by {@link Persistent#toString()}. */
		@Override public long getID(Object object) {
			return 0;
		}

		/** Throws instead of doing nothing to ensure that people don't accidentally believe that a MockWebOfTrust can store changes. */
		@Override public void commit() {
			throw new UnsupportedOperationException("Not implemented.");
		}

		/** Throws instead of doing nothing to ensure that people don't accidentally believe that a MockWebOfTrust can undo changes. */
		@Override public void rollback() {
			throw new UnsupportedOperationException("Not implemented.");
		}

		@Override public void purge() {
			throw new UnsupportedOperationException("Not implemented.");
		}

		@Override public void close() {
			throw new UnsupportedOperationException("Not implemented.");
		}

		@Override public boolean isClosed() {
			throw new UnsupportedOperationException("Not implemented.");
		}

		@Override public boolean isDatabaseFailure(Throwable error) {
			throw new UnsupportedOperationException("Not implemented.");
		}

		@Override public void addListener(DatabaseListener listener) {
			throw new UnsupportedOperationException("Not implemented.");
		}
	}

}
