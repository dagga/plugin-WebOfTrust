/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database.h2;

import java.io.File;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Properties;

import org.h2.Driver;

import plugins.WebOfTrust.Persistent;
import plugins.WebOfTrust.database.Database;

/**
 * Copies a whole database to a new {@link H2Database} by {@link H2Database#copyFrom(Database)}, but
 * removes the indices before, and creates them again after it.
 *
 * With indices each object changes many different pages of the file, so copying is much slower: A
 * real db4o database of 312 MB and 438000 objects took 33 to 39 seconds without them, while it was
 * not finished after 7 minutes with them.
 */
public final class H2BulkCopy {

	/** More than possible: Adding the indices always leaves unused space in the file. */
	private static final int ALWAYS_MAKE_FILE_SMALLER = 101;

	/**
	 * @param source See {@link H2Database#copyFrom(Database)}.
	 * @param sourceFile The new file gets its permissions.
	 * @param file The file of the new database. Must not exist. If an exception is thrown the file must
	 *     not be used, it can be incomplete.
	 * @param classes See {@link H2Database#open(File, Collection)}.
	 * @return The number of objects.
	 */
	public static int copy(Database source, File sourceFile, File file, Collection<Class<? extends Persistent>> classes) {
		final int objectCount;
		final int indexCount;
		H2Database copy = H2Database.open(file, classes);
		try {
			SafeFilePath.copyPermissions(sourceFile, file);
			indexCount = removeIndices(file);
			objectCount = copy.copyFrom(source);
		} finally {
			copy.close();
		}

		copy = H2Database.open(file, classes); // Adds the indices because they are missing
		try {
			final int newIndexCount = getIndices(file).size();
			if(newIndexCount != indexCount)
				throw new DatabaseException("The copy has " + newIndexCount + " indices instead of " + indexCount);
		} finally {
			copy.close(ALWAYS_MAKE_FILE_SMALLER);
		}
		return objectCount;
	}

	/** @return The number of the removed indices. */
	private static int removeIndices(File file) {
		final List<String> indices = getIndices(file);
		try {
			final Connection connection = connect(file);
			try {
				final Statement statement = connection.createStatement();
				for(String index : indices)
					statement.execute("DROP INDEX \"" + index + '"');
			} finally {
				connection.close();
			}
		} catch(SQLException e) {
			throw new DatabaseException(e);
		}
		return indices.size();
	}

	/** @return The names of all indices, except the ones of the primary keys. */
	private static List<String> getIndices(File file) {
		final List<String> result = new ArrayList<String>();
		try {
			final Connection connection = connect(file);
			try {
				final ResultSet rows = connection.createStatement().executeQuery(
					"SELECT INDEX_NAME FROM INFORMATION_SCHEMA.INDEXES WHERE TABLE_SCHEMA = 'PUBLIC' AND INDEX_TYPE_NAME = 'INDEX'");
				while(rows.next())
					result.add(rows.getString(1));
			} finally {
				connection.close();
			}
		} catch(SQLException e) {
			throw new DatabaseException(e);
		}
		return result;
	}

	/** The database must be open already: This is an additional connection to it, which thus uses its settings. */
	private static Connection connect(File file) throws SQLException {
		final Properties login = new Properties();
		login.setProperty("user", "sa");
		login.setProperty("password", "");
		final String path = file.getAbsolutePath();
		return new Driver().connect("jdbc:h2:" + SafeFilePath.PREFIX
			+ path.substring(0, path.length() - H2Database.FILE_EXTENSION.length()) + ";IFEXISTS=TRUE", login);
	}

	private H2BulkCopy() { }

}
