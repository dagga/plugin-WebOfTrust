/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database.h2;

import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import plugins.WebOfTrust.Persistent;

/** The tables of the database, and how the persistent classes are stored in them. Thread safe. */
final class Schema {

	/** The order of the tables is the one of the classes which were passed to the constructor. */
	final List<Table> mTables;

	private final Map<Class<?>, ClassMapping> mClasses = new IdentityHashMap<Class<?>, ClassMapping>();

	/** Key = {@link ClassMapping#mName}. */
	private final Map<String, ClassMapping> mClassesByName = new HashMap<String, ClassMapping>();

	/** Filled by {@link #getTable(Class)}. */
	private final Map<Class<?>, Table> mTablesOfTypes = new ConcurrentHashMap<Class<?>, Table>();

	/** @param classes All persistent classes. The abstract parent classes must be included. */
	Schema(Collection<Class<? extends Persistent>> classes) {
		mTables = Collections.unmodifiableList(Table.create(classes));
		for(Table table : mTables) {
			for(ClassMapping mapping : table.mClasses) {
				mClasses.put(mapping.mClass, mapping);
				if(mClassesByName.put(mapping.mName, mapping) != null)
					throw new IllegalArgumentException("Two classes have the name " + mapping.mName);
			}
		}
	}

	ClassMapping getMapping(Class<?> clazz) {
		final ClassMapping result = mClasses.get(clazz);
		if(result == null)
			throw new IllegalArgumentException("Not a persistent class: " + clazz);
		return result;
	}

	/** @param name See {@link ClassMapping#mName}. */
	ClassMapping getMapping(String name) {
		final ClassMapping result = mClassesByName.get(name);
		if(result == null)
			throw new DatabaseException("The database contains an unknown class: " + name);
		return result;
	}

	/** @return The table which contains the objects to which a field of the given type can refer. */
	Table getTable(Class<?> type) {
		Table result = mTablesOfTypes.get(type);
		if(result == null) {
			for(Table table : mTables) {
				if(!table.contains(type))
					continue;
				if(result != null)
					throw new IllegalArgumentException("More than one table contains the class: " + type);
				result = table;
			}
			if(result == null)
				throw new IllegalArgumentException("Not a persistent class: " + type);
			mTablesOfTypes.put(type, result);
		}
		return result;
	}

}
