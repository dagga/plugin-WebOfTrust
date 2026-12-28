/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust;

import java.util.Collection;
import java.util.Iterator;
import java.util.concurrent.CopyOnWriteArrayList;

import plugins.WebOfTrust.database.Constraint;
import plugins.WebOfTrust.database.Database;
import plugins.WebOfTrust.database.DatabaseListener;
import plugins.WebOfTrust.database.ObjectSet;
import plugins.WebOfTrust.database.Query;
import com.db4o.ext.ExtObjectContainer;
import com.db4o.ext.ObjectInfo;


/** A {@link Database} which is stored with db4o. Opening, upgrading and defragmenting the file is
 *  still done by class {@link WebOfTrust}, which passes the opened db4o database. */
final class Db4oDatabase implements Database {

	private final ExtObjectContainer mContainer;

	private final Collection<DatabaseListener> mListeners = new CopyOnWriteArrayList<DatabaseListener>();


	Db4oDatabase(ExtObjectContainer container) {
		mContainer = container;
	}

	/** Only for code which needs db4o itself. */
	ExtObjectContainer getContainer() {
		return mContainer;
	}

	@Override public Query query() {
		return new Db4oQuery(mContainer.query());
	}

	@Override public void store(Object object) {
		for(DatabaseListener listener : mListeners)
			listener.beforeStore(object);

		mContainer.store(object);
	}

	@Override public void storeCollection(Object collection, int depth) {
		mContainer.store(collection, depth);
	}

	@Override public void delete(Object object) {
		mContainer.delete(object);
	}

	@Override public void deleteCollection(Object collection) {
		mContainer.delete(collection);
	}

	@Override public void activate(Object object, int depth) {
		mContainer.activate(object, depth);
	}

	@Override public boolean isStored(Object object) {
		return mContainer.isStored(object);
	}

	@Override public long getID(Object object) {
		final ObjectInfo info = mContainer.getObjectInfo(object);
		return info != null ? info.getInternalID() : 0;
	}

	@Override public void commit() {
		mContainer.commit();

		for(DatabaseListener listener : mListeners)
			listener.afterCommit();
	}

	@Override public void rollback() {
		// As of db4o 7.4 it seems necessary to call gc(); to cause rollback() to work.
		System.gc();
		mContainer.rollback();
		System.gc();
	}

	@Override public void purge() {
		System.gc();
		mContainer.purge();
		System.gc();
	}

	@Override public void close() {
		if(isClosed())
			return;

		rollback(); // Without this, close() would commit.
		mContainer.close();
	}

	@Override public boolean isClosed() {
		return mContainer.isClosed();
	}

	@Override public void addListener(DatabaseListener listener) {
		mListeners.add(listener);
	}


	private static final class Db4oQuery implements Query {

		private final com.db4o.query.Query mQuery;

		Db4oQuery(com.db4o.query.Query query) {
			mQuery = query;
		}

		@Override public Constraint constrain(Object classOrValue) {
			return new Db4oConstraint(mQuery.constrain(classOrValue));
		}

		@Override public Query descend(String fieldName) {
			return new Db4oQuery(mQuery.descend(fieldName));
		}

		@Override public Query orderAscending() {
			mQuery.orderAscending();
			return this;
		}

		@Override public Query orderDescending() {
			mQuery.orderDescending();
			return this;
		}

		@Override public <Type> ObjectSet<Type> execute() {
			return new Db4oObjectSet<Type>(mQuery.<Type>execute());
		}

	}


	private static final class Db4oConstraint implements Constraint {

		private final com.db4o.query.Constraint mConstraint;

		Db4oConstraint(com.db4o.query.Constraint constraint) {
			mConstraint = constraint;
		}

		@Override public Constraint identity() {
			mConstraint.identity();
			return this;
		}

		@Override public Constraint greater() {
			mConstraint.greater();
			return this;
		}

		@Override public Constraint smaller() {
			mConstraint.smaller();
			return this;
		}

		@Override public Constraint not() {
			mConstraint.not();
			return this;
		}

		@Override public Constraint like() {
			mConstraint.like();
			return this;
		}

		@Override public Constraint or(Constraint other) {
			return new Db4oConstraint(mConstraint.or(((Db4oConstraint)other).mConstraint));
		}

	}


	private static final class Db4oObjectSet<Type> implements ObjectSet<Type> {

		private final com.db4o.ObjectSet<Type> mObjectSet;

		Db4oObjectSet(com.db4o.ObjectSet<Type> objectSet) {
			mObjectSet = objectSet;
		}

		@Override public boolean hasNext() {
			return mObjectSet.hasNext();
		}

		@Override public Type next() {
			return mObjectSet.next();
		}

		@Override public Type get(int index) {
			return mObjectSet.get(index);
		}

		@Override public int size() {
			return mObjectSet.size();
		}

		@Override public boolean isEmpty() {
			return mObjectSet.isEmpty();
		}

		@Override public Iterator<Type> iterator() {
			return mObjectSet.iterator();
		}

	}

}
