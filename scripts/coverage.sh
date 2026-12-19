#!/usr/bin/env bash
# scripts/coverage.sh — compatibility wrapper around the native `jeno coverage`
# command. The agent/CLI paths and line/branch thresholds live in [coverage] in
# jeno.toml; `--skip-tests` reuses target/jacoco.exec written by `jeno test`.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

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

exec "${JENO_CMD[@]}" coverage "$@"
