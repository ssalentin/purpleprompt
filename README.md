# Purple Prompt

**Built specifically for [T3 Code](https://t3.codes/).** Call your T3 Code agents from Android. Choose a project, start a task by voice and pick up the same thread on your next call. Both GPT-Live and Android voice use T3 Code’s built-in MCP interface to work with your projects, agents and threads.

**Unofficial community project.** Purple Prompt is not affiliated with, endorsed by or maintained by T3 Tools, Inc. or OpenAI.

<p align="center">
  <img src="assets/purpleprompt.png" alt="Purple Prompt. Call your coding agents. Built specifically for T3 Code. Unofficial Android app." width="100%">
</p>

Hold your assistant button and ask an agent to check a build. Keep your map on screen, interrupt with another question and hear the result when it’s ready. Your agent keeps working after you hang up.

[**Download the Linux kit with Android APK**](https://github.com/ssalentin/purpleprompt/releases/latest/download/Purple-Prompt-linux.tar.gz) · [Android APK only](https://github.com/ssalentin/purpleprompt/releases/latest/download/Purple-Prompt.apk) · [Release notes and checksums](https://github.com/ssalentin/purpleprompt/releases/latest)

<p align="center">
  <img src="assets/screens/talk-en.webp" width="31%" alt="Listening while Gemini Neon checks an Android build">
  &nbsp;&nbsp;<img src="assets/screens/compact-en.webp" width="31%" alt="Compact voice controls with a live test update over a navigation map">
  &nbsp;&nbsp;<img src="assets/screens/jobs-en.webp" width="31%" alt="Running and completed tasks from the current call">
</p>
<p align="center"><sub>Android views with sample tasks and an illustrated map.</sub></p>

## Connect your phone

**Start with the GPT-Live voice service** for a natural conversation with interruptions. The Linux kit contains the service, installer and signed Android app. If someone already runs it for you, ask them for a private pairing link and skip to [step 2](#2-scan-once-on-android).

Can’t run the service? There’s also an [Android voice fallback](#android-voice-fallback) that connects to T3 Code directly.

### 1. Run the installer on Linux

You’ll need a Linux user session with systemd, [T3 Code’s built-in MCP](https://t3.codes/docs/outside-agents) enabled, at least one project and [Codex CLI](https://developers.openai.com/codex/cli/) installed under the same account. Sign in to ChatGPT through Codex. The installer can guide you through sign-in.

**We recommend [Tailscale](https://tailscale.com/download)** on the computer and phone. Connect both to the same tailnet. The installer offers private [Tailscale Serve](https://tailscale.com/kb/1312/serve) over HTTPS. Both T3’s MCP port and the voice service stay on loopback.

Run this on the computer as the user who runs T3 Code.

```sh
curl -fL https://github.com/ssalentin/purpleprompt/releases/latest/download/Purple-Prompt-linux.tar.gz -o Purple-Prompt-linux.tar.gz &&
tar -xzf Purple-Prompt-linux.tar.gz &&
cd Purple-Prompt &&
./install.sh
```

The installer checks your setup, explains any fixes and asks before starting the service. It verifies T3 access and the phone’s HTTPS download path, then prints a private QR code. **The default is full T3 access.** Anyone who pairs can run tasks with that access. You can choose a different [access mode](docs/voice-service.md#access-and-network).

### 2. Scan once on Android

1. Scan the terminal QR code with the camera on Android 8 or later. The link works once and expires in ten minutes.
2. Tap **Download Android APK**, install it and return to the same page. Tap **Open Purple Prompt**, check the server name and confirm. If your browser blocks the button, copy the link and choose **Set up Purple Prompt → Paste pairing link** in the app.
3. Choose a project, tap the microphone and grant microphone access. Try **“Which projects do I have in T3?”**

**Upgrading from T3 Talk?** The name has changed. Purple Prompt still connects to your existing T3 Code installation, projects and threads. Download the APK manually from the [new release page](https://github.com/ssalentin/purpleprompt/releases/latest). The old update checker cannot follow the repository redirect. Install the new APK over the existing app to keep your settings. To update the service, run the installer from the new kit. To check a setup or pair another phone, use these commands in the extracted folder.

| Command | What it does |
| --- | --- |
| `./install.sh --check` | Checks local prerequisites and an existing service without starting a call or changing settings. |
| `./install.sh --pair` | Creates a fresh, private QR code and link. |
| `./install.sh --help` | Lists options including an existing private HTTPS proxy. |

[Installation and troubleshooting](docs/voice-service.md) · [Setup guide in German](docs/setup.md) · [Measured call latency](docs/latency.md)

### Android voice fallback

**Already paired with the service?** Choose **Settings → Voice mode → Android voice** between calls. Your pairing, default project and main threads stay in place. Select **GPT-Live** to switch back. This helps if GPT-Live is unavailable and your Purple Prompt service is still reachable.

**No Purple Prompt service?** Install the [standalone APK](https://github.com/ssalentin/purpleprompt/releases/latest/download/Purple-Prompt.apk). In T3 Code, open **Settings → Sharing & access** and copy the **MCP URL**. Use a phone-reachable HTTPS address ending in `/mcp`, such as a [T3 Connect or self-hosted address](https://t3.codes/docs/outside-agents). A computer’s `localhost` address won’t work on a phone.

In the app, tap **Set up Purple Prompt → Paste MCP URL**, check the host, then approve your chosen permissions in the browser. This connects the phone directly to T3 using OAuth. It works without Codex voice access. Direct sign-in replaces the current connection on the phone and keeps separate project associations.

Android takes turns listening and speaking. It uses your phone’s speech recognition and text-to-speech services, which may process speech online. With Android voice, each spoken request goes to T3, including in No Project. The app never changes speech providers automatically.

## Check your setup

Open **Settings → Diagnostics** to check microphone permission and Android speech services. Tap **Check connection** for a fresh T3 project lookup. GPT-Live via ChatGPT also checks access to the voice list. This starts no call or agent task and does not test audio, quota or API keys.

In **Settings → Updates**, tap **Check for updates** to compare the Android app and paired service with the latest stable GitHub release. Direct connections only check the app. Older services may show an unknown version. Open the release to download and install updates manually.

[Watch a sample call](assets/purpleprompt-demo-en.mp4) · [Deutsche Demo](assets/purpleprompt-demo.mp4) · [See the voice animation open around a simulated camera view](assets/purpleprompt-camera.mp4)

## Pick up any thread

<p align="center">
  <img src="assets/screens/connect-en.webp" width="32%" alt="GPT-Live setup with a private pairing link and Tailscale recommendation">
  &nbsp;&nbsp;&nbsp;<img src="assets/screens/open-threads-en.webp" width="32%" alt="Open threads across all projects, with a microphone next to each conversation">
</p>

- **Project & thread** shows the destination above the voice ring. Tap it to choose a project or a thread for the current call. Settings controls the default for future calls.
- **Open threads** starts with the current project. Select **All projects** to see open conversations elsewhere. Tap a title to select it or its microphone to start talking immediately. The project’s main thread stays in place.
- **Project memory** keeps one main thread per phone and project. T3 runs the agent in the project directory with its usual repository access and instructions, including `AGENTS.md` where supported. Choose a default project in Settings or start fresh without deleting your old thread.
- **Side tasks** run independently. Select **Open threads → Side task** to send just the next request to a separate thread in the displayed project. Say “In parallel, look up my next train.” T3 generates thread titles. Auto-Settle puts completed one-off lookups away while keeping their history. Main threads, errors and open questions stay visible.
- **Quick status checks** such as “How many threads are running in T3?” go straight to MCP without creating a thread. The live task panel counts the work in this conversation.
- **No Project** lets you talk about general topics without a persistent project thread. In GPT-Live, ordinary conversation stays in the voice session until a task needs T3.

## Use it hands-free

Choose Purple Prompt as your **default digital assistant** in Android settings. Some phones also need a separate gesture or power-button assignment. You can always start from the microphone button. The phone works on its own without Android Auto.

- **See what is happening.** The voice animation follows the conversation. A separate panel shows the current task, model and latest step. Questions that need your attention come first.
- **Share a camera.** With GPT-Live 1.2, tap the video button beside mute, choose voice or touch controls and grant camera access. Say “Camera on”, “Switch camera” or “Camera off”. Leaving the call screen stops video. The OpenAI API charges for video while sharing. Codex live vision is experimental. **Check image** uses your paired service for a separate, one-frame Codex check. **Watch for changes** lets you opt into a minute of observation with up to five Codex images. [Camera and privacy details](docs/voice-service.md#share-the-camera)
- **Keep the map visible.** Switch between full screen and a draggable overlay. Allow display over other apps to keep floating controls when switching apps. Navigation prompts can pause the mic and playback when Android grants them audio focus.
- **Read the details.** Open a task for its answer, activity and conversation history. Markdown includes headings, links, lists, tables and code blocks with a copy action.
- **Tune the sound.** Adjust language, style, pace and greetings. Speaker boost adds up to 6 dB on the phone speaker.
- **Finish naturally.** Say “Goodbye” to hear the farewell, or “Hang up” to end immediately. T3 keeps working after the call.

## How GPT-Live connects

The phone pairs with **one small service** running alongside T3 Code. It negotiates the GPT-Live session and uses T3’s standard MCP interface with OAuth. No custom MCP server, public MCP address or T3 Connect subscription is required. The phone speaks directly to OpenAI over WebRTC.

**Faster call setup.** With GPT-Live 1.2, the phone can prepare WebRTC while the app is open. API connections use [Instant Connect](https://developers.openai.com/api/docs/guides/voice-webrtc#use-instant-connect). ChatGPT via Codex prepares the offer locally. The microphone stays off until you start. Check **Settings → Diagnostics** during a call for its actual setup time. [Setup and privacy](docs/voice-service.md) · [Benchmark](docs/latency.md)

```mermaid
flowchart LR
    A["Purple Prompt on Android"] <-->|"Private HTTPS · Tailscale recommended"| B["Purple Prompt service"]
    subgraph Linux["Your Linux computer"]
        B <-->|"Local MCP + OAuth"| C["T3 Code · projects and threads"]
        B -->|"Session setup · optional image checks"| D["Signed-in Codex CLI"]
    end
    D --> E["OpenAI GPT-Live"]
    A <-->|"WebRTC audio"| E
    A -->|"Optional H.264 video"| E
    D -->|"Requested still images"| F["OpenAI image analysis"]
```

**ChatGPT through Codex** is the default. It uses an experimental Codex interface and depends on account eligibility and Codex version. Changing a ChatGPT voice affects the whole account and requires confirmation. **OpenAI API billing** is an [explicit alternative](docs/voice-service.md#choose-a-voice-provider) using a server-side key. Purple Prompt never switches to paid API calls automatically.

## Build from source

Use JDK 21, Android SDK Platform 36 and Build Tools 35.0.0 and 36.0.0. The source installer uses npm. The Linux release kit already contains the compiled service.

```sh
./install.sh
cd android
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Debug builds install separately. Paste the installer’s link in the debug app, or run `./install.sh --pair` for a fresh one. For a stable Android identity, see [release signing](docs/voice-service.md#sign-an-apk).

## Privacy

Your chosen T3 environment receives the requests sent to agents. Its normal thread history and permissions apply. Purple Prompt holds a short opening audio buffer in memory while connecting and saves no call recordings. Android Keystore protects stored credentials. Keep your private pairing link and QR code out of screenshots.

[Service guide](docs/voice-service.md) · [Verification](docs/testing.md) · [Security](SECURITY.md) · [Changes](CHANGELOG.md) · [Third-party notices](android/app/src/main/assets/notices/README.txt)

## License and feedback

Purple Prompt is available under the [MIT License](LICENSE). Bundled dependencies retain their [own licenses](android/app/src/main/assets/notices/README.txt).

Report bugs and propose improvements in [GitHub Issues](https://github.com/ssalentin/purpleprompt/issues). Include your app and service versions and voice mode when relevant. Omit private links, server addresses and conversation content. See [Security](SECURITY.md) for private reports.
