#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
: "${ANDROID_HOME:?ANDROID_HOME must refer to the existing Android SDK}"
gobind=$(go tool -n gobind)
if command -v cygpath >/dev/null; then gobind=$(cygpath -u "$gobind"); fi
export PATH="$(dirname "$gobind"):$PATH"
mkdir -p ../libs
go tool gomobile bind -trimpath -target=android/arm64 -androidapi=30 \
  '-ldflags=-s -w -extldflags=-Wl,-z,max-page-size=16384' \
  -javapkg=com.anezium.rokidbus.plugin.kakaotalk.nativebridge -o ../libs/kakaotalk-engine.aar \
  ./mobile
