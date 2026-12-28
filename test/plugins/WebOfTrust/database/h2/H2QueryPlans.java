/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.database.h2;

import java.io.Closeable;
import java.io.File;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.Properties;
import java.util.Set;

import org.h2.Driver;

import plugins.WebOfTrust.database.Query;

/**
 * Shows how H2 executes the queries of a {@link H2Database} which is open.
 *
 * Uses its own connection and only features of H2, not the internals of {@link H2Database}. So it
 * only sees what was committed. */
public final class H2QueryPlans implements Closeable {

	private final Connection mConnection;

	/** @param file The file with which the {@link H2Database} was opened. */
	public H2QueryPlans(File file) throws SQLException {
		final String name = file.getAbsolutePath();
		final Properties login = new Properties();
		login.setProperty("user", "sa");
		login.setProperty("password", "");
		// H2 uses the database which is open already if the name is the same.
		mConnection = new Driver().connect("jdbc:h2:" + SafeFilePath.PREFIX
			+ name.substring(0, name.length() - H2Database.FILE_EXTENSION.length())
			+ ";IFEXISTS=TRUE", login);
		execute("SET QUERY_STATISTICS TRUE");
	}

	private void execute(String sql) throws SQLException {
		mConnection.createStatement().execute(sql);
	}

	/** Executes the query.
	 *
	 * @return The SQL to which it was translated. */
	public Set<String> getSQL(Query query) throws SQLException {
		execute("SET QUERY_STATISTICS FALSE"); // Forgets the previous queries
		execute("SET QUERY_STATISTICS TRUE");
		query.execute();
		final Set<String> result = new LinkedHashSet<String>();
		final ResultSet statements = mConnection.createStatement().executeQuery(
			"SELECT SQL_STATEMENT FROM INFORMATION_SCHEMA.QUERY_STATISTICS");
		while(statements.next()) {
			final String sql = statements.getString(1);
			if(sql.startsWith("SELECT ") && !sql.contains("INFORMATION_SCHEMA"))
				result.add(sql);
		}
		statements.close();
		return result;
	}

	/** H2 chooses the plan now, {@link #getPlan(PreparedStatement)} returns it. */
	public PreparedStatement prepareExplain(String sql) throws SQLException {
		return mConnection.prepareStatement("EXPLAIN " + sql);
	}

	/** @return The SQL with a comment after the name of each table which contains the index. */
	public static String getPlan(PreparedStatement explain) throws SQLException {
		final ResultSet result = explain.executeQuery();
		result.next();
		final String plan = result.getString(1);
		result.close();
		return plan;
	}

	@Override public void close() {
		try {
			mConnection.close();
		} catch(SQLException e) {
			throw new DatabaseException(e);
		}
	}

}
