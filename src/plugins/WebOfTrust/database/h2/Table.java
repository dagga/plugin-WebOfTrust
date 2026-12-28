/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database.h2;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import plugins.WebOfTrust.Persistent;

/**
 * The table which contains the objects of a direct subclass of {@link Persistent}, and of all subclasses of that class, e.g. all messages.
 * A row is one object. The column {@link #ID_COLUMN} is its ID, which is unique in the whole database, {@link #CLASS_COLUMN} is the name of
 * its class, and there is one {@link Column} for each field of the classes, which is null or 0 if the class of the row does not have it.
 *
 * The names of the tables and columns are made from the names of the classes and fields: Renaming a class or a field changes the database
 * format. New fields do not: {@link H2Database} adds the column.
 */
final class Table {

	static final String ID_COLUMN = "OBJECT_ID";

	static final String CLASS_COLUMN = "OBJECT_CLASS";

	final String mName;

	/** Key = the name of the field. The fields of all classes of the table. */
	final Map<String, Column> mColumns = new LinkedHashMap<String, Column>();

	/** The columns which have an index. */
	final Set<Column> mIndexedColumns = new LinkedHashSet<Column>();

	/** The classes which are not abstract. */
	final List<ClassMapping> mClasses = new ArrayList<ClassMapping>();

	/** Returns the class of an object. Parameter: The ID. */
	final String mSelectClassSQL;

	private final Map<Field, Column> mColumnsOfFields = new LinkedHashMap<Field, Column>();

	private Table(Class<?> rootClass) {
		mName = Column.upperCaseWithUnderscores(rootClass.getSimpleName());
		mSelectClassSQL = "SELECT \"" + CLASS_COLUMN + "\" FROM \"" + mName + "\" WHERE \"" + ID_COLUMN + "\" = ?";
	}

	/** @return The tables for the given classes. The abstract parent classes must be included. */
	static List<Table> create(Collection<Class<? extends Persistent>> classes) {
		final Map<Class<?>, Table> tables = new LinkedHashMap<Class<?>, Table>();

		for(Class<? extends Persistent> clazz : classes) {
			if(clazz == Persistent.class)
				continue;

			final LinkedList<Class<?>> hierarchy = new LinkedList<Class<?>>(); // Starts with Persistent
			for(Class<?> c = clazz; c != Object.class; c = c.getSuperclass()) {
				if(!classes.contains(c))
					throw new IllegalArgumentException("Class is missing in the list of the persistent classes: " + c);
				hierarchy.addFirst(c);
			}

			final Class<?> rootClass = hierarchy.get(1);
			Table table = tables.get(rootClass);
			if(table == null) {
				table = new Table(rootClass);
				tables.put(rootClass, table);
			}
			table.addClass(clazz, hierarchy);
		}

		return new ArrayList<Table>(tables.values());
	}

	private void addClass(Class<? extends Persistent> clazz, List<Class<?>> hierarchy) {
		final List<Column> columns = new ArrayList<Column>();
		for(Class<?> c : hierarchy) {
			for(Field field : c.getDeclaredFields()) {
				if(Modifier.isStatic(field.getModifiers()) || Modifier.isTransient(field.getModifiers()))
					continue;

				Column column = mColumnsOfFields.get(field);
				if(column == null) {
					column = Column.create(field);
					if(mColumns.put(field.getName(), column) != null)
						throw new IllegalArgumentException("Two classes of the table " + mName + " have this field: " + field);
					for(Column other : mColumnsOfFields.values()) {
						if(other.mName.equals(column.mName))
							throw new IllegalArgumentException("Two fields of the table " + mName + " have the column name " + column.mName);
					}
					mColumnsOfFields.put(field, column);
				}

				columns.add(column);

				if(field.getAnnotation(Persistent.IndexedField.class) != null)
					mIndexedColumns.add(column);
			}
		}

		final Persistent.IndexedField annotation = clazz.getAnnotation(Persistent.IndexedField.class);
		if(annotation != null) {
			for(String fieldName : annotation.names())
				mIndexedColumns.add(getColumn(fieldName));
		}

		if(!Modifier.isAbstract(clazz.getModifiers()))
			mClasses.add(new ClassMapping(this, clazz, Collections.unmodifiableList(columns)));
	}

	/** @return True if objects of this table can be instances of the given class or interface. */
	boolean contains(Class<?> type) {
		for(ClassMapping mapping : mClasses) {
			if(type.isAssignableFrom(mapping.mClass))
				return true;
		}
		return false;
	}

	/** @param name See {@link ClassMapping#mName}. */
	ClassMapping getClassMapping(String name) {
		for(ClassMapping mapping : mClasses) {
			if(mapping.mName.equals(name))
				return mapping;
		}
		throw new DatabaseException("The table " + mName + " contains an object of an unknown class: " + name);
	}

	/** @return The column of the field with the given name. Throws if there is none: A query for it is a bug. */
	Column getColumn(String fieldName) {
		final Column result = mColumns.get(fieldName);
		if(result == null)
			throw new IllegalArgumentException("The table " + mName + " has no column for the field " + fieldName);
		return result;
	}

	@Override public String toString() {
		return mName;
	}

}
