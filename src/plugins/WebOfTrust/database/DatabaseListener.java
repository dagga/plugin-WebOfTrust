/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database;

/**
 * Is told about changes of a {@link Database}, see {@link Database#addListener(DatabaseListener)}. Called by the thread which does the change,
 * which holds the lock {@link plugins.WebOfTrust.Persistent#transactionLock(Database)} if it follows the rules.
 */
public interface DatabaseListener {

	/**
	 * Called before an object is stored, whether it is stored already or not. If this throws, the object is not stored, and the exception is
	 * passed to the caller of {@link Database#store(Object)}. Not called for the objects which are stored because the object refers to them.
	 */
	default void beforeStore(Object object) { }

	/** Called before an object which is stored is deleted. */
	default void beforeDelete(Object object) { }

	/** Called after the changes since the last commit were undone. Also if this failed, or if there were none. */
	default void afterRollback() { }

	/** Called after a transaction was committed. */
	default void afterCommit() { }

}
