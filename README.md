<p align="center">
  <img src="assets/t3talk.png" alt="T3 Talk. Talk to your T3 Code projects from Android." width="100%">
</p>

# T3 Talk

**A voice assistant for your [T3 Code](https://t3.codes/) projects on Android.** Hold the assistant button, ask a question and keep using your phone. The agent works in your repository. You hear the result and can follow up in the same thread, even on your next call.

[Connect your phone](#connect-your-phone) · [Choose a voice](#choose-a-voice) · [Project memory](#project-memory) · [Build from source](#build-from-source) · [Privacy](#privacy)

> “Check the Android build in the shop project.”<br>
> “While that runs, how many threads are active in T3?”<br>
> “What failed in the build?”

<p align="center">
  <img src="assets/screens/talk-en.webp" width="31%" alt="Listening while Gemini Neon checks an Android build">
  &nbsp;&nbsp;<img src="assets/screens/compact-en.webp" width="31%" alt="Compact voice controls with a live test update over a navigation map">
  &nbsp;&nbsp;<img src="assets/screens/jobs-en.webp" width="31%" alt="Running and completed tasks from the current call">
</p>
<p align="center"><sub>Android views with sample tasks and an illustrated map.</sub></p>

## Connect your phone

> **Version guide** · Direct MCP is in development for 0.5. The 0.4 APK uses the [voice service](docs/voice-service.md).

Use **Android 8 or later** and a [T3 Code MCP address](https://t3.codes/docs/outside-agents) your phone can reach over HTTPS. T3 Connect works as the network route. T3 Talk uses the MCP server built into T3 Code.

1. Install the Android APK. You can also [build it locally](#build-from-source).
2. In T3 Code, open **Settings → Sharing & access** and copy **MCP URL**. It should look like `https://your-environment.example/mcp`. A `localhost` address on your computer points to the phone when opened on Android.
3. In T3 Talk, tap **Connect to T3 Code**, paste the address and check the host. Approve access in your browser and return to the app. Choose the permissions you want T3 Talk to have.
4. Choose your default project. Tap the microphone, grant microphone access and try **“Which projects do I have in T3?”**

With Android speech, that is the entire setup. There is no separate T3 Talk process to install, no custom MCP server and no OpenAI key to enter.

## Choose a voice

| Voice | What you need | How it feels |
| --- | --- | --- |
| **Android speech** | Your phone’s speech recognition and text-to-speech services | Take turns speaking. After each reply the microphone opens again. |
| **GPT-Live with ChatGPT** | The [optional voice service](docs/voice-service.md) and a signed-in Codex installation | Talk and listen at the same time. Account voices, natural acknowledgments and interruptions depend on Codex and your account. |
| **GPT-Live with the OpenAI API** | An OpenAI project with [API billing](https://developers.openai.com/api/docs/models/gpt-live-1.1) | Full-duplex audio with a choice of model and voice for each session. |

T3 access and voice access are separate. Approving T3 does not grant access to GPT-Live. T3 Talk never switches to a paid API automatically. The ChatGPT route uses an experimental Codex interface. Changing a ChatGPT voice affects the whole account and requires confirmation.

## Project memory

- **One main thread per project.** The agent starts in the project directory with its usual repository access and instructions, including `AGENTS.md` where supported. Pick an existing thread or start over without deleting the old one.
- **Side tasks.** Say “In parallel, look up my next train” to start a separate thread. T3 can generate a title for it. Auto-Settle keeps successful one-off lookups out of your active list. Main threads, errors and unanswered questions stay visible.
- **Quick status checks.** “How many threads are running in T3?” reads the thread list over MCP. It does not create another thread. The call view counts only work from that conversation.
- **No Project.** Talk about general topics without a persistent project thread. With GPT-Live, ordinary conversation stays in the voice session until a task needs T3.

There is no required change to T3’s global settings. If titles come back in the wrong language, see [optional title preferences](docs/voice-service.md#thread-titles).

## Use it hands-free

Choose T3 Talk as your **default digital assistant** in Android settings. Some phones also need a separate gesture or power-button assignment. You can always start from the microphone button. You can use your phone on its own without Android Auto.

- **See what is happening.** The voice animation follows the conversation. A separate panel shows the current task, the model and the latest step. Questions that need your attention come first.
- **Keep the map visible.** Switch between full screen and a draggable overlay. Grant Android’s display-over-other-apps permission to keep the floating controls when switching apps. Navigation prompts can pause the mic and playback when Android grants them audio focus.
- **Read the details.** Open a task for its answer, activity and conversation history. Markdown includes headings, links, lists, tables and code blocks with a copy action.
- **Finish naturally.** Say “Goodbye” to hear the farewell, or “Hang up” to end immediately. T3 keeps working after the call.

## Build from source

Use JDK 21, Android SDK Platform 36 and Build Tools 35.0.0 and 36.0.0.

```sh
cd android
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

You can also copy the APK to your phone and open it there. To update an existing installation, use the same package and signing certificate. Debug builds install separately. See [release signing](docs/voice-service.md#sign-an-apk).

## Privacy

Your chosen T3 environment receives the requests you send to agents. Its normal thread history and permissions apply. Settling a thread preserves that history. Android speech may use a network service depending on your device, provider and language packs.

With GPT-Live, audio travels directly between the phone and OpenAI over WebRTC. T3 Talk keeps a short opening buffer in memory while connecting and saves no call recordings. Android Keystore protects stored credentials. Review and revoke MCP access in **T3 Code → Settings → Sharing & access**.

[Voice service and signing](docs/voice-service.md) · [Verification](docs/testing.md) · [Security](SECURITY.md) · [Release notes](CHANGELOG.md)

T3 Talk is an independent community project. It is not affiliated with T3 Code or OpenAI.
