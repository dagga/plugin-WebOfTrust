/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database;

import java.util.function.Consumer;

import plugins.WebOfTrust.Persistent;

/**
 * The database in which WebOfTrust stores its objects, whose classes extend {@link Persistent}. The rest of the code only uses this interface,
 * so the library which stores the objects can be replaced, see https://github.com/dagga/plugin-WebOfTrust/issues/81
 *
 * <b>One object in memory per stored object:</b> While an object which was stored or obtained from the database is in use, the database
 * returns the same Java object for it, so objects can be compared with ==.
 *
 * <b>Activation:</b> An object which was obtained by a query is active: Its fields have the stored values. The objects to which its fields
 * refer may be inactive: Their fields are null or 0 until {@link #activate(Object, int)} reads them. So each getter of a persistent object
 * activates the object first, see {@link Persistent#checkedActivate(int)}. Activating an active object does not read it again: Changes
 * which were not stored yet are kept.
 *
 * <b>Transactions:</b> There is only one transaction at a time, for all threads: See {@link Persistent#transactionLock(Database)}. Queries
 * also return the uncommitted changes.
 */
public interface Database {

	/** @return A new query, see {@link Query}. */
	Query query();

	/**
	 * Reads some fields of all objects of a class, including its subclasses, without creating the objects. This is much faster if there are
	 * many. As with a query, the uncommitted changes are included, but not the changes of objects which were not stored yet.
	 *
	 * @param type The class. For {@link plugins.WebOfTrust.database.h2.H2Database}, it must be a direct subclass of {@link Persistent}.
	 * @param reader Called for each object with the values of the fields, in the order in which a query without a sort order returns the
	 *     objects. Must not use the database.
	 * @param fields The names of the fields. They must not refer to persistent objects.
	 */
	void readFields(Class<? extends Persistent> type, Consumer<Object[]> reader, String... fields);

	/**
	 * Stores the current values of the fields of the object, whether it is stored already or not. An object which was deleted can be stored
	 * again. Collections must be stored with {@link #storeCollection(Object, int)} before.
	 *
	 * The objects to which it refers are stored too if they are not stored yet, and so on. Changes of those which are stored already must be
	 * stored separately: It is undefined whether this function stores them.
	 */
	void store(Object object);

	/**
	 * Stores the content of a collection which is a field of a persistent object, for example an ArrayList or a HashMap. Must be called
	 * before {@link #store(Object)} is called for the object.
	 *
	 * @param depth How deep the objects in the collection are stored, too. 1 = only the collection.
	 */
	void storeCollection(Object collection, int depth);

	/**
	 * Deletes the object. The objects to which it refers are not deleted. After the commit, the fields which refer to it are null for queries
	 * and when they are read from the database. The objects in memory are not changed: Neither the deleted one nor those which refer to it.
	 */
	void delete(Object object);

	/** Deletes a collection which was stored with {@link #storeCollection(Object, int)}. */
	void deleteCollection(Object collection);

	/**
	 * Reads the fields of the object if it is inactive, see {@link Database}. Does nothing if the object is not stored.
	 *
	 * @param object A persistent object, or a collection which is a field of one. Null is allowed and ignored.
	 * @param depth 1 = only the object. 2 = also the objects to which its fields refer, and so on.
	 */
	void activate(Object object, int depth);

	/**
	 * Reads the fields of the object again, including its collections, even if it is active: Changes which were not stored, or which were
	 * undone by {@link #rollback()}, are lost. Does nothing if the object is not stored.
	 *
	 * @param object A persistent object, or a collection which is a field of an active one. Null is allowed and ignored.
	 */
	void refresh(Object object);

	/** @return True if the object is stored, including the uncommitted changes. */
	boolean isStored(Object object);

	/**
	 * @return The ID of the object in the database, or 0 if it is not stored. Not constant forever: It can change when WebOfTrust restarts.
	 *     Undefined if the object was deleted, but this was not committed yet: Use {@link #isStored(Object)}.
	 */
	long getID(Object object);

	/** Must be called while holding the lock {@link Persistent#transactionLock(Database)}. */
	void commit();

	/**
	 * Undoes all changes since the last commit. Must be called while holding the lock {@link Persistent#transactionLock(Database)}.
	 *
	 * Afterwards it is undefined whether an object in memory which was changed since the last commit, stored or not, keeps the changed
	 * values, or gets the stored ones when it is activated or returned by a query the next time. So its fields must be set again before it
	 * is stored again.
	 */
	void rollback();

	/** Forgets the objects in memory which are not in use anymore. Only for unit tests. */
	void purge();

	/** Does not commit: The changes since the last commit are lost. Does nothing if the database is closed already. */
	void close();

	boolean isClosed();

	/**
	 * @return True if the given exception, which was thrown by this database, means that the database itself failed, for example because the
	 *     disk is full. Then the transaction must not be committed.
	 */
	boolean isDatabaseFailure(Throwable error);

	void addListener(DatabaseListener listener);

}
