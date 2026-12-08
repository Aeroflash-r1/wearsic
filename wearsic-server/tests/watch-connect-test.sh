#!/usr/bin/env bash
# Offline regression test for the wireless-debugging helpers behind
# `wearsic connect` (also used quietly by sideload/pair).
#
# Extracts mdns_addr_for + watch_connect_quiet from the SHIPPED CLI and fakes
# adb, so discovery/pairing decisions are pinned without a watch:
#   * an advertised _adb-tls-connect service is connected automatically
#   * a pairing-only watch is paired with the typed code first
#   * nothing advertised -> clean failure (the caller prints its own guide)
set -uo pipefail

CLI="${CLI:-$(cd "$(dirname "$0")/.." && pwd)/wearsic}"
[ -f "$CLI" ] || { echo "FAIL cannot find CLI at $CLI"; exit 1; }

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK/bin"

# The shipped functions, verbatim.
sed -n '/^mdns_python_addr_for() {/,/^}/p' "$CLI" > "$WORK/fn.sh"
sed -n '/^mdns_addr_for() {/,/^}/p' "$CLI" >> "$WORK/fn.sh"
sed -n '/^mdns_wait_for() {/,/^}/p' "$CLI" >> "$WORK/fn.sh"
sed -n '/^watch_connect_quiet() {/,/^}/p' "$CLI" >> "$WORK/fn.sh"
grep -q "mdns_addr_for" "$WORK/fn.sh" && grep -q "watch_connect_quiet" "$WORK/fn.sh" \
  || { echo "FAIL could not extract the connect helpers from the CLI"; exit 1; }

# Fake adb: records every call, serves mdns/devices from the environment.
cat > "$WORK/bin/adb" <<'FAKEADB'
#!/usr/bin/env bash
echo "ADB $*" >> "$CALLS"
state_file="${STATE:-/dev/null}"
connect_addr="${MDNS_CONNECT:-}"
if [ -s "$state_file" ]; then connect_addr="$(cat "$state_file")"; fi
case "$1" in
  mdns)
    echo "List of discovered mdns services"
    [ -n "$connect_addr" ] && echo "adb-a-1._adb-tls-connect._tcp.   adb-a-1    $connect_addr"
    [ -n "${MDNS_PAIR:-}" ] && echo "adb-a-2._adb-tls-pairing._tcp.   adb-a-2    $MDNS_PAIR"
    ;;
  pair) [ -n "${MDNS_AFTER_PAIR:-}" ] && printf '%s' "$MDNS_AFTER_PAIR" > "$state_file"; exit 0 ;;
  connect) exit 0 ;;
  devices)
    echo "List of devices attached"
    [ -n "${DEVICES:-}" ] && printf '%s\tdevice\n' "$DEVICES"
    ;;
esac
exit 0
FAKEADB
chmod +x "$WORK/bin/adb"

# Fake python3 for the mDNS fallback: prints $MDNS_PY when set, else nothing.
# Drains the embedded script on stdin so it never writes to the test's stdout.
cat > "$WORK/bin/python3" <<'FAKEPY'
#!/usr/bin/env bash
cat >/dev/null
kind="${2:-}"
[ "$kind" = connect ] && [ -n "${MDNS_PY:-}" ] && printf '%s\n' "$MDNS_PY" && exit 0
exit 1
FAKEPY
chmod +x "$WORK/bin/python3"

export PATH="$WORK/bin:$PATH" CALLS="$WORK/calls" STATE="$WORK/state"
# The remembered-address cache is per scenario; a leftover from an earlier
# case would short-circuit discovery.
export ADB_LAST_FILE="$WORK/last-address"
# The helper's settle pauses must not slow the test down.
sleep() { :; }
export -f sleep 2>/dev/null || true
# shellcheck source=/dev/null
source "$WORK/fn.sh"
# Re-define in this shell (source ran before export -f took effect everywhere).
sleep() { :; }

pass=0 fail=0
check() { # name expected actual
  if [ "$2" = "$3" ]; then pass=$((pass + 1)); else
    fail=$((fail + 1)); echo "FAIL $1: expected [$2] got [$3]"
  fi
}

# 1. Already advertising a connect service -> auto connect.
: > "$CALLS"; : > "$STATE"; rm -f "$ADB_LAST_FILE"
MDNS_CONNECT="192.168.1.37:38331" MDNS_PAIR="" DEVICES="192.168.1.37:38331"
export MDNS_CONNECT MDNS_PAIR DEVICES
watch_connect_quiet; rc=$?
check "connect rc" 0 "$rc"
check "connect called" 1 "$(grep -c '^ADB connect 192.168.1.37:38331' "$CALLS")"
check "no pairing" 0 "$(grep -c '^ADB pair' "$CALLS")"

# 2. Pairing-only watch -> pair with the typed code, then connect.
: > "$CALLS"; : > "$STATE"; rm -f "$ADB_LAST_FILE"
MDNS_CONNECT="" MDNS_PAIR="192.168.1.37:41235" DEVICES="192.168.1.37:38331" MDNS_AFTER_PAIR="192.168.1.37:38331"
export MDNS_CONNECT MDNS_PAIR DEVICES MDNS_AFTER_PAIR
printf '123456\n' | watch_connect_quiet; rc=$?
check "pair rc" 0 "$rc"
check "paired" 1 "$(grep -c '^ADB pair 192.168.1.37:41235 123456' "$CALLS")"
check "connected after pair" 1 "$(grep -c '^ADB connect 192.168.1.37:38331' "$CALLS")"

# 3. Nothing advertised -> failure, no adb connect.
: > "$CALLS"; : > "$STATE"; rm -f "$ADB_LAST_FILE"
MDNS_CONNECT="" MDNS_PAIR="" DEVICES=""
export MDNS_CONNECT MDNS_PAIR DEVICES
watch_connect_quiet; rc=$?
check "nothing rc" 1 "$rc"
check "no connect" 0 "$(grep -c '^ADB connect' "$CALLS")"

# 4. A previously used address reconnects without waiting for mDNS.
: > "$CALLS"; : > "$STATE"
printf '%s\n' "192.168.1.37:38331" > "$ADB_LAST_FILE"
MDNS_CONNECT="" MDNS_PAIR="" DEVICES="192.168.1.37:38331"
export MDNS_CONNECT MDNS_PAIR DEVICES
watch_connect_quiet; rc=$?
check "remembered rc" 0 "$rc"
check "remembered connect" 1 "$(grep -c '^ADB connect 192.168.1.37:38331' "$CALLS")"

# 5. adb cannot do mDNS (Termux) but the python fallback finds the service.
: > "$CALLS"; : > "$STATE"; rm -f "$ADB_LAST_FILE"
MDNS_CONNECT="" MDNS_PAIR="" DEVICES="192.168.1.37:38331" MDNS_PY="192.168.1.37:38331"
export MDNS_CONNECT MDNS_PAIR DEVICES MDNS_PY
watch_connect_quiet; rc=$?
check "python mdns rc" 0 "$rc"
check "python mdns connect" 1 "$(grep -c '^ADB connect 192.168.1.37:38331' "$CALLS")"
unset MDNS_PY

echo "watch-connect-test: $pass passed, $fail failed"
[ "$fail" -eq 0 ]
