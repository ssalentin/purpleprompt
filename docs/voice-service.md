# Set up GPT-Live on your T3 Code computer

Purple Prompt is an unofficial Android voice client built specifically for T3 Code. It is not affiliated with, endorsed by or maintained by T3 Tools, Inc. or OpenAI.

[Back to Purple Prompt](../README.md) · [Quick checks](#quick-checks) · [Android fallback](#android-voice-fallback) · [Signing](#sign-an-apk)

## Guided installation

Use the Linux user that runs T3 Code. The [Linux kit](https://github.com/ssalentin/purpleprompt/releases/latest/download/Purple-Prompt-linux.tar.gz) contains the installer, compiled voice service and signed Android app. The computer needs systemd user services, T3 Code with a project and the standard MCP endpoint enabled, and Codex CLI signed in with ChatGPT. Tested with T3 Code 0.1.15 and Codex CLI 0.177.1.

**We recommend [Tailscale](https://tailscale.com/download)** on your phone and computer. Sign both into the same tailnet and allow the phone to reach the computer on TCP 8443. The installer offers private [Tailscale Serve](https://tailscale.com/kb/1312/serve). It checks for existing routes and leaves occupied ports alone.

```sh
tar -xzf Purple-Prompt-linux.tar.gz
cd Purple-Prompt
./install.sh
```

Run as your regular T3 user. The installer checks the package files and the local environment, offers Codex device login if needed and shows the proposed HTTPS address and T3 access mode. Review the plan before confirming. It installs a user service, verifies T3 authorization and project access, starts the service and checks that HTTPS reaches the same process and serves the expected APK size.

If needed, the installer downloads a pinned Node.js runtime into `~/.local/share/t3talk/runtime` and verifies its SHA-256 digest. The automatic runtime setup supports Linux x86-64 and arm64 with a compatible glibc and needs `curl`, `tar`, `xz` and `sha256sum`. An existing Node.js 22.18+ also works. The kit needs no system-wide npm installation.

Scan the terminal QR code with Android’s camera, install the app, return to that page and tap **Open Purple Prompt**. Check the displayed host and approve pairing. If your browser stays on the page, tap **Copy pairing link** and in the app choose **Set up Purple Prompt → Paste pairing link**. The private link expires after ten minutes and can be used once. Keep it out of screenshots and shared terminal logs.

## Quick checks

```sh
./install.sh --check
```

Run this before setup to check local prerequisites or after installation to check the running service, HTTPS and APK download. The check makes no configuration changes, creates no pairing and starts no billable voice session. It cannot verify ChatGPT quota, microphone permissions or network access from a particular phone. For a final test, start a call and ask “How many threads are running in T3?”

| Symptom | Next step |
| --- | --- |
| Missing systemd user session | Sign in as the T3 user and run `systemctl --user status`. For operation after logout, check `loginctl show-user "$USER" -p Linger`. If needed, use `loginctl enable-linger "$USER"` with the permissions required by your host. |
| Built-in T3 MCP unavailable | Start T3 Code and enable MCP in **Settings → Sharing & access**. On the host, verify the resource at `http://127.0.0.1:3773/.well-known/oauth-protected-resource/mcp`. |
| T3 sign-in unavailable | Run `t3 auth pairing list --json >/dev/null` as the service user. If it reports a policy path permission error, ask the host administrator to check directory traversal and the policy file permissions. Keep signing keys private. |
| Codex sign-in unavailable | Check `codex login status`. Run `codex login --device-auth` for browserless login. Confirm the account can use the experimental Live interface. |
| Tailscale cannot start Serve | Check `tailscale serve status`. Your tailnet may require HTTPS or operator approval. If 8443 is occupied, use an existing private proxy with `--url`. |
| HTTPS points to the wrong service | Check DNS, TLS and prefix stripping. Open the private address with `/healthz` appended on the phone and check for `{"ok":true}`. |
| QR expired, missing or cut off | Run `./install.sh --pair` in a wider terminal, or `./install.sh --pair --no-qr` and open the complete private link on Android. |
| Voice fails after pairing | Check `systemctl --user status t3talk.service` and the provider sign-in. Try **Settings → Voice mode → Android voice** while the service remains reachable. |

## Access and network

The installer defaults to `full-access`. A paired phone can run tasks with that T3 access level. **All paired phones share a T3 identity.** To choose a different mode on first installation, pass `--access auto` or `--access approval-required`. T3’s own permission rules still apply. Use `./install.sh --help` for the full option list.

The service listens on `127.0.0.1:9130` and connects to T3’s standard MCP on `http://127.0.0.1:3773/mcp`. It uses the local T3 CLI to obtain a short-lived pairing grant, completes OAuth with PKCE and caches the resulting MCP session privately. You don’t need to copy a T3 token to the phone, install an MCP plugin or publish port 3773. A custom remote MCP address requires HTTPS and an explicit `T3_MCP_TOKEN` on the service.

If you already operate a private HTTPS reverse proxy, route the service first and run `./install.sh --url https://talk.example.net`. See the [Caddy example](../deploy/Caddyfile.example). An address such as `https://home.example.net/talk` works if the proxy strips `/talk` when forwarding to `127.0.0.1:9130`. Pass the service’s base URL without `/mcp`. Keep the route private and strip any client-provided `X-Talk-Handset` header. The installer never enables public Tailscale Funnel.

## Choose a voice provider

- **ChatGPT via Codex** is the default (`TALK_VOICE=chatgpt`). Purple Prompt asks Codex to create a WebRTC session through its [experimental realtime interface](https://github.com/openai/codex/blob/rust-v0.177.1/codex-rs/app-server-protocol/src/protocol/v2/realtime.rs). Codex manages sign-in. Eligibility and model availability depend on the account and CLI version. Voice changes made through the account confirmation screen affect the ChatGPT account.
- **OpenAI API** is an explicit alternative. Set `TALK_VOICE=api` and `OPENAI_API_KEY` in the private settings file. This uses [GPT-Live API billing](https://developers.openai.com/api/docs/models/gpt-live-1.2). The key stays on the server. Purple Prompt never silently switches providers.

Both paths request `gpt-live-1.2` by default. In **Stimme & Gespräch → Live-Modell** you can select the previous audio model if your provider cannot start a 1.2 call. Codex V3 accepts a model request but does not report the resolved model in its start event. Availability can vary by account.

Open **Settings → Diagnostics** during a call to check which model and reply timing the provider actually reported. The 1.2 API request sets `store=false`. The app uses client delegation and leaves Responses audio and image forwarding disabled. [Feature and voice reference in German](live-1.2.md)

**Antwortbeginn** controls how long to wait during a pause. **Tempo** controls speaking speed. The [Live API](https://developers.openai.com/api/docs/guides/live-conversations) accepts `speech_eagerness` at session startup. With Codex, Purple Prompt expresses this preference in the voice prompt. **Still zuhören** also disables Codex acknowledgement fillers or delays and suppresses API acknowledgements. Changes apply on the next call.

The [API voice list](https://developers.openai.com/api/reference/resources/live/methods/create) includes the ten [new voices](https://developers.openai.com/api/docs/changelog) for Mandarin, Spanish (Spain), Turkish, Korean, Indian English and Egyptian Arabic. ChatGPT voices and samples come from the signed-in account. Selecting one requires confirmation and changes that account across devices.

In both modes, the app exchanges audio with OpenAI over [WebRTC](https://developers.openai.com/api/docs/guides/voice-webrtc). The service handles session setup, transcribed requests, questions, results and background thread tracking.

## Share the camera

Update the service before installing the matching APK. With GPT-Live 1.2, the phone offers an optional [send-only H.264 track](https://developers.openai.com/api/docs/guides/voice-webrtc?api=live#share-video). It opens no camera during negotiation. Calls on older models and Android voice remain audio-only.

1. In a full-screen call, tap the video button beside mute. Choose **Voice and touch** or **Touch only** and grant Android camera access. You can revise that choice in the voice settings.
2. Say **Camera on**, **Rear camera on**, **Switch camera**, **Camera off** or use the controls. The app listens for whole commands in English and German. The preview mirrors only the front camera on the phone. Headphones help prevent other speech from triggering commands.
3. Video goes directly to OpenAI. The API charges its video rate while sharing. The Live indicator confirms outgoing data. The model samples frames and may miss details or movements. In ChatGPT mode, live image understanding via Codex is experimental. Use **Check image** on request to send one JPEG through the paired service to a separate, temporary Codex request using your ChatGPT allowance. Purple Prompt does not save that frame or add it to T3. The server limits checks to six per minute per device.
4. **Watch for changes** starts a one-minute observation, visible with a countdown. **Stop watching** leaves the camera on. With ChatGPT the app sends one initial frame, then checks locally for changes at least twelve seconds after each response. This separate Codex check uses up to five frames in total. The API uses the existing Live track. Rapid events can be missed. Switching lenses or stopping video cancels observation.
5. While sharing, address spoken project requests explicitly to **T3**. The app excludes conversation excerpts from project submissions for the rest of that call. Muting, navigation interruptions, leaving the full screen, losing the connection or hanging up stops capture. No automatic restart. Previously supplied frames may remain in the Live conversation. End the call for a fresh context.

## Android voice fallback

**With an existing pairing**, select **Settings → Voice mode → Android voice** between calls. Your phone handles speech while requests still use your paired service and its existing T3 project history. Choose **GPT-Live** to switch back. Android voice takes turns listening and speaking. Language packs and online processing depend on the installed speech provider.

**Without a service**, install the [APK](https://github.com/ssalentin/purpleprompt/releases/latest/download/Purple-Prompt.apk). Copy a reachable HTTPS **MCP URL** from T3 Code’s **Settings → Sharing & access**. Use **Set up Purple Prompt → Paste MCP URL → Continue in browser**. Review the T3 host and grant. This uses the [standard T3 outside-agent interface](https://t3.codes/docs/outside-agents) directly and stores separate thread associations on the device. It replaces the existing app connection. Use the voice mode selector above to preserve a service pairing. Direct mode requires the phone to be running to watch for results and settle work.

## Updates and device access

Purple Prompt replaces T3 Talk. The Android package ID, pairing scheme, systemd unit and storage directories keep their existing identifiers for in-place upgrades. Version 0.8.0 does not follow GitHub redirects when checking for updates. Download the first renamed APK manually. Old private links to `/t3talk.apk` continue to work alongside `/purpleprompt.apk`.

Run `./install.sh` from a freshly extracted kit. The installer keeps your settings, pairings and project history. The user service restarts, so finish the current call first. A failed startup or HTTPS check triggers a rollback to the previous service release. Open the new signed APK over the installed app on Android.

Use `./install.sh --pair` to add another phone. To list or revoke devices, run the following from the kit. Replace `DEVICE_ID` with the ID from the first command. If the installer supplied Node, use the `bin/node` in `~/.local/share/t3talk/runtime/node-*/` instead of `node`.

```sh
node --env-file="$HOME/.config/t3talk/env" server/dist/src/admin.js devices
node --env-file="$HOME/.config/t3talk/env" server/dist/src/admin.js revoke DEVICE_ID
```

Service settings live in `~/.config/t3talk/env` with mode 600. See the [example](../server/.env.example) for project, model, authentication and path options. After manual edits, run `systemctl --user restart t3talk.service` and `./install.sh --check`. The automatic installer preserves these settings during updates.

## From a source checkout

Run `./install.sh` in the repository root. This compiles the service with npm in a temporary directory. Add `--apk /path/to/Purple-Prompt.apk` on the initial install to offer a local APK download. Otherwise install the Android app separately. For a new API-only installation, create `~/.config/t3talk/env` from the example with mode 600 first. Configure your private HTTPS proxy, API provider and key. Use `./install.sh` without extra options to validate the existing configuration and install the service.

## Thread titles

The call card describes one voice request. ChatGPT calls prefer the final user transcript for the matching turn. If that event is missing, or on the API path, the app collects user transcript fragments. Android voice uses the first nonblank recognition candidate. Check the user message in the task history to see what T3 received. An agent may infer the intended subject from context even when a name was transcribed incorrectly.

The service, or the phone in direct mode, removes hesitations and shortens long sentences at a word boundary. A restarted status question can start with a short heading such as “Check package”. If a completed progress message for that run restates the question with a matching subject and action, the app can refine it once to “Has the package arrived?”. Tool output, guesses in the answer and other runs cannot supply a heading. This uses existing progress updates, leaves the message to T3 intact and needs no extra model call.

For every new thread, Purple Prompt sends a separate fallback title to `t3_thread_launch` with `generateTitle: true`. T3 can replace it in the background. Follow-up requests preserve the existing thread name.

On T3 Code 0.1.15, **Settings → Threads → Thread title instructions** can guide the language and format. For example, “Write the title in the language of the first request. Use three to eight words. Name the task and subject. Skip greetings and filler.” This preference may also affect other threads. Purple Prompt leaves it unchanged.

When available, T3’s MCP event stream wakes the service on completion and questions. On older versions Purple Prompt uses `t3_thread_wait` or periodic reads. No T3 patch is required.

## Speed and memory

In ChatGPT mode the service prepares one single-use Codex helper. With APK 0.9.3 and service 0.9.2 or newer, the phone can prepare its GPT-Live 1.2 WebRTC offer locally. Codex receives the offer only when you start the call.

With **OpenAI API** access, update the service to 0.9.3 first and then the phone. For [Instant Connect](https://developers.openai.com/api/docs/guides/voice-webrtc#use-instant-connect), a paired phone with microphone permission can post an offer to `/v1/connection` while the app is open. The service sends the offer, voice and session settings (including custom instructions) to `/v1/live/connections`. It returns only the SDP answer and a bounded lifetime. The phone keeps this answer in memory for up to 90 seconds and applies it to the original connection only on Start. No microphone or camera is opened by preparation.

The app discards unused preparations in the background. An early tap, failed preparation, expired ticket or changed network or settings uses normal signalling. Once activation begins the app does not open a second session. Set `TALK_PREWARM=0` and restart the service to disable server preparation in either mode. This leaves local ChatGPT preparation available. Open **Settings → Diagnostics** in a call to see the startup method and elapsed time. The opening audio buffer still lets you speak as soon as the microphone opens.

## Sign an APK

Keep the same signing certificate for all updates. Make a private signing directory and back up the key and password separately. Run these commands from the repository root with `ANDROID_HOME` and JDK 21 configured.

```sh
umask 077
mkdir -p "$HOME/.config/t3talk/signing"
export TALK_KEYSTORE="$HOME/.config/t3talk/signing/android.p12"
export TALK_STORE_PASS_FILE="$HOME/.config/t3talk/signing/key.pass"
if [ ! -e "$TALK_KEYSTORE" ] && [ ! -e "$TALK_STORE_PASS_FILE" ]; then
    openssl rand -hex 32 > "$TALK_STORE_PASS_FILE"
    keytool -genkeypair -keystore "$TALK_KEYSTORE" -storetype PKCS12 \
        -alias t3talk -keyalg RSA -keysize 3072 -validity 10000 \
        -dname "CN=Purple Prompt Android" -storepass:file "$TALK_STORE_PASS_FILE"
fi
(cd android && ./gradlew :app:assembleRelease)
scripts/sign-apk.sh
```

The script checks the APK manifest, WebRTC libraries, alignment and signing certificate. It produces `dist/Purple-Prompt.apk` and `dist/Purple-Prompt.apk.sha256`. Omit `-PtalkServer` for a portable APK. Any server address supplied at build time is visible to anyone who downloads it.


## Package a portable release

After signing the portable APK above, run these commands from the repository root. The packager verifies the signing identity, compares the payload against the unsigned release with a blank server address and checks the bundled third-party notices. It rebuilds the service with locked dependencies in a clean directory.

```sh
python3 scripts/package-linux.py --apk dist/Purple-Prompt.apk
(cd dist/public && sha256sum --check SHA256SUMS && tar -xzf Purple-Prompt-linux.tar.gz)
node scripts/verify-kit.mjs dist/public/Purple-Prompt
```

The offline smoke test uses a temporary home and a loopback service. It exercises setup, QR generation, APK delivery, one-use pairing, update, retained access and revocation without changing the host’s services or calling a model.
