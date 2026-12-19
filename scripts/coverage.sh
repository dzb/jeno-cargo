#!/usr/bin/env bash
# scripts/coverage.sh — Jeno's coverage closure, plugged in through [test].jvmArgs.
#
# jeno.toml attaches tools/jacoco/org.jacoco.agent-0.8.16-runtime.jar to every
# forked test JVM and writes target/jacoco.exec. This script runs the tests
# (unless --skip-tests), generates XML/CSV/HTML with the external JaCoCo CLI,
# and enforces the coverage gate in scripts/check-coverage.py.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

SKIP_TESTS=0
for arg in "$@"; do
  case "$arg" in
    --skip-tests) SKIP_TESTS=1 ;;
    -h|--help) sed -n '2,8p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "unknown argument: $arg (supported: --skip-tests)" >&2; exit 2 ;;
  esac
done

JACOCO_CLI="$ROOT/tools/jacoco/org.jacoco.cli-0.8.16-nodeps.jar"
JACOCO_AGENT="$ROOT/tools/jacoco/org.jacoco.agent-0.8.16-runtime.jar"
[ -f "$JACOCO_AGENT" ] || { echo "missing $JACOCO_AGENT" >&2; exit 1; }
[ -f "$JACOCO_CLI" ] || { echo "missing $JACOCO_CLI" >&2; exit 1; }

if [ -n "${JENO:-}" ]; then
  JENO_CMD=("$JENO")
elif [ -f target/classes/com/jujin/jeno/cli/Jeno.class ]; then
  CP="target/classes:$(find vendor -name '*.jar' -print | LC_ALL=C sort | tr '\n' ':')"
  JENO_CMD=(java -cp "$CP" com.jujin.jeno.cli.Jeno)
elif [ -x "$HOME/.jeno/bin/jeno" ]; then
  JENO_CMD=("$HOME/.jeno/bin/jeno")
elif command -v jeno >/dev/null 2>&1; then
  JENO_CMD=(jeno)
else
  echo "jeno not found — set JENO to the executable or run jeno build first" >&2
  exit 1
fi

if [ "$SKIP_TESTS" = 0 ]; then
  rm -f target/jacoco.exec
  "${JENO_CMD[@]}" test
fi

[ -d target/classes ] || { echo "target/classes is missing — run jeno build first" >&2; exit 1; }
[ -f target/jacoco.exec ] || {
  echo "target/jacoco.exec not found — run jeno test with the [test].jvmArgs agent first" >&2
  exit 1
}

rm -rf target/coverage
mkdir -p target/coverage
java -jar "$JACOCO_CLI" report target/jacoco.exec \
  --classfiles target/classes \
  --sourcefiles src/main/java \
  --encoding UTF-8 \
  --xml target/coverage/jacoco.xml \
  --csv target/coverage/jacoco.csv \
  --html target/coverage/html
python3 scripts/check-coverage.py target/coverage/jacoco.xml
