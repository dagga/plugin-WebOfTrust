/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database;

/** Is told about changes of a {@link Database}. Only for unit tests, see {@link Database#addListener(DatabaseListener)}. */
public interface DatabaseListener {

	/**
	 * Called before an object is stored, whether it is stored already or not. If this throws, the object is not stored, and the exception is
	 * passed to the caller of {@link Database#store(Object)}. Not called for the objects which are stored because the object refers to them.
	 */
	default void beforeStore(Object object) { }

	/** Called after a transaction was committed. */
	default void afterCommit() { }

}
