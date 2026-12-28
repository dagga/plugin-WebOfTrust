/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database;

/** A {@link Database} which can be read without waiting for the transactions which change it. */
public interface SnapshotSource {

	/**
	 * Can be called by any thread, without holding a lock. It neither waits for the transaction of
	 * another thread nor makes that wait, no matter how long either takes. The uncommitted changes are
	 * not visible, also not those of the calling thread.
	 *
	 * Throws an exception for which {@link Database#isDatabaseFailure(Throwable)} returns true if the
	 * database is closed.
	 */
	DatabaseSnapshot openSnapshot();

}
