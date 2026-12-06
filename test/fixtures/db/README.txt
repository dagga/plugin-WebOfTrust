Database fixtures of the non-regression test DatabaseUpgradeFromFormat7Test
=========================================================================

Files
-----

wot-format7-build0021.db4o
	WoT database of format version 7 created by the code of the release build0021.
	This is the format the users have.
wot-format7-next.db4o
	The same created by the code of branch "next" (also format version 7).
wot-format7-build0021.stored-classes.txt
	Golden file: stored classes and their number of instances in both raw fixture files.
wot-format7-build0021.dump.txt
	Golden file: content of both fixtures after opening them with the current code
	(CanonicalDump + puzzles + configuration, see tnr/dbfixture/DatabaseContentDump.java).
wot-format7-build0021.after-mutations.dump.txt
	Golden file: content after the modifications of testMutationsAfterOpen().
EXPECTED-DIFFERENCES-rewrite.md
	How to run the test on the IdentityFetcher rewrite branch (format 8) and what changes.

The .db4o files are created by test/plugins/WebOfTrust/tnr/dbfixture/Format7FixtureGenerator.java,
whose JavaDoc lists the content. The generator only uses APIs which exist in build0021.
Running it again produces a different file (dates, random IDs of own puzzles, db4o internals),
but the same dumps. Do not regenerate the fixtures without a reason: they represent databases of
users.

Generation
----------

Date: 2026-12-06
build0021: git describe "build0021", commit 8f9cc110f82781be658a569d1e001f7c88d6e477
           ("Version 0.4.5 build0021"). Compiled and run unmodified (its src/ directory), no
           changes were needed.
next:      git describe "build0020-1154-g830a28c5", commit 830a28c524bc1440ff97aa1e25c7d733b5a94a82
JDK:       OpenJDK 21.0.12.1 (Microsoft build 21.0.12.1+1-LTS), javac --release 8
fred:      build01507-4-gad0f5004ec (JARs of fred's build/output/), build0021 still uses
           freenet.support.CurrentTimeUTC which exists there (deprecated).
db4o:      db4o-7.4 submodule commit 831aecf5f88a8f6716707c61249d55d627246fac (same for
           build0021 and next), JAR built by the Gradle build of this repository:
           build/db4o/db4o.jar

SHA-256:
721c8e0ce16804c9edd26e3a71dcc2b1f674d282bbcc0526e7256836c6e3576c  wot-format7-build0021.db4o
fcfdb414d9b28a01ee1d1b91c88708d9bf8ca477e8254c7e3c1074aa6267a57d  wot-format7-next.db4o

Commands (WOT = this repository, FRED = fred's build/output directory, TMP = scratch directory;
for next replace "build0021" by "next" and the output name by wot-format7-next.db4o):

	git -C $WOT archive -o $TMP/build0021.tar build0021
	mkdir $TMP/build0021 && tar -xf $TMP/build0021.tar -C $TMP/build0021
	find $TMP/build0021/src -name "*.java" > $TMP/sources.txt
	echo $WOT/test/plugins/WebOfTrust/tnr/Keys.java >> $TMP/sources.txt
	echo $WOT/test/plugins/WebOfTrust/tnr/dbfixture/Format7FixtureGenerator.java >> $TMP/sources.txt
	javac --release 8 -nowarn -encoding UTF-8 -cp "$FRED/*:$WOT/build/db4o/db4o.jar" \
		-d $TMP/classes @$TMP/sources.txt
	java --add-opens java.base/java.lang=ALL-UNNAMED -Dis_WOT_unit_test=true -ea \
		-cp "$TMP/classes:$TMP/build0021/src:$FRED/*:$WOT/build/db4o/db4o.jar" \
		plugins.WebOfTrust.tnr.dbfixture.Format7FixtureGenerator $TMP/wot-format7-build0021.db4o

"$TMP/build0021/src" is on the class path for the l10n files. "--add-opens" is needed by db4o on
Java 9 and later, the Gradle build passes it to the tests as well. The output contains one
"[Fatal Error]" line of the XML parser: that is the intentionally broken identity file of M1.

Then update the golden files and review them with "git diff":

	./gradlew test -Ptest.class=DatabaseUpgradeFromFormat7Test -Pgolden.update
