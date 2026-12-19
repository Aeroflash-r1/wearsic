#!/usr/bin/env bash
# Offline tests for scripts/pair-watch-adb.sh using a stub adb on PATH.
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
SCRIPT="$ROOT/scripts/pair-watch-adb.sh"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

PASS=0
FAIL=0
t_eq()    { if [ "$2" = "$3" ]; then PASS=$((PASS+1)); else FAIL=$((FAIL+1)); echo "  FAIL: $1: expected [$2] got [$3]"; fi; }
t_has()   { if printf '%s' "$2" | grep -qF -- "$3"; then PASS=$((PASS+1)); else FAIL=$((FAIL+1)); echo "  FAIL: $1: [$3] missing from [$2]"; fi; }
t_lacks() { if printf '%s' "$2" | grep -qF -- "$3"; then FAIL=$((FAIL+1)); echo "  FAIL: $1: [$3] unexpectedly present in [$2]"; else PASS=$((PASS+1)); fi; }
t_fail()  { if "$@" >/dev/null 2>&1; then FAIL=$((FAIL+1)); echo "  FAIL: expected failure: $*"; else PASS=$((PASS+1)); fi; }

mkdir -p "$TMP/bin"
cat > "$TMP/bin/adb" <<'EOF'
#!/usr/bin/env bash
[ -n "${ADB_LOG:-}" ] && echo "$*" >> "$ADB_LOG"
if [ "${1:-}" = "-s" ]; then shift 2; fi
case "${1:-}" in
  devices)
    printf 'List of devices attached\nWATCH123\tdevice\n' ;;
  shell)
    shift
    cmd="$*"
    case "$cmd" in
      "pm path com.wearsic.app") echo "package:/data/app/com.wearsic.app/base.apk" ;;
      "pm path com.wearsic.app.test") echo "package:/data/app/com.wearsic.app.test/base.apk" ;;
      "dumpsys package com.wearsic.app") echo "  lastUpdateTime=2026-01-01 00:00:00" ;;
      "dumpsys package com.wearsic.app.test") echo "  lastUpdateTime=2026-12-19 05:00:00" ;;
      "am start"*) echo "Starting: Intent { act=android.intent.action.VIEW }" ;;
      getprop*) echo "Pixel Watch" ;;
      *) exit 0 ;;
    esac ;;
  *) exit 0 ;;
esac
EOF
chmod +x "$TMP/bin/adb" "$SCRIPT"

echo "=== pair-watch-adb.sh test ==="

out="$("$SCRIPT" --print --package com.wearsic.app.test http://192.168.1.5:8080 'ab&c/12345')"
t_has "print encodes url and special chars in key" "$out" "wearsic://setup?url=http%3A%2F%2F192.168.1.5%3A8080&key=ab%26c%2F12345"
t_has "print targets the given package" "$out" "-p 'com.wearsic.app.test'"

out="$("$SCRIPT" --print --package com.wearsic.app http://10.0.0.2:8080)"
t_has "keyless link omits key" "$out" "wearsic://setup?url=http%3A%2F%2F10.0.0.2%3A8080'"
t_lacks "keyless link has no key param" "$out" "key="

out="$("$SCRIPT" --print --reverse --package com.wearsic.app.test http://192.168.1.5:9123 key12345)"
t_has "reverse sets adb reverse" "$out" "reverse tcp:9123 tcp:9123"
t_has "reverse pairs loopback" "$out" "wearsic://setup?url=http%3A%2F%2F127.0.0.1%3A9123&key=key12345"

log="$TMP/log"
out="$(PATH="$TMP/bin:$PATH" ADB_LOG="$log" "$SCRIPT" --skip-check http://10.0.0.2:8080 key12345)"
t_has "auto-detects newest installed package" "$out" "pairing sent to com.wearsic.app.test"
t_has "stub received launch with package and deep link" "$(cat "$log")" "shell am start -a android.intent.action.VIEW -p 'com.wearsic.app.test' -d 'wearsic://setup?url=http%3A%2F%2F10.0.0.2%3A8080&key=key12345'"

t_has "help mentions reverse" "$("$SCRIPT" --help)" "--reverse"
t_fail "$SCRIPT" --skip-check --package com.wearsic.app http://10.0.0.2:8080
t_fail "$SCRIPT" --print ftp://example.com
t_fail "$SCRIPT" --print --package com.wearsic.app http://10.0.0.2:8080 short

echo "PASS=$PASS FAIL=$FAIL"
[ "$FAIL" = "0" ]
