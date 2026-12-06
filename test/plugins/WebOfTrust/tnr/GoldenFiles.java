/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;

/**
 * Golden files for the non-regression tests (TNR): files in the directory test/fixtures/ which
 * contain the expected output of some code. A test produces the output and compares it with the
 * golden file using {@link #assertMatches(String, String)}.
 *
 * To create or update the golden files after an intended change of behavior, run the tests with
 * the Gradle property "golden.update", then review the changes with "git diff" before committing:
 *
 *     ./gradlew test -Ptest.class=SomeTest -Pgolden.update
 *
 * The build passes the location of the fixtures directory as system property
 * {@link #FIXTURES_PROPERTY}. */
public final class GoldenFiles {

	public static final String FIXTURES_PROPERTY = "WOT_test_fixtures";

	public static final String UPDATE_PROPERTY = "wot.golden.update";

	private static final Charset UTF8 = Charset.forName("UTF-8");

	private GoldenFiles() {}

	/** @return The directory test/fixtures/ of the source tree. */
	public static File getFixturesDirectory() {
		String path = System.getProperty(FIXTURES_PROPERTY);
		assertNotNull("Please launch the JVM with -D" + FIXTURES_PROPERTY + "=/path/to/fixtures",
			path);
		return new File(path);
	}

	/** @return The fixture file at the given path relative to {@link #getFixturesDirectory()}. */
	public static File getFile(String relativePath) {
		return new File(getFixturesDirectory(), relativePath);
	}

	public static boolean isUpdateMode() {
		return Boolean.getBoolean(UPDATE_PROPERTY);
	}

	/**
	 * Asserts that the given text equals the content of the golden file at the given path relative
	 * to {@link #getFixturesDirectory()}.
	 * In update mode (see class JavaDoc) writes the text to the golden file instead.
	 * Upon mismatch the actual text is also written to "&lt;file name&gt;.actual" in the current
	 * working directory to allow diffing it. */
	public static void assertMatches(String relativePath, String actual) {
		File golden = getFile(relativePath);

		if(isUpdateMode()) {
			write(golden, actual);
			System.out.println("GoldenFiles: Updated " + golden);
			return;
		}

		if(!golden.exists()) {
			fail("Golden file does not exist: " + golden + ". Create it by running the test with "
			   + "-Pgolden.update and review it before committing.");
		}

		String expected = read(golden);
		if(!expected.equals(actual)) {
			File actualFile = new File(golden.getName() + ".actual").getAbsoluteFile();
			write(actualFile, actual);
			assertEquals("Mismatch with golden file " + golden + ", actual output written to "
				+ actualFile + ". If the change is intended run the test with -Pgolden.update.",
				expected, actual);
		}
	}

	public static String read(File file) {
		try {
			InputStream in = new FileInputStream(file);
			try {
				byte[] data = new byte[(int)file.length()];
				int offset = 0;
				while(offset < data.length) {
					int read = in.read(data, offset, data.length - offset);
					if(read < 0)
						throw new IOException("Unexpected end of file: " + file);
					offset += read;
				}
				return new String(data, UTF8);
			} finally {
				in.close();
			}
		} catch(IOException e) {
			throw new RuntimeException(e);
		}
	}

	public static void write(File file, String content) {
		try {
			File dir = file.getAbsoluteFile().getParentFile();
			if(!dir.isDirectory() && !dir.mkdirs())
				throw new IOException("Cannot create directory: " + dir);
			OutputStream out = new FileOutputStream(file);
			try {
				out.write(content.getBytes(UTF8));
			} finally {
				out.close();
			}
		} catch(IOException e) {
			throw new RuntimeException(e);
		}
	}

}
