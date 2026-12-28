/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.Test;

import plugins.WebOfTrust.QueryInventory.Entry;
import plugins.WebOfTrust.QueryInventory.Parameters;
import plugins.WebOfTrust.database.Constraint;
import plugins.WebOfTrust.database.Database;
import plugins.WebOfTrust.database.Query;
import plugins.WebOfTrust.tnr.GoldenFiles;

/** Compares the {@link QueryInventory} with the source code of WoT: Someone who adds a query, or
 *  changes one, shall think about the index which it needs. */
public final class QueryInventoryTest {

	private static final Pattern COMMENT_OR_LITERAL = Pattern.compile(
		"//[^\n]*|/\\*.*?\\*/|\"(?:\\\\.|[^\"\\\\])*+\"|'(?:\\\\.|[^'\\\\])*+'", Pattern.DOTALL);

	private static final Pattern QUERY = Pattern.compile("\\.\\s*query\\s*\\(\\s*\\)");

	private static final Pattern FIELD
		= Pattern.compile("\\.\\s*descend\\s*\\(\\s*\"(\\w+)\"\\s*\\)");

	private static final Pattern CLASS
		= Pattern.compile("\\.\\s*constrain\\s*\\(\\s*(?:\\w+\\.)*(\\w+)\\.class\\s*\\)");

	private static final Pattern TYPE_DECLARATION
		= Pattern.compile("\\b(?:class|interface|enum)\\s+\\w+");

	/** Not of annotations such as SuppressWarnings. */
	private static final Pattern NAME_BEFORE_PARENTHESIS
		= Pattern.compile("(?<![@\\w])(\\w+)\\s*\\(");

	/** What is known about the queries of all functions with the same name in a class. */
	private static final class Queries {
		final Set<String> fields = new TreeSet<String>();
		final Set<String> classes = new TreeSet<String>();
	}

	@Test public void testInventoryIsComplete() throws IOException {
		final TreeMap<String, Queries> source = getQueriesOfSource();
		// Ensures that the search works
		assertTrue(source.keySet().toString(), source.size() > 50);

		final TreeMap<String, Queries> inventory = new TreeMap<String, Queries>();
		final Set<String> onlyDb4o = new TreeSet<String>();
		for(Entry entry : QueryInventory.ENTRIES) {
			if(entry.index == QueryInventory.ONLY_DB4O)
				onlyDb4o.add(entry.location);
			else
				record(entry, inventory.computeIfAbsent(entry.location, l -> new Queries()));
		}

		source.keySet().removeAll(onlyDb4o);
		assertEquals("Functions with queries: QueryInventory, source code",
			String.join("\n", inventory.keySet()), String.join("\n", source.keySet()));
		for(String location : source.keySet()) {
			assertEquals("Fields in the queries of " + location,
				inventory.get(location).fields, source.get(location).fields);
			// The source code can also contain variables instead of classes.
			assertTrue("Classes in the queries of " + location + ": " + source.get(location).classes,
				inventory.get(location).classes.containsAll(source.get(location).classes));
		}
	}

	/** Builds the query with a {@link Database} which only records what is called. */
	private static void record(Entry entry, Queries result) {
		final ClassLoader loader = QueryInventoryTest.class.getClassLoader();
		final Constraint constraint = (Constraint)Proxy.newProxyInstance(loader,
			new Class<?>[] { Constraint.class }, (self, method, arguments) -> self);
		final Query query = (Query)Proxy.newProxyInstance(loader,
			new Class<?>[] { Query.class }, (self, method, arguments) -> {
				if(method.getName().equals("descend"))
					result.fields.add((String)arguments[0]);
				if(!method.getName().equals("constrain"))
					return self;
				if(arguments[0] instanceof Class)
					result.classes.add(((Class<?>)arguments[0]).getSimpleName());
				return constraint;
			});
		final Database db = (Database)Proxy.newProxyInstance(loader,
			new Class<?>[] { Database.class }, (self, method, arguments) -> query);

		final DatabaseGraph graph = new DatabaseGraph(2);
		entry.query.build(new Parameters(db, graph.own, graph.getPopularIdentity(),
			graph.getUnpopularIdentity(), graph.subscription));
	}

	/** @return The key is "Class.function", like {@link Entry#location}. */
	private static TreeMap<String, Queries> getQueriesOfSource() throws IOException {
		final Path root = new File(GoldenFiles.getFixturesDirectory(), "../../src").toPath();
		final List<Path> files;
		try(Stream<Path> all = Files.walk(root)) {
			files = all.filter(QueryInventoryTest::canContainQueries).collect(Collectors.toList());
		}
		final TreeMap<String, Queries> result = new TreeMap<String, Queries>();
		for(Path file : files) {
			final String name = file.getFileName().toString().replace(".java", "");
			final String code = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
			addQueries(name, removeCommentsAndLiterals(code), result);
		}
		return result;
	}

	/** False for the implementations of {@link Database}, and for the code which only deals with
	 *  db4o files. */
	private static boolean canContainQueries(Path file) {
		final String name = file.getFileName().toString();
		return name.endsWith(".java") && !name.startsWith("Db4o")
			&& !file.toString().replace(File.separatorChar, '/').contains("/WebOfTrust/database/");
	}

	/** Keeps the Strings which can be names of fields. */
	private static String removeCommentsAndLiterals(String code) {
		final Matcher matcher = COMMENT_OR_LITERAL.matcher(code);
		final StringBuffer result = new StringBuffer();
		while(matcher.find()) {
			final String found = matcher.group();
			matcher.appendReplacement(result, found.matches("\"\\w*\"") ? found : " ");
		}
		return matcher.appendTail(result).toString();
	}

	private static void addQueries(String fileName, String code, TreeMap<String, Queries> result) {
		int depth = 0; // Number of blocks which are open
		int headerStart = 0;
		int functionStart = 0;
		int functionDepth = 0; // 0 = not inside of a function
		String function = null;
		for(int i = 0; i < code.length(); ++i) {
			final char c = code.charAt(i);
			if(c == '{') {
				final String header = code.substring(headerStart, i);
				++depth;
				if(functionDepth == 0 && !TYPE_DECLARATION.matcher(header).find()) {
					final Matcher name = NAME_BEFORE_PARENTHESIS.matcher(header);
					function = name.find() ? name.group(1) : "initializer";
					functionStart = i;
					functionDepth = depth;
				}
			} else if(c == '}') {
				if(depth == functionDepth) {
					addQueriesOfFunction(fileName + "." + function,
						code.substring(functionStart, i), result);
					functionDepth = 0;
				}
				--depth;
			}
			if(c == '{' || c == '}' || c == ';')
				headerStart = i + 1;
		}
		assertEquals(fileName, 0, depth);
	}

	private static void addQueriesOfFunction(String location, String body,
			TreeMap<String, Queries> result) {
		
		if(!QUERY.matcher(body).find())
			return;
		final Queries queries = result.computeIfAbsent(location, l -> new Queries());
		for(Matcher field = FIELD.matcher(body); field.find(); )
			queries.fields.add(field.group(1));
		for(Matcher type = CLASS.matcher(body); type.find(); )
			queries.classes.add(type.group(1));
	}

}
