#!/bin/sh
# Build the local test APK in Linux without Gradle or device access.
set -eu
umask 077

fail() { printf 'build-apk: %s\n' "$*" >&2; exit 1; }
need() { command -v "$1" >/dev/null 2>&1 || fail "missing tool: $1"; }
usage() {
    cat <<'HELP'
Usage: sh tools/build-apk.sh [-o FILE.apk | FILE.apk]
       sh tools/build-apk.sh --init-signing

Default APK: /storage/emulated/0/录屏软件/FrameLoop-1.10.1.apk
APK_OUTPUT overrides the default; an explicit path takes priority.

Tool overrides: ANDROID_JAR (API 34), ANDROID_HOME or ANDROID_SDK_ROOT,
ANDROID_BUILD_TOOLS (directory), AAPT2, D8 or D8_JAR, ZIP, ZIPALIGN,
APKSIGNER, UNZIP_BIN, JAVA_HOME, JAVA_BIN, JAVAC_BIN, KEYTOOL_BIN.
Paths to executables should be absolute or use commands on PATH.
Without a configured Android SDK, Android jar and D8 jar can be found at
/workspace/sdk/android.jar and /workspace/.steadyrec-tools/r8.jar.

A dedicated local test key is generated on first use and reused across
builds. STEADYREC_SIGNING_DIR defaults to $HOME/.local/share/steadyrec-apk;
use an absolute private Linux path outside the source tree and shared storage.
--init-signing creates just the key (also used for the Gradle debug build).
HELP
}

init_only=false
output=${APK_OUTPUT:-/storage/emulated/0/录屏软件/FrameLoop-1.10.1.apk}
case "$#" in
    0) ;;
    1) case "$1" in
        -h|--help) usage; exit 0 ;;
        --init-signing) init_only=true ;;
        -*) fail 'invalid option (see --help)' ;;
        *) output=$1 ;;
       esac ;;
    2) case "$1" in -o|--output|--) output=$2 ;; *) fail 'invalid arguments (see --help)' ;; esac ;;
    *) fail 'invalid arguments (see --help)' ;;
esac

root=$(CDPATH='' cd -P -- "$(dirname -- "$0")/.." && pwd)
if [ -n "${JAVA_HOME:-}" ]; then
    PATH=$JAVA_HOME/bin:$PATH
    export PATH
fi
JAVA_BIN=${JAVA_BIN:-java}
JAVAC_BIN=${JAVAC_BIN:-javac}
KEYTOOL_BIN=${KEYTOOL_BIN:-keytool}

build_tmp=
key_tmp=
publication_tmp=
cleanup() {
    [ -z "$publication_tmp" ] || rm -f -- "$publication_tmp"
    [ -z "$key_tmp" ] || rm -rf -- "$key_tmp"
    [ -z "$build_tmp" ] || rm -rf -- "$build_tmp"
}
trap cleanup 0
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM

