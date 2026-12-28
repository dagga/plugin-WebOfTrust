/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database.h2;

import java.lang.reflect.Array;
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
import java.util.TreeMap;

import plugins.WebOfTrust.Persistent;

/** The column of a {@link Table} which contains the values of one field of a persistent class. */
abstract class Column {

	/** The name of the field, e.g. "mThreadID". */
	final String mFieldName;

	/** The name of the column, e.g. "THREAD_ID", see {@link #columnName(String)}. */
	final String mName;

	/** The type in SQL, with "NOT NULL DEFAULT" for primitive types: Objects stored before a field was added get the default. */
	final String mSQLType;

	private final Field mField;

	/** The value of the field in an object which is not active: null, 0 or false. */
	private final Object mDefault;

	private Column(Field field, String sqlType) {
		mFieldName = field.getName();
		mName = columnName(mFieldName);
		mSQLType = sqlType;
		mField = field;
		mField.setAccessible(true);
		mDefault = field.getType().isPrimitive() ? Array.get(Array.newInstance(field.getType(), 1), 0) : null;
	}

	/** @return The parameter of an SQL statement for a value of the field, or for a value with which it is compared in a query. */
	abstract Object toSQL(H2Database database, Object value);

	/** @return The value of the field for a value which {@link #read(ResultSet, int)} returned. */
	abstract Object fromSQL(H2Database database, Object value);

	/** @return The value of the column in the row. Arrays are returned as Object[]. */
	static Object read(ResultSet row, int index) throws SQLException {
		final Object value = row.getObject(index);
		return value instanceof java.sql.Array ? ((java.sql.Array)value).getArray() : value;
	}

	/**
	 * Activates the objects to which the value of the field refers.
	 *
	 * @param depth See {@link H2Database#activate(Object, int)}.
	 */
	void activateValue(H2Database database, Object value, int depth) { }

	/** Adds an SQL condition which is true if the value of the field is null, or if it is not if "not" is true. */
	void appendIsNull(H2Database database, String name, boolean not, StringBuilder sql) {
		sql.append(name).append(not ? " IS NOT NULL" : " IS NULL");
	}

	/** @return The table which contains the objects to which the field refers. */
	Table getReferredTable(H2Database database) {
		throw new IllegalArgumentException("The field does not refer to objects: " + mFieldName);
	}

	/** @return True if {@link #activateValue(H2Database, Object, int)} does something. */
	boolean hasReferences() {
		return false;
	}

