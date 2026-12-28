/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database.h2;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import plugins.WebOfTrust.Persistent;
import plugins.WebOfTrust.database.Constraint;
import plugins.WebOfTrust.database.ObjectSet;
import plugins.WebOfTrust.database.Query;

/**
 * Translates a query to SQL. The objects are sorted by their ID, in addition to the order which the
 * query demands: The IDs are given in the order in which the objects are stored for the first time.
 *
 * In the SQL, T0 is the alias of the table of the objects which have the constraints. For a field of
 * an object to which these refer, T1 is the table of the referred object, and so on.
 */
final class H2Query implements Query {

	private static final String ID = "\"" + Table.ID_COLUMN + '"';

	private static final String CLASS = "\"" + Table.CLASS_COLUMN + '"';

	private final H2Session mSession;

	/** The query which {@link H2Session#query()} returned. Is this object if this is that one. */
	private final H2Query mRoot;

	/** The fields by which this is reached from {@link #mRoot}, which has none. */
	private final List<String> mPath;

	/** Only used in {@link #mRoot}: The constraints which are classes, for the objects themselves. */
	private final List<FieldConstraint> mClasses = new ArrayList<FieldConstraint>();

	/** Only used in {@link #mRoot}: All other constraints, also those of the fields. */
	private final List<H2Constraint> mConstraints = new ArrayList<H2Constraint>();

	/** Only used in {@link #mRoot}: The queries for the fields by which the result is sorted. */
	private final List<H2Query> mOrder = new ArrayList<H2Query>();

	private boolean mDescending = false;

	H2Query(H2Session session) {
		mSession = session;
		mRoot = this;
		mPath = new ArrayList<String>();
	}

	private H2Query(H2Query parent, String fieldName) {
		mSession = parent.mSession;
		mRoot = parent.mRoot;
		mPath = new ArrayList<String>(parent.mPath);
		mPath.add(fieldName);
	}

	@Override public Constraint constrain(Object classOrValue) {
		final FieldConstraint result = new FieldConstraint(classOrValue);
		if(this == mRoot && classOrValue instanceof Class)
			mClasses.add(result);
		else
			mRoot.mConstraints.add(result);
		return result;
	}

	@Override public Query descend(String fieldName) {
		return new H2Query(this, fieldName);
	}

	@Override public Query orderAscending() {
		return order(false);
	}

	@Override public Query orderDescending() {
		return order(true);
	}

	private Query order(boolean descending) {
		if(this == mRoot)
			throw new UnsupportedOperationException("Sorting is only possible by a field");
		mDescending = descending;
		mRoot.mOrder.add(this);
		return this;
	}

	/**
	 * If this was returned by {@link #descend(String)}, the result are the objects to which the field
	 * refers, without duplicates. The constraints and the order are those of the whole query.
	 */
	@Override public <Type> ObjectSet<Type> execute() {
		final StringBuilder sql = new StringBuilder();
		final List<Object> parameters = new ArrayList<Object>();
		Table lastTable = null;
		boolean isOneTable = true;
		for(Table table : mSession.mSchema.mTables) {
			final List<ClassMapping> classes = mRoot.getMatchingClasses(table);
			if(classes.isEmpty())
				continue;
			if(lastTable != null) {
				isOneTable = false;
				sql.append(" UNION ALL ");
			}
			lastTable = table;
			appendSelect(table, classes, sql, parameters);
		}

		final H2ObjectSet<Type> result = new H2ObjectSet<Type>(mSession);
		if(lastTable == null)
			return result;
		if(isOneTable)
			appendOrder(lastTable, sql);
		else if(mRoot.mOrder.isEmpty())
			sql.append(" ORDER BY 1");
		else
			throw new UnsupportedOperationException("Sorting is only possible for one table");
		mSession.executeQuery(sql.toString(), parameters, this != mRoot, result);
		return result;
	}

	/** @return The classes of the table which match {@link #mClasses}. */
	private List<ClassMapping> getMatchingClasses(Table table) {
		if(mClasses.isEmpty())
			throw new IllegalStateException("The query has no constraint for the class");
		final List<ClassMapping> result = new ArrayList<ClassMapping>(table.mClasses);
		for(FieldConstraint constraint : mClasses)
			result.removeIf(mapping -> !constraint.matches(mapping));
		return result;
	}

