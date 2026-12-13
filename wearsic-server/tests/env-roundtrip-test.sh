#!/usr/bin/env bash
# ─────────────────────────────────────────────────────────────────────────────
# Regression test for silently-dead .env keys after the cookie line.
#
# THE BUG: run-termux.sh used to load .env by sourcing it (`. "$SCRIPT_DIR/.env"`).
# A pasted YouTube cookie written by the CLI is one long unquoted line full of
# spaces, semicolons and brackets, so the shell syntax error aborted the source
# mid-file: every key AFTER the cookie line never reached the engine. That is
# how WEARSIC_SEND_HISTORY=1 (appended last by a fresh setup) booted with
# "history sharing disabled" while the watch kept sending events the server
# silently dropped.
#
# The supervisor now parses .env line-by-line (never sources it), and
# write_env_value() single-quotes values outside a safe unquoted set. This
# test extracts both code paths straight from the shipped files and proves:
#   * a raw legacy cookie line does not poison later keys;
#   * CLI-written values round-trip byte-for-byte through env_value() AND
#     through the supervisor parser (spaces, quotes, $, backticks, ');
#   * plain values stay bare, rewrites keep exactly one line per key;
#   * a caller-supplied PORT still wins over .env for that run.
#
# Usage:  bash wearsic-server/tests/env-roundtrip-test.sh
# ─────────────────────────────────────────────────────────────────────────────
set -uo pipefail

HERE="$(CDPATH= cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
CLI="$HERE/wearsic"
RUN="$HERE/run-termux.sh"
[ -f "$CLI" ] && [ -f "$RUN" ] || { echo "FAIL cannot find CLI/supervisor"; exit 1; }
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

fails=0
pass() { echo "  ok   $1"; }
fail() { echo "  FAIL $1"; fails=$((fails + 1)); }
check() { # name expected actual
  if [ "$2" = "$3" ]; then pass "$1";
  else fail "$1"; echo "       expected: [$2]"; echo "       actual:   [$3]"; fi
}

# Extract the supervisor's .env block verbatim: the caller-override lines,
# the parser loop, and the restore lines that follow it.
awk '/^_caller_port=/{f=1} /^# Resolve the state dir/{f=0} f' "$RUN" > "$WORK/parser.sh"
grep -q 'while IFS=' "$WORK/parser.sh" || { echo "FAIL could not extract supervisor .env parser"; exit 1; }

# Extract the CLI's env_value/write_env_value verbatim.
{
  sed -n '/^env_value() {/,/^}/p' "$CLI"
  sed -n '/^write_env_value() {/,/^}/p' "$CLI"
} > "$WORK/cli-fn.sh"
grep -q '^write_env_value() {' "$WORK/cli-fn.sh" || { echo "FAIL could not extract CLI env writers"; exit 1; }

# run_parser DIR VAR [CALLER_PORT]: load DIR/.env via the supervisor block and
# print VAR's value.
run_parser() {
  SCRIPT_DIR="$1" PARSER_SH="$WORK/parser.sh" PRINT_VAR="$2" CALLER_PORT="${3:-}" \
    bash -c '
      [ -n "$CALLER_PORT" ] && PORT="$CALLER_PORT"
      source "$PARSER_SH"
      v="${!PRINT_VAR:-}"
      printf "%s" "$v"
    '
}

mkdir -p "$WORK/site"

echo "legacy raw cookie line:"
cat > "$WORK/site/.env" <<'EOF'
PORT=5861
WEARSIC_YOUTUBE_COOKIE=[; {"name": "SID", "value": "x"}; ]; //
WEARSIC_SEND_HISTORY=1
EOF
check "key after raw cookie line still loads" "1" "$(run_parser "$WORK/site" WEARSIC_SEND_HISTORY)"
check "key before raw cookie line still loads" "5861" "$(run_parser "$WORK/site" PORT)"
check "raw cookie value preserved byte-for-byte" \
  '[; {"name": "SID", "value": "x"}; ]; //' "$(run_parser "$WORK/site" WEARSIC_YOUTUBE_COOKIE)"
check "caller PORT wins over .env for the run" "9999" "$(run_parser "$WORK/site" PORT 9999)"

echo "CLI write -> env_value + supervisor parser round-trip:"
roundtrip() { # name value
  local name="$1" value="$2" got_cli got_sup
  printf '' > "$WORK/site/.env"
  got_cli="$(T_KEY="$name" T_VAL="$value" ENV_FILE="$WORK/site/.env" CLI_FN="$WORK/cli-fn.sh" bash -c '
    source "$CLI_FN"
    write_env_value "$T_KEY" "$T_VAL"
    env_value "$T_KEY"
  ')"
  got_sup="$(run_parser "$WORK/site" "$name")"
  check "$name via env_value()" "$value" "$got_cli"
  check "$name via supervisor parser" "$value" "$got_sup"
}
roundtrip TEST_PLAIN "5861"
roundtrip TEST_COOKIE 'SID=abc; SAPISID=def; HSID=ghi'
roundtrip TEST_JSON '[{"name": "SID", "value": "x"}]'
roundtrip TEST_TRICKY "it's \$HOME \`tick\` \\ slash"
roundtrip TEST_EMPTY ""

echo "rewrite behaviour:"
printf '' > "$WORK/site/.env"
T_KEY=PORT T_VAL=1111 ENV_FILE="$WORK/site/.env" CLI_FN="$WORK/cli-fn.sh" bash -c '
  source "$CLI_FN"; write_env_value "$T_KEY" "$T_VAL"'
T_KEY=PORT T_VAL=2222 ENV_FILE="$WORK/site/.env" CLI_FN="$WORK/cli-fn.sh" bash -c '
  source "$CLI_FN"; write_env_value "$T_KEY" "$T_VAL"'
check "rewritten key keeps one line" "1" "$(grep -c '^PORT=' "$WORK/site/.env")"
check "rewritten key takes the latest value" "2222" "$(run_parser "$WORK/site" PORT)"
check "plain value stays bare in the file" "PORT=2222" "$(grep '^PORT=' "$WORK/site/.env")"

echo
if [ "$fails" -eq 0 ]; then echo "env-roundtrip-test: PASSED"; exit 0; fi
echo "env-roundtrip-test: $fails FAILED"; exit 1
