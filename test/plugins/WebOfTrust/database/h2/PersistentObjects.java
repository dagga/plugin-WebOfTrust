/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database.h2;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

import plugins.WebOfTrust.Persistent;
import sun.reflect.ReflectionFactory;

/**
 * Creates persistent objects and accesses their fields without executing any of their code. So tests
 * of the database need no WebOfTrust, and can use values which the constructors would not accept.
 */
final class PersistentObjects {

	/** All classes which WebOfTrust stores. */
	static final List<Class<? extends Persistent>> CLASSES = getClasses();

	@SuppressWarnings("unchecked")
	private static List<Class<? extends Persistent>> getClasses() {
		try {
			final Field classes
				= Class.forName("plugins.WebOfTrust.PersistentClasses").getDeclaredField("CLASSES");
			classes.setAccessible(true);
			return (List<Class<? extends Persistent>>)classes.get(null);
		} catch(ReflectiveOperationException e) {
			throw new RuntimeException(e);
		}
	}

	/** @param fieldsAndValues The name of a field, its value, the name of another field, ... */
	static <T extends Persistent> T create(Class<T> clazz, Object... fieldsAndValues) {
		final T result;
		try {
			result = clazz.cast(ReflectionFactory.getReflectionFactory().newConstructorForSerialization(
				clazz, Object.class.getDeclaredConstructor()).newInstance());
		} catch(ReflectiveOperationException e) {
			throw new RuntimeException(e);
		}
		for(int i = 0; i < fieldsAndValues.length; i += 2)
			set(result, (String)fieldsAndValues[i], fieldsAndValues[i + 1]);
		return result;
	}

	/** @return The fields which are stored, including those of the parent classes. */
	static List<Field> getFields(Class<?> clazz) {
		final List<Field> result = new ArrayList<Field>();
		for(Class<?> c = clazz; c != Object.class; c = c.getSuperclass()) {
			for(Field field : c.getDeclaredFields()) {
				if((field.getModifiers() & (Modifier.STATIC | Modifier.TRANSIENT)) == 0) {
					field.setAccessible(true);
					result.add(field);
				}
			}
		}
		return result;
	}

	static void set(Persistent object, String field, Object value) {
		try {
			getField(object, field).set(object, value);
		} catch(IllegalAccessException e) {
			throw new RuntimeException(e);
		}
	}

	static Object get(Persistent object, String field) {
		try {
			return getField(object, field).get(object);
		} catch(IllegalAccessException e) {
			throw new RuntimeException(e);
		}
	}

	private static Field getField(Persistent object, String name) {
		for(Field field : getFields(object.getClass())) {
			if(field.getName().equals(name))
				return field;
		}
		throw new IllegalArgumentException("No field " + name + " in " + object.getClass());
	}

}
