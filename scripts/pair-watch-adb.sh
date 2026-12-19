#!/usr/bin/env bash
# Deliver a Wearsic server address (+ optional API key) to a Wear OS watch over
# adb — the pairing path for watches that have no Wear OS Data Layer link
# (ADB-only setup, debug/side-by-side builds, no Play services).
#
# It launches the watch app's `wearsic://setup` deep link with the right
# package id (com.wearsic.app, .test for debug builds, .minified), so the
# watch opens Settings with the server filled in and confirms "Paired with
# server". Nothing needs to be typed on the watch, and no Wearsic CLI install
# is required on this machine (works from a PC, Termux, or CI).
#
# Usage:
#   scripts/pair-watch-adb.sh [options] <server-url> [api-key]
#
# Examples:
#   scripts/pair-watch-adb.sh http://192.168.1.20:8080 mykey12345
#   scripts/pair-watch-adb.sh http://192.168.1.20:8080            # keyless LAN server
#   scripts/pair-watch-adb.sh --reverse http://192.168.1.20:8080 mykey12345
#   scripts/pair-watch-adb.sh --device 192.168.1.77:5555 --print http://10.0.0.5:8080 key12345
#
# Options:
#   --key KEY         API key (default: $WEARSIC_API_KEY or a positional 2nd arg;
#                     empty = keyless LAN server)
#   --device SERIAL   adb serial to use (default: the only connected device)
#   --package PKG     watch package id (default: auto-detect installed Wearsic)
#   --reverse         pair with http://127.0.0.1:<port> after setting up
#                     `adb reverse tcp:<port> tcp:<port>`. Use when the watch
#                     cannot reach this machine's LAN address. The reverse
#                     tunnel lasts as long as adb stays connected.
#   --skip-check      don't probe <server-url>/health before pairing
#   --print           print the adb command(s) instead of running them
#   -h, --help        show this help
#
# Environment: WEARSIC_SERVER_URL, WEARSIC_API_KEY, ADB (adb binary, default adb)
set -uo pipefail

ADB="${ADB:-adb}"
PKG_CANDIDATES="com.wearsic.app com.wearsic.app.test com.wearsic.app.minified"

die() { echo "error: $*" >&2; exit 1; }
say() { printf '%s\n' "$*"; }
ok()  { printf 'ok: %s\n' "$*"; }

usage() { sed -n '2,34p' "$0" | sed 's/^# \{0,1\}//'; }

# Percent-encode one value for a deep-link query string (byte-wise, UTF-8 safe).
urlencode() {
  local LC_ALL=C in="$1" out="" i ch n
  for (( i = 0; i < ${#in}; i++ )); do
    ch="${in:i:1}"
    case "$ch" in
      [a-zA-Z0-9.~_-]) out+="$ch" ;;
      *) printf -v n '%d' "'$ch"; printf -v ch '%%%02X' $(( n & 0xFF )); out+="$ch" ;;
    esac
  done
  printf '%s' "$out"
}

# The watch package actually installed (newest build when several are present).
detect_package() {
  local serial="$1" p first="" best="" best_t="" t
  local out
  for p in $PKG_CANDIDATES; do
    out="$("$ADB" -s "$serial" shell pm path "$p" 2>/dev/null | tr -d '\r')" || continue
    case "$out" in package:*) ;; *) continue ;; esac
    [ -n "$first" ] || first="$p"
    t="$("$ADB" -s "$serial" shell dumpsys package "$p" 2>/dev/null \
      | tr -d '\r' | sed -n 's/^[[:space:]]*lastUpdateTime=//p' | head -1)"
    if [ -n "$t" ] && { [ -z "$best_t" ] || [ "$t" \> "$best_t" ]; }; then
      best="$p"; best_t="$t"
    fi
  done
  if [ -n "$best" ]; then printf '%s' "$best"; else printf '%s' "$first"; fi
}

