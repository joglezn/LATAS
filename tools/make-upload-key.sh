#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE
# Makes the Google Play UPLOAD key on YOUR computer and writes the signing settings to ~/.gradle/gradle.properties (outside the repository).
# Nothing is stored in the project and the passwords are never printed. Needs keytool (it comes with the JDK / Android Studio).
set -euo pipefail

KEY_DIR="${LATAS_KEY_DIR:-$HOME/keys}"
KS="$KEY_DIR/latas-upload.jks"
ALIAS="upload"
PROPS="$HOME/.gradle/gradle.properties"

command -v keytool >/dev/null || { echo "keytool not found: install a JDK 17 or run this with Android Studio's JDK on the PATH." >&2; exit 1; }
[ -e "$KS" ] && { echo "$KS already exists: not overwriting it." >&2; exit 1; }

read -r -s -p "Password for the key (min 8 characters): " PASS; echo
read -r -s -p "Repeat it: " PASS2; echo
[ "$PASS" = "$PASS2" ] && [ "${#PASS}" -ge 8 ] || { echo "Passwords differ or are too short." >&2; exit 1; }
read -r -p "Your name (for the certificate): " CN

mkdir -p "$KEY_DIR" "$(dirname "$PROPS")"
chmod 700 "$KEY_DIR"
keytool -genkeypair -v -keystore "$KS" -alias "$ALIAS" -keyalg RSA -keysize 2048 -validity 10000 \
  -storepass "$PASS" -keypass "$PASS" -dname "CN=$CN"
chmod 600 "$KS"

touch "$PROPS"; chmod 600 "$PROPS"
grep -q '^latas.keystore=' "$PROPS" && { echo "$PROPS already has latas.keystore: edit it by hand." >&2; exit 1; }
{
  echo "latas.edition=play"
  echo "latas.playPad=true"
  echo "latas.keystore=$KS"
  echo "latas.keyAlias=$ALIAS"
  echo "latas.keystorePassword=$PASS"
  echo "latas.keyPassword=$PASS"
} >> "$PROPS"

echo
echo "Key: $KS   Settings added to: $PROPS"
echo "MAKE TWO COPIES of the .jks and keep the password in a password manager. Then: ./gradlew :app:bundleRelease"
