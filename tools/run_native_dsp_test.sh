#!/usr/bin/env sh
set -eu
ROOT="$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)"
JAVA_BIN="$(command -v javac)"
JAVA_HOME="${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$JAVA_BIN")")")}"
TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

g++ -std=c++17 -O3 -ffast-math -shared -fPIC \
  -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
  "$ROOT/app/src/main/cpp/acoustic_dsp.cpp" \
  -o "$TMP_DIR/libacoustic_dsp.so"

javac -d "$TMP_DIR" "$ROOT/tools/NativeDsp.java"
java -Djava.library.path="$TMP_DIR" -cp "$TMP_DIR" com.example.acousticranger.NativeDsp
