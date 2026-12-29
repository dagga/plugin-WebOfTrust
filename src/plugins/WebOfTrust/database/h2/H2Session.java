/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database.h2;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import plugins.WebOfTrust.Persistent;
import plugins.WebOfTrust.database.Database;
import plugins.WebOfTrust.database.Query;

/**
 * Reads the objects with one connection, and thus in one transaction. The base of {@link H2Database},
 * which can also change them, and of {@link H2Snapshot}, which cannot.
 *
 * {@link #mObjects} contains the objects which are in use, so there is only one object in memory for
 * each row. An object to which a field refers is created without reading its fields.
 * {@link #activate(Object, int)} reads them.
 *
 * All access to the connection and to the state of the objects is synchronized on this object. No lock
 * of another class of WebOfTrust is taken while holding it, so it cannot cause a deadlock.
 */
abstract class H2Session implements Database {

	/** For {@link #readFields(Class, Consumer, String...)}: H2 has the whole result in memory. */
	private static final int ROWS_PER_READ = 10 * 1000;

	final Schema mSchema;

	/** The objects which are in memory. */
	final ObjectMap mObjects = new ObjectMap();

	/** Contains the values of {@link #mObjects} whose object was garbage collected. */
	private final ReferenceQueue<Persistent> mCollectedObjects = new ReferenceQueue<Persistent>();

	private final CollectionOwners mCollectionOwners = new CollectionOwners();

	/** {@link H2Database#rollback()} replaces it if H2 closed it because of an error. */
	H2Connection mConnection;

	boolean mClosed = false;

	H2Session(Schema schema) {
		mSchema = schema;
	}

	/** @throws DatabaseException If this was closed. */
	final H2Connection getConnection() {
		if(mClosed)
			throw new DatabaseException("The database is closed");
		return mConnection;
	}

	@Override public final synchronized boolean isClosed() {
		return mClosed;
	}

	@Override public final Query query() {
		return new H2Query(this);
	}

	@Override public final synchronized void readFields(Class<? extends Persistent> type,
			Consumer<Object[]> reader, String... fields) {

		final Table table = mSchema.getTable(type);
		for(ClassMapping mapping : table.mClasses) {
			if(!type.isAssignableFrom(mapping.mClass))
				throw new IllegalArgumentException("Not a direct subclass of Persistent: " + type);
		}

		final StringBuilder sql = new StringBuilder("SELECT \"" + Table.ID_COLUMN + '"');
		final Column[] columns = new Column[fields.length];
		for(int i = 0; i < fields.length; ++i) {
			columns[i] = table.getColumn(fields[i]);
			if(columns[i].isReference())
				throw new IllegalArgumentException("Refers to a persistent object: " + fields[i]);
			sql.append(", \"").append(columns[i].mName).append('"');
		}
		sql.append(" FROM \"").append(table.mName).append("\" WHERE \"" + Table.ID_COLUMN
			+ "\" > ? ORDER BY \"" + Table.ID_COLUMN + "\" FETCH FIRST " + ROWS_PER_READ
			+ " ROWS ONLY");

		try {
			long lastID = 0; // The first one is 1
			int count;
			do {
				count = 0;
				final ResultSet rows = getConnection().query(sql.toString(), lastID);
				try {
					for(; rows.next(); ++count) {
						lastID = rows.getLong(1);
						final Object[] values = new Object[columns.length];
						for(int i = 0; i < values.length; ++i)
							values[i] = columns[i].fromSQL(this, Column.read(rows, i + 2));
						reader.accept(values);
					}
				} finally {
					rows.close();
				}
			} while(count == ROWS_PER_READ);
		} catch(SQLException e) {
			throw new DatabaseException(e);
		}
	}

	@Override public final void activate(Object object, int depth) {
		if(depth < 1 || object == null)
			return;

		if(object instanceof Persistent) {
			final Persistent persistent = (Persistent)object;
			// An active object of another session, for example of a database which was closed, does not need
			// anything. An inactive one would silently seem to have no content, so getState() throws.
			final StoredObject anyState = (StoredObject)persistent.getDatabaseState();
			if(anyState != null && anyState.mSession != this && anyState.mActive)
				return;

			final StoredObject state = getState(persistent);
			if(state == null)
				return;

			if(!state.mActive)
				readFieldsIfInactive(persistent, state);

			if(depth > 1) {
				for(Column column : mSchema.getMapping(persistent.getClass()).mReferences)
					activate(column.get(persistent), depth - 1);
			}
		}
	}

