#!/bin/sh
set -eu
root=$(CDPATH='' cd -- "$(dirname -- "$0")/.." && pwd)
src="$root/app/src/main/java/com/maplecode/steadyrec"
out=$(mktemp -d)
trap 'rm -rf -- "$out"' EXIT
"${JAVAC_BIN:-javac}" --release 8 -Xlint:-options -encoding UTF-8 -d "$out" \
  "$src/RecordingControl.java" "$src/VideoStartState.java" "$src/OrientationPolicy.java" \
  "$src/OrientationStability.java" "$root/tests/RecordingLifecycleTest.java"
"${JAVA_BIN:-java}" -cp "$out" com.maplecode.steadyrec.RecordingLifecycleTest
