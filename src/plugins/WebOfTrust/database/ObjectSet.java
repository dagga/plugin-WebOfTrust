/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * The result of a {@link Query}: The matching objects at the time of {@link Query#execute()}. Their fields are read when they are obtained
 * from this set. The objects whose deletion was committed since then are skipped, {@link #size()} still counts them.
 *
 * It can be processed with {@link #hasNext()} and {@link #next()}, or with for() which always starts at the first object.
 */
public interface ObjectSet<Type> extends Iterable<Type> {

	boolean hasNext();

	Type next();

	Type get(int index);

	int size();

	boolean isEmpty();

	@Override Iterator<Type> iterator();

	/** @return A new list of all objects of this set, also those which {@link #next()} returned already. */
	default List<Type> toList() {
		final List<Type> result = new ArrayList<Type>(size());
		for(Type object : this)
			result.add(object);
		return result;
	}

}
