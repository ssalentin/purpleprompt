# Optional voice service

[Back to T3 Talk](../README.md) · [Android signing](#sign-an-apk) · [Title settings](#thread-titles)

This guide is for the ChatGPT subscription route, a server-managed OpenAI API key or an older APK. Direct MCP with Android speech only needs the [phone setup](../README.md#connect-your-phone).

The service starts GPT-Live voice sessions and connects to the MCP server that ships with T3 Code. It also tracks main threads and can finish settling eligible side tasks after a call. The phone sends audio to OpenAI over WebRTC. The service receives the WebRTC offer, transcribed requests and T3 results.

## Choose a voice provider

Use the Linux account that runs T3 Code. You need Node.js 22.18 or newer, the T3 CLI and a private HTTPS address reachable from the phone.

- **ChatGPT via Codex**. Sign in with `codex login`, check `codex login status` and use `TALK_VOICE=chatgpt`. T3 Talk uses the experimental realtime interface of Codex app-server. It never reads or exports your ChatGPT credentials. Availability depends on your account and Codex version. The public [ChatGPT plan integration](https://developers.openai.com/siwc/token-sharing-open-source/) covers eligible Responses API requests. It does not grant arbitrary Live API access.
- **OpenAI API**. Choose `TALK_VOICE=api` and set `OPENAI_API_KEY` on the server for [GPT-Live](https://developers.openai.com/api/docs/guides/voice-webrtc). This uses OpenAI API billing. The key stays on your server. The two providers are never switched automatically.

## Start the service

From the repository root, build the service and create a private environment file.

```sh
(cd server && npm ci --ignore-scripts && npm run build)
mkdir -p "$HOME/.config/t3talk"
test -e "$HOME/.config/t3talk/env" || install -m 600 server/.env.example "$HOME/.config/t3talk/env"
```

Edit `~/.config/t3talk/env`. Set `TALK_URL` to your HTTPS address and `T3_PROJECT` to the desired default project. The [example](../server/.env.example) grants full access. A paired phone can run work with your agents’ permissions. All paired phones share a T3 identity.

```sh
node --env-file="$HOME/.config/t3talk/env" server/dist/src/index.js
```

For a persistent user service on Linux, run [deploy/install-user.sh](../deploy/install-user.sh) after building. The installer uses the same environment file and restarts the user unit. For a foreground process, leave the terminal open.

Route the private HTTPS address to `127.0.0.1:9130` and check `/healthz` from the phone. The [Caddy example](../deploy/Caddyfile.example) assumes private DNS, TLS and network access rules are in place. The service uses the T3 CLI for OAuth with PKCE at `http://127.0.0.1:3773/mcp`. That address belongs to the server. Keep this port on loopback.

## Pair a phone

In a second terminal at the repository root, run the following command.

```sh
node --env-file="$HOME/.config/t3talk/env" server/dist/src/admin.js pair
```

Open the one-time link on the phone or paste it into T3 Talk’s pairing screen. Confirm the displayed address. The link expires in ten minutes. To revoke access, replace `pair` with `devices`, then use `revoke DEVICE_ID`. Reinstall updates over the existing app to preserve pairing.

## Thread titles

The service requests native title generation on new side tasks and free-form work. It passes `generateTitle: true` with a short fallback to `t3_thread_launch`. The project main thread keeps a stable name. It does not need a title generator. T3 handles background title changes independently of the answer.

On T3 Code 0.1.15, **Settings → Threads → Thread title instructions** can guide the language and format. For example, “Write the title in the language of the first request. Use three to eight words. Name the task and subject. Skip greetings and filler.” This preference may also affect other threads. Talk leaves it unchanged.

When available, T3’s MCP event stream wakes the service on completion and questions. On older versions Talk uses `t3_thread_wait` or periodic reads. No T3 patch is required.

## Speed and memory

By default, the service prepares one local Codex helper in ChatGPT mode. The helper is single-use. It opens no GPT-Live audio session until you start a call. To save idle memory, set `TALK_PREWARM=0` and restart the service. On the phone, audio captured during the handshake is held in memory so you can start speaking as soon as the mic opens.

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
        -dname "CN=T3 Talk Android" -storepass:file "$TALK_STORE_PASS_FILE"
fi
(cd android && ./gradlew :app:assembleRelease)
scripts/sign-apk.sh
```

The script checks the APK manifest, WebRTC libraries, alignment and signing certificate. It produces `dist/T3-Talk.apk` and `dist/T3-Talk.apk.sha256`. Omit `-PtalkServer` for a portable APK. Any server address supplied at build time is visible to anyone who downloads it.
