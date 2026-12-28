/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database.h2;

import java.lang.reflect.Field;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import freenet.keys.FreenetURI;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.Persistent;

/** The column of a {@link Table} which contains the values of one field of a persistent class. */
abstract class Column {

	/** The name of the field, e.g. "mTrustee". */
	final String mFieldName;

	/** The name of the column, e.g. "TRUSTEE", see {@link #columnName(String)}. */
	final String mName;

	/**
	 * The type in SQL, with "NOT NULL DEFAULT" for primitive types: Objects stored before a field was
	 * added get the default.
	 */
	final String mSQLType;

	/**
	 * How many percent of the rows have different values, if there are many rows. H2 uses the index
	 * of the column for which this is the highest. These are fixed values instead of the statistics of
	 * H2, see {@link H2Database#SETTINGS}.
	 */
	final int mSelectivity;

	private final Field mField;

	private Column(Field field, String sqlType, int selectivity) {
		mFieldName = field.getName();
		mName = columnName(mFieldName);
		mSQLType = sqlType;
		mSelectivity = selectivity;
		mField = field;
		mField.setAccessible(true);
	}

	/**
	 * @return The parameter of an SQL statement for a value of the field, or for a value with which it
	 *     is compared in a query.
	 */
	abstract Object toSQL(H2Session session, Object value);

	/** @return The value of the field for a value which {@link #read(ResultSet, int)} returned. */
	abstract Object fromSQL(H2Session session, Object value);

	/** @return The value of the column in the row. Arrays are returned as Object[]. */
	static Object read(ResultSet row, int index) throws SQLException {
		final Object value = row.getObject(index);
		return value instanceof java.sql.Array ? ((java.sql.Array)value).getArray() : value;
	}

	/**
	 * Adds an SQL condition which is true if the value of the field is null, or if it is not if "not"
	 * is true.
	 */
	void appendIsNull(Schema schema, String name, boolean not, StringBuilder sql) {
		sql.append(name).append(not ? " IS NOT NULL" : " IS NULL");
	}

	/** @return The table which contains the objects to which the field refers. */
	Table getReferredTable(Schema schema) {
		throw new IllegalArgumentException("The field does not refer to objects: " + mFieldName);
	}

	/** @return False if the field has a primitive type. */
	final boolean canBeNull() {
		return !mField.getType().isPrimitive();
	}

	/** @return True if the field refers to persistent objects. */
	boolean isReference() {
		return false;
	}

	/** @return True if the value of the field is a list or a map. */
	boolean isCollection() {
		return false;
	}

	/**
	 * Replaces the content of a collection which is the value of the field. Does not change it if it is
	 * the same, because other threads may be reading it.
	 *
	 * @param content Returned by {@link #fromSQL(H2Session, Object)}. Null means empty.
	 */
	void setContent(Object collection, Object content) {
		throw new UnsupportedOperationException("Not a collection: " + mFieldName);
	}

	/**
	 * @return True if a value which {@link #read(ResultSet, int)} returned is the same as the one which
	 *     {@link #toSQL(H2Session, Object)} returned.
	 */
	boolean isSameSQL(Object expected, Object actual) {
		if(expected instanceof Object[] && actual instanceof Object[])
			return Arrays.equals((Object[])expected, (Object[])actual);
		if(expected instanceof byte[] && actual instanceof byte[])
			return Arrays.equals((byte[])expected, (byte[])actual);
		if(expected instanceof Number && actual instanceof Number) // JDBC returns an Integer for a Byte
			return ((Number)expected).longValue() == ((Number)actual).longValue();
		return expected == null ? actual == null : expected.equals(actual);
	}

	final Object get(Persistent object) {
		try {
			return mField.get(object);
		} catch(IllegalAccessException e) {
			throw new RuntimeException(e);
		}
	}

	final void set(Persistent object, Object value) {
		try {
			mField.set(object, value);
		} catch(IllegalAccessException e) {
			throw new RuntimeException(e);
		}
	}

	/** mTrustee becomes TRUSTEE, mID becomes ID, mRequestURIString becomes REQUEST_URI_STRING. */
	static String columnName(String fieldName) {
		return upperCaseWithUnderscores(
			fieldName.matches("m[A-Z].*") ? fieldName.substring(1) : fieldName);
	}

