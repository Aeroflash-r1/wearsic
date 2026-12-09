#!/usr/bin/env bash
# Offline test for `wearsic completions [bash|zsh]`: the printed bash
# script must actually complete commands/subcommands, and the zsh script
# must carry the expected structure (zsh itself is not required to run it).
set -uo pipefail

CLI="${CLI:-$(cd "$(dirname "$0")/.." && pwd)/wearsic}"
[ -f "$CLI" ] || { echo "FAIL cannot find CLI at $CLI"; exit 1; }

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

# The shipped function, verbatim. (Extract by the NEXT function's header,
# not the first bare "}" — the printed completion scripts contain their
# own closing braces at column 0.)
sed -n '/^cmd_completions() {/,/^cmd_shortcuts() {/p' "$CLI" | sed '$d' > "$WORK/fn.sh"
grep -q "cmd_completions" "$WORK/fn.sh" \
  || { echo "FAIL could not extract cmd_completions from the CLI"; exit 1; }
# shellcheck source=/dev/null
source "$WORK/fn.sh"

pass=0 fail=0
check() { # name expected actual
  if [ "$2" = "$3" ]; then pass=$((pass + 1)); else
    fail=$((fail + 1)); echo "FAIL $1: expected [$2] got [$3]"
  fi
}

die() { echo "DIE $*" >&2; exit 1; }
usage() { echo "usage-stub"; }

# --- bash script: printed, sourced, and exercised -------------------------
cmd_completions bash > "$WORK/comp.bash" 2>/dev/null
check "bash script non-empty" "yes" "$([ -s "$WORK/comp.bash" ] && echo yes)"
# shellcheck source=/dev/null
source "$WORK/comp.bash"

COMP_WORDS=(wearsic st); COMP_CWORD=1; _wearsic
check "top-level completes st*" "start stop status" "${COMPREPLY[*]}"

COMP_WORDS=(wearsic server cl); COMP_CWORD=2; _wearsic
check "server subcommands" "cloudflare" "${COMPREPLY[*]}"

COMP_WORDS=(wearsic cloudflare st); COMP_CWORD=2; _wearsic
check "cloudflare subcommands" "start status stop" "${COMPREPLY[*]}"

COMP_WORDS=(wearsic device ""); COMP_CWORD=2; _wearsic
check "device subcommands" "list delete" "${COMPREPLY[*]}"

COMP_WORDS=(wearsic completions ""); COMP_CWORD=2; _wearsic
check "completions shells" "bash zsh" "${COMPREPLY[*]}"

# --- zsh script: structure markers ----------------------------------------
cmd_completions zsh > "$WORK/comp.zsh" 2>/dev/null
check "zsh compdef header" "#compdef wearsic" "$(head -1 "$WORK/comp.zsh")"
check "zsh has _wearsic" "yes" "$(grep -q '^_wearsic()' "$WORK/comp.zsh" && echo yes)"
check "zsh lists server commands" "yes" "$(grep -q 'server_commands=' "$WORK/comp.zsh" && echo yes)"

# --- bad shell is an error, not a silent empty script ----------------------
out="$(cmd_completions bogus 2>&1)"; rc=$?
check "bogus shell rc" "1" "$rc"
case "$out" in *Usage*) pass=$((pass + 1)) ;; *) fail=$((fail + 1)); echo "FAIL bogus usage message: $out" ;; esac

echo "completions-test: $pass passed, $fail failed"
[ "$fail" -eq 0 ]