url="${WEARSIC_SERVER_URL:-}"
key="${WEARSIC_API_KEY:-}"
key_set=0
[ -n "${WEARSIC_API_KEY+x}" ] && key_set=1
device=""
package=""
reverse=0
skip_check=0
print_only=0

while [ $# -gt 0 ]; do
  case "$1" in
    --key) [ -n "${2+x}" ] || die "--key needs a value"; key="$2"; key_set=1; shift 2 ;;
    --device|-s) [ -n "${2:-}" ] || die "--device needs an adb serial (see: adb devices)"; device="$2"; shift 2 ;;
    --package) [ -n "${2:-}" ] || die "--package needs a package id"; package="$2"; shift 2 ;;
    --reverse) reverse=1; shift ;;
    --skip-check) skip_check=1; shift ;;
    --print) print_only=1; shift ;;
    -h|--help) usage; exit 0 ;;
    -*) die "unknown option: $1 (try: $0 --help)" ;;
    *)
      if [ -z "$url" ]; then url="$1"
      elif [ "$key_set" = "0" ]; then key="$1"; key_set=1
      else die "unexpected argument: $1 (try: $0 --help)"; fi
      shift ;;
  esac
done

[ -n "$url" ] || die "server URL required (try: $0 --help)"
url="${url%/}"
case "$url" in
  *[[:space:]]*) die "the server URL must not contain spaces" ;;
  http://[!/]*|https://[!/]*) : ;;
  *) die "the URL must look like http://host:port or https://host — got: $url" ;;
esac
if [ "$reverse" = "1" ]; then
  caseless="$(printf '%s' "$url" | tr 'A-Z' 'a-z')"
  case "$caseless" in
    https://*) die "--reverse works with the local http:// address, not an HTTPS URL" ;;
  esac
fi

if [ -n "$key" ] && [ "${#key}" -lt 8 ]; then
  die "the watch app rejects API keys shorter than 8 characters"
fi

port=""
if [ "$reverse" = "1" ]; then
  port="$(printf '%s' "$url" | sed -n 's#^[A-Za-z]*://[^/:]*:\([0-9][0-9]*\).*#\1#p')"
  if [ -z "$port" ]; then
    case "$url" in http://*) port="80" ;; *) port="8080" ;; esac
  fi
fi

link_for() { # $1 = url
  local enc_url enc_key
  enc_url="$(urlencode "$1")"
  if [ -n "$key" ]; then
    enc_key="$(urlencode "$key")"
    printf 'wearsic://setup?url=%s&key=%s' "$enc_url" "$enc_key"
  else
    printf 'wearsic://setup?url=%s' "$enc_url"
  fi
}

if [ "$print_only" = "1" ]; then
  if [ -z "$package" ] && command -v "$ADB" >/dev/null 2>&1; then
    devs="$("$ADB" devices 2>/dev/null | awk 'NR > 1 && $2 == "device" { print $1 }')"
    c="$(printf '%s\n' "$devs" | grep -c .)"
    if [ -n "$device" ] || [ "$c" = "1" ]; then
      serial="${device:-$devs}"
      package="$(detect_package "$serial")"
    fi
  fi
  if [ "$reverse" = "1" ]; then
    if [ -n "$device" ]; then printf '%s -s %q reverse tcp:%s tcp:%s\n' "$ADB" "$device" "$port" "$port"
    else printf '%s reverse tcp:%s tcp:%s\n' "$ADB" "$port" "$port"; fi
  fi
  final_url="$url"
  [ "$reverse" = "1" ] && final_url="http://127.0.0.1:$port"
  link="$(link_for "$final_url")"
  if [ -n "$package" ]; then
    printf "%s%s shell \"am start -a android.intent.action.VIEW -p '%s' -d '%s'\"\n" \
      "$ADB" "${device:+ -s $device}" "$package" "$link"
  else
    printf "%s%s shell \"am start -a android.intent.action.VIEW -d '%s'\"\n" \
      "$ADB" "${device:+ -s $device}" "$link"
  fi
  exit 0
fi