	private void appendSelect(Table table, List<ClassMapping> classes, StringBuilder sql,
			List<Object> parameters) {

		final String result = "T" + mPath.size();
		sql.append("SELECT ").append(result).append('.').append(ID).append(", ").append(result)
			.append('.').append(CLASS).append(" FROM \"").append(table.mName).append("\" T0");
		Table joined = table;
		for(int i = 0; i < mPath.size(); ++i) {
			final Column column = joined.getColumn(mPath.get(i));
			joined = column.getReferredTable(mSession.mSchema);
			sql.append(" INNER JOIN \"").append(joined.mName).append("\" T").append(i + 1)
				.append(" ON ");
			appendJoinCondition(i, column, sql);
		}

		String separator = " WHERE ";
		if(classes.size() != table.mClasses.size()) {
			sql.append(separator).append("T0.");
			appendIsClass(classes, sql);
			separator = " AND ";
		}
		for(H2Constraint constraint : mRoot.mConstraints) {
			sql.append(separator);
			constraint.appendSQL(table, sql, parameters);
			separator = " AND ";
		}
	}

	private void appendOrder(Table table, StringBuilder sql) {
		sql.append(" ORDER BY ");
		for(H2Query field : mRoot.mOrder) {
			field.appendValue(table, 0, sql);
			if(field.mDescending)
				sql.append(" DESC"); // Null is last then
			else if(field.mPath.size() > 1 || table.getColumn(field.mPath.get(0)).canBeNull())
				sql.append(" NULLS LAST"); // As with db4o. H2 would sort null first.
			sql.append(", ");
		}
		sql.append("T0.").append(ID);
	}

	/** Adds the value of the field of this query. The first call must be for {@link #mRoot}'s table. */
	private void appendValue(Table table, int alias, StringBuilder sql) {
		final Column column = table.getColumn(mPath.get(alias));
		if(alias == mPath.size() - 1) {
			appendName(alias, column, sql);
			return;
		}
		final Table referredTable = column.getReferredTable(mSession.mSchema);
		sql.append("(SELECT ");
		appendValue(referredTable, alias + 1, sql);
		sql.append(" FROM \"").append(referredTable.mName).append("\" T").append(alias + 1)
			.append(" WHERE ");
		appendJoinCondition(alias, column, sql);
		sql.append(')');
	}

	private static void appendName(int alias, Column column, StringBuilder sql) {
		sql.append('T').append(alias).append(".\"").append(column.mName).append('"');
	}

	/** Adds the condition that the row of the next table is the one to which the column refers. */
	private static void appendJoinCondition(int alias, Column column, StringBuilder sql) {
		sql.append('T').append(alias + 1).append('.').append(ID).append(" = ");
		appendName(alias, column, sql);
	}

	private static void appendIsClass(List<ClassMapping> classes, StringBuilder sql) {
		sql.append(CLASS).append(" IN (");
		for(int i = 0; i < classes.size(); ++i)
			sql.append(i != 0 ? ", '" : "'").append(classes.get(i).mName).append('\'');
		sql.append(')');
	}


	private abstract class H2Constraint implements Constraint {

		/**
		 * Adds a condition. If it is unknown because a field is null, the constraint does not match.
		 *
		 * @param table The one of the objects which have the constraints.
		 */
		abstract void appendSQL(Table table, StringBuilder sql, List<Object> parameters);

		@Override public final Constraint or(Constraint other) {
			final OrConstraint result = new OrConstraint(this, (H2Constraint)other);
			// Not contained: They are constraints for the class, or of another query, or were used already
			if(this == other || !mRoot.mConstraints.containsAll(Arrays.asList(this, other)))
				throw new IllegalArgumentException("These constraints cannot be combined");
			mRoot.mConstraints.remove(this);
			mRoot.mConstraints.remove(other);
			mRoot.mConstraints.add(result);
			return result;
		}

	}


	private final class OrConstraint extends H2Constraint {

		private final H2Constraint mFirst;

		private final H2Constraint mSecond;

		private boolean mNot = false;

		OrConstraint(H2Constraint first, H2Constraint second) {
			mFirst = first;
			mSecond = second;
		}

		@Override void appendSQL(Table table, StringBuilder sql, List<Object> parameters) {
			sql.append(mNot ? "NOT COALESCE(" : "(");
			mFirst.appendSQL(table, sql, parameters);
			sql.append(" OR ");
			mSecond.appendSQL(table, sql, parameters);
			sql.append(mNot ? ", FALSE)" : ")");
		}

		@Override public Constraint identity() {
			throw newException();
		}

		@Override public Constraint greater() {
			throw newException();
		}

		@Override public Constraint smaller() {
			throw newException();
		}

		@Override public Constraint not() {
			mNot = !mNot;
			return this;
		}

		@Override public Constraint like() {
			throw newException();
		}

		private UnsupportedOperationException newException() {
			return new UnsupportedOperationException("Must be called before or()");
		}

	}


	private enum Operator { EQUAL, GREATER, SMALLER, LIKE }


	/** Is for the field to which the query refers, or for the object itself if it is the root. */
	private final class FieldConstraint extends H2Constraint {

		/** Also can be a class. */
		private final Object mValue;

		private Operator mOperator = Operator.EQUAL;

		private boolean mNot = false;

		FieldConstraint(Object value) {
			mValue = value;
		}

