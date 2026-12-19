#!/usr/bin/env bash
# Downloads a checksum-verified cloudflared for this host into dist/tools/.
#
# The Wearsic CLI already fetches its own pinned copy (`wearsic cloudflare`),
# and in Termux `pkg install cloudflared` is the native choice. This script is
# for machines that want the binary pre-provisioned (offline installs, CI,
# Docker images) or want to pass it via CLOUDFLARED_PATH=...
#
# Usage: scripts/get-cloudflared.sh [output-dir]
set -euo pipefail

VERSION="2026.12.2"
OUT_DIR="${1:-$(cd "$(dirname "$0")/.." && pwd)/dist/tools}"
mkdir -p "$OUT_DIR"

case "$(uname -m)" in
  aarch64|arm64) arch="arm64"; sha="4dcab96c353485a9b7f3919c2762f2875560553469460c821a696b6f16e2d947" ;;
  x86_64|amd64)  arch="amd64"; sha="758796d8fdea3c095a6899865e50a7a80b99d12d63a6e0e881ac14dcb1da51c2" ;;
  armv7l|armv8l|arm) arch="arm"; sha="e175a36a85d351d0eb2078bd1f7b7b1ce65330644ab85ce30849244f4eb60010" ;;
  i386|i686)     arch="386";   sha="ebd67ce26bd6853563b4c1d54ab08f9a48dae125a5de07fd3274c9e1dccc85a2" ;;
  *) echo "No pinned cloudflared for $(uname -m). Install it manually or set CLOUDFLARED_PATH." >&2; exit 1 ;;
esac

out="$OUT_DIR/cloudflared-linux-$arch"
url="https://github.com/cloudflare/cloudflared/releases/download/$VERSION/cloudflared-linux-$arch"

if [ -x "$out" ] && [ "$(sha256sum "$out" 2>/dev/null | cut -d' ' -f1)" = "$sha" ]; then
  echo "Already present and verified: $out"
  exit 0
fi

echo "Downloading cloudflared $VERSION ($arch)…"
tmp="$out.tmp.$$"
trap 'rm -f "$tmp"' EXIT
if command -v curl >/dev/null 2>&1; then
  curl -fL --retry 3 -o "$tmp" "$url"
else
  wget -O "$tmp" "$url"
fi

actual="$(sha256sum "$tmp" | cut -d' ' -f1)"
if [ "$actual" != "$sha" ]; then
  echo "Checksum mismatch for $url" >&2
  echo "  expected $sha" >&2
  echo "  got      $actual" >&2
  exit 1
fi
chmod 0755 "$tmp"
mv -f "$tmp" "$out"
trap - EXIT
"$out" --version
echo "Saved: $out"
