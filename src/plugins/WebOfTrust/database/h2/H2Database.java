/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database.h2;

import java.io.File;
import java.io.IOException;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import org.h2.Driver;
import org.h2.engine.Constants;

import plugins.WebOfTrust.Persistent;
import plugins.WebOfTrust.database.Database;
import plugins.WebOfTrust.database.DatabaseListener;
import plugins.WebOfTrust.database.ObjectSet;
import plugins.WebOfTrust.database.Query;
import freenet.support.Logger;

/**
 * Stores the objects in a file of the SQL database H2, see https://h2database.com/ : Each {@link Table} contains the objects of one class and
 * of its subclasses.
 *
 * What was committed must survive if the node is killed, if the power fails or if the disk is full. The defaults of H2 do not guarantee that,
 * so do not change {@link #SETTINGS}, {@link SafeFilePath}, {@link #create(File)} or the version of H2 without testing it again.
 *
 * There is one connection for all threads, and thus one transaction. All access to it is synchronized on this object. No other lock is taken
 * while holding it, so it cannot cause a deadlock.
 *
 * {@link #mObjects} contains the objects which are in use, so there is only one object in memory for each row. An object to which a field
 * refers is created without reading its fields. {@link #activate(Object, int)} reads them.
 */
public final class H2Database implements Database {

	/** The extension which H2 adds to the name of the file. */
	public static final String FILE_EXTENSION = Constants.SUFFIX_MV_FILE;

	/**
	 * <ul>
	 * <li>WRITE_DELAY=0: H2 writes each commit immediately. Otherwise a commit could be lost, or a part of it.</li>
	 * <li>DB_CLOSE_ON_EXIT=FALSE: WebOfTrust closes the database when the node shuts down.</li>
	 * <li>TRACE_LEVEL_FILE=0: No log file. Errors are thrown as exceptions, which WebOfTrust logs.</li>
	 * <li>CACHE_SIZE: In KiB.</li>
	 * <li>MAX_MEMORY_ROWS: No limit. H2 would write larger results to the directory for temporary files, without {@link SafeFilePath}.</li>
	 * </ul>
	 */
	private static final String SETTINGS = ";WRITE_DELAY=0;DB_CLOSE_ON_EXIT=FALSE;TRACE_LEVEL_FILE=0;CACHE_SIZE=16384;MAX_MEMORY_ROWS="
		+ Integer.MAX_VALUE;

	/** The IDs of new objects are taken from this sequence. An ID is never used again, so a reference to a deleted object stays invalid. */
	private static final String ID_SEQUENCE = "OBJECT_ID_SEQUENCE";

	/** The increment of {@link #ID_SEQUENCE}. */
	private static final int IDS_PER_SEQUENCE_VALUE = 100;

	private final File mFile;

	/** Is replaced by {@link #rollback()} if H2 closed it because of an error. */
	private Connection mConnection;

	private final List<Table> mTables;

	private final Map<Class<?>, ClassMapping> mClasses = new IdentityHashMap<Class<?>, ClassMapping>();

	/** The table which contains the objects to which a field of the given type can refer. Filled by {@link #getTable(Class)}. */
	private final Map<Class<?>, Table> mTablesOfTypes = new IdentityHashMap<Class<?>, Table>();

	/** Key = SQL. The number of different statements is limited because the values are parameters. */
	private final Map<String, PreparedStatement> mStatements = new HashMap<String, PreparedStatement>();

	/** Key = ID. The objects which are in memory. */
	private final Map<Long, StoredObject> mObjects = new HashMap<Long, StoredObject>();

	/** Contains the values of {@link #mObjects} whose object was garbage collected. */
	private final ReferenceQueue<Persistent> mCollectedObjects = new ReferenceQueue<Persistent>();

	/** Key = ID of an object which was stored or deleted since the last commit. Value = whether it was stored at the last commit. */
	private final Map<Long, Boolean> mStoredBeforeTransaction = new HashMap<Long, Boolean>();