	@Override public final synchronized void refresh(Object object) {
		if(object instanceof Persistent) {
			final StoredObject state = getState((Persistent)object);
			if(state != null) {
				readFields((Persistent)object, state);
			}
		} else if(object != null)
			refreshCollection(object);
	}

	/** @return An empty map for the content of a field of type HashMap. */
	HashMap<String, Object> createMap() {
		return new HashMap<String, Object>();
	}

	private void refreshCollection(Object collection) {
		final StoredObject state = mCollectionOwners.get(collection);
		final Persistent owner = state != null ? state.get() : null;
		if(owner == null || !state.mStored)
			return;

		final ClassMapping mapping = mSchema.getMapping(owner.getClass());
		for(int i = 0; i < mapping.mColumns.size(); ++i) {
			final Column column = mapping.mColumns.get(i);
			if(column.get(owner) == collection) {
				column.setContent(collection, column.fromSQL(this, readStoredRow(mapping, state.mID)[i]));
				return;
			}
		}
	}

	/** Must be called when the fields of the object were read or stored. */
	final void rememberCollections(ClassMapping mapping, Persistent object, StoredObject state) {
		for(Column column : mapping.mCollections) {
			final Object collection = column.get(object);
			if(collection != null)
				mCollectionOwners.put(collection, state);
		}
	}

	private synchronized void readFieldsIfInactive(Persistent object, StoredObject state) {
		if(!state.mActive) // Another thread may have read them
			readFields(object, state);
	}

	private void readFields(Persistent object, StoredObject state) {
		if(!state.mStored)
			return;

		final ClassMapping mapping = mSchema.getMapping(object.getClass());
		setFields(mapping, object, state, readStoredRow(mapping, state.mID));
	}

	/** @param values See {@link #readRow(ClassMapping, long)}. */
	private void setFields(ClassMapping mapping, Persistent object, StoredObject state,
			Object[] values) {

		// All values are converted before the first field is set, so an exception does not leave a half
		// read object.
		for(int i = 0; i < values.length; ++i)
			values[i] = mapping.mColumns.get(i).fromSQL(this, values[i]);
		for(int i = 0; i < values.length; ++i)
			mapping.mColumns.get(i).set(object, values[i]);
		rememberCollections(mapping, object, state);
		state.mActive = true;
	}

	/**
	 * The row is read completely before its values are used, because creating the objects to which it
	 * refers can use the same statement.
	 *
	 * @return The values of the columns, see {@link Column#fromSQL(H2Session, Object)}. Null if there
	 *     is no such row.
	 */
	final Object[] readRow(ClassMapping mapping, long id) {
		try {
			final ResultSet row = getConnection().query(mapping.mSelectSQL, id);
			try {
				if(!row.next())
					return null;
				final Object[] result = new Object[mapping.mColumns.size()];
				for(int i = 0; i < result.length; ++i)
					result[i] = Column.read(row, i + 1);
				return result;
			} finally {
				row.close();
			}
		} catch(SQLException e) {
			throw new DatabaseException(e);
		}
	}

	@Override public final synchronized boolean isStored(Object object) {
		final StoredObject state = getOwnState(object);
		return state != null && state.mStored;
	}

	@Override public final synchronized long getID(Object object) {
		final StoredObject state = getOwnState(object);
		return state != null && state.mStored ? state.mID : 0;
	}

	@Override public final synchronized void purge() {
		System.gc();
		forgetCollectedObjects();
	}

	/** As {@link #readRow(ClassMapping, long)}, but throws if there is no such row. */
	final Object[] readStoredRow(ClassMapping mapping, long id) {
		final Object[] result = readRow(mapping, id);
		if(result == null)
			throw new DatabaseException("Object not found: " + mapping.mName + " " + id);
		return result;
	}

	@Override public final boolean isDatabaseFailure(Throwable error) {
		return error instanceof DatabaseException;
	}

	/** @return Null if the object was neither stored in nor obtained from this session. */
	private StoredObject getOwnState(Object object) {
		if(!(object instanceof Persistent))
			return null;
		final StoredObject state = (StoredObject)((Persistent)object).getDatabaseState();
		return state != null && state.mSession == this ? state : null;
	}

