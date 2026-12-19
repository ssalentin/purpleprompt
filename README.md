# Purple Prompt

**Built specifically for [T3 Code](https://t3.codes/).** Call your T3 Code agents from Android. Choose a project, start a task by voice, show live camera video and pick up the same thread on your next call.

**Unofficial community project.** Purple Prompt is not affiliated with, endorsed by or maintained by T3 Tools, Inc. or OpenAI.

<p align="center">
  <img src="assets/purpleprompt.png" alt="Purple Prompt. Call your coding agents. Built specifically for T3 Code. Unofficial Android app." width="100%">
</p>

Hold your assistant button and ask an agent to check a build. Keep your map on screen, interrupt with another question and hear the result when it’s ready. Your agent keeps working after you hang up.

[**Download Android APK**](https://github.com/ssalentin/purpleprompt/releases/latest/download/Purple-Prompt.apk) · [Release notes and checksums](https://github.com/ssalentin/purpleprompt/releases/latest) · [Optional Linux voice service (Codex)](docs/voice-service.md)

<p align="center">
  <img src="assets/screens/talk-en.webp" width="31%" alt="Listening while Gemini Neon checks an Android build">
  &nbsp;&nbsp;<img src="assets/screens/compact-en.webp" width="31%" alt="Compact voice controls with a live test update over a navigation map">
  &nbsp;&nbsp;<img src="assets/screens/jobs-en.webp" width="31%" alt="Running and completed tasks from the current call">
</p>
<p align="center"><sub>Android views with sample tasks and an illustrated map.</sub></p>

## What you need

For the simplest setup — **no extra Purple Prompt server, no Node.js and no Codex login required** — you only need:

| Requirement | Why |
| --- | --- |
| **Android 8.0 or later** | Runs Purple Prompt (microphone, optional camera, direct WebRTC to OpenAI). |
| **T3 Code with built-in MCP enabled** | Gives your phone access to projects, agents and threads over standard OAuth 2.1 + PKCE. |
| **A private HTTPS address for T3 `/mcp`** | Your phone must reach T3 over HTTPS (not `localhost`). Use [Tailscale](https://tailscale.com/download) + private reverse proxy, or [T3 Connect](https://t3.codes/docs/outside-agents). |
| **An OpenAI project API key** *(optional)* | Enables **GPT-Live 1.2** with natural interruption, **native live camera video**, **Instant Connect** and **48 session voices**. Without a key, Purple Prompt still works with free **Android voice**. |

## Connect your phone in 3 steps

1. **Install the Android app.** Download and open the signed [`Purple-Prompt.apk`](https://github.com/ssalentin/purpleprompt/releases/latest/download/Purple-Prompt.apk) on your phone.
2. **Connect directly to T3 Code.**
   - In T3 Code, open **Settings → Sharing & access** and enable the built-in MCP server.
   - Make its `/mcp` endpoint reachable from your phone over private HTTPS (for example via Tailscale Serve / a private reverse proxy or T3 Connect — keep it off the public internet).
   - In Purple Prompt, tap **Set up Purple Prompt**, enter or paste your T3 MCP URL into the input field, tap **Connect to T3**, verify the host name and approve the access level in your browser.
3. **Add your OpenAI API key *(optional, BYOK)*.**
   - After browser approval, Purple Prompt returns directly to step 2. Create a **project API key** (`sk-proj-…`, ideally with a monthly spending limit) in your [OpenAI Platform](https://platform.openai.com/api-keys) account. Never use an organization Admin key (`sk-admin-…`).
   - Tap **2. Add OpenAI API key**, paste the key and tap **Check & save**. The app encrypts it in Android Keystore, checks `GET /v1/models/gpt-live-1.2` for free and immediately switches to **GPT-Live 1.2** with native live video — or tap **Continue without key (Android voice)** for audio-only turn-taking.

Select a project, tap the microphone and try **“Which projects do I have in T3?”**

> **Switching from the Linux voice service?** You can test direct mode side by side before turning off your service. Direct OAuth sign-in keeps its own main-thread mapping on the phone, while your existing threads remain intact in T3 Code.

## How it works

The phone talks directly to **T3 Code’s standard MCP endpoint** and directly to **OpenAI GPT-Live 1.2** over WebRTC. There is no middleware daemon sitting in the middle.

```mermaid
flowchart LR
    A["Purple Prompt on Android<br/>Keystore: T3 OAuth + OpenAI Key"] <-->|"Private HTTPS · OAuth 2.1 + PKCE"| C["T3 Code (/mcp)<br/>projects, agents and threads"]
    A <-->|"WebRTC audio + native H.264 video<br/>(Instant Connect + WARP dcid=4)"| E["OpenAI GPT-Live 1.2 API<br/>48 voices · store=false"]
```

- **Instant Connect (on by default in API mode):** While the app is open and idle, it can prepare a WebRTC ticket via `POST /v1/live/connections` with the microphone and camera completely off. Tapping Start reuses that saved answer without waiting for another HTTP handshake. On backgrounding or settings changes, unused tickets are discarded cleanly.
- **Native live video:** With GPT-Live 1.2 over the OpenAI API, the camera H.264 track goes straight into the voice model — no still-image upload loop and no multi-second delay.

## Costs, privacy & built-in controls

GPT-Live API calls are billed directly by OpenAI to your API project, **per second** (separate from your T3 agent/model costs and separate from any ChatGPT subscription):

| Item | Rate / Cost |
| --- | --- |
| **Active audio** | **$0.05 / min** (15 s initialization minimum, credited toward running call time) |
| **Camera sharing surcharge** | **+$0.02 / min** (only while the camera is actively sending; **$0.07 / min** total with audio) |
| **Optional idle standby** | **$0.02 / min** (opt-in in **Costs & controls**, if supported by the session) |
| **Instant Connect ticket prep & refresh** | **$0.00** (no voice duration charge until a call actually connects) |
| **Concise task titles (`gpt-5.4-mini`)** | **~$0.0001 / task** (1 tiny background call per delegated T3 task, `store=false`, credentials skipped, private tokens redacted) |
| **Android voice fallback** | **$0.00 OpenAI API cost** (uses the phone’s speech recognition and TTS) |

**What Purple Prompt does to protect your budget:**
- **Live & per-key cost strip:** Right on the Home screen and in **Settings → Costs & controls**, see today’s, 7-day and monthly totals plus active/video minutes for the current key (or all keys).
- **Hard & soft limits:** Set daily and monthly USD limits (presets or off). Choose what happens when a limit is hit: **Warn**, **Confirm before call**, or **Block GPT-Live (Android voice stays available)**.
- **Auto-hangup on silence:** Automatically ends forgotten calls after 5, 10 or 15 minutes with no speech, no active T3 tasks and camera off.
- **Camera reminder:** Optional gentle reminder after 3, 5 or 10 minutes of active camera sharing so the `+$0.02/min` video rate doesn’t slip by unnoticed.
- **Transparent billing source:** OpenAI restricts `/v1/organization/costs` to organization-wide Admin keys (project keys receive HTTP 403), so Purple Prompt never asks for an Admin key. Instead, it tracks active and paused seconds directly from GPT-Live’s `session.usage.updated` and `session.closed` events plus local camera uptime, and provides a 1-tap button to open `platform.openai.com/usage`.

## Alternatives

### Android voice (no OpenAI key needed)

Skip step 3 above — or switch anytime under **Settings → Voice mode → Android voice** between calls. Your phone’s speech recognition and text-to-speech take turns listening and speaking while talking directly to T3 Code over OAuth. No OpenAI key or billing is required. Depending on your Android speech provider and language packs, speech may be processed online.

### Optional Linux voice service (ChatGPT via Codex)

If you prefer using an existing ChatGPT subscription through Codex CLI instead of an OpenAI API key, the optional Linux voice service (`server/` and the release Linux kit) remains available. See [Installation and troubleshooting](docs/voice-service.md) and the [German setup guide](docs/setup.md). Note that native live camera recognition via Codex is currently unverified (#18); Codex mode uses an automatic single-frame workaround instead.

## Check your setup

Open **Settings → Diagnostics** to check microphone permission, OpenAI API key status, Instant Connect readiness and Android speech services. Tap **Check connection** for a fresh T3 project lookup and — in direct API mode — a free read-only check of your OpenAI API key against `gpt-live-1.2`. This starts no call, records no audio and costs nothing.

In **Settings → Updates**, tap **Check for updates** to compare your installed app with the latest stable GitHub release.

[Watch a sample call](assets/purpleprompt-demo-en.mp4) · [Deutsche Demo](assets/purpleprompt-demo.mp4) · [See the voice animation open around a simulated camera view](assets/purpleprompt-camera.mp4)

## Pick up any thread

<p align="center">
  <img src="assets/screens/connect-en.webp" width="32%" alt="Set up Purple Prompt">
  &nbsp;&nbsp;&nbsp;<img src="assets/screens/open-threads-en.webp" width="32%" alt="Open threads across all projects, with a microphone next to each conversation">
</p>

- **Project & thread** shows the destination above the voice ring. Tap it to choose a project or a thread for the current call. Settings controls the default for future calls.
- **Project lists** refresh when you open them, every 30 seconds while visible and when you return to the app. You can keep talking if a refresh fails.
- **Voice switching** supports German commands such as “Wechsle zu Webshop”. Wait for the confirmation and the violet highlight before giving your next task. A new project gets its main thread with the first request. Say “Abbrechen” to cancel a pending switch.
- **Open threads** starts with the current project. Select **All projects** to see open conversations elsewhere. Tap a title to select it or its microphone to start talking immediately. The project’s main thread stays in place.
- **Project memory** keeps one main thread per phone and project. T3 runs the agent in the project directory with its usual repository access and instructions, including `AGENTS.md` where supported. Choose a default project in Settings or start fresh without deleting your old thread.
- **Side tasks** run independently. Select **Open threads → Side task** to send just the next request to a separate thread in the displayed project. Say “In parallel, look up my next train.” T3 generates thread titles. Auto-Settle puts completed one-off lookups away while keeping their history. (In direct mode, Auto-Settle runs while the app is open or on the next launch within 24 hours.)
- **Quick status checks** such as “How many threads are running in T3?” go straight to MCP without creating a thread. The live task panel counts the work in this conversation.
- **No Project** lets you talk about general topics without a persistent project thread. In GPT-Live, ordinary conversation stays in the voice session until a task needs T3.

## Use it hands-free

Choose Purple Prompt as your **default digital assistant** in Android settings. Some phones also need a separate gesture or power-button assignment. You can always start from the microphone button. The phone works on its own without Android Auto.

- **See what is happening.** The voice animation follows the conversation. A separate panel shows the current task, model and latest step. Questions that need your attention come first.
- **Share a camera.** In a GPT-Live 1.2 call, tap the video button beside mute. With the OpenAI API, video goes straight into the voice model in real time. Tap the light on supported rear cameras. Muting or leaving the call screen stops sharing. [Camera settings and privacy](docs/voice-service.md#share-the-camera)
- **Keep the map visible.** Switch between full screen and a draggable overlay. Allow display over other apps to keep floating controls when switching apps. Navigation prompts can pause the mic and playback when Android grants them audio focus.
- **Read the details.** Open a task for its answer, activity and conversation history. Markdown includes headings, links, lists, tables and code blocks with a copy action.
- **Tune the sound.** Adjust language, style, pace, eagerness and greetings. Speaker boost adds up to 6 dB on the phone speaker.
- **Finish naturally.** Say “Goodbye” to hear the farewell, or “Hang up” to end immediately. T3 keeps working after the call.

## Build from source

Use JDK 21, Android SDK Platform 36 and Build Tools 35.0.0 and 36.0.0.

```sh
cd android
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Debug builds install separately (`dev.t3talk.debug`). For a stable release identity, see [release signing](docs/voice-service.md#sign-an-apk).

## Privacy

- **Credentials:** Both your T3 OAuth token and your optional OpenAI API key are encrypted separately on the phone using Android Keystore (`AES-256-GCM`) and never embedded in builds, logs or Git. If your phone is lost, revoke the OAuth session in T3 Code (**Settings → Sharing & access**) and revoke the API key in the OpenAI dashboard.
- **Calls & storage:** Purple Prompt sets `store=false` on GPT-Live 1.2 API sessions, holds only a short opening audio buffer in memory while connecting and saves no call recordings. Only anonymized cost totals (timestamps, durations, model, USD estimate, truncated key hash) are kept locally on the phone.
- **Your T3 environment** receives spoken requests assigned to agents. Its normal thread history and permissions apply.

[German setup guide](docs/setup.md) · [Optional Linux service guide](docs/voice-service.md) · [Verification](docs/testing.md) · [Security](SECURITY.md) · [Changes](CHANGELOG.md) · [Third-party notices](android/app/src/main/assets/notices/README.txt)

## License and feedback

Purple Prompt is available under the [MIT License](LICENSE). Bundled dependencies retain their [own licenses](android/app/src/main/assets/notices/README.txt).

Report bugs and propose improvements in [GitHub Issues](https://github.com/ssalentin/purpleprompt/issues). Include your app version and voice mode when relevant. Omit private links, server addresses, API keys and conversation content. See [Security](SECURITY.md) for private reports.
