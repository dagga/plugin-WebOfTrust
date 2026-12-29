/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database.h2;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import org.h2.Driver;
import org.h2.engine.Constants;
import org.h2.mvstore.MVStoreTool;
import org.h2.store.fs.FilePath;

import plugins.WebOfTrust.Persistent;
import plugins.WebOfTrust.database.Database;
import plugins.WebOfTrust.database.DatabaseListener;
import plugins.WebOfTrust.database.DatabaseSnapshot;
import plugins.WebOfTrust.database.ObjectSet;
import plugins.WebOfTrust.database.Query;
import plugins.WebOfTrust.database.SnapshotSource;
import freenet.support.Logger;

/**
 * Stores the objects in a file of the SQL database H2, see https://h2database.com/ : Each {@link Table} contains the objects of one class and
 * of its subclasses.
 *
 * What was committed must survive if the node is killed, if the power fails or if the disk is full. The defaults of H2 do not guarantee that,
 * so do not change {@link #SETTINGS}, {@link SafeFilePath}, {@link #create(File)} or the version of H2 without repeating the
 * crash tests, see https://github.com/dagga/plugin-WebOfTrust/issues/45
 *
 * There is one connection for all threads which change something, and thus one transaction. Each
 * snapshot has another one, see {@link SnapshotPool}.
 */
public final class H2Database extends H2Session implements SnapshotSource {

	/** The extension which H2 adds to the name of the file. */
	public static final String FILE_EXTENSION = Constants.SUFFIX_MV_FILE;

	/**
	 * <ul>
	 * <li>WRITE_DELAY=0: H2 writes each commit immediately. Otherwise a commit could be lost, or a part
	 * of it.</li>
	 * <li>RETENTION_TIME=0: The space of old data is used again as soon as no commit and no snapshot
	 * needs it. The default of 45 seconds is only a protection against disks which write in another
	 * order, for which we have {@link SafeFilePath}. With it, the file gets very large during an import
	 * of many trust lists.</li>
	 * <li>MAX_COMPACT_TIME=0: See {@link #closeConnection()} instead.</li>
	 * <li>DB_CLOSE_ON_EXIT=FALSE: WebOfTrust closes the database when the node shuts down.</li>
	 * <li>TRACE_LEVEL_FILE=0: No log file. Errors are thrown as exceptions, which WebOfTrust logs.</li>
	 * <li>PAGE_SIZE: In bytes. The default is 16384. The indices change random pages, so with 4096 the
	 * commit of a trust list writes half as much.</li>
	 * <li>CACHE_SIZE: In KiB.</li>
	 * <li>ANALYZE_AUTO=0: No statistics. H2 creates them from samples while it writes, so it could
	 * suddenly choose worse indices, or the statement which was prepared when the tables were empty
	 * would keep a bad one. {@link Column#mSelectivity} is used instead.</li>
	 * <li>OPTIMIZE_REUSE_RESULTS=0: H2 would return the result of the last execution of a statement if nothing was committed since then. But
	 * in a snapshot, that result can be older than the last commit, and the next snapshot which uses the connection would get it.</li>
	 * <li>MAX_MEMORY_ROWS: No limit. H2 would write larger results to the directory for temporary files,
	 * without {@link SafeFilePath}.</li>
	 * </ul>
	 */
	private static final String SETTINGS = ";WRITE_DELAY=0;RETENTION_TIME=0;MAX_COMPACT_TIME=0"
		+ ";DB_CLOSE_ON_EXIT=FALSE;TRACE_LEVEL_FILE=0;PAGE_SIZE=4096;CACHE_SIZE=16384;ANALYZE_AUTO=0"
		+ ";OPTIMIZE_REUSE_RESULTS=0"
		+ ";MAX_MEMORY_ROWS=" + Integer.MAX_VALUE;

	/** For {@link #connect(File, String)}: Fails if the file does not exist, instead of creating it. */
	static final String MUST_EXIST = ";IFEXISTS=TRUE";

	/** See {@link Column#mSelectivity}. There are only a few classes. */
	private static final int CLASS_SELECTIVITY = 1;

	/** The IDs of new objects are taken from this sequence. An ID is never used again, so a reference to a deleted object stays invalid. */
	private static final String ID_SEQUENCE = "OBJECT_ID_SEQUENCE";