	/**
	 * Key = ID. The objects which were deleted since the last commit: The objects which refer to them must get them until then, because the
	 * deletion can be undone by {@link #rollback()}.
	 */
	private final Map<Long, Persistent> mDeletedObjects = new HashMap<Long, Persistent>();

	private final List<DatabaseListener> mListeners = new CopyOnWriteArrayList<DatabaseListener>();

	private long mNextID = 0;

	/** The first ID which must not be used before getting the next value of {@link #ID_SEQUENCE}. */
	private long mEndOfIDs = 0;

	/** Null, except while {@link #copyFrom(Database)} is running. */
	private Database mCopySource = null;

	private boolean mClosed = false;

	/**
	 * Opens the database, creates it if the file does not exist.
	 *
	 * @param file Its name must end with {@link #FILE_EXTENSION}.
	 * @param classes All persistent classes, see {@link plugins.WebOfTrust.PersistentClasses}.
	 */
	public static H2Database open(File file, Collection<Class<? extends Persistent>> classes) {
		Logger.normal(H2Database.class, "Opening database using H2 " + Constants.FULL_VERSION);
		try {
			if(!file.exists())
				create(file);
			return new H2Database(file, Table.create(classes));
		} catch(IOException e) {
			throw new DatabaseException(e);
		} catch(SQLException e) {
			throw new DatabaseException(e);
		}
	}

	/** Creates an empty database with a temporary name: If the node is killed meanwhile, H2 may not be able to open the file. */
	private static void create(File file) throws IOException, SQLException {
		final File temporaryFile = new File(getPathWithoutExtension(file) + ".new" + FILE_EXTENSION);
		Files.deleteIfExists(temporaryFile.toPath());
		final Connection connection = connect(temporaryFile, "");
		try {
			connection.createStatement().execute("CHECKPOINT SYNC");
		} finally {
			connection.close(); // Also closes the database because there is no other connection
		}
		Files.move(temporaryFile.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE);
	}

	private static String getPathWithoutExtension(File file) {
		final String path = file.getAbsolutePath();
		if(!path.endsWith(FILE_EXTENSION))
			throw new IllegalArgumentException("Name does not end with " + FILE_EXTENSION + ": " + file);
		return path.substring(0, path.length() - FILE_EXTENSION.length());
	}

	private static Connection connect(File file, String additionalSettings) throws SQLException {
		SafeFilePath.register();
		final Properties login = new Properties();
		login.setProperty("user", "sa");
		login.setProperty("password", "");
		final Driver driver = new Driver();
		// java.sql.DriverManager does not work with the class loader of plugins, and would refer to it forever.
		Driver.unload();
		return driver.connect("jdbc:h2:" + SafeFilePath.PREFIX + getPathWithoutExtension(file) + SETTINGS + additionalSettings, login);
	}

	private H2Database(File file, List<Table> tables) throws SQLException {
		mFile = file;
		mTables = tables;
		for(Table table : tables) {
			for(ClassMapping mapping : table.mClasses)
				mClasses.put(mapping.mClass, mapping);
		}
		connect();
	}

	/** Also adds what is missing because the database was created by an older version of WebOfTrust. */
	private void connect() throws SQLException {
		mStatements.clear();
		mNextID = mEndOfIDs = 0;
		mConnection = connect(mFile, ";IFEXISTS=TRUE");
		try {
			final Statement statement = mConnection.createStatement();
			try {
				// H2 locks the file, but another connection of the same process would use the same database.
				final ResultSet sessions = statement.executeQuery("SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS");
				sessions.next();
				if(sessions.getInt(1) != 1)
					throw new DatabaseException("The database is open already: " + mFile);

				// NO CACHE: H2 would skip IDs if it was not closed.
				statement.execute("CREATE SEQUENCE IF NOT EXISTS \"" + ID_SEQUENCE + "\" START WITH 1 INCREMENT BY " + IDS_PER_SEQUENCE_VALUE + " NO CACHE");
				for(Table table : mTables)
					createTable(statement, table);
			} finally {
				statement.close();
			}

			mConnection.setAutoCommit(false);
		} catch(SQLException e) {
			mConnection.close();
			throw e;
		} catch(RuntimeException e) {
			mConnection.close();
			throw e;
		}
	}

