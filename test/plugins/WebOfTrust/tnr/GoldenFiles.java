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
 * Golden files of two branches: The golden files were written on branch "next", and "next" is
 * merged into the IdentityFetcher rewrite branch, whose behavior differs on purpose. So the golden
 * files of "next" are kept unchanged on the rewrite branch, and where the rewrite's output differs
 * it is stored in a second file next to it, see {@link #getRewriteFile(String)}: "name.txt" or
 * "name.next.txt" is overridden by "name.rewrite.txt". {@link #assertMatches(String, String)}
 * compares with the override if it exists. In update mode it only creates the override if the
 * output differs from the golden file of "next", and deletes it if it doesn't differ anymore.
 * So update mode never modifies the golden files of "next"; a golden file which only the rewrite
 * branch has is a ".rewrite." file without counterpart.
 * This keeps merges of "next" free of conflicts in the golden files, and
 * "diff name.txt name.rewrite.txt" shows each difference, which the file
 * EXPECTED-DIFFERENCES-rewrite.md of the directory explains.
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
	 * @return The file which overrides the golden file of branch "next" at the given path on the
	 *     IdentityFetcher rewrite branch, see the class JavaDoc: ".next." in the file name is
	 *     replaced by ".rewrite.", otherwise ".rewrite" is inserted before the extension.
	 *     The file may not exist. */
	public static File getRewriteFile(String relativePath) {
		File file = getFile(relativePath);
		String name = file.getName();
		if(name.contains(".next.")) {
			name = name.replace(".next.", ".rewrite.");
		} else {
			int dot = name.lastIndexOf('.');
			name = dot < 0 ? name + ".rewrite" : name.substring(0, dot) + ".rewrite"
				+ name.substring(dot);
		}
		return new File(file.getParentFile(), name);
	}

	/**
	 * Asserts that the given text equals the content of the golden file at the given path relative
	 * to {@link #getFixturesDirectory()}, or of the file which overrides it on the rewrite branch
	 * if it exists, see {@link #getRewriteFile(String)}.
	 * In update mode (see class JavaDoc) writes the text to the golden file of the rewrite branch
	 * instead if it differs from the golden file of "next".
	 * Upon mismatch the actual text is also written to "&lt;file name&gt;.actual" in the current
	 * working directory to allow diffing it. */
	public static void assertMatches(String relativePath, String actual) {
		File nextGolden = getFile(relativePath);
		File rewriteGolden = getRewriteFile(relativePath);

		if(isUpdateMode()) {
			if(nextGolden.exists() && read(nextGolden).equals(actual)) {
				if(rewriteGolden.exists() && !rewriteGolden.delete())
					throw new RuntimeException("Cannot delete " + rewriteGolden);
				System.out.println("GoldenFiles: Equal to the golden file of next: " + nextGolden);
			} else {
				write(rewriteGolden, actual);
				System.out.println("GoldenFiles: Updated " + rewriteGolden);
			}
			return;
		}

		File golden = rewriteGolden.exists() ? rewriteGolden : nextGolden;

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
