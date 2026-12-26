#!/usr/bin/env bash
# Instala el Android SDK necesario para compilar las extensiones.
set -e

export ANDROID_HOME="$HOME/android-sdk"
SM="$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager"
ZIP=commandlinetools-linux-17093898_latest.zip

if [ ! -x "$SM" ]; then
  TMP=$(mktemp -d)
  curl -fL "https://dl.google.com/android/repository/$ZIP" -o "$TMP/sdk.zip"
  unzip -q "$TMP/sdk.zip" -d "$TMP"
  mkdir -p "$ANDROID_HOME/cmdline-tools"
  rm -rf "$ANDROID_HOME/cmdline-tools/latest"
  mv "$TMP/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest"
  rm -rf "$TMP"
fi

yes | "$SM" --sdk_root="$ANDROID_HOME" "build-tools;36.0.0" "platforms;android-37.0" || true

grep -q 'ANDROID_HOME=' ~/.bashrc || cat >> ~/.bashrc <<'BASHRC'
export ANDROID_HOME="$HOME/android-sdk"
BASHRC

[ -d "$ANDROID_HOME/build-tools/36.0.0" ] && echo "OK build-tools" || echo "FALTA build-tools"
[ -d "$ANDROID_HOME/platforms/android-37.0" ] && echo "OK platform 37" || echo "FALTA platform 37"