	/** Also adds the columns and indices which are missing because the table was created by an older version of WebOfTrust. */
	private static void createTable(Statement statement, Table table) throws SQLException {
		final boolean isNew = !finishAddingColumn(statement, table);
		final StringBuilder sql = new StringBuilder("CREATE TABLE IF NOT EXISTS \"" + table.mName + "\"(\"" + Table.ID_COLUMN
			+ "\" BIGINT PRIMARY KEY, \"" + Table.CLASS_COLUMN + "\" VARCHAR NOT NULL");
		for(Column column : table.mColumns.values())
			sql.append(", \"").append(column.mName).append("\" ").append(column.mSQLType);
		statement.execute(sql.append(')').toString());

		final Set<String> existingColumns = new HashSet<String>();
		final ResultSet result = statement.executeQuery("SELECT * FROM \"" + table.mName + "\" WHERE FALSE");
		for(int i = 1; i <= result.getMetaData().getColumnCount(); ++i)
			existingColumns.add(result.getMetaData().getColumnName(i));
		result.close();
		for(Column column : table.mColumns.values()) {
			if(!existingColumns.contains(column.mName))
				statement.execute("ALTER TABLE \"" + table.mName + "\" ADD COLUMN \"" + column.mName + "\" " + column.mSQLType);
		}

		if(isNew) {
			// Until H2 has statistics it would prefer the index of the class to better ones, and queries which were prepared then keep it.
			setSelectivity(statement, table, Table.CLASS_COLUMN, 1);
			for(Column column : table.mIndexedColumns) {
				if(column.hasReferences())
					setSelectivity(statement, table, column.mName, 10); // The default is 50
			}
		}

		createIndex(statement, table, Table.CLASS_COLUMN);
		for(Column column : table.mIndexedColumns)
			createIndex(statement, table, column.mName);
	}

	/**
	 * To add a column H2 copies the table to a new one with a temporary name, deletes the old one, and renames the new one. These are separate
	 * transactions. So if the node was killed the table may have the temporary name.
	 *
	 * @return False if the table does not exist.
	 */
	private static boolean finishAddingColumn(Statement statement, Table table) throws SQLException {
		boolean exists = false;
		final List<String> copies = new ArrayList<String>();
		final ResultSet tables = statement.executeQuery("SELECT TABLE_NAME FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA = 'PUBLIC'");
		while(tables.next()) {
			final String name = tables.getString(1);
			if(name.equals(table.mName))
				exists = true;
			else if(name.matches(table.mName + "_COPY_[0-9]+_[0-9]+"))
				copies.add(name);
		}
		tables.close();

		if(!exists && copies.size() > 1)
			throw new DatabaseException("The table " + table.mName + " is missing, and there is more than one copy of it: " + copies);

		for(String copy : copies) {
			if(exists)
				statement.execute("DROP TABLE \"" + copy + '"'); // It may be incomplete
			else {
				Logger.error(H2Database.class, "Adding a column was interrupted, using the copy of the table: " + copy);
				statement.execute("ALTER TABLE \"" + copy + "\" RENAME TO \"" + table.mName + '"');
				exists = true;
			}
		}
		return exists;
	}

	private static void setSelectivity(Statement statement, Table table, String column, int percent) throws SQLException {
		statement.execute("ALTER TABLE \"" + table.mName + "\" ALTER COLUMN \"" + column + "\" SELECTIVITY " + percent);
	}

	private static void createIndex(Statement statement, Table table, String column) throws SQLException {
		statement.execute("CREATE INDEX IF NOT EXISTS \"INDEX_" + table.mName + "_" + column + "\" ON \"" + table.mName + "\"(\"" + column + "\")");
	}

