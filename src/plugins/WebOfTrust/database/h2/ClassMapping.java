/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database.h2;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.util.List;

import plugins.WebOfTrust.Persistent;

/** How the objects of a persistent class which is not abstract are stored in a {@link Table}. */
final class ClassMapping {

	final Table mTable;

	final Class<? extends Persistent> mClass;

	/** The value of the column {@link Table#CLASS_COLUMN}. */
	final String mName;

	/** The columns of the fields of the class and of its parent classes. */
	final List<Column> mColumns;

	/** Parameter: The ID. */
	final String mSelectSQL;

	/** Parameters: The columns, and then the ID. */
	final String mInsertSQL;

	/** Parameters: The columns, and then the ID. */
	final String mUpdateSQL;

	/** Parameter: The ID. */
	final String mDeleteSQL;

	private final Constructor<? extends Persistent> mConstructor;

	ClassMapping(Table table, Class<? extends Persistent> clazz, List<Column> columns) {
		mTable = table;
		mClass = clazz;
		mName = clazz.getSimpleName();
		mColumns = columns;

		try {
			mConstructor = clazz.getDeclaredConstructor();
		} catch(NoSuchMethodException e) {
			throw new IllegalArgumentException("A persistent class needs a constructor without parameters: " + clazz, e);
		}
		mConstructor.setAccessible(true);

		final StringBuilder names = new StringBuilder();
		final StringBuilder parameters = new StringBuilder();
		final StringBuilder assignments = new StringBuilder();
		for(Column column : columns) {
			names.append('"').append(column.mName).append("\", ");
			parameters.append("?, ");
			assignments.append(assignments.length() != 0 ? ", " : "").append('"').append(column.mName).append("\" = ?");
		}
		final String whereID = " WHERE \"" + Table.ID_COLUMN + "\" = ?";
		mSelectSQL = "SELECT " + names.substring(0, names.length() - 2) + " FROM \"" + table.mName + "\"" + whereID;
		mInsertSQL = "INSERT INTO \"" + table.mName + "\"(" + names + '"' + Table.ID_COLUMN + "\", \"" + Table.CLASS_COLUMN + "\") VALUES("
			+ parameters + "?, '" + mName + "')";
		mUpdateSQL = "UPDATE \"" + table.mName + "\" SET " + assignments + whereID;
		mDeleteSQL = "DELETE FROM \"" + table.mName + "\"" + whereID;
	}

	/** @return A new object which is not active: Its fields are null, 0 or false. */
	Persistent newInstance() {
		final Persistent result;
		try {
			result = mConstructor.newInstance();
		} catch(InstantiationException e) {
			throw new RuntimeException(e);
		} catch(IllegalAccessException e) {
			throw new RuntimeException(e);
		} catch(InvocationTargetException e) {
			throw new RuntimeException(e);
		}
		for(Column column : mColumns)
			column.clear(result);
		return result;
	}

}