	/** The operating system may keep what H2 wrote in memory, so it would be lost if the power failed. */
	private static final String FORCE_TO_DISK = "CHECKPOINT SYNC";

	/**
	 * The increment of {@link #ID_SEQUENCE}. Large because H2 writes all pages which were changed by the current transaction when it gets a
	 * new value: With 100, the file of a large import was several times larger. The unused IDs are lost when the database is closed.
	 */
	private static final int IDS_PER_SEQUENCE_VALUE = 1000 * 1000;

	/** The time which a commit may need in addition to keep the file small. Usually it needs far less. */
	private static final int MAX_COMPACTION_MS = 500;

	/** With this, the file is not much larger than its content while it is closed. This usually takes one or two seconds. */
	private static final int MIN_USED_PERCENT_WHEN_CLOSED = 80;

	/** More than possible, see {@link #closeConnection(int)}. */
	private static final int ALWAYS_DEFRAGMENT = 101;

	/** If the node was killed the file may be large, but opening it should not take longer than necessary. */
	private static final int MIN_USED_PERCENT_WHEN_OPENED = 40;

	/** {@link #copyFrom(Database)} commits, so the file does not become many times larger than its content. */
	private static final int OBJECTS_PER_COMMIT_OF_COPY = 10 * 1000;

	private final File mFile;

	private final SnapshotPool mSnapshots;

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

