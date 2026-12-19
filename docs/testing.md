# Purple Prompt testen

[Einrichtung](setup.md) · [Datenschutz](../SECURITY.md) · [Zurück zur App](../README.md)

Die normalen Tests brauchen weder ein ChatGPT-Konto noch einen API-Schlüssel oder ein T3-Projekt. Der Build lädt die Abhängigkeiten über npm, Gradle und Maven. Für die optionalen Sprachtests weiter unten brauchst du einen eingerichteten Sprachdienst.

## Lokal prüfen

Starte im Stammverzeichnis mit Node.js ab 22.18, JDK 21, Android-Plattform 36, Build Tools 35.0.0 und 36.0.0 und Python 3.13.

```sh
(cd server && npm ci --ignore-scripts && npm test)
node --test deploy/setup.test.mjs
(cd android && ./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug)
python3 scripts/verify-apk.py android/app/build/outputs/apk/debug/app-debug.apk
```

| Prüfung | Was sie abdeckt |
| --- | --- |
| [Server](../server/test) | OAuth mit PKCE, MCP-Antworten, Kopplung, WebRTC-Verbindungsaufbau, Projektauswahl, Speicher für Hauptthreads, parallele Anfragen, Status und Auto-Settle. Tests verwenden lokale Gegenstellen und temporäre Daten. |
| [Android](../android/app/src/test/java/dev/t3talk) | Gesprächsablauf, falsche und doppelte Ereignisse, Sprachprotokolle, Standardprojekt, Jobzählung, Abschied, Mikrofon, Audiofokus, Gerätewechsel und Android-Oberfläche mit Robolectric. |
| [APK-Prüfung](../scripts/verify-apk.py) | Manifest, Assistenzrolle, Dienste, Sicherungsregeln, Netzwerkrichtlinien, native WebRTC-Bibliotheken für vier Architekturen, JNI-Symbole, 16-KiB-Alignment und Signatur. `--release` verlangt zusätzlich eine Release-Identität. |

Die Android-Testberichte stehen unter `android/app/build/reports/tests/testDebugUnitTest/`. Drei Tests laufen nur bei ausdrücklicher Auswahl. Einer verbraucht echtes Sprachkontingent, einer prüft den realen T3-Direktzugang und einer rendert die Demo. Die übrigen Oberflächentests erzeugen bereits Einzelbilder mit Beispieldaten unter `android/app/build/screens/`.

## Installer und fertiges Paket