	/**
	 * @return Null if the object is not stored in any database.
	 * @throws IllegalArgumentException If it is an object of another session. Without this, storing an
	 *     object of a {@link H2Snapshot} would create a second row for it, and a query for the objects
	 *     which refer to it would find nothing.
	 */
	final StoredObject getState(Persistent object) {
		final StoredObject state = (StoredObject)object.getDatabaseState();
		if(state != null && state.mSession != this)
			throw new IllegalArgumentException("The object belongs to another database or snapshot: "
				+ object.getClass().getSimpleName() + " " + state.mID);
		return state;
	}

	/** @return The ID of the object, or one which no object has if it is not stored. */
	final synchronized long getIDForQuery(Persistent object) {
		final StoredObject state = getState(object);
		return state != null && state.mStored ? state.mID : 0;
	}

	final StoredObject addToMemory(Persistent object, long id, boolean stored, boolean active) {
		forgetCollectedObjects();
		final StoredObject state
			= new StoredObject(this, id, object, stored, active, mCollectedObjects);
		object.setDatabaseState(state);
		mObjects.put(state);
		return state;
	}

	final void forgetCollectedObjects() {
		Reference<? extends Persistent> state;
		while((state = mCollectedObjects.poll()) != null)
			mObjects.remove((StoredObject)state);
	}

	/** @return The value for the column of a field which refers to the given object. */
	abstract long getIDForReference(Object object);

	/**
	 * @return True if the object was deleted, but the deletion was not committed yet. The objects which
	 *     refer to it must get it until then, because the deletion can be undone.
	 */
	abstract boolean isDeletionUncommitted(long id);

	/**
	 * @param type The type of the field which refers to the object.
	 * @return The object with the given ID, which is not active if it was not in memory. Null if it was
	 *     deleted, after the commit.
	 */
	final synchronized Persistent getObject(Class<?> type, long id) {
		final StoredObject state = mObjects.get(id);
		final Persistent object = state != null ? state.get() : null;
		if(object != null)
			return state.mStored || isDeletionUncommitted(id) ? object : null;

		final Table table = mSchema.getTable(type);
		final String className;
		try {
			className = getClassName(table, id);
		} catch(SQLException e) {
			throw new DatabaseException(e);
		}
		if(className == null)
			return null;

		final Persistent result = mSchema.getMapping(className).newInstance();
		addToMemory(result, id, true, false);
		return result;
	}

	/** @return See {@link ClassMapping#mName}. Null if the table does not contain the object. */
	final String getClassName(Table table, long id) throws SQLException {
		final ResultSet row = getConnection().query(table.mSelectClassSQL, id);
		try {
			return row.next() ? row.getString(1) : null;
		} finally {
			row.close();
		}
	}

	/**
	 * @return The active object with the given ID, which a query returned. Null if it was deleted since
	 *     then.
	 */
	final synchronized Persistent getActiveObject(ClassMapping mapping, long id) {
		StoredObject state = mObjects.get(id);
		Persistent object = state != null ? state.get() : null;
		if(object != null) {
			if(!state.mStored)
				return null;
			activate(object, 1);
			return object;
		}

		final Object[] values = readRow(mapping, id);
		if(values == null)
			return null;
		object = mapping.newInstance();
		// Before the fields are set, because the objects to which they refer may refer to this object.
		state = addToMemory(object, id, true, false);
		setFields(mapping, object, state, values);
		return object;
	}

	/**
	 * Executes the SQL of a {@link H2Query} and adds the objects to the result.
	 *
	 * @param skipDuplicates True if the SQL can return the same object more than once.
	 */
	final synchronized void executeQuery(String sql, List<Object> parameters,
			boolean skipDuplicates, H2ObjectSet<?> result) {

		final Set<Long> ids = skipDuplicates ? new HashSet<Long>() : null;
		try {
			final ResultSet rows = getConnection().query(sql, parameters.toArray());
			try {
				while(rows.next()) {
					final long id = rows.getLong(1);
					if(ids == null || ids.add(id))
						result.add(mSchema.getMapping(rows.getString(2)), id);
				}
			} finally {
				rows.close();
			}
		} catch(SQLException e) {
			throw new DatabaseException(e);
		}
	}

}