	/**
	 * Opens the database, creates it if the file does not exist.
	 *
	 * @param file Its name must end with {@link #FILE_EXTENSION}.
	 * @param classes All persistent classes, see {@link plugins.WebOfTrust.PersistentClasses}.
	 */
	public static H2Database open(File file, Collection<Class<? extends Persistent>> classes) {
		Logger.normal(H2Database.class, "Opening database using H2 " + Constants.FULL_VERSION);
		try {
			// If the node was killed while closeConnection() replaced the file, only the new one may exist
			MVStoreTool.compactCleanUp(file.getAbsolutePath());
			if(!file.exists())
				create(file);
			return new H2Database(file, new Schema(classes));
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
		connect(temporaryFile, "").close(); // Also closes the database, as there is no other connection. H2 forces the file to the disk then.
		FilePath.get(SafeFilePath.PREFIX + temporaryFile).moveTo(FilePath.get(SafeFilePath.PREFIX + file.getAbsolutePath()), true);
	}

	private static String getPathWithoutExtension(File file) {
		final String path = file.getAbsolutePath();
		if(!path.endsWith(FILE_EXTENSION))
			throw new IllegalArgumentException("Name does not end with " + FILE_EXTENSION + ": " + file);
		return path.substring(0, path.length() - FILE_EXTENSION.length());
	}

	/** Opens the database if it is not open yet. */
	static H2Connection connect(File file, String additionalSettings) throws SQLException {
		SafeFilePath.register();
		final Properties login = new Properties();
		login.setProperty("user", "sa");
		login.setProperty("password", "");
		final Driver driver = new Driver();
		// java.sql.DriverManager does not work with the class loader of plugins, and would refer to it forever.
		Driver.unload();
		return new H2Connection(InterruptedCommit.connect(driver, "jdbc:h2:" + SafeFilePath.PREFIX
			+ getPathWithoutExtension(file) + SETTINGS + additionalSettings, login));
	}

	private H2Database(File file, Schema schema) throws SQLException {
		super(schema);
		mFile = file;
		mSnapshots = new SnapshotPool(file, schema);
		connect();
		try {
			// H2 locks the file, but another connection of the same process would use the same database.
			if(!"1".equals(selectString("SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS")))
				throw new DatabaseException("The database is open already: " + mFile);

			// NO CACHE: H2 would skip IDs if it was not closed.
			mConnection.execute("CREATE SEQUENCE IF NOT EXISTS \"" + ID_SEQUENCE
				+ "\" START WITH 1 INCREMENT BY " + IDS_PER_SEQUENCE_VALUE + " NO CACHE");
			for(Table table : mSchema.mTables)
				createTable(table);
			mConnection.commit();
			if(mConnection.getFileCompactor().getUsedPercent() < MIN_USED_PERCENT_WHEN_OPENED) {
				closeConnection(MIN_USED_PERCENT_WHEN_OPENED);
				connect();
			}
		} catch(SQLException e) {
			mConnection.close();
			throw e;
		} catch(RuntimeException e) {
			mConnection.close();
			throw e;
		}
	}

	/** Must be called again after H2 closed the connection. */
	private void connect() throws SQLException {
		mNextID = mEndOfIDs = 0;
		mConnection = connect(mFile, MUST_EXIST);
		mConnection.setAutoCommit(false);
	}

	/**
	 * Also adds the columns and indices which are missing because the table was created by an older
	 * version of WebOfTrust. Each of these statements is a transaction.
	 */
	private void createTable(Table table) throws SQLException {
		finishAddingColumn(table);

		final StringBuilder sql = new StringBuilder("CREATE TABLE IF NOT EXISTS \"" + table.mName + "\"(\"" + Table.ID_COLUMN
			+ "\" BIGINT PRIMARY KEY, \"" + Table.CLASS_COLUMN + "\" VARCHAR NOT NULL SELECTIVITY " + CLASS_SELECTIVITY);
		for(Column column : table.mColumns.values())
			sql.append(", ").append(getDefinition(column));
		mConnection.execute(sql.append(')').toString());

		final Map<String, Integer> selectivities = getSelectivities(table);
		for(Column column : table.mColumns.values()) {
			if(!selectivities.containsKey(column.mName))
				mConnection.execute("ALTER TABLE \"" + table.mName + "\" ADD COLUMN " + getDefinition(column));
		}

		// Before the indices are used. Only changes something if an older version of WebOfTrust has created the column.
		setSelectivity(table, Table.CLASS_COLUMN, CLASS_SELECTIVITY, selectivities);
		for(Column column : table.mColumns.values()) {
			if(selectivities.containsKey(column.mName))
				setSelectivity(table, column.mName, column.mSelectivity, selectivities);
		}

		if(table.mClasses.size() > 1)
			createIndex(table, Table.CLASS_COLUMN);
		for(Column column : table.mIndexedColumns)
			createIndex(table, column.mName);
	}

	/** @return Key = the name of a column which exists. Value = see {@link Column#mSelectivity}. */
	private Map<String, Integer> getSelectivities(Table table) throws SQLException {
		final Map<String, Integer> result = new HashMap<String, Integer>();
		final ResultSet columns = mConnection.query("SELECT COLUMN_NAME, SELECTIVITY FROM INFORMATION_SCHEMA.COLUMNS"
			+ " WHERE TABLE_SCHEMA = 'PUBLIC' AND TABLE_NAME = ?", table.mName);
		while(columns.next())
			result.put(columns.getString(1), columns.getInt(2));
		columns.close();
		return result;
	}

	/**
	 * To add a column H2 copies the table to a new one with a temporary name, deletes the old one, and renames the new one. These are separate
	 * transactions. So if the node was killed the table may have the temporary name.
	 */
	private void finishAddingColumn(Table table) throws SQLException {
		boolean exists = false;
		final List<String> copies = new ArrayList<String>();
		final ResultSet tables = mConnection.query("SELECT TABLE_NAME FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA = 'PUBLIC'");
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
				mConnection.execute("DROP TABLE \"" + copy + '"'); // It may be incomplete
			else {
				Logger.error(H2Database.class, "Adding a column was interrupted, using the copy of the table: " + copy);
				mConnection.execute("ALTER TABLE \"" + copy + "\" RENAME TO \"" + table.mName + '"');
				exists = true;
			}
		}
	}

	/** Contains the selectivity because each statement which changes the schema is a commit, which waits for the disk. */
	private static String getDefinition(Column column) {
		return "\"" + column.mName + "\" " + column.mSQLType + " SELECTIVITY " + column.mSelectivity;
	}

	/** @param oldValues See {@link #getSelectivities(Table)}. */
	private void setSelectivity(Table table, String column, int percent, Map<String, Integer> oldValues) throws SQLException {
		if(!Integer.valueOf(percent).equals(oldValues.get(column)))
			mConnection.execute("ALTER TABLE \"" + table.mName + "\" ALTER COLUMN \"" + column + "\" SELECTIVITY " + percent);
	}

	private void createIndex(Table table, String column) throws SQLException {
		mConnection.execute("CREATE INDEX IF NOT EXISTS \"INDEX_" + table.mName + "_" + column + "\" ON \"" + table.mName + "\"(\"" + column + "\")");
	}