	/** EditionHint becomes EDITION_HINT. */
	static String upperCaseWithUnderscores(String name) {
		return name.replaceAll("([a-z0-9])([A-Z])", "$1_$2")
			.replaceAll("([A-Z])([A-Z][a-z])", "$1_$2").toUpperCase(Locale.ROOT);
	}

	static Column create(Field field) {
		final Class<?> type = field.getType();

		if(type == String.class)
			return new Plain(field, "VARCHAR", 100);
		if(type == boolean.class)
			return new Plain(field, "BOOLEAN DEFAULT FALSE NOT NULL", 1);
		if(type == int.class)
			return new Plain(field, "INTEGER DEFAULT 0 NOT NULL", 50);
		if(type == long.class)
			return new Plain(field, "BIGINT DEFAULT 0 NOT NULL", 50);
		if(type == byte.class)
			return new ByteColumn(field);
		if(type == byte[].class)
			return new Plain(field, "VARBINARY", 100);
		if(type == Date.class)
			return new DateColumn(field);
		if(type.isEnum())
			return new EnumColumn(field);
		if(type == ArrayList.class && typeParameter(field, 0) == String.class)
			return new StringList(field);
		if(type == HashMap.class && typeParameter(field, 0) == String.class)
			return new MapColumn(field, typeParameter(field, 1));
		if(type == FreenetURI.class)
			return new AlwaysNull(field);
		if(Persistent.class.isAssignableFrom(type))
			return new Reference(field);

		throw new IllegalArgumentException("Type not supported by the database: " + field);
	}

	private static Class<?> typeParameter(Field field, int index) {
		final Type type = field.getGenericType();
		if(!(type instanceof ParameterizedType))
			throw new IllegalArgumentException("Type parameters are missing: " + field);
		return (Class<?>)((ParameterizedType)type).getActualTypeArguments()[index];
	}


	/** Types which JDBC supports. */
	private static final class Plain extends Column {
		Plain(Field field, String sqlType, int selectivity) {
			super(field, sqlType, selectivity);
		}

		@Override Object toSQL(H2Session session, Object value) {
			return value;
		}

		@Override Object fromSQL(H2Session session, Object value) {
			return value;
		}
	}


	private static final class ByteColumn extends Column {
		ByteColumn(Field field) {
			super(field, "TINYINT DEFAULT 0 NOT NULL", 1);
		}

		@Override Object toSQL(H2Session session, Object value) {
			return value;
		}

		@Override Object fromSQL(H2Session session, Object value) {
			return ((Number)value).byteValue();
		}
	}


	/** Dates are stored as milliseconds: The range of the date types of SQL is too small for new Date(Long.MAX_VALUE). */
	private static final class DateColumn extends Column {
		DateColumn(Field field) {
			super(field, "BIGINT", 50);
		}

		@Override Object toSQL(H2Session session, Object value) {
			return value != null ? ((Date)value).getTime() : null;
		}

		@Override Object fromSQL(H2Session session, Object value) {
			return value != null ? new Date((Long)value) : null;
		}
	}


	private static final class EnumColumn extends Column {
		private final Class<?> mType;

		EnumColumn(Field field) {
			super(field, "VARCHAR", 1);
			mType = field.getType();
		}

		@Override Object toSQL(H2Session session, Object value) {
			return value != null ? ((Enum<?>)value).name() : null;
		}

		@SuppressWarnings({ "unchecked", "rawtypes" })
		@Override Object fromSQL(H2Session session, Object value) {
			return value != null ? Enum.valueOf((Class)mType, (String)value) : null;
		}
	}


	/**
	 * Fields which are not used anymore, but still exist because of old db4o databases. They always
	 * are null in databases of the current format.
	 */
	private static final class AlwaysNull extends Column {
		AlwaysNull(Field field) {
			super(field, "VARCHAR", 1);
		}

		@Override Object toSQL(H2Session session, Object value) {
			if(value != null)
				throw new IllegalArgumentException("The field must be null: " + mFieldName);
			return null;
		}

		@Override Object fromSQL(H2Session session, Object value) {
			return null;
		}
	}


	/** A field which refers to a persistent object: The column contains the ID of the object. */
	private static final class Reference extends Column {
		private final Class<?> mType;

