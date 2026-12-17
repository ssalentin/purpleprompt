#!/usr/bin/env bash
# Install an already-built release under the current T3 user's account. No sudo needed.
set -euo pipefail
umask 077
cd "$(dirname "$0")/.."
base="$HOME/.local/share/t3talk"
config="$HOME/.config/t3talk/env"
test -s server/dist/src/index.js || { echo 'Build the gateway first (cd server && npm ci && npm run build).' >&2; exit 1; }
test -s "$config" || { echo "Configure $config first." >&2; exit 1; }
chmod 600 "$config"
mkdir -p "$base/releases" "$HOME/.config/systemd/user"
release=$(mktemp -d "$base/releases/$(date -u +%Y%m%dT%H%M%SZ).XXXXXX")
mkdir -p "$release/dist/src"
cp server/package.json "$release/"
cp server/dist/src/*.js "$release/dist/src/"
ln -s "$release" "$release/current"
mv -Tf "$release/current" "$base/current"
install -m 0644 deploy/t3talk.service "$HOME/.config/systemd/user/t3talk.service"
systemctl --user daemon-reload
systemctl --user enable t3talk.service
systemctl --user restart t3talk.service
systemctl --user is-active t3talk.service