signing_dir=${STEADYREC_SIGNING_DIR:-${HOME:?set HOME or STEADYREC_SIGNING_DIR}/.local/share/steadyrec-apk}
case "$signing_dir" in /*) ;; *) fail 'STEADYREC_SIGNING_DIR must be an absolute path' ;; esac
signing_dir=$(realpath -m -- "$signing_dir")
case "$signing_dir" in
    /|"$root"|"$root"/*|/storage|/storage/*|/mnt/media_rw|/mnt/media_rw/*|/mnt/runtime|/mnt/runtime/*|/sdcard|/sdcard/*)
        fail 'test signing files must not be stored in the project or Android shared storage' ;;
esac
key=$signing_dir/test-key.p12
password=$signing_dir/test-password
alias=steadyrec-local-test

check_signing() {
    [ -d "$signing_dir" ] && [ "$(stat -c '%a:%u' -- "$signing_dir")" = "700:$(id -u)" ] ||
        fail "signing directory needs to be owned by the current user and mode 700: $signing_dir"
    for f in "$key" "$password"; do
        [ ! -L "$f" ] && [ -f "$f" ] && [ -s "$f" ] &&
            [ "$(stat -c '%a:%u' -- "$f")" = "600:$(id -u)" ] ||
            fail "missing or insecure signing file (expected regular mode 600 file): $f"
    done
}

ensure_signing() {
    if [ ! -e "$signing_dir" ]; then
        need "$KEYTOOL_BIN"
        need openssl
        signing_parent=$(dirname -- "$signing_dir")
        mkdir -p -- "$signing_parent"
        key_tmp=$(mktemp -d "$signing_parent/.steadyrec-key.XXXXXXXX")
        chmod 700 "$key_tmp"
        openssl rand -hex 24 > "$key_tmp/test-password"
        "$KEYTOOL_BIN" -genkeypair -noprompt -keystore "$key_tmp/test-key.p12" -storetype PKCS12 \
            -storepass:file "$key_tmp/test-password" -keypass:file "$key_tmp/test-password" \
            -alias "$alias" -keyalg RSA -keysize 2048 -validity 10000 -dname 'CN=SteadyRec Local Test'
        chmod 600 "$key_tmp/test-key.p12" "$key_tmp/test-password"
        # Publish the pair together. A concurrent initializer may have published first.
        if mv -T -- "$key_tmp" "$signing_dir" 2>/dev/null; then
            key_tmp=
        elif [ ! -d "$signing_dir" ]; then
            fail "could not publish signing files: $signing_dir"
        fi
    fi
    check_signing
}

if "$init_only"; then
    ensure_signing
    printf 'Dedicated test signing ready in %s\n' "$signing_dir"
    exit 0
fi

case "$output" in
    /*.apk) ;;
    *.apk) output=$PWD/$output ;;
    *) fail 'the output must be a path ending in .apk' ;;
esac
out_dir=$(dirname -- "$output")
[ -d "$out_dir" ] || fail "output directory does not exist: $out_dir"
[ ! -d "$output" ] || fail "output is a directory: $output"

sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
build_tools=${ANDROID_BUILD_TOOLS:-}
if [ -z "$build_tools" ] && [ -n "$sdk" ] && [ -d "$sdk/build-tools/34.0.0" ]; then
    build_tools=$sdk/build-tools/34.0.0
fi
if [ -n "$build_tools" ]; then
    PATH=$build_tools:$PATH
    export PATH
fi
android_jar=${ANDROID_JAR:-${sdk:+$sdk/platforms/android-34/android.jar}}
android_jar=${android_jar:-/workspace/sdk/android.jar}
[ -f "$android_jar" ] && [ -r "$android_jar" ] || fail 'cannot read the API 34 android.jar (set ANDROID_JAR or ANDROID_HOME)'

AAPT2=${AAPT2:-aapt2}
ZIP=${ZIP:-zip}
ZIPALIGN=${ZIPALIGN:-zipalign}
APKSIGNER=${APKSIGNER:-apksigner}
UNZIP_BIN=${UNZIP_BIN:-unzip}
for tool in "$AAPT2" "$JAVAC_BIN" "$ZIP" "$ZIPALIGN" "$APKSIGNER" "$UNZIP_BIN"; do need "$tool"; done
if [ -n "${D8:-}" ]; then
    need "$D8"
elif [ -z "${D8_JAR:-}" ] && command -v d8 >/dev/null 2>&1; then
    D8=d8
else
    D8_JAR=${D8_JAR:-/workspace/.steadyrec-tools/r8.jar}
    need "$JAVA_BIN"
    [ -f "$D8_JAR" ] && [ -r "$D8_JAR" ] || fail 'cannot read D8/R8 jar (set D8, D8_JAR, or install SDK build-tools)'
fi

src=$root/app/src/main
[ -r "$src/AndroidManifest.xml" ] && [ -d "$src/res" ] && [ -d "$src/java" ] ||
    fail 'expected app/src/main/{AndroidManifest.xml,res,java}'

build_tmp=$(mktemp -d /tmp/steadyrec-build.XXXXXXXX)
TMPDIR=$build_tmp
export TMPDIR
mkdir "$build_tmp/r" "$build_tmp/classes" "$build_tmp/dex"

printf '%s\n' 'Compiling and linking Android resources (AAPT2)...'
"$AAPT2" compile --dir "$src/res" -o "$build_tmp/res.zip"
if [ -d "$src/assets" ]; then set -- -A "$src/assets"; else set --; fi
"$AAPT2" link --manifest "$src/AndroidManifest.xml" -I "$android_jar" \
    --min-sdk-version 29 --target-sdk-version 34 --compile-sdk-version-code 34 \
    --version-code 20 --version-name 1.10.1 --replace-version \
    --custom-package com.maplecode.steadyrec --java "$build_tmp/r" \
    -o "$build_tmp/unsigned.apk" "$@" "$build_tmp/res.zip"

printf '%s\n' 'Compiling Java (source/target 8) and creating DEX files...'
find "$src/java" -type f -name '*.java' -print > "$build_tmp/source-paths"
[ -s "$build_tmp/source-paths" ] || fail 'no Java sources found'
find "$build_tmp/r" -type f -name '*.java' -print >> "$build_tmp/source-paths"
sed 's/[\\"]/\\&/g; s/^/"/; s/$/"/' "$build_tmp/source-paths" > "$build_tmp/sources.args"
"$JAVAC_BIN" --release 8 -Xlint:-options -encoding UTF-8 -classpath "$android_jar" \
    -d "$build_tmp/classes" "@$build_tmp/sources.args"
# ZIP option arguments are a fixed name; archive only compiled classes, not source or metadata.
(cd "$build_tmp/classes" && "$ZIP" -q -r "$build_tmp/classes.jar" .)
if [ -n "${D8:-}" ]; then
    "$D8" --release --min-api 29 --lib "$android_jar" --output "$build_tmp/dex" "$build_tmp/classes.jar"
else
    "$JAVA_BIN" "-Djava.io.tmpdir=$build_tmp" -cp "$D8_JAR" com.android.tools.r8.D8 \
        --release --min-api 29 --lib "$android_jar" --output "$build_tmp/dex" "$build_tmp/classes.jar"
fi
[ -f "$build_tmp/dex/classes.dex" ] || fail 'D8 did not produce classes.dex'
(cd "$build_tmp/dex" && "$ZIP" -q "$build_tmp/unsigned.apk" classes*.dex)

printf '%s\n' 'Aligning and signing with the dedicated local test key...'
ensure_signing
"$ZIPALIGN" -f 4 "$build_tmp/unsigned.apk" "$build_tmp/aligned.apk"
"$APKSIGNER" sign --ks "$key" --ks-type PKCS12 --ks-key-alias "$alias" \
    --ks-pass "file:$password" \
    --v1-signing-enabled false --v2-signing-enabled true --v3-signing-enabled true --v4-signing-enabled false \
    --out "$build_tmp/signed.apk" "$build_tmp/aligned.apk"
AAPT2=$AAPT2 ZIPALIGN=$ZIPALIGN APKSIGNER=$APKSIGNER UNZIP_BIN=$UNZIP_BIN \
    sh "$root/tools/verify-apk.sh" "$build_tmp/signed.apk"

# The only output leaving the Linux temp area is the verified APK. Stage a
# publication copy on the destination filesystem so the final rename is atomic.
publication_tmp=$(mktemp "$out_dir/.steadyrec-apk.XXXXXXXX")
cat "$build_tmp/signed.apk" > "$publication_tmp"
mv -fT -- "$publication_tmp" "$output"
publication_tmp=
printf 'APK: %s\n' "$output"
