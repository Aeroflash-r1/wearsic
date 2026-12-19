#!/usr/bin/env bash
# ─────────────────────────────────────────────────────────────────────────────
# Drift guard for the Ed25519 release-signing PUBLIC keys.
#
# The same two keys (primary + emergency) are embedded in THREE places that
# must never disagree:
#   * EngineUpdater.kt   PUBLIC_KEY_BASE64 / EMERGENCY_PUBLIC_KEY_BASE64
#                        (the server auto-updater's trust root)
#   * install.sh         PRIMARY_KEY default + emergency heredoc
#                        (first-install bootstrap verification)
#   * wearsic CLI        the update command's embedded key list
#                        (manual `wearsic update` verification)
#
# Rotating ONE copy without the others silently breaks updates for the
# installs that verify with the stale copy (or worse, leaves a revoked
# primary trusted somewhere). There is deliberately no single-sourced
# runtime file — the installer must verify before anything is downloaded —
# so this test is the single-source enforcement: the Kotlin constants are
# the source of truth, and both shell copies must match them exactly,
# once each.
#
# Usage:  bash wearsic-server/tests/signing-keys-test.sh
# ─────────────────────────────────────────────────────────────────────────────
set -uo pipefail

HERE="$(CDPATH= cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
ROOT="$(CDPATH= cd -- "$HERE/.." && pwd)"
UPDATER="$HERE/src/main/kotlin/com/wearsic/server/EngineUpdater.kt"
INSTALL="$ROOT/install.sh"
CLI="$HERE/wearsic"
for f in "$UPDATER" "$INSTALL" "$CLI"; do
  [ -f "$f" ] || { echo "FAIL cannot find $f"; exit 1; }
done

fails=0
pass() { echo "  ok   $1"; }
fail() { echo "  FAIL $1"; fails=$((fails + 1)); }

primary="$(grep -oP 'PUBLIC_KEY_BASE64: String = "\K[^"]+' "$UPDATER" | head -1)"
emergency="$(grep -oP 'EMERGENCY_PUBLIC_KEY_BASE64: String = "\K[^"]+' "$UPDATER" | head -1)"
[ -n "$primary" ] && [ -n "$emergency" ] || { echo "FAIL could not parse keys from EngineUpdater.kt"; exit 1; }
echo "signing keys (from EngineUpdater.kt):"
echo "  primary:   ${primary:0:12}…"
echo "  emergency: ${emergency:0:12}…"

count_in() { grep -oF "$2" "$1" | wc -l | tr -d ' '; }

for spec in "install.sh:$INSTALL" "wearsic CLI:$CLI"; do
  name="${spec%%:*}"; file="${spec#*:}"
  for pair in "primary:$primary" "emergency:$emergency"; do
    kind="${pair%%:*}"; key="${pair#*:}"
    n="$(count_in "$file" "$key")"
    if [ "$n" = "1" ]; then
      pass "$kind key appears exactly once in $name"
    else
      fail "$kind key appears $n time(s) in $name (expected exactly 1 — drift!)"
    fi
  done
done

# And the Kotlin side itself: each key exactly once (a duplicated const
# would mean two trust roots fighting).
for pair in "primary:$primary" "emergency:$emergency"; do
  kind="${pair%%:*}"; key="${pair#*:}"
  n="$(count_in "$UPDATER" "$key")"
  if [ "$n" = "1" ]; then
    pass "$kind key appears exactly once in EngineUpdater.kt"
  else
    fail "$kind key appears $n time(s) in EngineUpdater.kt (expected exactly 1)"
  fi
done

if [ "$fails" -gt 0 ]; then
  echo ""
  echo "signing-keys-test: $fails FAILED — rotate keys in ALL THREE places (see header)"
  exit 1
fi
echo ""
echo "signing-keys-test: PASSED"