	@Override public Query query() {
		return new H2Query(this);
	}

	@Override public synchronized void store(Object object) {
		for(DatabaseListener listener : mListeners)
			listener.beforeStore(object);

		storePersistent((Persistent)object);
	}

	private void storePersistent(Persistent object) {
		final ClassMapping mapping = getMapping(object.getClass());
		StoredObject state = getState(object);
		final boolean isNew = state == null || !state.mStored;

		if(isNew) {
			if(state == null)
				state = addToMemory(object, newID(), false, true);
			// Before the values of the fields are obtained, because the objects to which they refer may refer to this object.
			state.mStored = true;
			state.mActive = true;
		} else if(!state.mActive)
			throw new IllegalStateException("Object must be activated before it is stored: " + object);
		mStoredBeforeTransaction.putIfAbsent(state.mID, !isNew);

		executeUpdate(isNew ? mapping.mInsertSQL : mapping.mUpdateSQL, getRow(mapping, object, state.mID));
	}

	/** @return The parameters for {@link ClassMapping#mInsertSQL} and {@link ClassMapping#mUpdateSQL}. */
	private Object[] getRow(ClassMapping mapping, Persistent object, long id) {
		final Object[] result = new Object[mapping.mColumns.size() + 1];
		int i = 0;
		for(Column column : mapping.mColumns)
			result[i++] = column.toSQL(this, column.get(object));
		result[i] = id;
		return result;
	}

	/** Does nothing: The content of a collection is stored in the row of the object to which it belongs, by {@link #store(Object)}. */
	@Override public void storeCollection(Object collection, int depth) { }

	/** Does nothing, see {@link #storeCollection(Object, int)}. */
	@Override public void deleteCollection(Object collection) { }

	@Override public synchronized void delete(Object object) {
		final StoredObject state = getState((Persistent)object);
		if(state == null || !state.mStored)
			return;

		mStoredBeforeTransaction.putIfAbsent(state.mID, true);
		executeUpdate(getMapping(object.getClass()).mDeleteSQL, state.mID);
		state.mStored = false;
		mDeletedObjects.put(state.mID, (Persistent)object);
	}

	@Override public void activate(Object object, int depth) {
		if(depth < 1 || object == null)
			return;

		if(object instanceof Persistent) {
			final Persistent persistent = (Persistent)object;
			final StoredObject state = getState(persistent);
			if(state == null)
				return;

			if(!state.mActive)
				readFields(persistent, state);

			if(depth > 1) {
				for(Column column : getMapping(persistent.getClass()).mColumns) {
					if(column.hasReferences()) {
						final Object value = column.get(persistent);
						if(value != null)
							column.activateValue(this, value, depth - 1);
					}
				}
			}
		} else if(object instanceof Collection) {
			if(depth > 1) {
				for(Object element : (Collection<?>)object)
					activate(element, depth - 1);
			}
		}
	}

	/** Does nothing for collections: They are read with the object to which they belong. */
	@Override public synchronized void refresh(Object object) {
		final StoredObject state = object instanceof Persistent ? getState((Persistent)object) : null;
		if(state == null || !state.mStored)
			return;

		state.mActive = false;
		readFields((Persistent)object, state);
	}

	private synchronized void readFields(Persistent object, StoredObject state) {
		if(state.mActive || !state.mStored)
			return;

		final ClassMapping mapping = getMapping(object.getClass());
		final Object[] values = readRow(mapping, state.mID);

		// The row was read completely before this, because creating the objects to which it refers can use the same statement.
		// All values are converted before the first field is set, so an exception does not leave a half read object.
		for(int i = 0; i < values.length; ++i)
			values[i] = mapping.mColumns.get(i).fromSQL(this, values[i]);
		for(int i = 0; i < values.length; ++i)
			mapping.mColumns.get(i).set(object, values[i]);
		state.mActive = true;
	}

