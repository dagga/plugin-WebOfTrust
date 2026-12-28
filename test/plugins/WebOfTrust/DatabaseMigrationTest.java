/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust;

import static java.util.Arrays.asList;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Properties;
import java.util.Random;
import java.util.TreeSet;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import plugins.WebOfTrust.database.Database;
import plugins.WebOfTrust.database.ObjectSet;
import plugins.WebOfTrust.database.Query;
import plugins.WebOfTrust.database.h2.H2Database;
import plugins.WebOfTrust.network.input.EditionHint;
import plugins.WebOfTrust.tnr.GoldenFiles;
import plugins.WebOfTrust.tnr.dbfixture.DatabaseContentDump;

import com.db4o.Db4o;
import com.db4o.reflect.jdk.JdkReflector;

import freenet.keys.FreenetURI;

/** Tests {@link DatabaseMigration}: What it copies, when it does so, and what it does if that fails. */
public final class DatabaseMigrationTest {

	private static final String FIXTURE_BUILD0021 = "db/wot-format7-build0021.db4o";

	private static final String FIXTURE_NEXT = "db/wot-format7-next.db4o";

	/** The number of objects in each of the fixtures, see test/fixtures/db/ */
	private static final int FIXTURE_OBJECT_COUNT = 61;

	@Rule public final TemporaryFolder mTempFolder = new TemporaryFolder();

	private File mDb4oFile;
	private File mFile;

	@Before public void setUp() throws Exception {
		mDb4oFile = new File(mTempFolder.getRoot(), WebOfTrust.DATABASE_FILENAME);
		mFile = new File(mTempFolder.getRoot(), "WebOfTrust.mv.db");
	}

	/** Uses its own configuration, so this test does not depend on the code which opens the database. */
	static Database openDb4o(File file, boolean readOnly) {
		final com.db4o.config.Configuration config = Db4o.newConfiguration();
		config.readOnly(readOnly);
		config.reflectWith(new JdkReflector(DatabaseMigrationTest.class.getClassLoader()));
		config.activationDepth(Persistent.DEFAULT_ACTIVATION_DEPTH);
		config.updateDepth(1);
		config.exceptionsOnNotStorable(true);
		config.automaticShutDown(false);
		config.callbacks(false);
		config.classActivationDepthConfigurable(false);
		return new Db4oDatabase(Db4o.openFile(config, file.getAbsolutePath()).ext());
	}

	private Database openDb4o() {
		return openDb4o(mDb4oFile, false);
	}

	private Database openH2() {
		return H2Database.open(mFile, PersistentClasses.CLASSES);
	}

	private void installFixture(String fixture) throws Exception {
		assertTrue(DatabaseContentDump.copy(GoldenFiles.getFile(fixture), mTempFolder.getRoot())
			.renameTo(mDb4oFile));
	}

	private DatabaseMigration.Result copySuccessfully() {
		final DatabaseMigration.Result result = DatabaseMigration.copy(openDb4o(), mDb4oFile, mFile);
		assertNull(result.getError());
		assertTrue(result.isSuccessful());
		return result;
	}

	/** @return The number of objects. */
	static int assertSameContent(File db4oFile, File file) throws Exception {
		final Database db4o = openDb4o(db4oFile, false);
		try {
			final Database h2 = H2Database.open(file, PersistentClasses.CLASSES);
			try {
				DatabaseComparison.assertSameReferences(db4o, h2);
				return DatabaseComparison.assertSameContent(db4o, h2);
			} finally {
				h2.close();
			}
		} finally {
			db4o.close();
		}
	}

	private void assertFiles(String... names) {
		assertEquals(new TreeSet<String>(asList(names)), new TreeSet<String>(asList(mTempFolder.getRoot().list())));
	}

	@Test public void testGetFile() {
		assertEquals(mFile, DatabaseMigration.getFile(mDb4oFile));
		assertEquals(new File(mTempFolder.getRoot(), "test.mv.db"),
			DatabaseMigration.getFile(new File(mTempFolder.getRoot(), "test")));
		assertNotNull(DatabaseMigration.getFile(new File("WebOfTrust.db4o")).getParentFile());
	}

	@Test public void testCopyOfBuild0021Database() throws Exception {
		testCopyOfFixture(FIXTURE_BUILD0021);
	}

	@Test public void testCopyOfNextDatabase() throws Exception {
		testCopyOfFixture(FIXTURE_NEXT);
	}

