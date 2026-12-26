#!/bin/sh
set -eu
root=$(CDPATH='' cd -- "$(dirname -- "$0")/.." && pwd)
src="$root/app/src/main/java/com/maplecode/steadyrec"
out=$(mktemp -d)
trap 'rm -rf -- "$out"' EXIT HUP INT TERM
"${JAVAC_BIN:-javac}" --release 8 -Xlint:-options -encoding UTF-8 -d "$out" \
    "$src/CaptureTimeline.java" "$src/PcmSourceClock.java" \
    "$src/PlaybackCadence.java" "$src/PlaybackTimeline.java" "$root/tests/PlaybackTimelineTest.java"
"${JAVA_BIN:-java}" -cp "$out" com.maplecode.steadyrec.PlaybackTimelineTest
