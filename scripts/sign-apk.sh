#!/usr/bin/env bash
# Sign a local release with your own persistent Android identity. Never put passwords on the CLI.
set -euo pipefail
umask 077
cd "$(dirname "$0")/.."
: "$ANDROID_HOME" "$TALK_KEYSTORE" "$TALK_STORE_PASS_FILE"
tools="$ANDROID_HOME/build-tools/36.0.0"
apk=android/app/build/outputs/apk/release/app-release-unsigned.apk
dest="dist/Purple-Prompt.apk"
mkdir -p dist
working=$(mktemp -d "dist/sign.XXXXXXXX")
trap 'rm -rf -- "$working"' EXIT
"${ZIPALIGN:-$tools/zipalign}" -c -P 16 4 "$apk"
key_args=()
if [[ -n "${TALK_KEY_PASS_FILE:-}" && "$TALK_KEY_PASS_FILE" != "$TALK_STORE_PASS_FILE" ]]; then
    key_args=(--key-pass "file:$TALK_KEY_PASS_FILE")
fi
"$tools/apksigner" sign --ks "$TALK_KEYSTORE" --ks-key-alias "${TALK_KEY_ALIAS:-t3talk}" \
  --ks-pass "file:$TALK_STORE_PASS_FILE" "${key_args[@]}" \
  --out "$working/Purple-Prompt.apk" "$apk"
"$tools/apksigner" verify --verbose --print-certs "$working/Purple-Prompt.apk"
python3 scripts/verify-apk.py --release "$working/Purple-Prompt.apk"
mv "$working/Purple-Prompt.apk" "$dest"
(cd dist && sha256sum Purple-Prompt.apk > Purple-Prompt.apk.sha256 && cat Purple-Prompt.apk.sha256)
