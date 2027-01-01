#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
classes=$(mktemp -d)
trap 'rm -rf "$classes"' EXIT
src=app/src/main/java/jp/replaycam/app
compile_tests() {
  if command -v javac >/dev/null 2>&1; then
    javac "$@"
  else
    java -m jdk.compiler/com.sun.tools.javac.Main "$@"
  fi
}
compile_tests -source 8 -target 8 -Xlint:-options -d "$classes" \
  "$src/ReplayBuffer.java" "$src/VideoClock.java" "$src/ResolutionPolicy.java" \
  tests/ReplayBufferTest.java tests/CaptureTest.java tests/ResolutionPolicyTest.java \
  "$src/CaptureSounds.java" tests/CaptureSoundsTest.java \
  tests/doubles/android/media/MediaActionSound.java tests/doubles/android/util/Log.java
java -Xmx64m -XX:MaxDirectMemorySize=64m -cp "$classes" jp.replaycam.app.ReplayBufferTest
java -Xmx64m -XX:MaxDirectMemorySize=256m -cp "$classes" jp.replaycam.app.CaptureTest
java -Xmx64m -XX:MaxDirectMemorySize=256m -cp "$classes" jp.replaycam.app.ResolutionPolicyTest
java -Xmx64m -cp "$classes" jp.replaycam.app.CaptureSoundsTest