	/** @return The values of the columns, see {@link Column#fromSQL(H2Database, Object)}. */
	private Object[] readRow(ClassMapping mapping, long id) {
		try {
			final ResultSet row = executeQuery(mapping.mSelectSQL, id);
			try {
				if(!row.next())
					throw new DatabaseException("Object not found: " + mapping.mName + " " + id);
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

	@Override public synchronized boolean isStored(Object object) {
		final StoredObject state = object instanceof Persistent ? getState((Persistent)object) : null;
		return state != null && state.mStored;
	}

	@Override public synchronized long getID(Object object) {
		return isStored(object) ? getState((Persistent)object).mID : 0;
	}

	@Override public synchronized void commit() {
		try {
			mConnection.commit();
			if(!mStoredBeforeTransaction.isEmpty())
				forceToDisk();
		} catch(SQLException e) {
			throw new DatabaseException(e);
		}
		mStoredBeforeTransaction.clear();
		mDeletedObjects.clear();

		for(DatabaseListener listener : mListeners)
			listener.afterCommit();
	}

	/** The operating system may keep what H2 wrote in memory, so it would be lost if the power failed. */
	private void forceToDisk() throws SQLException {
		prepare("CHECKPOINT SYNC").execute();
	}

	/**
	 * The fields of the objects which were stored or deleted since the last commit are read again when they are activated the next time.
	 *
	 * If writing to the file failed, for example because the disk is full, H2 has closed the database. Then this opens it again, so WebOfTrust
	 * continues to work with what was committed before.
	 */
	@Override public synchronized void rollback() {
		if(mClosed)
			throw new IllegalStateException("The database is closed");

		boolean isOpenedAgain = false;
		try {
			try {
				mConnection.rollback();
			} catch(SQLException e) {
				Logger.error(this, "H2 closed the database because of an error, opening it again", e);
				connect();
				isOpenedAgain = true;
			}
			if(isOpenedAgain) { // The commit which failed may have been written completely
				for(Map.Entry<Long, Boolean> change : mStoredBeforeTransaction.entrySet()) {
					final StoredObject state = mObjects.get(change.getKey());
					final Persistent object = state != null ? state.get() : null;
					if(object != null)
						change.setValue(getClassName(getMapping(object.getClass()).mTable, state.mID) != null);
				}
			}
		} catch(SQLException e) {
			throw new DatabaseException(e);
		}

		for(Map.Entry<Long, Boolean> change : mStoredBeforeTransaction.entrySet()) {
			final StoredObject state = mObjects.get(change.getKey());
			if(state == null)
				continue;
			state.mStored = change.getValue();
			if(state.mStored)
				state.mActive = false; // The fields are not cleared because another thread may be reading them
			else
				removeFromMemory(state);
		}
		mStoredBeforeTransaction.clear();
		mDeletedObjects.clear();
	}

	@Override public synchronized void purge() {
		System.gc();
		forgetCollectedObjects();
	}

	@Override public synchronized void close() {
		if(mClosed)
			return;

		mClosed = true;
		try {
			if(!mConnection.isClosed()) { // H2 closes it if there was an error
				mConnection.rollback();
				mConnection.close(); // Also closes the database because there is no other connection
			}
		} catch(SQLException e) {
			throw new DatabaseException(e);
		} finally {
			mStatements.clear();
			mObjects.clear();
		}
	}

	@Override public synchronized boolean isClosed() {
		return mClosed;
	}

	@Override public boolean isDatabaseFailure(Throwable error) {
		return error instanceof DatabaseException;
	}

	/**
	 * Copies all objects of another database into this one, which must be empty. The objects keep their IDs. Then opens the file again and
	 * compares its content with the other database.
	 *
	 * @return The number of objects.
	 * @throws RuntimeException If the content of the databases is different, or if the copy failed for another reason. This database must not
	 * be used then.
	 */
	public synchronized int copyFrom(Database source) {
		final Query query = source.query();
		query.constrain(Persistent.class);
		final ObjectSet<Persistent> objects = query.execute();

		mCopySource = source;
		try {
			long lastID = 0;
			for(Persistent object : objects) {
				final ClassMapping mapping = getMapping(object.getClass());
				executeUpdate(mapping.mInsertSQL, getRowForCopy(source, mapping, object));
				lastID = Math.max(lastID, source.getID(object));
			}

			// This also commits.
			final Statement statement = mConnection.createStatement();
			try {
				statement.execute("ALTER SEQUENCE \"" + ID_SEQUENCE + "\" RESTART WITH " + (lastID + 1));
			} finally {
				statement.close();
			}
			mConnection.commit();
			forceToDisk();

			mConnection.close();
			connect();
			long copiedObjects = 0;
			for(Table table : mTables)
				copiedObjects += getSize(table);
			if(copiedObjects != objects.size())
				throw new DatabaseException("The copy has " + copiedObjects + " objects instead of " + objects.size());
			for(Persistent object : objects) {
				final ClassMapping mapping = getMapping(object.getClass());
				final Object[] expected = getRowForCopy(source, mapping, object);
				final Object[] actual = readRow(mapping, source.getID(object));
				for(int i = 0; i < actual.length; ++i) {
					if(!Column.isSameSQL(expected[i], actual[i]))
						throw new DatabaseException("The copy is different: " + mapping.mName + " " + source.getID(object) + " " + mapping.mColumns.get(i).mFieldName);
				}
			}
		} catch(SQLException e) {
			throw new DatabaseException(e);
		} finally {
			mCopySource = null;
		}
		return objects.size();
	}

	/** @return The number of objects in the table. */
	private long getSize(Table table) throws SQLException {
		final ResultSet row = executeQuery("SELECT COUNT(*) FROM \"" + table.mName + '"');
		try {
			row.next();
			return row.getLong(1);
		} finally {
			row.close();
		}
	}

	private Object[] getRowForCopy(Database source, ClassMapping mapping, Persistent object) {
		source.activate(object, 1);
		for(Column column : mapping.mColumns) {
			// Collections are separate objects in db4o. 3 is needed for the content of a HashMap.
			final Object value = column.get(object);
			if(value instanceof Collection || value instanceof Map)
				source.activate(value, 3);
		}
		return getRow(mapping, object, source.getID(object));
	}

	@Override public void addListener(DatabaseListener listener) {
		mListeners.add(listener);
	}


	/** @return Null if the object was neither stored in nor obtained from this database. */
	private StoredObject getState(Persistent object) {
		final StoredObject state = (StoredObject)object.getDatabaseState();
		return state != null && state.mDatabase == this ? state : null;
	}

	private ClassMapping getMapping(Class<?> clazz) {
		final ClassMapping result = mClasses.get(clazz);
		if(result == null)
			throw new IllegalArgumentException("Not a persistent class: " + clazz);
		return result;
	}

	List<Table> getTables() {
		return mTables;
	}

	/** @return The table which contains the objects to which a field of the given type can refer. */
	synchronized Table getTable(Class<?> type) {
		Table result = mTablesOfTypes.get(type);
		if(result == null) {
			for(Table table : mTables) {
				if(table.contains(type)) {
					if(result != null)
						throw new IllegalArgumentException("The database contains the class in more than one table: " + type);
					result = table;
				}
			}
			if(result == null)
				throw new IllegalArgumentException("Not a persistent class: " + type);
			mTablesOfTypes.put(type, result);
		}
		return result;
	}

	private StoredObject addToMemory(Persistent object, long id, boolean stored, boolean active) {
		forgetCollectedObjects();
		final StoredObject state = new StoredObject(this, id, object, stored, active, mCollectedObjects);
		object.setDatabaseState(state);
		mObjects.put(id, state);
		return state;
	}

	private void removeFromMemory(StoredObject state) {
		mObjects.remove(state.mID);
		final Persistent object = state.get();
		if(object != null)
			object.setDatabaseState(null);
	}

	private void forgetCollectedObjects() {
		Reference<? extends Persistent> state;
		while((state = mCollectedObjects.poll()) != null)
			mObjects.remove(((StoredObject)state).mID, state); // Not if the object was obtained again since then
	}

	/** @return The value for the column of a field which refers to the given object. Stores the object if it is not stored yet. */
	synchronized long getIDForReference(Object object) {
		if(mCopySource != null)
			return mCopySource.getID(object);

		final Persistent persistent = (Persistent)object;
		if(getState(persistent) == null)
			storePersistent(persistent);
		return getState(persistent).mID;
	}

	/**
	 * @param type The type of the field which refers to the object.
	 * @return The object with the given ID, which is not active if it was not in memory. Null if it was deleted, after the commit.
	 */
	synchronized Persistent getObject(Class<?> type, long id) {
		final StoredObject state = mObjects.get(id);
		final Persistent object = state != null ? state.get() : null;
		if(object != null)
			return state.mStored || mDeletedObjects.containsKey(id) ? object : null;

		final Table table = getTable(type);
		final String className;
		try {
			className = getClassName(table, id);
		} catch(SQLException e) {
			throw new DatabaseException(e);
		}
		if(className == null)
			return null;

		final Persistent result = table.getClassMapping(className).newInstance();
		addToMemory(result, id, true, false);
		return result;
	}

	/** @return See {@link ClassMapping#mName}. Null if the table does not contain the object. */
	private String getClassName(Table table, long id) throws SQLException {
		final ResultSet row = executeQuery(table.mSelectClassSQL, id);
		try {
			return row.next() ? row.getString(1) : null;
		} finally {
			row.close();
		}
	}

	/** @return The active object with the given ID, which a query returned. Null if it was deleted since then. */
	synchronized Persistent getActiveObject(ClassMapping mapping, long id) {
		final Persistent object = getObject(mapping.mClass, id);
		if(!isStored(object))
			return null;
		activate(object, 1);
		return object;
	}

	/** Executes the SQL of a {@link H2Query} and adds the objects to the result. */
	synchronized void executeQuery(Table table, String sql, List<Object> parameters, H2ObjectSet<?> result) {
		try {
			final ResultSet rows = executeQuery(sql, parameters.toArray());
			try {
				while(rows.next())
					result.add(table.getClassMapping(rows.getString(2)), rows.getLong(1));
			} finally {
				rows.close();
			}
		} catch(SQLException e) {
			throw new DatabaseException(e);
		}
	}

	private long newID() {
		if(mNextID == mEndOfIDs) {
			try {
				final ResultSet row = executeQuery("SELECT NEXT VALUE FOR \"" + ID_SEQUENCE + "\"");
				try {
					row.next();
					mNextID = row.getLong(1);
					mEndOfIDs = mNextID + IDS_PER_SEQUENCE_VALUE;
				} finally {
					row.close();
				}
			} catch(SQLException e) {
				throw new DatabaseException(e);
			}
		}
		return mNextID++;
	}

	private PreparedStatement prepare(String sql, Object... parameters) throws SQLException {
		PreparedStatement statement = mStatements.get(sql);
		if(statement == null) {
			statement = mConnection.prepareStatement(sql);
			mStatements.put(sql, statement);
		}
		for(int i = 0; i < parameters.length; ++i)
			statement.setObject(i + 1, parameters[i]);
		return statement;
	}

	/** The result must be closed before the same SQL is executed again. Must be called while synchronized on this object. */
	private ResultSet executeQuery(String sql, Object... parameters) throws SQLException {
		return prepare(sql, parameters).executeQuery();
	}

	private void executeUpdate(String sql, Object... parameters) {
		final int updatedRows;
		try {
			updatedRows = prepare(sql, parameters).executeUpdate();
		} catch(SQLException e) {
			throw new DatabaseException(e);
		}
		if(updatedRows != 1)
			throw new DatabaseException("Object not found: " + sql);
	}

}
