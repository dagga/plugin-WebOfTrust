/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static org.junit.Assert.assertTrue;

import java.io.File;

import org.junit.Test;

import plugins.WebOfTrust.database.Database;
import plugins.WebOfTrust.database.h2.H2Database;

/** Runs the {@link DatabaseContractTest} with {@link H2Database}. */
public final class H2DatabaseContractTest extends DatabaseContractTest {

	@Override protected Database openDatabase(File directory) {
		return open(directory);
	}

	static H2Database open(File directory) {
		return H2Database.open(new File(directory, "test" + H2Database.FILE_EXTENSION),
			PersistentClasses.CLASSES);
	}

	@Test public void testDatabaseIsH2() {
		assertTrue(mDB instanceof H2Database);
	}

}
