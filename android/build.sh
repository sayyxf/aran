#!/usr/bin/env bash
# Build the Aran Android APK without Gradle (plain javac + aapt2 + d8 + apksigner).
set -euo pipefail
cd "$(dirname "$0")"

VERSION_NAME="0.1.0-android"
OUT="dist/Aran-0.1.0-android.apk"
KEYSTORE="${ARAN_KEYSTORE:-aran-release.keystore}"
KEY_ALIAS="${ARAN_KEY_ALIAS:-aran}"
KS_PASS="${ARAN_KS_PASS:-}"
if [ -z "$KS_PASS" ] && [ -f .keystore-pass ]; then
  KS_PASS="$(cat .keystore-pass)"
fi

SDK_ROOT="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"

first_file() {
  local f
  for f in "$@"; do
    if [ -n "$f" ] && [ -f "$f" ]; then
      printf '%s\n' "$f"
      return 0
    fi
  done
  return 1
}

# Tool jars: explicit env var > repo-local sdk/ layout > standard Android SDK install.
if [ -z "${ANDROID_JAR:-}" ]; then
  ANDROID_JAR="$(first_file \
    "sdk/platform-tmp/android-35/android.jar" \
    "${SDK_ROOT:+$SDK_ROOT/platforms/android-35/android.jar}" || true)"
fi
if [ -z "${D8_JAR:-}" ]; then
  D8_JAR="$(first_file \
    "sdk/bt-tmp/android-15/lib/d8.jar" \
    ${SDK_ROOT:+"$SDK_ROOT"/build-tools/*/lib/d8.jar} || true)"
fi
if [ -z "${APKSIGNER_JAR:-}" ]; then
  APKSIGNER_JAR="$(first_file \
    "sdk/bt-tmp/android-15/lib/apksigner.jar" \
    ${SDK_ROOT:+"$SDK_ROOT"/build-tools/*/lib/apksigner.jar} || true)"
fi
if [ -z "${JSON_JAR:-}" ]; then
  JSON_JAR="$(first_file "sdk/json.jar" || true)"
fi
if [ -z "${JSON_JAR:-}" ]; then
  if command -v curl >/dev/null 2>&1; then
    echo "Downloading org.json 20240303 from Maven Central..."
    mkdir -p sdk
    curl -fsSL -o sdk/json.jar \
      https://repo1.maven.org/maven2/org/json/json/20240303/json-20240303.jar
    JSON_JAR="sdk/json.jar"
  fi
fi

for f in "${ANDROID_JAR:-}" "${D8_JAR:-}" "${APKSIGNER_JAR:-}" "${JSON_JAR:-}"; do
  [ -n "$f" ] && [ -f "$f" ] || {
    echo "Missing required jar. See sdk/README.md or set ANDROID_JAR / D8_JAR / APKSIGNER_JAR / JSON_JAR." >&2
    exit 1
  }
done
for tool in javac java jar zip aapt2 keytool; do
  command -v "$tool" >/dev/null 2>&1 || { echo "Missing required tool: $tool" >&2; exit 1; }
done

echo "== 1/5 sync HUD assets =="
cp ../aran/static/index.html ../aran/static/style.css ../aran/static/app.js ../aran/static/favicon.svg app/src/main/assets/
if command -v node >/dev/null 2>&1; then
  node --check app/src/main/assets/app.js
fi
python3 tools/make_icons.py >/dev/null

echo "== 2/5 JVM core tests =="
rm -rf build/classes build/test-classes
mkdir -p build/classes build/test-classes
# shellcheck disable=SC2046
javac -encoding UTF-8 -source 8 -target 8 -Xlint:-options -cp "$JSON_JAR" \
  -d build/classes $(find app/src/main/java/com/aran/assistant/core -name '*.java')
# shellcheck disable=SC2046
javac -encoding UTF-8 -source 8 -target 8 -Xlint:-options -cp "$JSON_JAR:build/classes" \
  -d build/test-classes tests/CoreTest.java
java -cp "$JSON_JAR:build/classes:build/test-classes" CoreTest

echo "== 3/5 compile resources + app =="
rm -rf build/gen build/res.zip build/base.apk build/app-classes build/app-classes.jar build/dex build/unsigned.apk
mkdir -p build/gen build/app-classes build/dex dist
aapt2 compile --dir app/src/main/res -o build/res.zip
aapt2 link -o build/base.apk -I "$ANDROID_JAR" \
  --manifest app/src/main/AndroidManifest.xml \
  -R build/res.zip --java build/gen \
  --min-sdk-version 26 --target-sdk-version 34 \
  --version-code 1 --version-name "$VERSION_NAME" \
  -A app/src/main/assets --auto-add-overlay
# shellcheck disable=SC2046
javac -encoding UTF-8 -source 8 -target 8 -Xlint:-options -cp "$ANDROID_JAR" \
  -d build/app-classes $(find app/src/main/java build/gen -name '*.java')

echo "== 4/5 dex + package =="
jar cf build/app-classes.jar -C build/app-classes .
java -cp "$D8_JAR" com.android.tools.r8.D8 --release --min-api 26 \
  --lib "$ANDROID_JAR" --output build/dex build/app-classes.jar
cp build/base.apk build/unsigned.apk
(cd build/dex && zip -q ../unsigned.apk classes.dex)

echo "== 5/5 sign + verify =="
if [ ! -f "$KEYSTORE" ]; then
  if [ -z "$KS_PASS" ]; then
    KS_PASS="$(python3 -c 'import secrets; print(secrets.token_hex(16))')"
    printf '%s\n' "$KS_PASS" > .keystore-pass
    chmod 600 .keystore-pass
    echo "Generated $KEYSTORE; password saved to .keystore-pass (gitignored). Back both up."
  fi
  keytool -genkeypair -keystore "$KEYSTORE" -alias "$KEY_ALIAS" -keyalg RSA -keysize 2048 \
    -validity 10000 -storepass "$KS_PASS" -keypass "$KS_PASS" \
    -dname "CN=Aran, OU=Personal, O=Aran, L=Chennai, C=IN"
fi
if [ -z "$KS_PASS" ]; then
  echo "Signing key $KEYSTORE exists but no password was found. Set ARAN_KS_PASS or create .keystore-pass." >&2
  exit 1
fi
java -jar "$APKSIGNER_JAR" sign --ks "$KEYSTORE" \
  --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" --ks-key-alias "$KEY_ALIAS" \
  --out "$OUT" build/unsigned.apk
rm -f "$OUT.idsig"
java -jar "$APKSIGNER_JAR" verify --verbose --print-certs "$OUT" | head -12
aapt2 dump badging "$OUT" | head -10
if command -v sha256sum >/dev/null 2>&1; then
  sha256sum "$OUT"
fi
ls -la "$OUT"
