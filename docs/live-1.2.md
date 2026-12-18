# GPT-Live 1.2 in Purple Prompt

Stand 18. Dezember 2026. Für Video brauchst du den Sprachdienst und die Android-App ab **0.9.2**. Für Instant Connect über die OpenAI API aktualisiere zuerst den Sprachdienst und dann die App auf **0.9.3** oder neuer. Die Android-Sprachdienste und die direkte MCP-Verbindung funktionieren weiterhin ohne OpenAI-Sprachsitzung.

## Was dein Zugang unterstützt

[OpenAI](https://openai.com/de-DE/index/introducing-gpt-live-1-2/) nennt GPT-Live 1.2 als Standard für Plus, Pro, Business und Enterprise in ChatGPT und Codex. Für Free und Go gibt es eine eigene Quip-Variante. Für die Video- und Bildschirmfreigabe in der Ankündigung nennt OpenAI die mobilen ChatGPT-Apps. Welche Funktionen die experimentelle Codex-Schnittstelle tatsächlich liefert, hängt vom Konto und der installierten CLI ab.

| Funktion | ChatGPT über Codex | OpenAI API |
| --- | --- | --- |
| Sitzung | Codex `thread/realtime/start`, Version `v3`, mit dem Modellwunsch `gpt-live-1.2` | `POST /v1/live/sessions` mit `session.model=gpt-live-1.2` und WebRTC |
| Schnellstart | Das Handy bereitet das WebRTC-Angebot lokal vor. Codex erhält es erst beim Start. | [Instant Connect](https://developers.openai.com/api/docs/guides/voice-webrtc#use-instant-connect) über `POST /v1/live/connections`. Die App aktiviert das Ticket beim Start. |
| Stimmen | Das Konto liefert die verfügbaren Stimmen und Hörproben über `account/voiceSettings/read`. Nur eine bestätigte Änderung schreibt die Kontoeinstellung. | 48 benannte Stimmen zur Wahl über `audio.output.voice`. Die Wahl gilt für die Sitzung. |
| Antwortbeginn | Die App formuliert die gewünschte Länge der Pause im Gesprächsauftrag. | `speech_eagerness` hat die Werte `low`, `medium` und `high`. Die Sitzung bestätigt die Einstellung beim Start. |
| Still zuhören | `delegationAckFiller=false` und eine Anweisung für ruhiges Zuhören | `delegation.acknowledgement_delay_ms=800` und eine leere Rückmeldung bei der Übergabe |
| Kamera | Der Test bestätigte den H.264-Transport. Die fortlaufende Erkennung über Codex bleibt experimentell. Für verlässlicheres Lesen stehen **Bild prüfen** und **Szene beobachten** zur Verfügung. | GPT-Live erhält das Bild über den bestehenden WebRTC-Kanal. Die Beobachtung nutzt denselben Kanal. |
| Kosten | Sprachgespräche und Bildprüfungen nutzen die jeweiligen Kontingente des Kontos. | Laut [Modellseite](https://developers.openai.com/api/docs/models/gpt-live-1.2) kostet eine aktive Minute 0,05 USD für Audio oder 0,07 USD bei laufendem Video. Aufgaben beim jeweiligen T3-Anbieter können zusätzlich kosten. |

**Einstellungen → Diagnose** zeigt während des Gesprächs, welche Modell-ID der Anbieter gemeldet hat. Codex kann diese Information auslassen. Der Live-Hinweis in der Kamera belegt, dass das Handy Videodaten sendet. Ob der Assistent einen bestimmten Inhalt verstanden hat, prüfst du am besten mit einer gut lesbaren Testkarte.

## Verbindungsaufbau

Wenn du die App mit erteilter Mikrofonberechtigung öffnest, kann sie die Verbindung für ein Gespräch vorbereiten. Dabei bleiben Mikrofon und Kamera aus. Beim API-Zugang übermittelt der gekoppelte Dienst das WebRTC-Angebot und die Gesprächseinstellungen einschließlich eigener Anweisungen vorab an OpenAI. Die App hält die Antwort nur im Arbeitsspeicher, höchstens 90 Sekunden lang. Die Vorbereitung läuft einmal pro Konfiguration im Vordergrund. Ein Netzwechsel, geänderte Einstellungen oder ein Wechsel in den Hintergrund machen sie ungültig.

Drückst du früher auf Start oder fehlt eine gültige Vorbereitung, beginnt der übliche Verbindungsaufbau. Es gibt keinen automatischen Wechsel des Zugangs. Unter **Einstellungen → Diagnose** siehst du im Gespräch den Startweg und die Zeit vom Start bis zur Bestätigung der Live-Sitzung. Erste Worte puffert die App wie bisher ab dem Öffnen des Mikrofons. [Messverfahren und Ergebnisse](latency.md)

## Sprache einstellen

Öffne **Stimme & Gespräch**. Unter **Antwortbeginn** lässt dir „Länger warten“ mehr Zeit für Diktate. „Früh antworten“ eignet sich für kurze Wechsel. **Tempo** beeinflusst, wie schnell die Stimme spricht. Änderungen am Modell, an der Stimme und am Antwortbeginn gelten ab dem nächsten Anruf. Für reine Audiogespräche bleibt die frühere Modellgeneration auswählbar.

OpenAI kündigt 15 neue ChatGPT-Stimmen an. Der [API-Änderungsverlauf](https://developers.openai.com/api/docs/changelog) nennt zehn zusätzliche API-Stimmen. Die beiden Listen unterscheiden sich.

| Sprachprägung | Neue API-Stimmen |
| --- | --- |
| Mandarin | Bailin und Tanyang |
| Spanisch aus Spanien | Senda und Lino |
| Türkisch | Yaz und Orkun |
| Koreanisch | Sandeul |
| Indisches Englisch | Aabha |
| Ägyptisches Arabisch | Yomna und Nader |

Für Deutsch bietet die [API](https://developers.openai.com/api/reference/resources/live/methods/create) unter anderem Nuri, Juni und Flitz. Die gewählte Sprache beeinflusst die Sortierung. Probiere bei Eigennamen, Zahlen und Fachbegriffen aus, welche Stimme dir am besten gefällt.

## Kamera und Aufträge trennen

Nach der ersten Freigabe kannst du **„Kamera an“**, **„Kamera wechseln“**, **„Bild prüfen“**, **„Szene beobachten“**, **„Beobachtung aus“** und **„Kamera aus“** sagen. Bei aktiver Kamera beginnt ein Projektauftrag mit **„T3, …“**. [Anleitung und Grenzen der Beobachtung](setup.md#kamera-im-gespräch)

- Das Handy verhandelt den optionalen H.264-Kanal beim Gesprächsaufbau. Es öffnet die Kamera erst auf Anforderung. Die App schaltet die Videospur im laufenden Gespräch zu und entfernt sie beim Ausschalten. Ein neues Gespräch beginnt ohne alte Bilder. [WebRTC und Video](https://developers.openai.com/api/docs/guides/voice-webrtc?api=live#share-video)
- **Bild prüfen** über ChatGPT nutzt `POST /v1/camera/describe` auf dem gekoppelten Sprachdienst. Die einzelne JPEG-Aufnahme geht an eine kurzlebige Codex-Anfrage ohne Projektwerkzeuge. Bei der optionalen Beobachtung vergleicht das Handy Bildänderungen lokal. Höchstens fünf Bilder gehen in einer Minute über diesen zusätzlichen Weg. Der WebRTC-Videokanal läuft davon unabhängig, solange du die Kamera teilst.
- Purple Prompt verwendet [Client-Delegation](https://developers.openai.com/api/docs/guides/live-delegation). Die App übergibt gesprochene Projektaufträge als Text an T3. Die Option `include_input_audio` und bis zu acht automatisch ausgewählte Kamerabilder pro Übergabe gehören zur separaten Responses-Delegation. Diese würde Aufträge an ein weiteres API-Modell senden und ist hier ausgeschaltet.
- Die API-Sitzung setzt `store=false`. Die App aktiviert weder Aufnahme-Downloads noch das Abzweigen gespeicherter Sitzungen. Die Antwort für Instant Connect wird erst beim Start auf die ursprüngliche WebRTC-Verbindung angewendet. [Sitzungseinstellungen](https://developers.openai.com/api/docs/guides/live-conversations)
- Die Kamerafreigabe umfasst ausschließlich die gewählte Vorder- oder Rückkamera. Der Bildschirminhalt des Handys wird nicht übertragen.
