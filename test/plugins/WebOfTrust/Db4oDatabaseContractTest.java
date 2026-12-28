/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static org.junit.Assert.assertTrue;

import java.io.File;
import java.lang.reflect.Field;

import org.junit.Test;

import plugins.WebOfTrust.database.Database;

import com.db4o.Db4o;
import com.db4o.reflect.jdk.JdkReflector;

/** Runs the {@link DatabaseContractTest} with {@link Db4oDatabase}. */
public final class Db4oDatabaseContractTest extends DatabaseContractTest {

	@Override protected Database openDatabase(File directory) {
		return open(new File(directory, "test.db4o"));
	}

	/** Uses the same configuration as WebOfTrust.getNewDatabaseConfiguration(). */
	static Database open(File file) {
		final com.db4o.config.Configuration cfg = Db4o.newConfiguration();
		cfg.reflectWith(new JdkReflector(WebOfTrust.class.getClassLoader()));
		cfg.activationDepth(Persistent.DEFAULT_ACTIVATION_DEPTH);
		cfg.updateDepth(1);
		cfg.exceptionsOnNotStorable(true);
		cfg.automaticShutDown(false);
		cfg.callbacks(false);
		cfg.classActivationDepthConfigurable(false);
		for(Class<? extends Persistent> type : PersistentClasses.CLASSES) {
			if(type == Persistent.class)
				continue;
			cfg.objectClass(type).indexed(true);
			for(Field field : type.getDeclaredFields()) {
				if(field.getAnnotation(Persistent.IndexedField.class) != null)
					cfg.objectClass(type).objectField(field.getName()).indexed(true);
			}
		}
		return new Db4oDatabase(Db4o.openFile(cfg, file.getAbsolutePath()).ext());
	}

	@Test public void testDatabaseIsDb4o() {
		assertTrue(mDB instanceof Db4oDatabase);
	}

}