	private void testCopyOfFixture(String fixture) throws Exception {
		installFixture(fixture);
		assertTrue(DatabaseMigration.isCopyNeeded(mDb4oFile, mFile));
		final DatabaseMigration.Result result = copySuccessfully();
		assertEquals(FIXTURE_OBJECT_COUNT, result.getObjectCount());
		assertNull(result.getReplacedFile());
		assertFalse(DatabaseMigration.isCopyNeeded(mDb4oFile, mFile));
		assertFiles("WebOfTrust.db4o", "WebOfTrust.mv.db", "WebOfTrust.mv.db.copied-from");
		assertEquals(FIXTURE_OBJECT_COUNT, assertSameContent(mDb4oFile, mFile));
	}

	/** The fixtures only contain objects of some classes. */
	@Test public void testCopyOfAllClasses() throws Exception {
		final long seed = RandomSeeds.next();
		System.out.println(getClass().getSimpleName() + " seed: " + seed);
		final Random random = new Random(seed);
		final List<Persistent> objects = new ArrayList<Persistent>();
		for(Class<? extends Persistent> clazz : PersistentClasses.CLASSES) {
			for(int i = 0; i < 30 && !Modifier.isAbstract(clazz.getModifiers()); ++i)
				objects.add(newInstance(clazz));
		}
		for(Persistent object : objects)
			setRandomFields(object, objects, random);

		final Database db4o = openDb4o();
		for(Persistent object : objects)
			db4o.store(object);
		db4o.commit();
		// Fields which refer to a deleted object must not prevent copying.
		int deletedCount = 0;
		for(int i = 0; i < objects.size(); i += 10, ++deletedCount)
			db4o.delete(objects.get(i));
		db4o.commit();
		db4o.close();

		assertEquals(objects.size() - deletedCount, copySuccessfully().getObjectCount());
		assertEquals(objects.size() - deletedCount, assertSameContent(mDb4oFile, mFile));
	}

	/** Not by a constructor: They all check the values, and some need a WebOfTrust. */
	private static Persistent newInstance(Class<? extends Persistent> clazz) throws Exception {
		final Constructor<?> constructor = sun.reflect.ReflectionFactory.getReflectionFactory()
			.newConstructorForSerialization(clazz, Object.class.getDeclaredConstructor());
		return (Persistent)constructor.newInstance();
	}

	private static void setRandomFields(Persistent object, List<Persistent> objects, Random random) throws Exception {
		for(Class<?> clazz = object.getClass(); clazz != Object.class; clazz = clazz.getSuperclass()) {
			for(Field field : clazz.getDeclaredFields()) {
				if(Modifier.isStatic(field.getModifiers()) || Modifier.isTransient(field.getModifiers()))
					continue;
				field.setAccessible(true);
				// Databases of the current format do not contain a FreenetURI, see upgradeDatabaseFormatVersion12345()
				if(field.getType() == FreenetURI.class)
					continue;
				if(field.getType().isPrimitive() || random.nextInt(5) != 0)
					field.set(object, getRandomValue(field, objects, random));
			}
		}
	}

	private static Object getRandomValue(Field field, List<Persistent> objects, Random random) {
		final Class<?> type = field.getType();
		if(type == String.class)
			return getRandomString(random);
		if(type == boolean.class)
			return random.nextBoolean();
		if(type == byte.class)
			return (byte)random.nextInt();
		if(type == int.class)
			return random.nextInt();
		if(type == long.class)
			return random.nextLong();
		if(type == Date.class)
			return random.nextInt(5) == 0 ? new Date(Long.MAX_VALUE) : new Date(random.nextLong() >> 20);
		if(type == byte[].class) {
			final byte[] result = new byte[random.nextInt(3) * random.nextInt(5000)];
			random.nextBytes(result);
			return result;
		}
		if(type.isEnum())
			return type.getEnumConstants()[random.nextInt(type.getEnumConstants().length)];
		if(type == ArrayList.class) {
			final ArrayList<String> result = new ArrayList<String>();
			for(int i = random.nextInt(4); i > 0; --i)
				result.add(getRandomString(random));
			return result;
		}
		if(type == HashMap.class) {
			final boolean isInteger
				= ((ParameterizedType)field.getGenericType()).getActualTypeArguments()[1] == Integer.class;
			final HashMap<String, Object> result = new HashMap<String, Object>();
			for(int i = random.nextInt(4); i > 0; --i)
				result.put(getRandomString(random), isInteger ? (Object)random.nextInt() : getRandomString(random));
			return result;
		}
		if(Persistent.class.isAssignableFrom(type)) {
			while(true) {
				final Persistent result = objects.get(random.nextInt(objects.size()));
				if(type.isInstance(result))
					return result;
			}
		}
		throw new IllegalArgumentException("Please add the type to this test: " + field);
	}