command -v "$ADB" >/dev/null 2>&1 \
  || die "adb not found — on Termux run: pkg install android-tools; on a PC install Android platform-tools"

# Prove the server answers from this machine before it reaches the watch.
if [ "$skip_check" = "0" ]; then
  if [ -z "$port" ]; then
    port="$(printf '%s' "$url" | sed -n 's#^[A-Za-z]*://[^/:]*:\([0-9][0-9]*\).*#\1#p')"
    [ -n "$port" ] || port="8080"
  fi
  say "Checking $url/health …"
  probe_timeout=10
  case "$(printf '%s' "$url" | tr 'A-Z' 'a-z')" in https://*) probe_timeout=15 ;; esac
  if command -v curl >/dev/null 2>&1; then
    curl -fsS -m "$probe_timeout" "$url/health" >/dev/null 2>&1
  else
    wget -q -T "$probe_timeout" -O /dev/null "$url/health" >/dev/null 2>&1
  fi || die "no answer from $url/health — is the server running? (use --skip-check to pair anyway)"
  ok "the server answers at $url"
fi

# Pick the adb device.
devs="$("$ADB" devices 2>/dev/null | awk 'NR > 1 && $2 == "device" { print $1 }')"
if [ -n "$device" ]; then
  printf '%s\n' "$devs" | grep -qx "$device" \
    || die "adb device $device is not connected (check: adb devices)"
  serial="$device"
else
  c="$(printf '%s\n' "$devs" | grep -c .)"
  if [ "$c" = "0" ]; then
    die "no adb device connected. On the watch enable Wireless debugging (or plug in USB), then:
  adb pair <watch-ip>:<pair-port>   # type the code shown on the watch
  adb connect <watch-ip>:<port>
and run this command again."
  elif [ "$c" != "1" ]; then
    die "several adb devices are connected — pick one with --device SERIAL:
$(printf '%s\n' "$devs" | sed 's/^/  /')"
  fi
  serial="$devs"
fi
model="$("$ADB" -s "$serial" shell getprop ro.product.model 2>/dev/null | tr -d '\r' | head -1)"
[ -n "$model" ] && ok "device: $model ($serial)" || ok "device: $serial"

if [ -n "$package" ]; then
  pkg_out="$("$ADB" -s "$serial" shell pm path "$package" 2>/dev/null | tr -d '\r')" || true
  case "$pkg_out" in package:*) : ;; *) die "package $package is not installed on the watch" ;; esac
else
  package="$(detect_package "$serial")"
  [ -n "$package" ] || die "Wearsic is not installed on the watch — install the APK first (adb install -r <Wearsic-watch-….apk>)"
fi
ok "watch app: $package"

final_url="$url"
if [ "$reverse" = "1" ]; then
  "$ADB" -s "$serial" reverse "tcp:$port" "tcp:$port" >/dev/null 2>&1 \
    || die "adb reverse tcp:$port tcp:$port failed"
  final_url="http://127.0.0.1:$port"
  ok "adb reverse tcp:$port → this machine (active while adb stays connected)"
fi

link="$(link_for "$final_url")"
if ! out="$("$ADB" -s "$serial" shell "am start -a android.intent.action.VIEW -p '$package' -d '$link'" 2>&1)"; then
  printf '%s\n' "$out" >&2
  die "the watch refused the pairing intent (is $package the right package?)"
fi
case "$out" in
  *Error:*|*Exception*) printf '%s\n' "$out" >&2; die "the watch refused the pairing intent" ;;
esac

ok "pairing sent to $package"
say "Server: ${final_url}"
if [ -n "$key" ]; then say "API key: delivered"; else say "API key: none (keyless LAN server)"; fi
say ""
say "Open Wearsic on the watch — Settings shows the server filled in and a toast confirms “Paired with server”."
if [ "$reverse" = "1" ]; then
  say "The adb reverse tunnel ends when adb disconnects; run without --reverse for standalone Wi-Fi use."
fi
