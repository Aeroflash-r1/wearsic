#!/usr/bin/env bash
# Offline test for the CI log redaction (scripts/scrub-logs.sh).
#
# Guards the finding that `gradle.out` — the largest, most secret-prone CI
# artifact — was skipped by the old extension-based list. The scrub now
# detects text by content, so a `.out` file containing credentials MUST be
# redacted before it could ever be pushed to the public ci-logs branch.
set -uo pipefail

HERE="$(CDPATH= cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
SCRIPT="$HERE/../.github/scripts/scrub-logs.sh"
[ -f "$SCRIPT" ] || { echo "FAIL cannot find scrub script at $SCRIPT"; exit 2; }

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

PASS=0; FAIL=0
pass() { echo "  ok   $1"; PASS=$((PASS+1)); }
fail() { echo "  FAIL $1"; FAIL=$((FAIL+1)); }
check() { if [ "$2" = "$3" ]; then pass "$1"; else fail "$1"; echo "       expected: [$2]"; echo "       actual:   [$3]"; fi; }

# --- 1. gradle.out (a .out file) with a token is redacted ---
mkdir -p "$WORK/out"
cat > "$WORK/out/gradle.out" <<'EOF'
BUILD SUCCESSFUL
> Task :app:compileDebugKotlin
token=ghp_12345678901234567890123456789012
Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.secret
Bearer abcdefghijklmnopqrstuvwxyz123456
Basic dXNlcjpwYXNzd29yZDEyMzQ1Njc4OTA=
AIzaSyDummyKey000000000000000000000000000
plain line that must survive
EOF

bash "$SCRIPT" "$WORK/out"

REDACTED="$(grep -c 'REDACTED' "$WORK/out/gradle.out")"
# token=, Authorization: Bearer, bare Bearer, Basic, AIza → five rows.
check "gradle.out token rows redacted" 5 "$REDACTED"
check "gradle.out ghp_ gone" 0 "$(grep -c 'ghp_' "$WORK/out/gradle.out")"
check "gradle.out AIza gone" 0 "$(grep -c 'AIzaSy' "$WORK/out/gradle.out")"
check "gradle.out bare Bearer gone" 0 "$(grep -c 'Bearer abc' "$WORK/out/gradle.out")"
check "gradle.out Basic gone" 0 "$(grep -c 'Basic dXNl' "$WORK/out/gradle.out")"
check "gradle.out plain text survives" 1 "$(grep -c 'plain line that must survive' "$WORK/out/gradle.out")"

# --- 2. xml test results are still scrubbed ---
cat > "$WORK/out/test.xml" <<'EOF'
<testsuite name="x"><failure>token=ghp_abcdefghijklmnopqrstuvwxyz01234567</failure></testsuite>
EOF
bash "$SCRIPT" "$WORK/out"
check "xml redacted" 1 "$(grep -c 'REDACTED' "$WORK/out/test.xml")"
check "xml token gone" 0 "$(grep -c 'ghp_' "$WORK/out/test.xml")"

# --- 3. binary files are left untouched (no mangle attempts) ---
printf '\x00\x01\x02\x03\x04\x05ghp_not_text_still_binary' > "$WORK/out/blob.bin"
cp "$WORK/out/blob.bin" "$WORK/blob.orig"
bash "$SCRIPT" "$WORK/out"
cmp -s "$WORK/out/blob.bin" "$WORK/blob.orig" && pass "binary artifact untouched" || fail "binary artifact was modified"

echo
if [ "$FAIL" -eq 0 ]; then echo "ci-scrub-test: PASSED"; exit 0; fi
echo "ci-scrub-test: $FAIL FAILED"; exit 1
