#!/bin/sh
# Check the archive, binary manifest metadata, signature and alignment; no device needed.
set -eu
# Keep Java's filesystem encoding UTF-8 for APK paths in Android shared storage.
export LC_ALL=C.UTF-8

fail() { printf 'verify-apk: %s\n' "$*" >&2; exit 1; }

if [ "$#" -eq 1 ] && { [ "$1" = -h ] || [ "$1" = --help ]; }; then
    printf '%s\n' 'Usage: sh tools/verify-apk.sh FILE.apk' \
        'Tool overrides: AAPT2, ZIPALIGN, APKSIGNER, UNZIP_BIN (absolute paths or PATH commands).'
    exit 0
fi
[ "$#" -eq 1 ] || fail 'usage: sh tools/verify-apk.sh FILE.apk'
case "$1" in /*) apk=$1 ;; *) apk=$PWD/$1 ;; esac
[ -f "$apk" ] && [ -r "$apk" ] || fail "cannot read APK: $apk"

sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
build_tools=${ANDROID_BUILD_TOOLS:-}
if [ -z "$build_tools" ] && [ -n "$sdk" ] && [ -d "$sdk/build-tools/34.0.0" ]; then
    build_tools=$sdk/build-tools/34.0.0
fi
if [ -n "$build_tools" ]; then
    PATH=$build_tools:$PATH
    export PATH
fi
AAPT2=${AAPT2:-aapt2}
ZIPALIGN=${ZIPALIGN:-zipalign}
APKSIGNER=${APKSIGNER:-apksigner}
UNZIP_BIN=${UNZIP_BIN:-unzip}
for tool in "$AAPT2" "$ZIPALIGN" "$APKSIGNER" "$UNZIP_BIN"; do
    command -v "$tool" >/dev/null 2>&1 || fail "missing tool: $tool"
done

"$UNZIP_BIN" -tq "$apk"
entries=$("$UNZIP_BIN" -Z1 "$apk")
for entry in AndroidManifest.xml resources.arsc classes.dex; do
    printf '%s\n' "$entries" | grep -Fxq "$entry" || fail "missing APK entry: $entry"
done
# Read the binary manifest without needing badging to resolve launcher icons.
manifest=$("$AAPT2" dump xmltree --file AndroidManifest.xml "$apk")
attribute() { printf '%s\n' "$manifest" | grep -Eq "A: (android|http://schemas\.android\.com/apk/res/android):$1[^=]*=$2([[:space:]]|$)"; }
printf '%s\n' "$manifest" | grep -Eq 'A: package="com\.maplecode\.steadyrec"([[:space:]]|$)' || fail 'package must be com.maplecode.steadyrec'
attribute versionCode '(\(type 0x10\))?(0x0*15|21)' || fail 'versionCode must be 21'
attribute versionName '"1\.10\.2"' || fail 'versionName must be 1.10.2'
attribute minSdkVersion '(\(type 0x10\))?(0x0*1[dD]|29)' || fail 'minSdk must be 29'
attribute targetSdkVersion '(\(type 0x10\))?(0x0*22|34)' || fail 'targetSdk must be 34'

"$APKSIGNER" verify --verbose --print-certs "$apk"
"$ZIPALIGN" -c 4 "$apk"
printf '%s\n' 'APK verified: com.maplecode.steadyrec 1.10.2 (21), minSdk 29 / targetSdk 34, signature and 4-byte ZIP alignment OK.'
