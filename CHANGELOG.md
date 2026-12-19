# Änderungen

[Einrichtung und Aktualisierung](docs/setup.md#koppeln-und-aktualisieren) · [English overview](README.md)

## Unreleased

### Android app (APK)

- Fix voice project switching and project-list dead-ends during calls: share actual T3 project names with GPT-Live whenever a switch fails or is ambiguous, answer project-list questions even while awaiting a project choice (plus natural cancel phrases, compound `…projekt` names, unique substrings, `No Project`, and un-delegated API-mode project-list questions), and refresh only `t3_project_list` in `Talk.refreshProjects()` without re-running `orchestrator_capabilities` (#19).
- Add optional serverless **GPT-Live via OpenAI API (BYOK)** directly alongside T3 Code OAuth MCP (`DirectApi`), with the user's project API key encrypted in Android Keystore (`AES-256-GCM`) and validated via a free read-only `GET /v1/models/gpt-live-1.2` check. Uses native `gpt-live-1.2` H.264 live video directly over WebRTC without single-frame checks, all 48 API session voices, `speech_eagerness`, and `store=false` (#19, refs #18).
- Add optional **Instant Connect** (`POST /v1/live/connections` with 200/201 refresh) and **WARP** pre-negotiated data channel (`transport.dcid = 4` plus DTLS 1.3 / SPED / SNAP field trials) for foreground warm startup without opening the microphone or camera early (refs #14, #19).
- Add in-app **Costs & controls** on the Home screen and in Settings, tracking active/paused seconds directly from `session.usage.updated` and `session.closed` plus local camera uptime per key, with daily/monthly budget limits (warn / confirm / block with Android voice fallback), optional idle standby (`wake_policy`), auto-hangup on prolonged silence, and camera duration reminders (#19).
- Fix spoken farewell hang-up in OpenAI API mode by evaluating the current utterance after pauses or assistant replies (instead of merged `words.tail()`), normalizing German `ß` (`Tschüß`), and recognizing natural phrases such as “Danke dir, tschüss”, “Bis bald”, “Bis morgen”, “Tschö”, “Gute Nacht”, and “Purple Prompt, tschüss” (#19).
- Deduplicate multiple runs of the same thread into a single row and count in **Tasks → This call**, the Home status card, the compact bar, and call notifications so renamed follow-up runs no longer appear as separate threads (#19).
- Automatically request `t3_thread_update(action="regenerate_title")` when a voice run completes (skipping credentials) so evolving thread titles such as “Wechsel bestätigt” refresh in T3 and Purple Prompt (#19).
- Improve voice project switching to strip trailing “Projekt”/“project”, recognize phrases like “umschalten”, “switchen”, and “switch to”, and apply conservative fuzzy matching for speech-recognition slips (e.g. hyphenated compound project names) (#19).
- Pass brief prior dialogue context to the background `gpt-5.4-mini` title refiner for short follow-ups (without adding it to direct T3 prompts) and strip stray leading punctuation so split questions receive clear titles (#19).
- Fix off-main-thread UI updates in **Instant Connect** so the camera button, compact control, and live cost pill always lay out immediately at call start without truncation (#19).
- Allow actionable requests, web lookups, and confirmations about something shown on camera to delegate directly to T3 in **OpenAI API mode** (without requiring a spoken “T3,” prefix), passing the recent camera exchange as quoted observation data (#19).
- Replace clipped transcript snippets in run titles with concise subjects: clean local fallback (stripping mic checks and resolving bare confirmations from context) plus optional background title refinement via OpenAI (`gpt-5.4-mini`, fallback `gpt-4o-mini`, `store=false`, credentials skipped and private tokens redacted) (#19).
- Add automatic fallback model selection on `t3_thread_launch` when a T3 project has no default model (picking the user's favorite model or first available model from `orchestrator_capabilities`), and show a 1-tap Home and Diagnostics status banner when direct mode is still using audio-only Android voice without an OpenAI key (#19).
- Add a visible T3 MCP URL text field with explicit **Paste** button and keyboard Go action in setup, return directly to Step 2 (OpenAI API key or Android voice) after T3 browser OAuth approval, and upgrade the in-memory catalog immediately upon saving an OpenAI API key so GPT-Live 1.2 and native live video (camera button) are available without waiting for a catalog refresh (#19).
- Update `README.md`, `docs/setup.md`, and `docs/live-1.2.md` with step-by-step direct setup instructions, transparent published pricing, and corrected Instant Connect billing notes.

### Server (Linux kit)

No changes yet.

## 0.9.4 · A sharper camera with automatic image checks

### Android app (APK)

- For the complete camera update, install service 0.9.4 first and then install **Purple-Prompt.apk** over your current Android app. Pairing and settings stay in place. Basic camera transport requires service 0.9.2 or newer. Android voice and direct connections to T3 Code remain audio-only.
- Switch on the camera and ask about the view. With **Check images automatically** enabled, the phone checks the first view and significant changes for as long as you share. Existing users also get this choice. Questions asked during camera startup can use the first checked view. The status shows when a check is ready. Tap it for a manual check or spoken updates. [#13](https://github.com/ssalentin/purpleprompt/issues/13)
- The preview now uses the camera before network scaling, up to 1080p on supported phones. Hardware-encoded video targets up to 720p. Noisy still images can shrink to fit the image check limit without affecting the preview. Actual quality depends on the device and connection. [#17](https://github.com/ssalentin/purpleprompt/issues/17)
- Tap the light beside the camera switch or say “Camera light on” or “Camera light off” on supported rear cameras. Switching to the front camera or stopping video releases the light. [#17](https://github.com/ssalentin/purpleprompt/issues/17)

### Server (Linux kit)

- Run `./install.sh` from **Purple-Prompt-linux.tar.gz** between calls, then update the APK. Both components at 0.9.4 provide the new camera behavior. Older 0.9.2 and 0.9.3 clients can still call.
- ChatGPT via Codex uses a current image description to answer visual questions. Each check sends one JPEG through the paired service to a temporary Codex request, up to six per minute from your ChatGPT allowance. Checks can take several seconds. Purple Prompt does not save the images or send them to T3. API calls use the live video track and its video rate. [#13](https://github.com/ssalentin/purpleprompt/issues/13)

## 0.9.3 · Switch projects during a call

### Android app (APK)

- Install **Purple-Prompt.apk** over your current Android app to keep settings and pairing. This update works with the 0.9.2 service and direct connections to T3 Code. The project refresh endpoint is available from service 0.5.1. For GPT-Live 1.2 and camera support, use service 0.9.2 or newer.
- Project lists refresh when opened, every 30 seconds while visible and when you return to the app. A connection failure keeps the last working list and your current call. [#15](https://github.com/ssalentin/purpleprompt/issues/15)
- Say “Wechsle zu Webshop” in German to switch the project and any open chat. An unfamiliar name triggers a fresh lookup. Wait for confirmation before speaking your next request. Ambiguous names and failed lookups stay out of the old chat. [#16](https://github.com/ssalentin/purpleprompt/issues/16)
- A brief violet glow highlights the new project after a switch by voice or tap. [#16](https://github.com/ssalentin/purpleprompt/issues/16)

### Server (Linux kit)

No changes. No update needed.

## 0.9.2 · GPT-Live 1.2 and camera calls

### Android app (APK)

- Install **Purple-Prompt.apk** over your current app to keep settings and pairings. Direct Android voice connections need only the APK. For GPT-Live 1.2 and video, update the service to 0.9.2 first and then install this APK.
- GPT-Live 1.2 is the default with the new service. Set how long the assistant waits during pauses, separately from speaking speed. Find matching voices first and choose new regional language options. During a call, Diagnostics shows which settings the provider confirmed. [#7](https://github.com/ssalentin/purpleprompt/issues/7)
- Switch the optional camera on beside mute. Choose voice and touch or touch only. Say “Camera on”, “Switch camera” or “Camera off”. Use “Check image” for a separate Codex check in ChatGPT mode or “Watch for changes” for one minute of observation. Muting or leaving the call screen stops the camera. [#8](https://github.com/ssalentin/purpleprompt/issues/8)
- The voice vortex opens around the first camera frame, responds to speech and closes again when sharing stops. The transition respects Android’s reduced-motion setting. [#10](https://github.com/ssalentin/purpleprompt/issues/10)
- Choose projects and open threads from one control above the call. A side task in a different project returns you to the previous conversation. The task panel focuses on progress and history. [#9](https://github.com/ssalentin/purpleprompt/issues/9)

### Server (Linux kit)

- Run `./install.sh` from **Purple-Prompt-linux.tar.gz** between calls, then update the phone. Version 0.9.2 of both components is required for the new camera features. The 0.9.0 and 0.9.1 releases remain compatible for audio.
- The service requests `gpt-live-1.2` on your selected provider. The API offers 48 named voices and native reply timing. Codex uses the account’s voice list and a timing instruction. Previous audio models remain available. [#7](https://github.com/ssalentin/purpleprompt/issues/7)
- Video goes directly to OpenAI over H.264 WebRTC. The API charges its video rate while sharing. ChatGPT live image understanding via Codex is experimental. On request the paired service sends a single frame, or up to five during one minute of observation, to a temporary Codex request. Purple Prompt does not store these images or send them to T3. [#8](https://github.com/ssalentin/purpleprompt/issues/8)

## 0.9.1 · Clearer headings for spoken questions

### Android app (APK)

- A restarted question can get a clearer heading from the matching T3 progress update. The call card, task list, details, notification and spoken status use that same heading. [#11](https://github.com/ssalentin/purpleprompt/issues/11)
- Install **Purple-Prompt.apk** over your current app to get the live correction. Direct connections need only the APK. Paired phones can also use this feature with a 0.7.0 or newer service.

### Server (Linux kit)

- Remove hesitations from voice headings and use a short subject for disrupted status questions. A new thread gets the same fallback. The full request still reaches T3. [#11](https://github.com/ssalentin/purpleprompt/issues/11)
- Run `./install.sh` from **Purple-Prompt-linux.tar.gz** between calls to improve initial headings on paired phones running 0.7.0 or later. Either update can go first.

## 0.9.0 · Purple Prompt

**T3 Talk is now Purple Prompt.** It’s still built specifically for T3 Code. Both voice modes use T3 Code’s MCP interface, so you can keep working with the same projects, agents and threads.

Purple Prompt is an independent, unofficial Android app. It is not affiliated with, endorsed by or maintained by T3 Tools, Inc. or OpenAI.

### Android app (APK)

- The new speech bubble icon identifies Purple Prompt on your phone. The voice ring changes shape and color when listening or speaking. Help and update checks use the new GitHub URL. [#6](https://github.com/ssalentin/purpleprompt/issues/6)
- Download **Purple-Prompt.apk** manually and install it over the existing app to keep settings and pairings. The 0.8.0 update checker cannot follow the repository redirect. Direct connections need only the APK.

### Server (Linux kit)

- The installer, voice assistant and pairing pages use Purple Prompt. Existing private download links, device access and project history are preserved. [#6](https://github.com/ssalentin/purpleprompt/issues/6)
- For the new service branding, run `./install.sh` from **Purple-Prompt-linux.tar.gz** between calls. The APK and service remain compatible with 0.8.0 in either update order.

## 0.8.0 · Android diagnostics and update checks

- Check microphone permission, speech services and T3 access in Android Settings → Diagnostics without starting a call. [#1](https://github.com/ssalentin/purpleprompt/issues/1)
- Compare the Android app and paired service with the stable GitHub release on demand in Settings → Updates. [#2](https://github.com/ssalentin/purpleprompt/issues/2)
- T3 Talk is available under the MIT License, included with the Android APK and Linux kit. [#3](https://github.com/ssalentin/purpleprompt/issues/3)

## 0.7.0 · Clearer headings for voice tasks

- The large heading on the call screen keeps the wording of your question or instruction, including names, places and negations. Each voice task keeps its heading even when T3 updates the thread title.

## 0.6.0 · Voice project switching and live task status

- New main threads take their title from the first request. T3 can refine it in the background. Existing thread names stay intact.
- Follow the current task, model and progress in the expandable Android call notification. Hidden lock-screen content shows only general call status and task counts.
- Switch the active project by voice during a call. The app confirms the selection and keeps the next call’s default unchanged.
- Voice tasks get clearer headings that keep the question, action and time together. The call screen, task list, details and spoken status use the same heading for each task, even when several share a main thread.

## 0.5.1 · First public release

- GPT-Live is the recommended setup. The Linux kit contains a signed Android APK, compiled service and guided installer. It checks systemd, T3, Codex sign-in and HTTPS, offers private Tailscale Serve and creates a one-time QR code.
- Android voice is available between calls with the current pairing. For a service-free fallback, connect to a phone-reachable T3 MCP URL and choose permissions in the browser.
- Open threads across projects from the main screen. Select a thread for this call or tap its microphone to start immediately, keeping the project’s main thread intact.
- See task progress, model and pending questions while speaking. Read replies and history with formatted Markdown, scrollable tables and copyable code.
- The microphone can capture the first words during WebRTC negotiation. A single-use Codex helper and T3 event notifications reduce waiting. [Measurements and limitations](docs/latency.md).
- Short metadata questions use MCP directly. T3 generates titles for new side tasks. Pending Auto-Settle checks can resume after a restart.

This release includes the 0.4 development builds and 0.5.0 private preview. Install over an existing app signed with the same certificate. Run `./install.sh` from the new [Linux kit](https://github.com/ssalentin/purpleprompt/releases/latest) to update the service.

## 0.3.0

- **Standardprojekt** bestimmt, wo ein neues Gespräch beginnt. Die optionale Erkennung von Projektnamen verwendet das gewählte Projekt auch als Vorgabe bei unklaren Anfragen. Ein Wechsel während des Gesprächs verändert den nächsten Start nicht.
- **Projektverlauf** merkt sich pro Gerät und Projekt den Hauptthread. Du kannst einen vorhandenen Thread auswählen oder beim nächsten Auftrag neu anfangen. T3 startet neue Projektaufträge im Projektverzeichnis. Dort stehen dem Agenten die Dateien und seine üblichen Projektanweisungen zur Verfügung.
- **No Project** ermöglicht allgemeine Gespräche ohne festen Hauptthread. „Schau parallel nach …“ startet einen Nebenauftrag. Auto-Settle gilt für geeignete Einzelaufträge und lässt Hauptthreads erhalten.
- **Tschüss** lässt den Abschied ausklingen. Die App berücksichtigt den empfangenen Ton und vorübergehende Unterbrechungen durch Navigationsansagen. „Leg auf“ und die rote Taste trennen sofort.
- Aktualisiere zuerst den **Talk-Dienst** und dann die gleich signierte APK. Die bisherige Kopplung und die letzte Projektauswahl bleiben erhalten. Frühere Threads kannst du unter **Projektverlauf** übernehmen.

## 0.2.0

- **Stimme & Gespräch** bietet Deutsch als Voreinstellung, Hörproben, Begrüßung, Sprechweise und Reaktionen beim Zuhören. Die Animation reagiert auf die Sprache beider Seiten.
- **Kompaktansicht** lässt andere Apps sichtbar. Die Assistenztaste, der Wechsel zu Vollbild und die schwebende Karte verwenden dasselbe Gespräch. Die App kann bei vorübergehendem Audiofokusverlust pausieren.
- **Audio-Boost** verstärkt die Stimme am Handylautsprecher wahlweise um 3 oder 6 dB.
- **Aufträge** zeigt die eigene Gesprächsaktivität getrennt von anderen T3-Projekten. Eindeutige Statusabfragen nutzen MCP direkt. Auto-Settle kann kurze Auskünfte nach Abschluss ablegen.
- Die Oberfläche ist auf Sprache ausgerichtet. Für ein Diktat oder eine Rückfrage ist keine Texteingabe nötig.

## 0.1.0

- Erste installierbare Android-App mit Assistenzrolle, WebRTC-Gesprächen und privater Gerätekopplung.
- Lokaler Dienst mit OAuth-Anmeldung am T3-Code-MCP, Projektwahl und gesprochenen Ergebnissen.
- Sprachzugang über die experimentelle Codex-Echtzeitschnittstelle mit ChatGPT-Anmeldung oder über die OpenAI API.