	@Override public DatabaseSnapshot openSnapshot() {
		return mSnapshots.open();
	}

	/** For tests: Shows whether a snapshot was forgotten to be closed. */
	public int getOpenSnapshotAmount() {
		return mSnapshots.size();
	}

	@Override public synchronized void store(Object object) {
		for(DatabaseListener listener : mListeners)
			listener.beforeStore(object);

		storePersistent((Persistent)object);
	}

	private void storePersistent(Persistent object) {
		final ClassMapping mapping = mSchema.getMapping(object.getClass());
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
		rememberCollections(mapping, object, state);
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

		for(DatabaseListener listener : mListeners)
			listener.beforeDelete(object);

		mStoredBeforeTransaction.putIfAbsent(state.mID, true);
		executeUpdate(mSchema.getMapping(object.getClass()).mDeleteSQL, state.mID);
		state.mStored = false;
		mDeletedObjects.put(state.mID, (Persistent)object);
	}

	@Override public synchronized void commit() {
		final boolean hasChanges = !mStoredBeforeTransaction.isEmpty();
		try {
			getConnection().commit();
			if(hasChanges)
				mConnection.execute(FORCE_TO_DISK);
		} catch(SQLException e) {
			throw new DatabaseException(e);
		}
		mStoredBeforeTransaction.clear();
		mDeletedObjects.clear();

		for(DatabaseListener listener : mListeners)
			listener.afterCommit();

		if(hasChanges)
			compactFile();
	}

	/** Does not throw, because the transaction was already committed. */
	private void compactFile() {
		try {
			mConnection.getFileCompactor().compact(MAX_COMPACTION_MS);
		} catch(SQLException | RuntimeException e) {
			Logger.error(this, "Compacting the database failed, opening it again", e);
			rollback();
		}
	}

	/**
	 * Objects which are still in use keep the values of their fields, as with db4o: The thread which uses one can change it afterwards, and
	 * store it later. Reading it again meanwhile, for example because a query returns it, would silently undo the change. All others are
	 * read again.
	 *
	 * If writing to the file failed, for example because the disk is full, H2 has closed the database. Then this opens it again, so WebOfTrust
	 * continues to work with what was committed before.
	 */
	@Override public synchronized void rollback() {
		try {
			undoChanges();
		} finally {
			for(DatabaseListener listener : mListeners)
				listener.afterRollback();
		}
	}

