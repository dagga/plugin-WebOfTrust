/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust;

import java.lang.reflect.Field;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import plugins.WebOfTrust.database.Constraint;
import plugins.WebOfTrust.database.Database;
import plugins.WebOfTrust.database.DatabaseListener;
import plugins.WebOfTrust.database.ObjectSet;
import plugins.WebOfTrust.database.Query;

import com.db4o.Db4o;
import com.db4o.ext.Db4oException;
import com.db4o.ext.ExtObjectContainer;
import com.db4o.ext.ObjectInfo;
import com.db4o.reflect.jdk.JdkReflector;

import freenet.support.Logger;


/** A {@link Database} which is stored with db4o. All use of db4o is in this class and in
 *  {@link Db4oDatabaseFile}, which opens the file. Together with {@link Db4oDatabaseUpgrade} they
 *  can be deleted once databases of db4o do not have to be read anymore. */
public final class Db4oDatabase implements Database {

	private final ExtObjectContainer mContainer;

	private final Collection<DatabaseListener> mListeners = new CopyOnWriteArrayList<DatabaseListener>();

	private static transient volatile boolean logDEBUG = false;

	static {
		Logger.registerClass(Db4oDatabase.class);
	}


	Db4oDatabase(ExtObjectContainer container) {
		mContainer = container;
	}

	/** Only for code which needs db4o itself. */
	public ExtObjectContainer getContainer() {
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

	@Override public void readFields(Class<? extends Persistent> type, Consumer<Object[]> reader,
			String... fieldNames) {

		final Field[] fields = new Field[fieldNames.length];
		for(int i = 0; i < fields.length; ++i) {
			fields[i] = getField(type, fieldNames[i]);
			if(Persistent.class.isAssignableFrom(fields[i].getType()))
				throw new IllegalArgumentException("Refers to a persistent object: " + fields[i]);
		}

		final Query query = query();
		query.constrain(type);
		for(Persistent object : query.<Persistent>execute()) {
			// The object itself can contain changes which were not stored, or which were rolled back.
			final Object stored = mContainer.ext().peekPersisted(object, 1, false);
			final Object[] values = new Object[fields.length];
			try {
				for(int i = 0; i < values.length; ++i)
					values[i] = fields[i].get(stored);
			} catch(IllegalAccessException e) {
				throw new RuntimeException(e);
			}
			reader.accept(values);
		}
	}

	/** The field may belong to a parent class. */
	private static Field getField(Class<?> type, String name) {
		for(Class<?> c = type; c != null; c = c.getSuperclass()) {
			try {
				final Field result = c.getDeclaredField(name);
				result.setAccessible(true);
				return result;
			} catch(NoSuchFieldException e) { } // Try the parent class
		}
		throw new IllegalArgumentException("Field not found: " + type + '.' + name);
	}

	@Override public void storeCollection(Object collection, int depth) {
		mContainer.store(collection, depth);
	}

	@Override public void delete(Object object) {
		if(mContainer.isStored(object)) {
			for(DatabaseListener listener : mListeners)
				listener.beforeDelete(object);
		}

		mContainer.delete(object);
	}

	@Override public void deleteCollection(Object collection) {
		mContainer.delete(collection);
	}

	@Override public void activate(Object object, int depth) {
		mContainer.activate(object, depth);
	}

	@Override public void refresh(Object object) {
		if(!mContainer.isStored(object))
			return;

		if(object instanceof HashMap) {
			// Workaround for a bug of db4o: The content of a HashMap can be missing if it was
			// activated with a too low depth before. refresh() was not tested to help against that.
			mContainer.deactivate(object);
			mContainer.activate(object, 3);
		} else
			mContainer.refresh(object, Integer.MAX_VALUE);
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

		for(DatabaseListener listener : mListeners)
			listener.afterRollback();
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

	@Override public boolean isDatabaseFailure(Throwable error) {
		return error instanceof Db4oException;
	}

	@Override public void addListener(DatabaseListener listener) {
		mListeners.add(listener);
	}


	/** Must be used for each access to a database file: db4o can damage it if e.g. the indices differ. */
	static com.db4o.config.Configuration getNewConfiguration(boolean readOnly) {
		com.db4o.config.Configuration cfg = Db4o.newConfiguration();
		
		if(readOnly)
			cfg.readOnly(true);
		
		// Required config options:
		cfg.reflectWith(new JdkReflector(Db4oDatabase.class.getClassLoader()));
		cfg.activationDepth(Persistent.DEFAULT_ACTIVATION_DEPTH);
		cfg.updateDepth(1); // This must not be changed: We only activate(this, 1) before store(this).
		Logger.normal(Db4oDatabase.class, "Default activation depth: " + cfg.activationDepth());
		cfg.exceptionsOnNotStorable(true);
        // The shutdown hook does auto-commit. We do NOT want auto-commit: if a transaction hasn't commit()ed, it's not safe to commit it.
        cfg.automaticShutDown(false);
        
        // Performance config options:
        cfg.callbacks(false); // We don't use callbacks yet. TODO: Investigate whether we might want to use them
        cfg.classActivationDepthConfigurable(false);
        
        // Registration of indices (also performance)
        
        for(Class<? extends Persistent> clazz : PersistentClasses.CLASSES) {
        	boolean classHasIndex = clazz.getAnnotation(Persistent.IndexedClass.class) != null;
        	
        	// TODO: We enable class indexes for all classes to make sure nothing breaks because it is the db4o default, check whether enabling
        	// them only for the classes where we need them does not cause any harm.
        	classHasIndex = true;
        	
        	if(logDEBUG) Logger.debug(Db4oDatabase.class, "Persistent class: " + clazz.getCanonicalName() + "; hasIndex==" + classHasIndex);
        	
        	// TODO: Make very sure that it has no negative side effects if we disable class indices for some classes
        	// Maybe benchmark in comparison to a database which has class indices enabled for ALL classes.
        	cfg.objectClass(clazz).indexed(classHasIndex);
   
        	// Check the class' fields for @IndexedField annotations
        	for(Field field : clazz.getDeclaredFields()) {
        		if(field.getAnnotation(Persistent.IndexedField.class) != null) {
        			if(logDEBUG) Logger.debug(Db4oDatabase.class, "Registering indexed field " + clazz.getCanonicalName() + '.' + field.getName());
        			cfg.objectClass(clazz).objectField(field.getName()).indexed(true);
        		}
        	}
        	
    		// Check whether the class itself has an @IndexedField annotation
    		final Persistent.IndexedField annotation =  clazz.getAnnotation(Persistent.IndexedField.class);
    		if(annotation != null) {
        		for(String fieldName : annotation.names()) {
        			if(logDEBUG) Logger.debug(Db4oDatabase.class, "Registering indexed field " + clazz.getCanonicalName() + '.' + fieldName);
        			cfg.objectClass(clazz).objectField(fieldName).indexed(true);
        		}
    		}
        }
        
        // TODO: We should check whether db4o inherits the indexed attribute to child classes, for example for this one:
        // Unforunately, db4o does not provide any way to query the indexed() property of fields, you can only set it
        // We might figure out whether inheritance works by writing a benchmark.
        
        return cfg;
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
