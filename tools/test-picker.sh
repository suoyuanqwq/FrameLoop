#!/bin/sh
set -eu
root=$(CDPATH='' cd -- "$(dirname -- "$0")/.." && pwd)
out=$(mktemp -d)
trap 'rm -rf -- "$out"' EXIT
"${JAVAC_BIN:-javac}" --release 8 -Xlint:-options -encoding UTF-8 -d "$out" \
  "$root/app/src/main/java/com/maplecode/steadyrec/AppPickerFilter.java" "$root/tests/AppPickerFilterTest.java"
"${JAVA_BIN:-java}" -cp "$out" com.maplecode.steadyrec.AppPickerFilterTest