	private void undoChanges() {
		boolean isOpenedAgain = false;
		try {
			try {
				getConnection().rollback();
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
						change.setValue(getClassName(mSchema.getMapping(object.getClass()).mTable, state.mID) != null);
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
			if(!state.mStored)
				removeFromMemory(state);
		}
		mStoredBeforeTransaction.clear();
		mDeletedObjects.clear();
		forgetUnusedObjects();
	}

	/**
	 * WebOfTrust changes objects before it stores them. If something failed in between, nobody may get the changed values from a query
	 * afterwards. We cannot know which objects were changed.
	 */
	private void forgetUnusedObjects() {
		final WeakReference<Object> unused = new WeakReference<Object>(new Object());
		System.gc();
		if(unused.get() != null)
			Logger.error(this, "System.gc() does nothing, so changes which were not stored may be used. Remove -XX:+DisableExplicitGC!");
		forgetCollectedObjects();
	}

	/** Also closes all snapshots. */
	@Override public void close() {
		close(MIN_USED_PERCENT_WHEN_CLOSED);
	}

	/**
	 * Like {@link #close()}, but always replaces the file by one without unused space. That can contain deleted objects otherwise.
	 *
	 * @return False if this failed, for example because the disk is full, or if the database was closed already. The content is not
	 *     damaged then.
	 */
	public boolean closeAndDefragment() {
		return close(ALWAYS_DEFRAGMENT);
	}

	private synchronized boolean close(int minUsedPercent) {
		if(mClosed)
			return false;

		mClosed = true;
		mObjects.clear();
		mSnapshots.close();
		try {
			return closeConnection(minUsedPercent);
		} catch(SQLException e) {
			throw new DatabaseException(e);
		}
	}

	/**
	 * Also closes the database because there is no other connection. Everything which is not committed is lost.
	 *
	 * If less of the file is used, this copies the content to a new file, which then replaces it: If the node is killed meanwhile, the complete
	 * old file is still there. Also see {@link SafeFilePath#moveTo(FilePath, boolean)}.
	 *
	 * @return False if this copying failed.
	 */
	private boolean closeConnection(int minUsedPercent) throws SQLException {
		boolean isSuccessful = true;
		try {
			mConnection.rollback(); // SHUTDOWN COMPACT would commit
			if(mConnection.getFileCompactor().getUsedPercent() < minUsedPercent) {
				// H2 reads the pages in the order of the tables, which are spread over the whole file. This is slow on a hard disk, unless the
				// operating system has the file in memory.
				Files.copy(mFile.toPath(), OutputStream.nullOutputStream());
				mConnection.execute("SHUTDOWN COMPACT");
			}
		} catch(IOException | SQLException | RuntimeException e) {
			Logger.error(this, "Making the file of the database smaller failed", e);
			isSuccessful = false;
		}
		mConnection.close();
		return isSuccessful;
	}

	/**
	 * Copies all objects of another database into this one, which must be empty. The objects keep their IDs. Then opens the file again and
	 * compares its content with the other database. If this is interrupted, for example because the node is killed, the file contains only some
	 * of the objects.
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
			int insertedObjects = 0;
			for(Persistent object : objects) {
				final ClassMapping mapping = mSchema.getMapping(object.getClass());
				executeUpdate(mapping.mInsertSQL, getRowForCopy(source, mapping, object));
				lastID = Math.max(lastID, source.getID(object));
				if(++insertedObjects % OBJECTS_PER_COMMIT_OF_COPY == 0) {
					mConnection.commit();
					mConnection.getFileCompactor().compact(Long.MAX_VALUE);
				}
			}

			mConnection.execute("ALTER SEQUENCE \"" + ID_SEQUENCE + "\" RESTART WITH " + (lastID + 1));
			mConnection.commit(); // Not done by ALTER SEQUENCE, unlike by most statements which change the schema
			mConnection.execute(FORCE_TO_DISK);

			closeConnection(MIN_USED_PERCENT_WHEN_CLOSED);
			connect();
			long copiedObjects = 0;
			for(Table table : mSchema.mTables)
				copiedObjects += Long.parseLong(selectString("SELECT COUNT(*) FROM \"" + table.mName + '"'));
			if(copiedObjects != objects.size())
				throw new DatabaseException("The copy has " + copiedObjects + " objects instead of " + objects.size());
			for(Persistent object : objects) {
				final ClassMapping mapping = mSchema.getMapping(object.getClass());
				final Object[] expected = getRowForCopy(source, mapping, object);
				final Object[] actual = readStoredRow(mapping, source.getID(object));
				for(int i = 0; i < actual.length; ++i) {
					if(!mapping.mColumns.get(i).isSameSQL(expected[i], actual[i]))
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

	/** @return The first column of the only row. */
	private String selectString(String sql) throws SQLException {
		final ResultSet row = mConnection.query(sql);
		try {
			row.next();
			return row.getString(1);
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

	private void removeFromMemory(StoredObject state) {
		mObjects.remove(state);
		final Persistent object = state.get();
		if(object != null)
			object.setDatabaseState(null);
	}

	/** @return The value for the column of a field which refers to the given object. Stores the object if it is not stored yet. */
	@Override synchronized long getIDForReference(Object object) {
		if(mCopySource != null)
			return mCopySource.getID(object);

		final Persistent persistent = (Persistent)object;
		if(getState(persistent) == null)
			storePersistent(persistent);
		return getState(persistent).mID;
	}

	@Override boolean isDeletionUncommitted(long id) {
		return mDeletedObjects.containsKey(id);
	}

	private long newID() {
		if(mNextID == mEndOfIDs) {
			try {
				mNextID = Long.parseLong(selectString("SELECT NEXT VALUE FOR \"" + ID_SEQUENCE + "\""));
			} catch(SQLException e) {
				throw new DatabaseException(e);
			}
			mEndOfIDs = mNextID + IDS_PER_SEQUENCE_VALUE;
		}
		return mNextID++;
	}

	private void executeUpdate(String sql, Object... parameters) {
		final int updatedRows;
		try {
			updatedRows = getConnection().update(sql, parameters);
		} catch(SQLException e) {
			throw new DatabaseException(e);
		}
		if(updatedRows != 1)
			throw new DatabaseException("Object not found: " + sql);
	}

}
