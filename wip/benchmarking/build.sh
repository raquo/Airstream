#!/usr/bin/env bash
# Builds web/main.js: a fullLinkJS bundle of the current Airstream sources plus BenchEntry.scala.
# Always removes the temporary entry file afterwards.
#
# Usage, from anywhere:
#   wip/benchmarking/build.sh
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here/../.." && pwd)"
entry="$repo/src/main/scala/com/raquo/airstream/TmpBench.scala"

if [ -e "$entry" ]; then
  echo "Refusing to build: $entry already exists. A previous build may not have cleaned up." >&2
  exit 1
fi

log="$(mktemp)"
cleanup() {
  rm -f "$entry" "$log"
}
trap cleanup EXIT

cp "$here/BenchEntry.scala" "$entry"

echo "Running fullLinkJS…"
(cd "$repo" && sbt -batch -Dsbt.color=false fullLinkJS) > "$log" 2>&1 || {
  grep -E "\[error\]" "$log" >&2 || cat "$log" >&2
  exit 1
}

bundle="$(ls -td "$repo"/target/scala-*/airstream-opt/main.js | head -1)"
cp "$bundle" "$here/web/main.js"
echo "Built $here/web/main.js from $(git -C "$repo" rev-parse --short HEAD)$(git -C "$repo" diff --quiet -- src/main || echo ' + uncommitted changes')"
