#!/usr/bin/env bash
# Start the server, hit /health and /ready, then stop it.
set -euo pipefail

cd "$(dirname "$0")/../.."

export JAVA_HOME="${JAVA_HOME:-$HOME/.local/tools/jdk-21.0.13.1+2}"
export PATH="$JAVA_HOME/bin:$PATH"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/.local/tools/android-sdk}"

DB="$(mktemp -u /tmp/wearsic-smoke-XXXX.db)"
rm -f "$DB"
WEARSIC_DB_PATH="$DB" nohup ./gradlew :wearsic-server:run --console=plain > /tmp/wearsic-smoke.log 2>&1 &
PID=$!
trap 'kill $PID 2>/dev/null || true; pkill -f "wearsic-server:run" 2>/dev/null || true; rm -f "$DB"' EXIT

for i in $(seq 1 30); do
  if curl -sS http://127.0.0.1:8080/health >/dev/null 2>&1; then break; fi
  sleep 1
done

echo "== /health =="
curl -sS http://127.0.0.1:8080/health
echo
echo "== /ready =="
curl -sS http://127.0.0.1:8080/ready
echo
echo "SMOKE OK"