	private static String getRandomString(Random random) {
		final String[] strings = { "", " ", "a", "A", "NULL", "'\"\\", "\n\r\t", "\u00e9\u4e2d", "\ud83d\ude00", "%_" };
		return strings[random.nextInt(strings.length)] + (random.nextBoolean() ? Long.toString(random.nextLong()) : "");
	}

	@Test public void testEmptyDatabase() throws Exception {
		openDb4o().close();
		assertEquals(0, copySuccessfully().getObjectCount());
		assertEquals(0, assertSameContent(mDb4oFile, mFile));
	}

	@Test public void testNewObjectsDoNotGetTheIDOfACopiedOne() throws Exception {
		installFixture(FIXTURE_BUILD0021);
		copySuccessfully();
		final Database database = openH2();
		try {
			long highestID = 0;
			for(Persistent object : getAll(database, Persistent.class))
				highestID = Math.max(highestID, database.getID(object));
			final Persistent object = newInstance(EditionHint.class);
			database.store(object);
			assertTrue(database.getID(object) > highestID);
		} finally {
			database.close();
		}
	}

	/** The file must not be larger than necessary: Users should not see a file which is as large as the one of db4o, until the next restart. */
	@Test public void testFileOfCopyIsSmall() throws Exception {
		final Random random = new Random(1);
		final Database db4o = openDb4o();
		for(int i = 0; i < 20000; ++i) {
			final EditionHint hint = (EditionHint)newInstance(EditionHint.class);
			for(Field field : EditionHint.class.getDeclaredFields()) {
				if(field.getType() == String.class && !Modifier.isStatic(field.getModifiers())) {
					field.setAccessible(true);
					field.set(hint, Long.toHexString(random.nextLong()) + Long.toHexString(random.nextLong()));
				}
			}
			db4o.store(hint);
		}
		db4o.commit();
		assertEquals(20000, DatabaseMigration.copy(db4o, mDb4oFile, mFile).getObjectCount());

		final long size = mFile.length();
		final Properties login = new Properties();
		login.setProperty("user", "sa");
		login.setProperty("password", "");
		final String path = mFile.getAbsolutePath();
		try(Connection connection = new org.h2.Driver().connect(
				"jdbc:h2:" + path.substring(0, path.length() - ".mv.db".length()) + ";IFEXISTS=TRUE", login)) {
			connection.createStatement().execute("SHUTDOWN COMPACT");
		}
		final long smallestSize = mFile.length();
		assertTrue(size + " bytes, possible: " + smallestSize, size <= smallestSize + smallestSize / 20);
	}

	/** The databases contain the private keys of the user. */
	@Test public void testOtherUsersCannotReadCopyIfTheyCannotReadDb4oFile() throws Exception {
		installFixture(FIXTURE_BUILD0021);
		assumeTrue(Files.getFileStore(mDb4oFile.toPath()).supportsFileAttributeView("posix"));
		for(String permissions : asList("rw-------", "rw-r-----")) {
			Files.setPosixFilePermissions(mDb4oFile.toPath(), PosixFilePermissions.fromString(permissions));
			Files.deleteIfExists(mFile.toPath());
			copySuccessfully();
			assertEquals(permissions, PosixFilePermissions.toString(Files.getPosixFilePermissions(mFile.toPath())));
			openH2().close();
			assertEquals(permissions, PosixFilePermissions.toString(Files.getPosixFilePermissions(mFile.toPath())));
		}
	}

	private static <T> ObjectSet<T> getAll(Database database, Class<T> clazz) {
		final Query query = database.query();
		query.constrain(clazz);
		return query.execute();
	}

	@Test public void testNoCopyWithoutDb4oDatabase() throws Exception {
		assertFalse(DatabaseMigration.isCopyNeeded(mDb4oFile, mFile));
		openH2().close();
		assertFalse(DatabaseMigration.isCopyNeeded(mDb4oFile, mFile));
	}

	/** db4o was deleted by the user. */
	@Test public void testNoCopyIfDb4oFileWasDeletedAfterIt() throws Exception {
		installFixture(FIXTURE_BUILD0021);
		copySuccessfully();
		assertTrue(mDb4oFile.delete());
		assertFalse(DatabaseMigration.isCopyNeeded(mDb4oFile, mFile));
	}

