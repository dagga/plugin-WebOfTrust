/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database.h2;

import java.util.ArrayList;
import java.util.List;

import plugins.WebOfTrust.Persistent;
import plugins.WebOfTrust.database.Constraint;
import plugins.WebOfTrust.database.ObjectSet;
import plugins.WebOfTrust.database.Query;

/** Translates a query to SQL. */
final class H2Query implements Query {

	private final H2Database mDatabase;

	/** The query on which {@link #execute()} is called. Is this object if it was not returned by {@link #descend(String)}. */
	private final H2Query mRoot;

	/** The field to which this refers, null for {@link #mRoot}. */
	private final String mFieldName;

	private final List<H2Constraint> mConstraints = new ArrayList<H2Constraint>();

	/** The queries for the fields of the objects of this query. */
	private final List<H2Query> mFields = new ArrayList<H2Query>();

	/** Only used in {@link #mRoot}: The queries for the fields by which the result is sorted. */
	private final List<H2Query> mOrder = new ArrayList<H2Query>();

	private boolean mDescending = false;

	H2Query(H2Database database) {
		mDatabase = database;
		mRoot = this;
		mFieldName = null;
	}

	private H2Query(H2Query parent, String fieldName) {
		mDatabase = parent.mDatabase;
		mRoot = parent.mRoot;
		mFieldName = fieldName;
	}

	@Override public Constraint constrain(Object classOrValue) {
		final H2Constraint result = new H2Constraint(classOrValue);
		mConstraints.add(result);
		return result;
	}

	@Override public Query descend(String fieldName) {
		final H2Query result = new H2Query(this, fieldName);
		mFields.add(result);
		return result;
	}

	@Override public Query orderAscending() {
		return order(false);
	}

	@Override public Query orderDescending() {
		return order(true);
	}

	private Query order(boolean descending) {
		if(!mRoot.mFields.contains(this))
			throw new UnsupportedOperationException("Sorting is only possible by a field of the objects which the query returns");
		mDescending = descending;
		mRoot.mOrder.add(this);
		return this;
	}

	@Override public <Type> ObjectSet<Type> execute() {
		if(this != mRoot)
			throw new UnsupportedOperationException("Must be called on the query which Database.query() returned");

		final H2ObjectSet<Type> result = new H2ObjectSet<Type>(mDatabase);
		for(Table table : mDatabase.getTables()) {
			final List<ClassMapping> classes = getClasses(table);
			if(classes.isEmpty())
				continue;

			if(!result.isEmpty() && !mOrder.isEmpty())
				throw new UnsupportedOperationException("Sorting is only possible for the objects of one table");

			final List<Object> parameters = new ArrayList<Object>();
			mDatabase.executeQuery(table, getSQL(table, classes, parameters), parameters, result);
		}
		return result;
	}

	/** @return The classes of the table which match the constraints which are classes. */
	private List<ClassMapping> getClasses(Table table) {
		final List<ClassMapping> result = new ArrayList<ClassMapping>(table.mClasses);
		boolean hasClass = false;
		for(H2Constraint constraint : mConstraints) {
			if(!(constraint.mValue instanceof Class))
				continue;
			hasClass = true;
			for(ClassMapping mapping : table.mClasses) {
				if(((Class<?>)constraint.mValue).isAssignableFrom(mapping.mClass) == constraint.mNot)
					result.remove(mapping);
			}
		}
		if(!hasClass)
			throw new IllegalStateException("The query has no constraint for the class");
		return result;
	}

