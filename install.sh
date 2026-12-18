#!/usr/bin/env bash
# Purple Prompt for Linux. Run as the user who runs T3 Code, from the extracted kit or a clone.
set -euo pipefail
umask 077
cd -- "$(dirname -- "$0")"
case " $* " in
  *" --help "*|*" -h "*) cat <<'HELP'
Purple Prompt • GPT-Live for Android

  ./install.sh                         Guided install or safe update
  ./install.sh --check                 Read-only diagnosis, no pairing or restart
  ./install.sh --pair                  Show a fresh QR code for another phone
  ./install.sh --tailscale             Use private Tailscale Serve (recommended)
  ./install.sh --url https://HOST      Use an existing HTTPS reverse proxy
  ./install.sh --apk PATH              Include your own signed APK in a source install
  ./install.sh --access MODE           full-access (default), auto, approval-required

Use the Linux account running T3 Code and signed in with Codex. The kit includes
the Android APK. --yes accepts the plan for unattended installation. --no-qr
prints just the private link and instructions. Do not share that link.
HELP
  exit 0 ;;
esac
[[ "$(uname -s)" == Linux ]] || { echo "Run this installer on the Linux host running T3 Code." >&2; exit 1; }
if [[ -f RELEASE-SHA256SUMS ]]; then
  sha256sum --quiet -c RELEASE-SHA256SUMS || { echo "This copy is incomplete or modified. Extract a fresh release kit." >&2; exit 1; }
fi
use_node() {
  local bin="$1"
  [[ -n "$bin" && -x "$bin" ]] || return 1
  "$bin" -e 'const [major,minor]=process.versions.node.split(".").map(Number);process.exit(major>22||major===22&&minor>=18?0:1)' 2>/dev/null || return 1
  export PATH="$(dirname "$bin"):$PATH"
  shift
  exec "$bin" deploy/setup.mjs "$@"
}
# The fallback runtime stays private to this installation. Never replace the system Node.
node_path=$(command -v node || true)
node_version=v24.24.0
runtime="$HOME/.local/share/t3talk/runtime/node-$node_version"
if [[ -n "$node_path" ]] && use_node "$node_path" "$@"; then exit 0; fi
if use_node "$runtime/bin/node" "$@"; then exit 0; fi
case " $* " in
  *" --check "*|*" --pair "*) echo "Node.js 22.18+ is missing. Run ./install.sh to set up a private Node runtime." >&2; exit 1 ;;
esac
case "$(uname -m)" in
  x86_64) arch=x64; hash=e18f625c59096773a08eabc889e41a9b44a265478ca3ad36441b66f8216dde17 ;;
  aarch64|arm64) arch=arm64; hash=1d72b6c0f94bed300f455af7a57c373b1b899cf6768c51176b336a200db5de31 ;;
  *) echo "Install Node.js 22.18 or newer for this Linux architecture, then run ./install.sh again." >&2; exit 1 ;;
esac
for cmd in curl sha256sum tar xz; do
  command -v "$cmd" >/dev/null || { echo "Install $cmd or provide Node.js 22.18+, then retry." >&2; exit 1; }
done
echo "Setting up Node.js $node_version in your Purple Prompt directory…"
parent=$(dirname "$runtime")
mkdir -p "$parent"
tmp=$(mktemp -d "$parent/.download.XXXXXXXX")
trap 'rm -rf -- "$tmp"' EXIT
curl --proto '=https' --proto-redir '=https' --max-time 180 --retry 2 -fsSL \
  "https://nodejs.org/dist/$node_version/node-$node_version-linux-$arch.tar.xz" -o "$tmp/node.tar.xz"
printf '%s  %s\n' "$hash" "$tmp/node.tar.xz" | sha256sum --quiet -c -
mkdir "$tmp/node"
tar -xJf "$tmp/node.tar.xz" -C "$tmp/node" --strip-components=1 --no-same-owner
"$tmp/node/bin/node" --version >/dev/null || { echo "Install a compatible Node.js 22.18+ and retry." >&2; exit 1; }
mv -Tn "$tmp/node" "$runtime"
rm -rf -- "$tmp"
trap - EXIT
use_node "$runtime/bin/node" "$@" || { echo "Check the Node.js runtime under $runtime." >&2; exit 1; }
