#!/bin/sh
set -eu
root=$(CDPATH='' cd -- "$(dirname -- "$0")/.." && pwd)
src="$root/app/src/main/java/com/maplecode/steadyrec"
android_jar=${ANDROID_JAR:-${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}/platforms/android-34/android.jar}
[ -r "$android_jar" ] || android_jar=/workspace/sdk/android.jar
out=$(mktemp -d)
trap 'rm -rf -- "$out"' EXIT
# RecordingConfig now resolves status/error text through Android resources. For a host
# JVM test, bind the real default strings to a small stand-in rather than starting Android.
python3 - "$root/app/src/main/res/values/strings_engine.xml" "$root/app/src/main/res/values/strings_video_audio_target.xml" "$out" <<'PYGENERATE'
import json, pathlib, sys, xml.etree.ElementTree as ET
dest = pathlib.Path(sys.argv[-1])
strings = {v.attrib['name']: v.text for xml in sys.argv[1:-1] for v in ET.parse(xml).getroot().findall('string')}
package = 'package com.maplecode.steadyrec;\n'
keys = ''.join(f'static final int {name} = {i};\n' for i, name in enumerate(strings))
(dest / 'R.java').write_text(package + 'final class R { static final class string {\n' + keys + '} }\n', encoding='utf-8')
values = ',\n'.join(json.dumps(text, ensure_ascii=False) for text in strings.values())
(dest / 'AppLanguage.java').write_text(package + 'final class AppLanguage {\n'
    + 'static final String[] VALUES = {\n' + values + '};\n'
    + 'static boolean ready() { return true; }\n'
    + 'static String text(int id, Object... args) { return String.format(java.util.Locale.ROOT, VALUES[id], args); } }\n', encoding='utf-8')
PYGENERATE
"${JAVAC_BIN:-javac}" --release 8 -Xlint:-options -encoding UTF-8 -cp "$android_jar" -d "$out" \
    "$out/R.java" "$out/AppLanguage.java" "$src/RecordingConfig.java" "$src/CapturePolicy.java" "$src/CaptureTimeline.java" "$src/AudioClock.java" "$src/PcmQueue.java" "$src/QualityPresets.java" "$src/FloatingPlacement.java" "$src/SessionCommands.java" "$src/ConsentHandoff.java" "$src/PauseTimeline.java" "$src/AppAudioRules.java" "$src/OrientationPolicy.java" \
    "$root/tests/CaptureLogicTest.java"
"${JAVA_BIN:-java}" -cp "$out:$android_jar" com.maplecode.steadyrec.CaptureLogicTest
