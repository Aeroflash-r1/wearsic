#!/usr/bin/env bash
# ─────────────────────────────────────────────────────────────────────────────
# Shared redaction for CI failure artifacts before they are pushed to the
# public `ci-logs` branch.
#
# Gradle output can carry environment values, absolute paths and
# token-adjacent strings, and a permanent public branch must never leak
# them. This scrubs TEXT files of ANY extension in place (binary detection by
# content, not by a hardcoded extension list — which is why `gradle.out`
# and friends are covered).
#
# Usage:
#   scrub_dir <path>      scrub every text file under <path> in place
# ─────────────────────────────────────────────────────────────────────────────
set -u

scrub_file() {
  local f="$1"
  [ -f "$f" ] || return 0
  sed -E \
    -e 's/(ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|x-access-token:[^[:space:]]+|(Bearer|Basic)[[:space:]]+[A-Za-z0-9._~+/-]{20,}|AKIA[0-9A-Z]{16}|AIza[0-9A-Za-z_-]{30,})/REDACTED/g' \
    -e 's/(Authorization:[^,{}\n]*|X-Wearsic-Key:[^,{}\n]*|X-API-Key:[^,{}\n]*)/Authorization: REDACTED/g' \
    "$f" > "$f.scrubbed" && mv "$f.scrubbed" "$f"
}

scrub_dir() {
  local dir="$1"
  find "$dir" -type f | while read -r f; do
    if file "$f" | grep -qiE 'text|empty|json|xml'; then
      scrub_file "$f"
    fi
  done
}

if [ "$#" -ge 1 ]; then
  scrub_dir "$1"
fi