	/** The node was killed while an older version defragmented the database. */
	@Test public void testDb4oDefragmentationBackupIsNotIgnored() throws Exception {
		installFixture(FIXTURE_BUILD0021);
		final File backup = new File(mDb4oFile.getPath() + ".backup");
		assertTrue(mDb4oFile.renameTo(backup));
		assertTrue(DatabaseMigration.isCopyNeeded(mDb4oFile, mFile));
		assertTrue(mDb4oFile.createNewFile()); // The defragmentation had started to write it
		assertTrue(DatabaseMigration.isCopyNeeded(mDb4oFile, mFile));
	}

	@Test public void testDb4oFileIsOnlyChangedByDb4o() throws Exception {
		installFixture(FIXTURE_BUILD0021);
		final byte[][] contentAfterClose = new byte[1][];
		// Everything after closing it is done by DatabaseMigration.
		final Database db4o = intercept(openDb4o(), new Interceptor() {
			@Override public void after(String method, Object[] arguments, Database database) throws Exception {
				if(method.equals("close"))
					contentAfterClose[0] = Files.readAllBytes(mDb4oFile.toPath());
			}
		});
		assertTrue(DatabaseMigration.copy(db4o, mDb4oFile, mFile).isSuccessful());
		assertArrayEquals(contentAfterClose[0], Files.readAllBytes(mDb4oFile.toPath()));
		assertFalse(DatabaseMigration.isCopyNeeded(mDb4oFile, mFile));
		assertArrayEquals(contentAfterClose[0], Files.readAllBytes(mDb4oFile.toPath()));
	}

	/** For example if the user moves Freenet to another computer. */
	@Test public void testNoCopyIfOnlyTheDateOfTheDb4oFileChanged() throws Exception {
		installFixture(FIXTURE_BUILD0021);
		copySuccessfully();
		assertTrue(mDb4oFile.setLastModified(mFile.lastModified() + 60 * 1000));
		assertFalse(DatabaseMigration.isCopyNeeded(mDb4oFile, mFile));
	}

	/** The user went back to an older version of WebOfTrust, and then uses this one again. */
	@Test public void testDatabaseOfOlderVersionIsUsedIfItIsNewer() throws Exception {
		installFixture(FIXTURE_BUILD0021);
		copySuccessfully();
		setNicknames("changed with H2", openH2());
		final byte[] h2Content = Files.readAllBytes(mFile.toPath());

		for(int i = 1; i <= 3; ++i) {
			setNicknames("changed with db4o " + i, openDb4o());
			assertTrue(mDb4oFile.setLastModified(mFile.lastModified() + 60 * 1000));
			assertTrue(DatabaseMigration.isCopyNeeded(mDb4oFile, mFile));

			final File replaced = new File(mFile.getPath() + ".replaced" + (i == 1 ? "" : "-" + i));
			assertFalse(replaced.exists());
			assertEquals(replaced, copySuccessfully().getReplacedFile());
			assertTrue(replaced.exists());
			assertFalse(DatabaseMigration.isCopyNeeded(mDb4oFile, mFile));
			assertSameContent(mDb4oFile, mFile);
			assertNicknames("changed with db4o " + i);
		}
		assertArrayEquals(h2Content, Files.readAllBytes(new File(mFile.getPath() + ".replaced").toPath()));

		// The user can go back to the kept database.
		assertTrue(mFile.delete());
		assertTrue(new File(mFile.getPath() + ".replaced").renameTo(mFile));
		assertTrue(mDb4oFile.setLastModified(mFile.lastModified() - 60 * 1000));
		assertFalse(DatabaseMigration.isCopyNeeded(mDb4oFile, mFile));
		assertNicknames("changed with H2");
	}

	/** For example if the user restored a backup of the db4o file. It must not replace newer data. */
	@Test public void testDifferentDb4oFileIsNotUsedIfItIsOlder() throws Exception {
		installFixture(FIXTURE_BUILD0021);
		copySuccessfully();
		setNicknames("changed with db4o", openDb4o());
		assertTrue(mDb4oFile.setLastModified(mFile.lastModified() - 60 * 1000));
		assertFalse(DatabaseMigration.isCopyNeeded(mDb4oFile, mFile));
	}