`node --test deploy/setup.test.mjs` testet Erstinstallation, Update, Konflikte, Prüfmodus und Rückkehr zur vorherigen Version mit simulierten Systemdiensten. Mit `node scripts/verify-kit.mjs /pfad/zum/entpackten/Purple-Prompt` prüfst du ein erstelltes Linux-Paket. Dieser Test verwendet einen eigenen temporären Benutzerordner, einen lokalen HTTP-Dienst und simulierte Systembefehle. Er prüft die APK, den QR-Code, die Einmalkopplung, die Aktualisierung und den Widerruf eines Testzugangs. Die [Paketbauanleitung](voice-service.md#package-a-portable-release) beschreibt die Voraussetzungen.

## Android 15 mit nativem WebRTC

Der manuell gestartete [CI-Lauf](../.github/workflows/verify.yml) verwendet eine frische Linux-VM mit KVM. Er installiert eine Debug-APK und eine getrennte Test-App für die Beobachtung der Android-Fenster. Das Testgerät hat eine echte Android-Assistenzrolle. Eine [lokale WebRTC-Gegenstelle](../scripts/emulator-peer.py) liefert simulierte Sprachereignisse, Aufträge und einen konstanten 440-Hz-Ton. Mikrofon-Frames, WebRTC, Opus und der Datenkanal laufen über die native Bibliothek der App. Es gibt keine Verbindung zu einem produktiven T3 oder GPT-Live.

Zum Nachstellen eine **frische, entbehrliche x86-64-Linux-VM** mit Android-SDK, Kommandozeilenwerkzeugen, SDK-Lizenzen, KVM-Zugriff und freiem Emulator-Port 5554 verwenden. Das Skript erstellt `PurplePrompt_CI`, ändert Einstellungen im Emulator und leert dort die Daten der Debug-App.

```sh
python3.13 -m venv .venv
. .venv/bin/activate
python -m pip install --only-binary=:all: aiortc==1.17.2 numpy==2.5.5 aiohttp
(cd server && npm ci --ignore-scripts && npm run build)
(cd android && ./gradlew -PtalkUiProbe :app:assembleDebug :probe:assembleDebug)
scripts/run-emulator.sh
```

[Der Ablauf](../scripts/emulator-test.py) koppelt die App, wählt ein vom Serverstandard abweichendes Projekt, startet per Mikrofon und wiederholt den Start über die Android-Tastenfunktion. Er prüft das Umschalten zwischen Vollbild und schwebender Karte, die Zahl der Android-Instanzen, Stummschalten, die Empfangsverstärkung, die Zuordnung zum Hauptthread und eine erneute APK-Installation mit derselben Signatur. Bei der Verabschiedung wird die Wiedergabe absichtlich verzögert. Der Test misst die Zeit zwischen dem Ende des Tons und dem Auflegen. Ergebnisse liegen unter `android/app/build/emulator/`. Nur der Debug-Build mit `-PtalkUiProbe` stellt dem Test den Signalpegel bereit.

Der Emulator zeigt der Frontkamera eine grüne Karte mit einem weißen Quadrat und der Rückkamera eine violette Karte mit drei weißen Quadraten. Die Gegenstelle prüft, dass vor der Freigabe keine Bilder ankommen, decodiert anschließend die H.264-Bilder und prüft die automatisch gesendeten JPEGs mit derselben Funktion wie der Sprachdienst. Die Gegenstelle bestimmt die Farbe aus den empfangenen JPEGs. Die Bildbeschreibungen müssen nach dem Start und beiden Kamerawechseln in der Reihenfolge Grün, Violett, Grün als stille Aktualisierung im Gespräch eintreffen. Die Sprachbefehle kommen als synthetische Transkripte an. Nach dem Ausschalten müssen Video und Bildprüfungen enden und Audio weiterlaufen.

Für 0.9.4 wurden zusätzlich synthetische Bild- und Sprachdaten mit GPT-Live über ChatGPT getestet. Eine Gegenstelle übertrug drei H.264-Testkarten und nutzte dieselbe Bildprüfung wie der Dienst. Die Antworten nannten Grün mit einem, Orange mit zwei und Violett mit drei weißen Quadraten. Im Direktmodus las die Android-Gesprächslogik mit einer simulierten Kamera über dieselbe Live-Verbindung nacheinander 7248 und 6093 vor. Die erste Frage traf vor dem verzögerten Bildbefund ein. Die zweite Karte löste ohne Tastendruck eine stille Aktualisierung aus. Es entstand kein T3-Auftrag. Dieser Durchlauf prüft weder eine physische LED noch die Erkennungsqualität bei beliebigen Motiven. Für den separaten API-Modus prüfen automatisierte Tests die Videokonfiguration und den Verzicht auf zusätzliche JPEGs.

Mit `(cd android && TALK_DEMO=1 ./gradlew :app:testDebugUnitTest --tests dev.t3talk.HandsetTest.recordCameraDemo)` erzeugst du unter `android/app/build/camera-frames` sechs Sekunden des [Übergangs zur Kamera](../assets/purpleprompt-camera.mp4) bei 30 Bildern pro Sekunde. Der Test zeichnet die Android-Ansicht mit einem Testmotiv und simulierten Sprachpegeln. Die Tests prüfen außerdem eine verspätete erste Bildausgabe, kleine Displays, Querformat und deaktivierte Animationen.

Das Skript prüft außerdem die gemeinsame Projekt- und Threadauswahl sowie die formatierte Antwort und den Verlauf. Für die Android-Stimme übernimmt die getrennte Test-App die Rollen des Browsers, der Erkennung und der Sprachausgabe. Die MCP-Gegenstelle und alle Inhalte sind simuliert. Die App verbindet sich über Androids echte Dienstschnittstellen.

## Optional mit lokalem T3

Mit `(cd android && TALK_DIRECT_TEST=1 ./gradlew :app:testDebugUnitTest --tests dev.t3talk.direct.DirectIntegrationTest)` prüfst du als T3-Benutzer einen echten OAuth-Ablauf gegen die lokale T3-Installation. Der Test benötigt die T3-CLI. Er erstellt dafür eine eigene temporäre Freigabe, liest Metadaten und widerruft den Zugang anschließend. Es wird kein Agent gestartet.

## Optional mit echter Sprache

Der [Android-Integrationstest](../android/app/src/test/java/dev/t3talk/LiveIntegrationTest.kt) verwendet die Kotlin-Klassen für Gespräch, Aufträge und HTTPS. [Ein Python-Prozess](../scripts/rtc-peer.py) übernimmt auf Linux die WebRTC-Verbindung und spielt eine Mono-WAV mit 16 Bit PCM ab. Er öffnet kein Mikrofon. Der Test prüft empfangene Audio-Frames, den erwarteten Text und den Abschluss des Datenkanals. Er kann die Verständlichkeit am Handylautsprecher oder die Hardware-Echounterdrückung nicht beurteilen.

**Die folgenden Befehle verwenden echtes Sprachkontingent.** Mit `TALK_VOICE=api` fallen API-Kosten an. `main` und `lookup` verschicken das erkannte Diktat als echten Auftrag mit den konfigurierten Rechten. Verwende dafür ein Testprojekt ohne private Daten.

Führe die Tests als Benutzer des Sprachdienstes im gebauten Repository aus. Der [Teststarter](../scripts/test-live.mjs) erzeugt für jeden Aufruf ein eigenes Testgerät im lokalen `TALK_STATE`. Er übergibt den Zugang in einer temporären Datei mit Modus 0600 und widerruft ihn am Ende auch bei einem Testfehler. Falls die Maschine während des Tests ausfällt, kannst du verwaiste Einträge mit dem Namen `Purple Prompt · LiveIntegrationTest` in der [Geräteliste](../SECURITY.md#ein-gerät-entfernen) identifizieren und einzeln widerrufen.

```sh
. .venv/bin/activate
export TALK_PYTHON="$PWD/.venv/bin/python"
config="$HOME/.config/t3talk/env"
node --env-file="$config" scripts/test-live.mjs farewell Testprojekt /tmp/abschied.wav
node --env-file="$config" scripts/test-live.mjs metadata Testprojekt /tmp/status.wav Thread
```

Ersetze `Testprojekt` durch den genauen Namen in T3. Für `farewell` eignet sich „Vielen Dank, tschüss, bis später!“. Für `metadata` nutze „Wie viele Threads laufen jetzt gerade in T3 Code?“. Der letzte Parameter ist ein Textfragment, das in der gesprochenen Antwort vorkommen muss. Verwende einen Ausschnitt, der zum erwarteten Ergebnis passt. Eine anders formulierte, sachlich richtige Antwort kann den Test scheitern lassen.

Für `main` kann eine eigens für den Test angelegte `AGENTS.md` ein Prüfwort vorgeben. Die WAV fragt nach dem Wort, ohne es selbst zu nennen. Für `lookup` eignet sich eine kurze Auskunft, die genau eine Antwort ergibt.

```sh
node --env-file="$config" scripts/test-live.mjs main Testprojekt /tmp/pruefwort.wav Mohnblume
node --env-file="$config" scripts/test-live.mjs lookup Testprojekt /tmp/hauptstadt.wav Rom
```

`main` prüft, ob der Hauptthread anschließend in der Projektliste des Geräts verknüpft ist. `lookup` prüft Auto-Settle nach dem Auflegen. Die erzeugten Threads bleiben in T3. Optional legen `TALK_TEST_MODEL` und `TALK_TEST_EFFORT` das zu verwendende T3-Modell und seine Denkstufe fest.

Für zwei Anrufe mit identischer Geräte-ID kannst du stattdessen auf einem eigens gekoppelten Testzugang den Kotlin-Test zweimal mit `TALK_LIVE_TEST=1`, `TALK_TEST_MAIN=1`, `TALK_URL`, `TALK_TOKEN_FILE`, `TALK_TEST_PROJECT`, `TALK_PYTHON`, `TALK_WAV` und `TALK_EXPECT` starten. Verwende absolute Dateipfade. Die geschützte Token-Datei enthält nur den Gerätezugang des Testgeräts. Die zweite WAV fragt nach der vorherigen Antwort. Der Test vergleicht die Thread-IDs vor und nach dem Aufruf.

```sh
(cd android && ./gradlew :app:testDebugUnitTest --tests dev.t3talk.LiveIntegrationTest)
```

## Demobilder erzeugen

Die [deutsche Demo](../assets/purpleprompt-demo.mp4) und die [englische Demo](../assets/purpleprompt-demo-en.mp4) zeigen einen gespielten Ablauf mit der App-Oberfläche. Die Karte ist gezeichnet. Test-Audio steuert die Animation und ist im veröffentlichten Clip stumm.

[DemoRecording](../android/app/src/test/java/dev/t3talk/DemoRecording.kt) erwartet vier kurze Audiosignale unter `android/app/build/demo-input/`. Erzeuge sie aus eigenen oder synthetischen Beispielen. Das Format ist PCM, 24 kHz, ein Kanal, 16 Bit Little Endian ohne WAV-Kopf.

```sh
mkdir -p android/app/build/demo-input
for name in start confirm status done; do
    ffmpeg -i "$name.wav" -ac 1 -ar 24000 -f s16le "android/app/build/demo-input/$name.pcm"
done
(cd android && TALK_DEMO=1 ./gradlew :app:testDebugUnitTest --tests 'dev.t3talk.HandsetTest.record*Demo')
ffmpeg -framerate 30 -i 'android/app/build/demo-frames/%03d.png' -c:v libx264 \
    -pix_fmt yuv420p -movflags +faststart android/app/build/handset.mp4
```

Für die englische Version ersetze `demo-frames` durch `demo-frames-en`. Das ergibt die 14 Sekunden lange Hochkantansicht der App, ohne die seitlichen Titel der Social-Media-Videos. Der Renderer verwendet weder ein Nutzerkonto noch die Kamera oder ein Mikrofon.

## Auf einem echten Gerät prüfen

- Ein Kameragespräch mit einem Testmotiv beginnen. Die Freigabe erst ablehnen, dann erlauben. Die Kamera per Taste und Sprache wechseln und schließen. Beim Sperren, Stummschalten und Minimieren muss die Kamera ausgehen. Nach dem Zurückkehren bleibt sie aus. Bei einer Rückkamera mit Blitz auch den Lichtschalter testen und das Erlöschen beim Wechsel zur Frontkamera prüfen.
- Zwei deutlich unterschiedliche Karten mit Farben, Formen oder Ziffern zeigen. Ohne zusätzliche Bildtaste nach Farbe und Anzahl fragen. Den Wechsel während einer laufenden Prüfung und nach mehr als einer Minute wiederholen. Eine Live-Anzeige allein belegt keine Erkennung. Die richtige Antwort, eine verspätete Antwort und einen fehlenden Befund getrennt erfassen.
- Einen Anruf per App starten. Während der Wiedergabe dazwischenreden, die Lautstärke mit den Tasten ändern und die Sprachqualität bei normaler Lautstärke sowie mit Audio-Boost vergleichen.
- Die Assistenzrolle einstellen. Aus einer anderen App, aus Purple Prompt selbst und nach dem Auflegen erneut über die Hardwaretaste starten. Prüfen, ob die App nur einmal in der Übersicht steht.
- Zwischen Vollbild und Kompaktansicht wechseln. Prüfen, ob ein Appwechsel das Gespräch offen lässt und eine Navigationsansage die Stimme pausiert. Das Verhalten hängt davon ab, wie die andere App Audiofokus anfordert.
- Bluetooth oder Kopfhörer verbinden und trennen. Während eines Gesprächs stummschalten, eine Navigationsansage abwarten und kontrollieren, dass das Mikrofon stumm bleibt.
- Einen Auftrag starten, auflegen und erneut anrufen. Im selben Projekt auf die vorherige Antwort Bezug nehmen. In einem anderen Projekt muss ein eigener Verlauf erscheinen.
- „Tschüss“ sagen und den hörbaren Schluss der Antwort prüfen. In einem weiteren Anruf „Leg auf“ sagen und die sofortige Trennung prüfen.