		/** Does nothing: Persistent objects are always compared by their identity. */
		@Override public Constraint identity() {
			return this;
		}

		@Override public Constraint greater() {
			return setOperator(Operator.GREATER);
		}

		@Override public Constraint smaller() {
			return setOperator(Operator.SMALLER);
		}

		@Override public Constraint like() {
			if(!(mValue instanceof String))
				throw new UnsupportedOperationException("Only possible for a String: " + mValue);
			return setOperator(Operator.LIKE);
		}

		private Constraint setOperator(Operator operator) {
			if(mValue == null || mValue instanceof Class || mValue instanceof Persistent)
				throw new IllegalArgumentException("Can only be equal or not: " + mValue);
			mOperator = operator;
			return this;
		}

		@Override public Constraint not() {
			mNot = !mNot;
			return this;
		}

		/** @return True if the constraint is a class which matches the objects of the given one. */
		boolean matches(ClassMapping mapping) {
			return ((Class<?>)mValue).isAssignableFrom(mapping.mClass) != mNot;
		}

		@Override void appendSQL(Table table, StringBuilder sql, List<Object> parameters) {
			if(mPath.isEmpty()) {
				sql.append("T0.").append(ID).append(mNot ? " <> ?" : " = ?");
				parameters.add(mSession.getIDForQuery((Persistent)mValue));
			} else
				appendSQL(table, 0, sql, parameters);
		}

		/** @param alias The number of the alias of the table. */
		private void appendSQL(Table table, int alias, StringBuilder sql, List<Object> parameters) {
			final Column column = table.getColumn(mPath.get(alias));
			if(alias == mPath.size() - 1) {
				final StringBuilder name = new StringBuilder();
				appendName(alias, column, name);
				appendSQL(column, name.toString(), sql, parameters);
				return;
			}
			final Table referredTable = column.getReferredTable(mSession.mSchema);
			sql.append("EXISTS(SELECT 1 FROM \"").append(referredTable.mName).append("\" T")
				.append(alias + 1).append(" WHERE ");
			appendJoinCondition(alias, column, sql);
			sql.append(" AND ");
			appendSQL(referredTable, alias + 1, sql, parameters);
			sql.append(')');
		}

		/** @param name The name of the column in the SQL. */
		private void appendSQL(Column column, String name, StringBuilder sql,
				List<Object> parameters) {

			if(mValue == null) {
				column.appendIsNull(mSession.mSchema, name, mNot, sql);
				return;
			}
			if(mValue instanceof Class) {
				appendClassSQL(column.getReferredTable(mSession.mSchema), name, sql);
				return;
			}

			final Object parameter = mValue instanceof Persistent
				? (Object)mSession.getIDForQuery((Persistent)mValue) : column.toSQL(mSession, mValue);
			switch(mOperator) {
				case EQUAL:
					sql.append(name).append(mNot ? " IS DISTINCT FROM ?" : " = ?");
					break;
				case GREATER:
					appendOrNull(name, mNot ? " <= ?" : " > ?", sql);
					break;
				case SMALLER:
					appendOrNull(name, mNot ? " >= ?" : " < ?", sql);
					break;
				case LIKE:
					// Not the LIKE of SQL: In db4o _ and % are normal characters.
					sql.append(mNot ? "(" : "").append("LOCATE(?, LOWER(").append(name)
						.append(mNot ? ")) = 0 OR " + name + " IS NULL)" : ")) > 0");
					parameters.add(((String)parameter).toLowerCase(Locale.ENGLISH)); // Like LOWER()
					return;
			}
			parameters.add(parameter);
		}

		/** If the constraint is inverted null matches too, as in db4o. */
		private void appendOrNull(String name, String comparison, StringBuilder sql) {
			if(mNot)
				sql.append('(').append(name).append(comparison).append(" OR ").append(name)
					.append(" IS NULL)");
			else
				sql.append(name).append(comparison);
		}

		/**
		 * The subquery does not refer to the row of T0, so H2 only executes it once. It always is for the
		 * matching classes, or for the not matching ones if the constraint is inverted. So it is fast for
		 * "not OwnIdentity", as there are only a few own identities.
		 */
		private void appendClassSQL(Table referredTable, String name, StringBuilder sql) {
			final List<ClassMapping> classes = new ArrayList<ClassMapping>(referredTable.mClasses);
			classes.removeIf(mapping -> matches(mapping) == mNot);
			if(mNot)
				sql.append('(').append(name).append(" IS NULL OR ").append(name).append(" NOT IN (");
			else
				sql.append(name).append(" IN (");
			sql.append("SELECT ").append(ID).append(" FROM \"").append(referredTable.mName)
				.append("\" WHERE ");
			appendIsClass(classes, sql);
			sql.append(mNot ? "))" : ")");
		}

	}

}