	private String getSQL(Table table, List<ClassMapping> classes, List<Object> parameters) {
		final StringBuilder sql = new StringBuilder("SELECT \"" + Table.ID_COLUMN + "\", \"" + Table.CLASS_COLUMN + "\" FROM \"" + table.mName + "\" T0");
		String separator = " WHERE ";

		if(classes.size() != table.mClasses.size()) {
			sql.append(separator).append("T0.\"" + Table.CLASS_COLUMN + "\" IN (");
			for(int i = 0; i < classes.size(); ++i)
				sql.append(i != 0 ? ", '" : "'").append(classes.get(i).mName).append('\'');
			sql.append(')');
			separator = " AND ";
		}

		for(H2Constraint constraint : mConstraints) {
			if(constraint.mValue instanceof Class)
				continue;
			sql.append(separator);
			constraint.appendObjectSQL(sql, parameters);
			separator = " AND ";
		}

		for(H2Query field : mFields)
			separator = field.appendFieldSQL(table, 0, sql, separator, parameters);

		sql.append(" ORDER BY ");
		for(H2Query field : mOrder)
			sql.append("T0.\"").append(table.getColumn(field.mFieldName).mName).append(field.mDescending ? "\" DESC, " : "\", ");
		return sql.append("T0.\"" + Table.ID_COLUMN + '"').toString();
	}

	/**
	 * Adds the constraints of this query for a field.
	 *
	 * @param table The table of the objects which have the field.
	 * @param alias The number of its alias.
	 * @param separator Must be added before the next constraint.
	 * @return The new separator.
	 */
	private String appendFieldSQL(Table table, int alias, StringBuilder sql, String separator, List<Object> parameters) {
		final Column column = table.getColumn(mFieldName);

		for(H2Constraint constraint : mConstraints) {
			sql.append(separator);
			constraint.appendFieldSQL(column, "T" + alias + ".\"" + column.mName + '"', sql, parameters);
			separator = " AND ";
		}

		for(H2Query field : mFields) {
			if(field.mConstraints.isEmpty() && field.mFields.isEmpty())
				continue;
			final Table referredTable = column.getReferredTable(mDatabase);
			sql.append(separator).append("EXISTS(SELECT 1 FROM \"").append(referredTable.mName).append("\" T").append(alias + 1)
				.append(" WHERE T").append(alias + 1).append(".\"" + Table.ID_COLUMN + "\" = T").append(alias).append(".\"").append(column.mName).append('"');
			field.appendFieldSQL(referredTable, alias + 1, sql, " AND ", parameters);
			sql.append(')');
			separator = " AND ";
		}

		return separator;
	}


	private final class H2Constraint implements Constraint {

		private final Object mValue;

		/** "=", "&gt;" or "&lt;" */
		private String mOperator = "=";

		private boolean mNot = false;

		H2Constraint(Object value) {
			mValue = value;
		}

		/** Does nothing: Persistent objects are always compared by their identity. */
		@Override public Constraint identity() {
			return this;
		}

		@Override public Constraint greater() {
			mOperator = ">";
			return this;
		}

		@Override public Constraint smaller() {
			mOperator = "<";
			return this;
		}

		@Override public Constraint not() {
			mNot = !mNot;
			return this;
		}

		@Override public Constraint like() {
			throw new UnsupportedOperationException("Not implemented yet");
		}

		@Override public Constraint or(Constraint other) {
			throw new UnsupportedOperationException("Not implemented yet");
		}

		/** For a constraint of {@link H2Query#mRoot}: The result is the object itself. */
		void appendObjectSQL(StringBuilder sql, List<Object> parameters) {
			sql.append("T0.\"" + Table.ID_COLUMN + '"').append(mNot ? " <> ?" : " = ?");
			parameters.add(mDatabase.getID(mValue)); // 0 if it is not stored: There is no such row.
		}

		void appendFieldSQL(Column column, String name, StringBuilder sql, List<Object> parameters) {
			if(mValue == null) {
				if(!mOperator.equals("="))
					throw new IllegalArgumentException("Null is neither greater nor smaller than a value");
				column.appendIsNull(mDatabase, name, mNot, sql);
				return;
			}

			parameters.add(mValue instanceof Persistent ? (Object)mDatabase.getID(mValue) : column.toSQL(mDatabase, mValue));
			if(!mNot)
				sql.append(name).append(' ').append(mOperator).append(" ?");
			else if(mOperator.equals("="))
				sql.append(name).append(" IS DISTINCT FROM ?");
			else
				sql.append('(').append(name).append(mOperator.equals(">") ? " <= ?" : " >= ?").append(" OR ").append(name).append(" IS NULL)");
		}

	}

}
