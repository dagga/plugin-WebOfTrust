/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database;

/**
 * What was committed to a {@link Database} at the time when {@link SnapshotSource#openSnapshot()}
 * was called. Later changes of the database are never visible, so all queries fit together.
 *
 * It can only be read: All functions which store, delete, commit or roll back throw an
 * {@link UnsupportedOperationException}.
 *
 * <b>Its objects are not the ones of the database:</b> A snapshot has its own objects in memory, also
 * for the same stored object. The ones of the database must not be passed to the functions of a
 * snapshot nor to its queries, and the other way round: This throws an
 * {@link IllegalArgumentException}. To find the same object, query it by its ID in the snapshot.
 * The transient references of its objects have to be initialized with an object which returns this
 * snapshot as the database.
 *
 * <b>Threads:</b> It can be used by several threads, but they wait for each other. For parallel
 * reading, each thread should open its own.
 *
 * If a function throws another {@link RuntimeException}, the snapshot may be unusable because the
 * database was closed after an error, for example because the disk is full. Then a new one can be
 * opened.
 */
public interface DatabaseSnapshot extends Database, AutoCloseable {

	/**
	 * Must always be called, so use try-with-resources: Until then the database file cannot reuse the
	 * space of what was deleted since the snapshot was opened. Objects which are active can still be
	 * read afterwards, all others throw when they are activated.
	 */
	@Override void close();

}
