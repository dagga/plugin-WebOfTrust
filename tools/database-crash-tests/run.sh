#!/bin/bash
# Crash tests of the database, see README.md
set -e -u
cd "$(dirname "$(readlink -f "$0")")/../.."

usage() {
	echo "Usage: $0 [kill|kill-commit|kill-copy|power|power-copy|disk-full|all] [SECONDS] [IDENTITIES,TRUSTS,CHANGES]"
	exit 2
}
TEST=${1:-all}
SECONDS_PER_TEST=${2:-60}
SIZE=${3:-}
case "$TEST" in kill|kill-commit|kill-copy|power|power-copy|disk-full|all) ;; *) usage ;; esac
[[ "$SECONDS_PER_TEST" =~ ^[0-9]+$ ]] || usage

FRED=${FRED_LIB_DIR:-../fred/build/output}
WORK=$PWD/build/database-crash-tests
# Optional: A directory with classes which replace others, to try a change of H2
PATCH=${PATCH:-}
JAVA=${JAVA_HOME:+$JAVA_HOME/bin/}
# For all JVMs, also for the ones which the tests start. db4o needs --add-opens with Java >= 16.
export JDK_JAVA_OPTIONS="--add-opens=java.base/java.lang=ALL-UNNAMED -Djava.awt.headless=true"
mkdir -p "$WORK/classes"
chmod 700 "$WORK"

if [ -z "${SKIP_BUILD:-}" ]; then
	./gradlew --no-daemon -q -PfredLibDir="$FRED" jar
	"${JAVA}javac" -nowarn -XDignore.symbol.file -d "$WORK/classes" -cp "dist/WebOfTrust.jar:$FRED/*" \
		tools/database-crash-tests/src/plugins/WebOfTrust/*.java
	gcc -Wall -O2 -shared -fPIC -o "$WORK/libfilelog.so" tools/database-crash-tests/filelog.c -ldl -lpthread
fi

# java MAIN_CLASS ARGUMENT...
# filelog.c also ignores fsync(), which makes everything much faster. A killed process does not need it, as the
# operating system continues to run, and PowerFailureTest simulates what it does.
run() {
	LD_PRELOAD=$WORK/libfilelog.so FILELOG_DIR=${OBSERVED:-$WORK} "${JAVA}java" -Xmx512m -Dfilelog="$WORK/libfilelog.so" \
		-cp "${PATCH:+$PATCH:}$WORK/classes:dist/WebOfTrust.jar:$FRED/*" "plugins.WebOfTrust.$@" || FAILED=1
}

FAILED=0
wants() { [ "$TEST" = all ] || [ "$TEST" = "$1" ]; }

if wants kill; then run KillTest "$WORK" "$SECONDS_PER_TEST" "${PROCESSES:-3}" "${SIZE:-1000,10000,300}" write; fi
if wants kill-commit; then run PowerFailureTest "$WORK" "$SECONDS_PER_TEST" "${SIZE:-1000,10000,300}" "${TRANSACTIONS:-60}" commit ${SEED:-}; fi
if wants kill-copy; then run KillTest "$WORK" "$SECONDS_PER_TEST" "${PROCESSES:-3}" "${SIZE:-1000,10000,300}" copy; fi
if wants power; then run PowerFailureTest "$WORK" "$SECONDS_PER_TEST" "${SIZE:-300,3000,300}" "${TRANSACTIONS:-60}" power ${SEED:-}; fi
if wants power-copy; then run PowerFailureTest "$WORK" "$SECONDS_PER_TEST" "${SIZE:-300,3000,300}" 0 power ${SEED:-}; fi
if wants disk-full; then
	mkdir -p "$WORK/disk-full"
	OBSERVED=$WORK/disk-full run DiskFullTest "$WORK/disk-full" "$SECONDS_PER_TEST" "${SIZE:-300,3000,300}"
fi
exit $FAILED
