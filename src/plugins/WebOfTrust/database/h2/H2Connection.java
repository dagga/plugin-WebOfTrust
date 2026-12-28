/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database.h2;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;

import org.h2.engine.Session;
import org.h2.engine.SessionLocal;
import org.h2.jdbc.JdbcConnection;

/** A connection and the SQL statements which were prepared for it. Not thread safe. */
final class H2Connection {

	private final Connection mConnection;

	/** Key = SQL. The number of different statements is limited because the values are parameters. */
	private final Map<String, PreparedStatement> mStatements = new HashMap<String, PreparedStatement>();

	private FileCompactor mFileCompactor = null;

	H2Connection(Connection connection) {
		mConnection = connection;
	}

	/** The result must be closed before the same SQL is executed again. */
	ResultSet query(String sql, Object... parameters) throws SQLException {
		return prepare(sql, parameters).executeQuery();
	}

	/** @return The number of changed rows. */
	int update(String sql, Object... parameters) throws SQLException {
		return prepare(sql, parameters).executeUpdate();
	}

	/** Executes a statement which is only needed once. */
	void execute(String sql) throws SQLException {
		final Statement statement = mConnection.createStatement();
		try {
			statement.execute(sql);
		} finally {
			statement.close();
		}
	}

	void commit() throws SQLException {
		mConnection.commit();
	}

	void rollback() throws SQLException {
		mConnection.rollback();
	}

	void setAutoCommit(boolean autoCommit) throws SQLException {
		mConnection.setAutoCommit(autoCommit);
	}

	FileCompactor getFileCompactor() throws SQLException {
		if(mFileCompactor == null) {
			final Session session = mConnection.unwrap(JdbcConnection.class).getSession();
			mFileCompactor
				= new FileCompactor(((SessionLocal)session).getDatabase().getStore().getMvStore());
		}
		return mFileCompactor;
	}

	/** Also closes the database if there is no other connection. Does nothing if H2 closed it already. */
	void close() throws SQLException {
		mStatements.clear();
		mConnection.close();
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

}