		Reference(Field field) {
			// There are only a few own identities, so many rows refer to the same one, e.g. all Scores.
			super(field, "BIGINT", field.getType() == OwnIdentity.class ? 1 : 10);
			mType = field.getType();
		}

		@Override Object toSQL(H2Session session, Object value) {
			return value != null ? session.getIDForReference(value) : null;
		}

		@Override Object fromSQL(H2Session session, Object value) {
			return value != null ? session.getObject(mType, (Long)value) : null;
		}

		/** A reference to an object which was deleted is null, too. */
		@Override void appendIsNull(Schema schema, String name, boolean not, StringBuilder sql) {
			sql.append(not ? "" : "NOT ").append("EXISTS(SELECT 1 FROM \"").append(getReferredTable(schema).mName)
				.append("\" WHERE \"" + Table.ID_COLUMN + "\" = ").append(name).append(')');
		}

		@Override Table getReferredTable(Schema schema) {
			return schema.getTable(mType);
		}

		@Override boolean isReference() {
			return true;
		}
	}


	/** The column contains an array of the Strings. */
	private static final class StringList extends Column {
		StringList(Field field) {
			super(field, "VARCHAR ARRAY", 100);
		}

		@Override Object toSQL(H2Session session, Object value) {
			return value != null ? ((List<?>)value).toArray(new String[0]) : null;
		}

		@Override Object fromSQL(H2Session session, Object value) {
			if(value == null)
				return null;
			final Object[] elements = (Object[])value;
			final ArrayList<String> result = new ArrayList<String>(elements.length);
			for(Object element : elements)
				result.add((String)element);
			return result;
		}

		@Override boolean isCollection() {
			return true;
		}

		@SuppressWarnings("unchecked")
		@Override void setContent(Object collection, Object content) {
			if(collection.equals(content))
				return;
			final List<String> list = (List<String>)collection;
			list.clear();
			if(content != null)
				list.addAll((List<String>)content);
		}
	}


	/**
	 * A HashMap whose keys are Strings, and whose values are Strings or Integers. The column contains
	 * key, value, key, value, ...
	 *
	 * The order is the one of the HashMap which was stored, which depends on how it was created. Maps
	 * of snapshots keep it: So clients get the properties of an identity in the same order, no matter
	 * whether they are read from a snapshot or from the object which was stored.
	 */
	private static final class MapColumn extends Column {
		private final boolean mValuesAreIntegers;

		MapColumn(Field field, Class<?> valueType) {
			super(field, "VARCHAR ARRAY", 100);
			if(valueType != String.class && valueType != Integer.class)
				throw new IllegalArgumentException("Type not supported by the database: " + field);
			mValuesAreIntegers = valueType == Integer.class;
		}

		@Override Object toSQL(H2Session session, Object value) {
			if(value == null)
				return null;
			final List<String> result = new ArrayList<String>();
			// In the order of the map: FCP replies contain it, and it depends on the order in which the entries are added again.
			for(Map.Entry<?, ?> entry : ((Map<?, ?>)value).entrySet()) {
				result.add((String)entry.getKey());
				result.add(entry.getValue() != null ? entry.getValue().toString() : null);
			}
			return result.toArray(new String[result.size()]);
		}

		@Override Object fromSQL(H2Session session, Object value) {
			if(value == null)
				return null;
			return read(value, session.createMap());
		}

		private HashMap<String, Object> read(Object value, HashMap<String, Object> result) {
			final Object[] values = (Object[])value;
			for(int i = 0; i < values.length; i += 2) {
				final String entry = (String)values[i + 1];
				result.put((String)values[i], mValuesAreIntegers && entry != null ? Integer.valueOf(entry) : entry);
			}
			return result;
		}

		@Override boolean isCollection() {
			return true;
		}

		/** The order does not matter. */
		@Override boolean isSameSQL(Object expected, Object actual) {
			if(expected == null || actual == null)
				return expected == actual;
			return read(expected, new HashMap<String, Object>()).equals(
				read(actual, new HashMap<String, Object>()));
		}

		@SuppressWarnings("unchecked")
		@Override void setContent(Object collection, Object content) {
			if(collection.equals(content))
				return;
			final Map<String, Object> map = (Map<String, Object>)collection;
			map.clear();
			if(content != null)
				map.putAll((Map<String, Object>)content);
		}
	}

}
