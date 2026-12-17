<p align="center">
  <img src="assets/t3talk-en.png" alt="T3 Talk. Your T3 projects. Now with voice." width="100%">
</p>

# T3 Talk

[Deutsch](README.md) · [Watch the 14-second demo](assets/t3talk-demo-en.mp4) · [Tour](docs/tour.html) · [Setup guide in German](docs/setup.md) · [Tests](docs/testing.md) · [Privacy](SECURITY.md)

Hold the assistant button on your Android phone to talk to your [T3 Code](https://t3.codes/) projects. Ask an agent to check a build. Keep talking, switch apps or follow a route. When the result comes in, you can hear it and ask a follow-up in the same conversation.

> “Check why sign-in fails in the shop.”
>
> “How many threads are running in T3?”
>
> “What did the agent find in the shop?”

T3 Talk combines a native Android app with a small service running next to T3 Code. The service uses [T3 Code's MCP endpoint](https://t3.codes/docs/outside-agents) to work with your projects. Your phone connects directly to GPT-Live over WebRTC for audio. Your repositories, tools and agent settings stay in T3.

<p align="center">
  <img src="assets/screens/talk.webp" width="31%" alt="Listening during a conversation with two jobs">
  &nbsp;&nbsp;<img src="assets/screens/compact.webp" width="31%" alt="Compact call controls over an illustrated navigation screen">
  &nbsp;&nbsp;<img src="assets/screens/jobs.webp" width="31%" alt="One active job and a completed job in the current call">
</p>
<p align="center"><sub>Actual Android views with sample data and an illustrated map. The interface is currently in German. Speech supports multiple languages.</sub></p>

## Pick up where you left off

Choose **Einstellungen → Standardprojekt** to set the default project for new conversations and threads. Enable **Projektnamen erkennen** to route by spoken project name. Switching projects at the top of the call screen only changes the current conversation.

| What you say or do | What happens |
| --- | --- |
| Ask the shop agent to check a build | The first request starts a main thread in the project directory. Your T3 agent can use repository files and its usual project instructions, including `AGENTS.md` where supported. |
| Call again in that project and ask “Where did we leave off?” | T3 Talk reuses this phone's main thread for that project. You can adopt another thread or start fresh in **Projektverlauf**. |
| Say “In parallel, check my calendar for today” | A separate job runs alongside the main thread. Auto-Settle can mark successful one-off lookups as settled. |
| Ask “How many threads are running in T3?” | The service reads T3 metadata directly over MCP without creating a thread. |
| Select **No Project** | Chat with GPT-Live about general topics. It can still delegate specific tasks to T3. |

## While you talk

- **Speak over a reply.** Say “Goodbye” to give the assistant time to finish its farewell. “Hang up” and the red button end the call immediately. Work in T3 continues.
- **Follow your agents.** See which jobs belong to this call, open a job for details, answer a question or stop a run. Open **Alle Projekte** to see work elsewhere.
- **Keep the map visible.** Drag the floating controls, open full screen or return to the smaller view. Talk pauses both the mic and playback when navigation temporarily takes audio focus.

## First call

You need Android 8 or later, T3 Code with outside MCP access enabled, Node.js 22.18 or later, a private HTTPS address reachable by your phone, and a voice provider. Building the APK requires JDK 21, Android SDK Platform 36 and Build Tools 35.0.0 and 36.0.0. The phone works on its own without Android Auto or a car kit.

### 1. Choose voice access

| Access | On the server | Voice settings |
| --- | --- | --- |
| ChatGPT through Codex | Run `codex login` and check `codex login status` as the service user. This path uses Codex's experimental realtime interface. | Preview the voices available to your account. Confirming a change updates your ChatGPT account voice. |
| OpenAI API | Set `TALK_VOICE=api` and `OPENAI_API_KEY` on the server. [GPT-Live](https://developers.openai.com/api/docs/guides/live-conversations) is billed through the API. | Choose the Live model and voice for a session. |

There is no automatic switch to paid API usage. Availability through ChatGPT depends on your Codex version and account. The Android app never needs your OpenAI key or a T3 bearer token.

### 2. Run the service

Start in the repository root, using the same Linux account that runs T3 Code and Codex.

```sh
(cd server && npm ci --ignore-scripts && npm run build)
mkdir -p "$HOME/.config/t3talk"
test -e "$HOME/.config/t3talk/env" || install -m 600 server/.env.example "$HOME/.config/t3talk/env"
```

Edit `~/.config/t3talk/env`. Set `TALK_URL` to your private HTTPS address and `T3_PROJECT` to the name of your preferred T3 project. The [example configuration](server/.env.example) sets `T3_ACCESS=full-access`. A paired phone can run work with your agents' permissions. Use a private network you trust. All paired devices share a single T3 identity.

```sh
node --env-file="$HOME/.config/t3talk/env" server/dist/src/index.js
```

Proxy the private URL to `127.0.0.1:9130` and check `/healthz` from the phone. The [Caddy example](deploy/Caddyfile.example) assumes private DNS, TLS and network access rules are in place. Talk uses the local T3 CLI for OAuth with PKCE at `http://127.0.0.1:3773/mcp`. Keep the MCP port on loopback.

### 3. Install Android

```sh
(cd android && ./gradlew :app:assembleDebug)
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
```

You can also copy the APK to your phone and open it there. Use a [persistent release signing key](docs/setup.md#signierte-apk) for long-term updates.

### 4. Pair once

In a second terminal at the repository root, generate a one-time link.

```sh
node --env-file="$HOME/.config/t3talk/env" server/dist/src/admin.js pair
```

Open the link on your phone, or copy it and choose **Handy koppeln → Kopplungslink einfügen**. Check the displayed server address and confirm. The link expires in ten minutes. The device credential is encrypted using Android Keystore. If you lose your phone, list devices with the same command using `devices` in place of `pair`, then run it with `revoke DEVICE_ID`.

### 5. Start talking

Open the gear icon and choose **Stimme & Gespräch → Sprache → Englisch** for English replies. Tap the microphone, grant microphone access and wait for the short tone. Try “Which projects do I have in T3?” or “How many threads are running in T3 right now?”

| German setting | What it controls |
| --- | --- |
| Digitaler Assistent | Select T3 Talk as your default assistant. Some devices also need a system gesture or side-button setting. |
| Kompaktansicht | Launch over another app. Allow Android's draw-over-other-apps permission for a floating card that follows app changes. |
| Stimme & Gespräch | Select language, voice, greeting, pace, tone, listening cues and interruptions. Delivery preferences guide the model and results can vary. |
| Audio-Boost | Raise received speech by 3 or 6 dB on the phone speaker. Headsets and the earpiece keep their original gain. |
| Standardprojekt | Default project and optional spoken project detection. |
| Modell für neue Threads | Select a T3 model and reasoning effort for new threads. Existing threads retain their own settings. |
| Projektverlauf | Open, replace or reset the main thread for this project. The previous thread stays in T3. |
| Auto-Settle | Settle short lookups, all successful standalone jobs or none. Main threads, errors and unanswered questions stay visible. |

## Connections

```mermaid
flowchart LR
  A[Android · T3 Talk] <-->|WebRTC · audio| L[GPT-Live]
  A <-->|Private HTTPS · requests| G[T3 Talk service]
  G <-->|OAuth · standard MCP| T[T3 Code]
  G -->|Voice setup| C[Codex or OpenAI API]
  T --> R[Projects and agents]
```

The service receives session setup data, requests and agent results. The app does not record calls. Agent work remains in T3 history even after a thread is settled. See [data flow and device revocation](SECURITY.md) for details.

[German guide](README.md) · [Testing](docs/testing.md) · [Social card](assets/t3talk-en.png) · [Demo](assets/t3talk-demo-en.mp4)

T3 Talk is an independent community project. T3 Code and OpenAI provide the services it connects to.
