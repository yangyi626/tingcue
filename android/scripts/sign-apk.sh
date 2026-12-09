#!/bin/sh
# Sign an existing aligned release APK. Keep the keystore and password on the build host.
set -eu
umask 077
cd "$(dirname "$0")/../.."
: "${ANDROID_HOME:?Set ANDROID_HOME}" "${JAVA_HOME:?Set JAVA_HOME}"
tools="$ANDROID_HOME/build-tools/35.0.0"
signing="${TINGCUE_SIGNING_DIR:-$HOME/.local/share/tingcue/signing}"
mkdir -p "$signing" releases
if [ ! -e "$signing/password" ] && [ ! -e "$signing/tingcue.p12" ]; then
    openssl rand -hex 32 > "$signing/password"
    "$JAVA_HOME/bin/keytool" -genkeypair -storetype PKCS12 -keystore "$signing/tingcue.p12" -storepass:file "$signing/password" -alias tingcue -keyalg RSA -keysize 3072 -validity 10000 -dname "CN=TingCue Lite Local Release"
fi
artifact=releases/TingCue-Lite-0.1.1-arm64.apk
"$tools/apksigner" sign --v4-signing-enabled false --ks "$signing/tingcue.p12" --ks-key-alias tingcue --ks-pass "file:$signing/password" --out "$artifact" android/app/build/outputs/apk/release/app-release-unsigned.apk
"$tools/apksigner" verify --verbose --print-certs "$artifact"
"$tools/zipalign" -c -P 16 4 "$artifact"
(cd releases && shasum -a 256 TingCue-Lite-0.1.1-arm64.apk > TingCue-Lite-0.1.1-arm64.apk.sha256)
chmod 644 "$artifact" "$artifact.sha256"
