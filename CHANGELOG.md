# Änderungen

[Einrichtung und Aktualisierung](docs/setup.md#koppeln-und-aktualisieren) · [English overview](README.md)

## Unreleased

### Android app (APK)

- GPT-Live 1.2 is the default with an updated service. Choose when replies start independently of speaking speed, find matching voices first and select new regional language options. Previous speaking preferences carry over. [#7](https://github.com/ssalentin/purpleprompt/issues/7)
- Share the front or rear camera during a call. Switch or stop it by voice or from the call controls. Optional one-minute observation reports changes. Camera access stops when the screen is hidden or the mic is muted. [#8](https://github.com/ssalentin/purpleprompt/issues/8)
- Choose projects and open threads from one control above the call. A side task in a different project returns you to the previous conversation. The task panel focuses on progress and history. [#9](https://github.com/ssalentin/purpleprompt/issues/9)
- The voice vortex opens around the first camera frame, responds to speech during video and closes when sharing stops. Android's reduced-motion setting skips the transition. [#10](https://github.com/ssalentin/purpleprompt/issues/10)
- During a call, Diagnostics distinguishes the requested model from the provider's report and shows negotiated video support. [#7](https://github.com/ssalentin/purpleprompt/issues/7)

### Server (Linux kit)

- Request GPT-Live 1.2 on the selected provider. The API offers 48 named voices and native reply timing. Codex uses the account’s voice list and a timing instruction. The service keeps older audio models available. [#7](https://github.com/ssalentin/purpleprompt/issues/7)
- Support optional H.264 video in GPT-Live 1.2 calls. For ChatGPT users, the optional Codex image check handles a single frame on request or up to five frames per minute of observation. [#8](https://github.com/ssalentin/purpleprompt/issues/8)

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