	/** WebOfTrust was installed newly, and then the user tried an older version. */
	@Test public void testDb4oDatabaseWhichWasNeverCopied() throws Exception {
		openH2().close();
		installFixture(FIXTURE_BUILD0021);
		assertTrue(mDb4oFile.setLastModified(mFile.lastModified() - 60 * 1000));
		assertFalse(DatabaseMigration.isCopyNeeded(mDb4oFile, mFile));
		assertTrue(mDb4oFile.setLastModified(mFile.lastModified() + 60 * 1000));
		assertTrue(DatabaseMigration.isCopyNeeded(mDb4oFile, mFile));
	}

	@Test public void testDamagedFingerprint() throws Exception {
		installFixture(FIXTURE_BUILD0021);
		copySuccessfully();
		final File fingerprint = new File(mFile.getPath() + DatabaseMigration.FINGERPRINT_FILE_EXTENSION);
		for(String content : new String[] { "", "\\uXYZ", "Length=5" }) {
			Files.write(fingerprint.toPath(), content.getBytes("UTF-8"));
			assertTrue(mFile.setLastModified(mDb4oFile.lastModified() + 60 * 1000));
			assertFalse(DatabaseMigration.isCopyNeeded(mDb4oFile, mFile));
		}
	}

	private void setNicknames(String nickname, Database database) throws Exception {
		final Field field = Identity.class.getDeclaredField("mNickname");
		field.setAccessible(true);
		for(Identity identity : getAll(database, Identity.class)) {
			database.activate(identity, 1);
			field.set(identity, nickname);
			database.store(identity);
		}
		database.commit();
		database.close();
	}

	private void assertNicknames(String nickname) throws Exception {
		final Field field = Identity.class.getDeclaredField("mNickname");
		field.setAccessible(true);
		final Database database = openH2();
		try {
			final ObjectSet<Identity> identities = getAll(database, Identity.class);
			assertFalse(identities.isEmpty());
			for(Identity identity : identities)
				assertEquals(nickname, field.get(identity));
		} finally {
			database.close();
		}
	}

	/** Such files remain if the node was killed while it copied the database. */
	@Test public void testIncompleteFilesAreReplaced() throws Exception {
		installFixture(FIXTURE_BUILD0021);
		for(String name : asList("incomplete-WebOfTrust.mv.db", "incomplete-WebOfTrust.new.mv.db",
				"WebOfTrust.mv.db.copied-from.new", "WebOfTrust.mv.db.copied-from")) {
			Files.write(new File(mTempFolder.getRoot(), name).toPath(), new byte[12345]);
		}
		assertTrue(DatabaseMigration.isCopyNeeded(mDb4oFile, mFile));
		copySuccessfully();
		assertFiles("WebOfTrust.db4o", "WebOfTrust.mv.db", "WebOfTrust.mv.db.copied-from");
		assertEquals(FIXTURE_OBJECT_COUNT, assertSameContent(mDb4oFile, mFile));
	}

	private void assertCopyFails(Database db4o, File db4oFile) throws Exception {
		final byte[] previousContent = mFile.exists() ? Files.readAllBytes(mFile.toPath()) : null;
		final DatabaseMigration.Result result = DatabaseMigration.copy(db4o, db4oFile, mFile);
		assertFalse(result.isSuccessful());
		assertNotNull(result.getError());
		assertEquals(0, result.getObjectCount());
		assertNull(result.getReplacedFile());
		assertTrue("The caller must be able to open it again", db4o.isClosed());
		if(previousContent != null)
			assertArrayEquals(previousContent, Files.readAllBytes(mFile.toPath()));
		else
			assertFiles("WebOfTrust.db4o");
		assertTrue("Must be tried again", DatabaseMigration.isCopyNeeded(mDb4oFile, mFile));
	}

	private void assertCopyWorksNow() throws Exception {
		copySuccessfully();
		assertEquals(FIXTURE_OBJECT_COUNT, assertSameContent(mDb4oFile, mFile));
	}

	@Test public void testErrorWhileCopyingOrComparing() throws Exception {
		installFixture(FIXTURE_BUILD0021);
		for(final int failAt : new int[] { 1, FIXTURE_OBJECT_COUNT, FIXTURE_OBJECT_COUNT + 1, 2 * FIXTURE_OBJECT_COUNT }) {
			for(final Throwable error : new Throwable[] { new IllegalStateException("Test"), new OutOfMemoryError("Test") }) {
				assertCopyFails(intercept(openDb4o(), new Interceptor() {
					private int mActivatedObjects = 0;

					@Override public void after(String method, Object[] arguments, Database database) throws Throwable {
						if(method.equals("activate") && arguments[0] instanceof Persistent && ++mActivatedObjects == failAt)
							throw error;
					}
				}), mDb4oFile);
			}
		}
		assertCopyWorksNow();
	}

