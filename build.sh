#!/bin/sh
# Manual build without Gradle: aapt2 -> javac -> d8 -> zipalign -> apksigner.
# Toolchain locations can be overridden with JAVA_HOME / ANDROID_SDK_ROOT /
# KEYSTORE / KEY_ALIAS / KEYSTORE_PASSWORD.
set -eu

PROJECT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
TOOLS_DIR=$(dirname "$PROJECT_DIR")
JAVA_HOME=${JAVA_HOME:-"$TOOLS_DIR/jdk"}
ANDROID_SDK_ROOT=${ANDROID_SDK_ROOT:-"$TOOLS_DIR/sdk"}
BUILD_TOOLS=${BUILD_TOOLS:-"$ANDROID_SDK_ROOT/build-tools/34.0.0"}
ANDROID_JAR=${ANDROID_JAR:-"$ANDROID_SDK_ROOT/platforms/android-34/android.jar"}
KEYSTORE=${KEYSTORE:-"$PROJECT_DIR/debug.keystore"}
KEY_ALIAS=${KEY_ALIAS:-debug}
KEYSTORE_PASSWORD=${KEYSTORE_PASSWORD:-android}
PATH="$JAVA_HOME/bin:$PATH"
export PATH

OUT="$PROJECT_DIR/build"
rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/dex"

"$BUILD_TOOLS/aapt2" compile --dir "$PROJECT_DIR/app/src/main/res" \
    -o "$OUT/res.zip"
"$BUILD_TOOLS/aapt2" link \
    -o "$OUT/unsigned.apk" \
    -I "$ANDROID_JAR" \
    --manifest "$PROJECT_DIR/app/src/main/AndroidManifest.xml" \
    "$OUT/res.zip"

find "$PROJECT_DIR/app/src/main/java" -name '*.java' > "$OUT/sources.txt"
"$JAVA_HOME/bin/javac" -encoding UTF-8 -source 8 -target 8 -Xlint:-options \
    -classpath "$ANDROID_JAR" \
    -d "$OUT/classes" @"$OUT/sources.txt"

# Hand d8 one jar instead of an unquoted $(find ...) list, which breaks on
# paths with spaces (and on very long class lists).
(cd "$OUT/classes" && "$JAVA_HOME/bin/jar" cf "$OUT/classes.jar" .)
"$BUILD_TOOLS/d8" --lib "$ANDROID_JAR" --min-api 26 \
    --output "$OUT/dex" "$OUT/classes.jar"

cp "$OUT/unsigned.apk" "$OUT/withdex.apk"
(cd "$OUT/dex" && zip -q "$OUT/withdex.apk" classes.dex)
"$BUILD_TOOLS/zipalign" -f 4 "$OUT/withdex.apk" "$OUT/aligned.apk"
"$BUILD_TOOLS/apksigner" sign \
    --ks "$KEYSTORE" --ks-key-alias "$KEY_ALIAS" \
    --ks-pass "pass:$KEYSTORE_PASSWORD" \
    --key-pass "pass:$KEYSTORE_PASSWORD" \
    --out "$PROJECT_DIR/muse-link-for-amazfit.apk" "$OUT/aligned.apk"
"$BUILD_TOOLS/apksigner" verify "$PROJECT_DIR/muse-link-for-amazfit.apk"
echo "Built: $PROJECT_DIR/muse-link-for-amazfit.apk"
