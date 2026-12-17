<p align="center">
  <img src="assets/t3talk.png" alt="T3 Talk. Dein T3 Code. Jetzt mit Stimme." width="100%">
</p>

# T3 Talk

[English](README.en.md) · [14 Sekunden Demo](assets/t3talk-demo.mp4) · [Rundgang](docs/tour.html) · [Einrichtung](docs/setup.md) · [Tests](docs/testing.md) · [Datenschutz](SECURITY.md)

Halte die Assistententaste deines Android-Handys gedrückt und sprich mit deinen [T3-Code](https://t3.codes/)-Projekten. Deine Agenten arbeiten weiter, während du redest oder eine andere App öffnest. Rückfragen und Ergebnisse hörst du direkt im Gespräch.

> „Prüf bitte im Webshop, warum die Anmeldung abbricht.“
>
> „Wie viele Threads laufen gerade in T3?“
>
> „Und was hat der Agent im Webshop herausgefunden?“

T3 Talk besteht aus einer nativen Android-App und einem kleinen Dienst auf deinem T3-Server. Er verwendet die [MCP-Schnittstelle von T3 Code](https://t3.codes/docs/outside-agents). Für die Stimme verbindet sich das Handy direkt per WebRTC mit GPT-Live. Deine Repositories, Werkzeuge und Modelle bleiben in T3 konfiguriert.

<p align="center">
  <img src="assets/screens/talk.webp" width="31%" alt="Im Gespräch mit zwei Aufträgen">
  &nbsp;&nbsp;<img src="assets/screens/compact.webp" width="31%" alt="Kompaktansicht über einer gezeichneten Navigationskarte">
  &nbsp;&nbsp;<img src="assets/screens/jobs.webp" width="31%" alt="Ein Auftrag läuft, ein weiterer ist erledigt">
</p>
<p align="center"><sub>Android-Ansichten mit Beispieldaten und einer gezeichneten Karte. Die Oberfläche ist deutschsprachig.</sub></p>

## Ein Projekt, ein Verlauf

Wähle unter **Einstellungen → Standardprojekt** den Ort für neue Gespräche und Threads. Schalte **Projektnamen erkennen** ein, wenn du auch per Sprache zwischen Projekten wechseln möchtest. Wenn du das Projekt oben in der App wechselst, gilt die Auswahl nur für das aktuelle Gespräch.

| Wenn du … | passiert Folgendes |
| --- | --- |
| im Webshop einen Build prüfen lässt | T3 Talk beginnt beim ersten Auftrag einen Hauptthread im Projektverzeichnis. Der T3-Agent kann Dateien lesen und die üblichen Repo-Anweisungen wie `AGENTS.md` berücksichtigen. |
| auflegst und später im selben Projekt fragst „Wo waren wir?“ | T3 setzt auf diesem Handy denselben Hauptthread fort. |
| „Schau parallel nach, was heute im Kalender steht“ sagst | Ein eigener Auftrag läuft neben dem Hauptthread. Auto-Settle kann den neuen Thread nach einer erfolgreichen Auskunft ablegen. |
| „Wie viele Threads laufen gerade in T3?“ fragst | Der Dienst liest die Metadaten direkt über MCP. Dafür entsteht kein Thread. |
| **No Project** wählst | Du kannst dich mit GPT-Live über allgemeine Themen unterhalten. Konkrete Aufträge kann GPT-Live weiterhin an T3 übergeben. |

Unter **Einstellungen → Projektverlauf** kannst du einen vorhandenen Thread zum Hauptthread machen oder neu beginnen. Der bisherige Verlauf bleibt in T3 erhalten. [Mehr zu Projekten und Auto-Settle](docs/setup.md#projekte-und-gesprächsverlauf)

## Während des Gesprächs

- **Sprich einfach weiter.** Du kannst eine Antwort unterbrechen. Bei „Tschüss“ wartet die App auf den gesprochenen Abschied. „Leg auf“ und die rote Taste beenden das Gespräch sofort. Bereits gestartete Aufträge laufen in T3 weiter.
- **Sieh nach, wer woran arbeitet.** Die Startseite zählt Aufträge des aktuellen oder letzten Gesprächs. „Alle Projekte“ zeigt auch andere Threads und trennt Unteragenten. Tippe auf einen Auftrag, um die letzte Antwort und die Schritte des Agenten zu sehen.
- **Lass die Karte im Blick.** Die verschiebbare Kompaktansicht zeigt Gesprächsstatus und Aufträge. Wenn die Navigation vorübergehend den Audiofokus anfordert, pausieren Mikrofon und Ausgabe. Danach geht es weiter.

## In fünf Schritten zum ersten Gespräch

Du brauchst ein Handy ab **Android 8**, T3 Code mit aktiviertem MCP, Node.js ab 22.18, einen Sprachzugang und eine vom Handy erreichbare private HTTPS-Adresse. Für den APK-Build brauchst du zusätzlich JDK 21 und das Android SDK. Du brauchst weder Android Auto noch eine Freisprechanlage.

### 1. Sprachzugang wählen

| Zugang | Einrichtung auf dem Server | Stimmen |
| --- | --- | --- |
| ChatGPT über Codex | `codex login`, dann `codex login status`. Die App nutzt den experimentellen Echtzeitmodus des lokalen Codex App Servers. | Hörproben und Stimmen aus deinem Konto. Eine bestätigte Änderung gilt kontoweit. |
| OpenAI API | `TALK_VOICE=api` und `OPENAI_API_KEY` setzen. [GPT-Live](https://developers.openai.com/api/docs/guides/live-conversations) wird über die API abgerechnet. | Modell und Stimme pro Sitzung. |

T3 Talk wechselt nie automatisch auf die kostenpflichtige API. Der ChatGPT-Weg hängt von der installierten Codex-Version, dem Konto und seinen Nutzungsgrenzen ab.

### 2. Den Dienst einrichten

Führe die Befehle im geklonten Repository unter demselben Benutzer wie T3 Code und Codex aus.

```sh
(cd server && npm ci --ignore-scripts && npm run build)
mkdir -p "$HOME/.config/t3talk"
test -e "$HOME/.config/t3talk/env" || install -m 600 server/.env.example "$HOME/.config/t3talk/env"
```

Setze in `~/.config/t3talk/env` die Variable `TALK_URL` auf deine private HTTPS-Adresse und `T3_PROJECT` auf einen Projektnamen aus deinem T3. Die [Vorlage](server/.env.example) wählt `full-access`. Ein gekoppeltes Gerät kann damit Aufgaben mit den Rechten deiner T3-Agenten starten. [Details zu den Zugriffsmodi](SECURITY.md).

```sh
node --env-file="$HOME/.config/t3talk/env" server/dist/src/index.js
```

Leite deine HTTPS-Adresse an `127.0.0.1:9130` weiter. T3 Talk meldet sich lokal über OAuth mit PKCE am MCP-Endpunkt `http://127.0.0.1:3773/mcp` an. Der MCP-Port bleibt auf Loopback. Siehe [Caddy-Beispiel](deploy/Caddyfile.example) und [Installation als dauerhafter Dienst](docs/setup.md).

### 3. App installieren

Aus dem Stammverzeichnis kannst du die Android-App selbst bauen.

```sh
(cd android && ./gradlew :app:assembleDebug)
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
```

Alternativ kannst du die APK aufs Handy kopieren und dort öffnen. Für dauerhafte Updates empfiehlt sich eine [eigene signierte Version](docs/setup.md#signierte-apk).

### 4. Handy koppeln

Erzeuge in einem zweiten Terminal aus dem Stammverzeichnis einen einmaligen Link.

```sh
node --env-file="$HOME/.config/t3talk/env" server/dist/src/admin.js pair
```

Öffne den Link auf dem Handy oder kopiere ihn und tippe in T3 Talk auf **Handy koppeln → Kopplungslink einfügen**. Bestätige die angezeigte Adresse. Der Link gilt zehn Minuten. Die App schützt den Gerätezugang mit einem Schlüssel aus dem Android Keystore.

### 5. Lossprechen

Tippe aufs Mikrofon, erlaube den Zugriff und warte auf den kurzen Ton. Probiere „Welche T3-Projekte habe ich?“ und danach „Wie viele Threads laufen gerade in T3?“.

| Unter Einstellungen | Das kannst du ändern |
| --- | --- |
| Digitaler Assistent | T3 Talk als Standard wählen. Je nach Hersteller zusätzlich die Seitentaste unter „Gesten“ oder „Tasten“ belegen. |
| Kompaktansicht | Direkt über der aktuellen App starten. Für eine dauerhaft schwebende Karte beim Appwechsel „Über anderen Apps einblenden“ erlauben. |
| Stimme & Gespräch | Sprache, Stimme, Begrüßung, Tempo, Stil, Stimmlage, Zuhörreaktionen und Zwischenfragen. GPT-Live interpretiert die Sprechwünsche, die genaue Umsetzung variiert. |
| Audio-Boost | Aus, +3 oder +6 dB für die empfangene Stimme am Handylautsprecher. Beim Wechsel zu Hörer oder Headset bleibt der Originalpegel erhalten. |
| Standardprojekt | Projekt oder Servervorgabe wählen, auf Wunsch Projektnamen beim Sprechen erkennen. |
| Modell für neue Threads | Modell und verfügbare Denkstufe für den nächsten neuen T3-Thread festlegen. Bestehende Threads behalten ihre Konfiguration. |
| Projektverlauf | Den Hauptthread des aktuellen Projekts öffnen, wechseln oder neu beginnen. |
| Auto-Settle | Nur kurze Auskünfte, alle erfolgreich abgeschlossenen Einzelaufträge oder aus. Hauptthreads, Rückfragen und Fehler bleiben erhalten. |

<details>
<summary>Stimmen, Audio-Boost und die Arbeit eines Agenten ansehen</summary>
<p align="center">
  <img src="assets/screens/speech.webp" width="31%" alt="Stimme und Gespräch konfigurieren">
  &nbsp;&nbsp;<img src="assets/screens/boost.webp" width="31%" alt="Die Stimme am Lautsprecher mit bis zu sechs Dezibel verstärken">
  &nbsp;&nbsp;<img src="assets/screens/details.webp" width="31%" alt="Modell, letzte Antwort und Aktivität des Agenten">
</p>
</details>

## Wie die Verbindung funktioniert

```mermaid
flowchart LR
  A[Android · T3 Talk] <-->|WebRTC · Sprache| L[GPT-Live]
  A <-->|Privates HTTPS · Aufträge| G[T3 Talk Dienst]
  G <-->|OAuth · Standard-MCP| T[T3 Code]
  G -->|Sprachverbindung einrichten| C[Codex oder OpenAI API]
  T --> R[Projekte und Agenten]
```

[Architektur und Fehlerbehebung](docs/setup.md) · [Interaktives Schaubild zum lokalen Öffnen](docs/konzept.html) · [Testverfahren](docs/testing.md) · [Änderungen](CHANGELOG.md) · [Pressebild DE](assets/t3talk.png) · [Social card EN](assets/t3talk-en.png)

T3 Talk ist ein unabhängiges Community-Projekt. T3 Code und OpenAI sind die jeweiligen Anbieter der angebundenen Dienste.