	/** @return True if a value which {@link #read(ResultSet, int)} returned is the same as the one which {@link #toSQL(H2Database, Object)} returned. */
	static boolean isSameSQL(Object expected, Object actual) {
		if(expected instanceof Object[] && actual instanceof Object[])
			return Arrays.equals((Object[])expected, (Object[])actual);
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

	/** Sets the field to null, 0 or false, for an object which is not active. */
	final void clear(Persistent object) {
		set(object, mDefault);
	}

	/**
	 * mThreadID becomes THREAD_ID, mURI becomes URI, mFreenetURI becomes FREENET_URI.
	 */
	static String columnName(String fieldName) {
		return upperCaseWithUnderscores(fieldName.matches("m[A-Z].*") ? fieldName.substring(1) : fieldName);
	}

	/** WoTOwnIdentity becomes WOT_OWN_IDENTITY. */
	static String upperCaseWithUnderscores(String name) {
		return name.replace("WoT", "Wot").replaceAll("([a-z0-9])([A-Z])", "$1_$2").replaceAll("([A-Z])([A-Z][a-z])", "$1_$2").toUpperCase(Locale.ROOT);
	}

	static Column create(Field field) {
		final Class<?> type = field.getType();

		if(type == String.class)
			return new Plain(field, "VARCHAR");
		if(type == boolean.class)
			return new Plain(field, "BOOLEAN DEFAULT FALSE NOT NULL");
		if(type == int.class)
			return new Plain(field, "INTEGER DEFAULT 0 NOT NULL");
		if(type == long.class)
			return new Plain(field, "BIGINT DEFAULT 0 NOT NULL");
		if(type == byte.class)
			return new ByteColumn(field);
		if(type == Date.class)
			return new DateColumn(field);
		if(type.isEnum())
			return new EnumColumn(field);
		if(type.isArray() && isPersistentOrInterface(type.getComponentType()))
			return new ReferenceArray(field);
		if(type == ArrayList.class && isPersistentOrInterface(typeParameter(field, 0)))
			return new ReferenceList(field);
		if(type == HashMap.class && typeParameter(field, 0) == String.class)
			return new MapColumn(field, typeParameter(field, 1));
		if(isPersistentOrInterface(type))
			return new Reference(field);

		throw new IllegalArgumentException("Type not supported by the database: " + field);
	}

	/** Interfaces are the ones of persistent classes, e.g. Identity: {@link Reference} checks the values. */
	private static boolean isPersistentOrInterface(Class<?> type) {
		return type.isInterface() || Persistent.class.isAssignableFrom(type);
	}

	private static Class<?> typeParameter(Field field, int index) {
		final Type type = field.getGenericType();
		if(!(type instanceof ParameterizedType))
			throw new IllegalArgumentException("Type parameters are missing: " + field);
		return (Class<?>)((ParameterizedType)type).getActualTypeArguments()[index];
	}


	/** Types which JDBC supports. */
	private static final class Plain extends Column {
		Plain(Field field, String sqlType) {
			super(field, sqlType);
		}

		@Override Object toSQL(H2Database database, Object value) {
			return value;
		}

		@Override Object fromSQL(H2Database database, Object value) {
			return value;
		}
	}


	private static final class ByteColumn extends Column {
		ByteColumn(Field field) {
			super(field, "TINYINT DEFAULT 0 NOT NULL");
		}

		@Override Object toSQL(H2Database database, Object value) {
			return value;
		}

		@Override Object fromSQL(H2Database database, Object value) {
			return ((Number)value).byteValue();
		}
	}


	/** Dates are stored as milliseconds: The range of the date types of SQL is too small for new Date(Long.MAX_VALUE). */
	private static final class DateColumn extends Column {
		DateColumn(Field field) {
			super(field, "BIGINT");
		}

		@Override Object toSQL(H2Database database, Object value) {
			return value != null ? ((Date)value).getTime() : null;
		}

		@Override Object fromSQL(H2Database database, Object value) {
			return value != null ? new Date((Long)value) : null;
		}
	}


	private static final class EnumColumn extends Column {
		private final Class<?> mType;

		EnumColumn(Field field) {
			super(field, "VARCHAR");
			mType = field.getType();
		}

		@Override Object toSQL(H2Database database, Object value) {
			return value != null ? ((Enum<?>)value).name() : null;
		}

		@SuppressWarnings({ "unchecked", "rawtypes" })
		@Override Object fromSQL(H2Database database, Object value) {
			return value != null ? Enum.valueOf((Class)mType, (String)value) : null;
		}
	}


	/** A field which refers to a persistent object: The column contains the ID of the object. */
	private static final class Reference extends Column {
		private final Class<?> mType;

		Reference(Field field) {
			super(field, "BIGINT");
			mType = field.getType();
		}

		@Override Object toSQL(H2Database database, Object value) {
			return value != null ? database.getIDForReference(value) : null;
		}

		@Override Object fromSQL(H2Database database, Object value) {
			return value != null ? database.getObject(mType, (Long)value) : null;
		}

		@Override void activateValue(H2Database database, Object value, int depth) {
			database.activate(value, depth);
		}

		/** A reference to an object which was deleted is null, too. */
		@Override void appendIsNull(H2Database database, String name, boolean not, StringBuilder sql) {
			sql.append(not ? "" : "NOT ").append("EXISTS(SELECT 1 FROM \"").append(getReferredTable(database).mName)
				.append("\" WHERE \"" + Table.ID_COLUMN + "\" = ").append(name).append(')');
		}

		@Override Table getReferredTable(H2Database database) {
			return database.getTable(mType);
		}

		@Override boolean hasReferences() {
			return true;
		}
	}


	/** The column contains an array of the IDs. An element whose object was deleted is read as null. */
	private static final class ReferenceArray extends Column {
		private final Class<?> mElementType;

		ReferenceArray(Field field) {
			super(field, "BIGINT ARRAY");
			mElementType = field.getType().getComponentType();
		}

		@Override Object toSQL(H2Database database, Object value) {
			if(value == null)
				return null;
			final Object[] elements = (Object[])value;
			final Long[] ids = new Long[elements.length];
			for(int i = 0; i < ids.length; ++i)
				ids[i] = elements[i] != null ? database.getIDForReference(elements[i]) : null;
			return ids;
		}

		@Override Object fromSQL(H2Database database, Object value) {
			if(value == null)
				return null;
			final Object[] ids = (Object[])value;
			final Object elements = Array.newInstance(mElementType, ids.length);
			for(int i = 0; i < ids.length; ++i)
				Array.set(elements, i, ids[i] != null ? database.getObject(mElementType, (Long)ids[i]) : null);
			return elements;
		}

		@Override void activateValue(H2Database database, Object value, int depth) {
			for(Object element : (Object[])value)
				database.activate(element, depth);
		}

		@Override boolean hasReferences() {
			return true;
		}
	}


	/** Like {@link ReferenceArray}. */
	private static final class ReferenceList extends Column {
		private final Class<?> mElementType;

		ReferenceList(Field field) {
			super(field, "BIGINT ARRAY");
			mElementType = typeParameter(field, 0);
		}

		@Override Object toSQL(H2Database database, Object value) {
			if(value == null)
				return null;
			final List<?> elements = (List<?>)value;
			final Long[] ids = new Long[elements.size()];
			for(int i = 0; i < ids.length; ++i)
				ids[i] = elements.get(i) != null ? database.getIDForReference(elements.get(i)) : null;
			return ids;
		}

		@Override Object fromSQL(H2Database database, Object value) {
			if(value == null)
				return null;
			final Object[] ids = (Object[])value;
			final ArrayList<Object> elements = new ArrayList<Object>(ids.length);
			for(Object id : ids)
				elements.add(id != null ? database.getObject(mElementType, (Long)id) : null);
			return elements;
		}

		@Override void activateValue(H2Database database, Object value, int depth) {
			database.activate(value, depth);
		}

		@Override boolean hasReferences() {
			return true;
		}
	}


	/** A HashMap whose keys are Strings, and whose values are Strings or Integers. The column contains key, value, key, value, ... */
	private static final class MapColumn extends Column {
		private final boolean mValuesAreIntegers;

		MapColumn(Field field, Class<?> valueType) {
			super(field, "VARCHAR ARRAY");
			if(valueType != String.class && valueType != Integer.class)
				throw new IllegalArgumentException("Type not supported by the database: " + field);
			mValuesAreIntegers = valueType == Integer.class;
		}

		@Override Object toSQL(H2Database database, Object value) {
			if(value == null)
				return null;
			final List<String> result = new ArrayList<String>();
			for(Map.Entry<?, ?> entry : new TreeMap<Object, Object>((Map<?, ?>)value).entrySet()) { // Sorted: Same map = same content
				result.add((String)entry.getKey());
				result.add(entry.getValue() != null ? entry.getValue().toString() : null);
			}
			return result.toArray(new String[result.size()]);
		}

		@Override Object fromSQL(H2Database database, Object value) {
			if(value == null)
				return null;
			final Object[] values = (Object[])value;
			final HashMap<String, Object> result = new HashMap<String, Object>();
			for(int i = 0; i < values.length; i += 2) {
				final String entry = (String)values[i + 1];
				result.put((String)values[i], mValuesAreIntegers && entry != null ? Integer.valueOf(entry) : entry);
			}
			return result;
		}
	}

}
