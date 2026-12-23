#!/usr/bin/env bash
# Build and test both modules in one command.
set -euo pipefail

cd "$(dirname "$0")/../.."

export JAVA_HOME="${JAVA_HOME:-$HOME/.local/tools/jdk-21.0.13.1+2}"
export PATH="$JAVA_HOME/bin:$PATH"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/.local/tools/android-sdk}"

echo "== server tests =="
./gradlew :wearsic-server:test --console=plain

echo "== app unit tests + lint =="
./gradlew :app:testDebugUnitTest :app:lintDebug --console=plain

echo "ALL CHECKS PASSED"