	/** The previous database must stay the current one until the new copy is complete. */
	@Test public void testErrorWhileReplacingAPreviousCopy() throws Exception {
		installFixture(FIXTURE_BUILD0021);
		copySuccessfully();
		setNicknames("changed with db4o", openDb4o());
		assertTrue(mDb4oFile.setLastModified(mFile.lastModified() + 60 * 1000));
		assertCopyFails(intercept(openDb4o(), new Interceptor() {
			@Override public void after(String method, Object[] arguments, Database database) throws Exception {
				if(method.equals("close"))
					throw new IllegalStateException("Test");
			}
		}), mDb4oFile);
		assertFiles("WebOfTrust.db4o", "WebOfTrust.mv.db", "WebOfTrust.mv.db.copied-from");
	}

	@Test public void testWrongCopyIsDetected() throws Exception {
		installFixture(FIXTURE_BUILD0021);
		final Field field = Identity.class.getDeclaredField("mNickname");
		field.setAccessible(true);
		final Object[] changedObject = new Object[1]; // Keeps it in memory
		assertCopyFails(intercept(openDb4o(), new Interceptor() {
			private int mActivatedObjects = 0;

			@Override public void after(String method, Object[] arguments, Database database) throws Exception {
				if(!method.equals("activate") || !(arguments[0] instanceof Persistent))
					return;
				if(++mActivatedObjects > FIXTURE_OBJECT_COUNT && arguments[0] instanceof Identity
						&& changedObject[0] == null) {
					changedObject[0] = arguments[0];
					field.set(arguments[0], "different");
				}
			}
		}), mDb4oFile);
		assertNotNull(changedObject[0]);
		assertCopyWorksNow();
	}

	@Test public void testTemporaryFileCannotBeCreated() throws Exception {
		installFixture(FIXTURE_BUILD0021);
		final File directory = new File(mTempFolder.getRoot(), "incomplete-WebOfTrust.mv.db");
		assertTrue(directory.mkdir());
		final File content = new File(directory, "file"); // So the directory cannot be deleted
		assertTrue(content.createNewFile());

		assertFalse(DatabaseMigration.copy(openDb4o(), mDb4oFile, mFile).isSuccessful());
		assertFalse(mFile.exists());
		assertTrue(DatabaseMigration.isCopyNeeded(mDb4oFile, mFile));

		assertTrue(content.delete());
		assertCopyWorksNow();
	}

	@Test public void testNotEnoughDiskSpace() throws Exception {
		installFixture(FIXTURE_BUILD0021);
		assertTrue(DatabaseMigration.getNeededDiskSpace(mDb4oFile) > 2 * mDb4oFile.length());
		@SuppressWarnings("serial")
		final File hugeFile = new File(mDb4oFile.getPath()) {
			@Override public long length() {
				return Long.MAX_VALUE / 4;
			}
		};
		final Database db4o = openDb4o();
		assertCopyFails(db4o, hugeFile);
		assertCopyWorksNow();
	}

	/** db4o returns null for enums if the database was opened read-only, so the copy would be wrong. */
	@Test public void testReadOnlyDb4oDatabaseIsRefused() throws Exception {
		installFixture(FIXTURE_BUILD0021);
		// Not assertCopyFails(): db4o throws if it shall roll back, so Db4oDatabase cannot close it.
		assertFalse(DatabaseMigration.copy(openDb4o(mDb4oFile, true), mDb4oFile, mFile).isSuccessful());
		assertFiles("WebOfTrust.db4o");
		assertCopyWorksNow();
	}


	private interface Interceptor {

		/** Is called after each function of the {@link Database}. */
		void after(String method, Object[] arguments, Database database) throws Throwable;
	}

	private static Database intercept(final Database database, final Interceptor interceptor) {
		return (Database)Proxy.newProxyInstance(DatabaseMigrationTest.class.getClassLoader(),
			new Class<?>[] { Database.class }, new InvocationHandler() {
				@Override public Object invoke(Object proxy, Method method, Object[] arguments) throws Throwable {
					final Object result;
					try {
						result = method.invoke(database, arguments);
					} catch(InvocationTargetException e) {
						throw e.getCause();
					}
					interceptor.after(method.getName(), arguments, database);
					return result;
				}
			});
	}

}
