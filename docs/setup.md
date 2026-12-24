# Purple Prompt einrichten

Purple Prompt ist eine inoffizielle Android-App speziell für T3 Code. Sie ist unabhängig von T3 Tools, Inc. und OpenAI. Keines der beiden Unternehmen betreut oder empfiehlt die App.

[Zurück zur App](../README.md) · [Sicherheit](../SECURITY.md) · [Tests](testing.md)

## Schnellstart direkt mit T3 + OpenAI API (empfohlen, ohne Sprachdienst)

Für das einfachste Setup brauchst du **keinen eigenen Purple-Prompt-Server**, kein Node.js und keinen Codex-Login:

1. **Android-App installieren:** Lade die signierte [`Purple-Prompt.apk`](https://github.com/ssalentin/purpleprompt/releases/latest/download/Purple-Prompt.apk) herunter und installiere sie auf Android 8 oder neuer.
2. **Direkt mit T3 Code verbinden:** Aktiviere in T3 Code unter **Settings → Sharing & access** den eingebauten MCP-Server und mache seine `/mcp`-Adresse privat per HTTPS erreichbar (z. B. über [Tailscale](https://tailscale.com/download) + Reverse Proxy oder T3 Connect — **nicht** öffentlich ins Internet). Tippe in der App auf **Purple Prompt einrichten**, gib die Adresse ins Textfeld ein oder tippe auf **Einfügen**, wähle **Mit T3 verbinden**, prüfe den Hostnamen und bestätige die Rechte im Browser (OAuth 2.1 + PKCE).
3. **OpenAI API-Schlüssel hinterlegen (optional, BYOK):** Nach der Browser-Anmeldung springt Purple Prompt direkt zurück zu Schritt 2. Erstelle bei OpenAI einen **Projekt-API-Schlüssel** (`sk-proj-…`, idealerweise mit Monatslimit — **keinen** Admin-Schlüssel `sk-admin-…`). Tippe auf **2. OpenAI API-Schlüssel hinterlegen** → **Prüfen & speichern**. Der Schlüssel landet verschlüsselt im Android Keystore, wird vorab kostenlos über `GET /v1/models/gpt-live-1.2` geprüft und schaltet sofort **GPT-Live 1.2** samt nativem Live-Video frei — oder tippe auf **Ohne Schlüssel fortfahren (Android-Stimme)** für reines Audio.

**Kosten & eingebaute Kontrolle:**
- Abgerechnet wird sekundengenau direkt bei OpenAI (**0,05 $/Min** aktives Audio mit 15 s Mindestbuchung zum Start, **+0,02 $/Min** nur bei aktiver Kamera, **0,02 $/Min** im optionalen Standby). Das Vorbereiten von Instant-Connect-Tickets (`/v1/live/connections`) ist **kostenlos**. Für kurze, prägnante Aufgabentitel sendet jeder delegierte T3-Auftrag im OpenAI-API-Modus zusätzlich eine winzige Hintergrundanfrage an `gpt-5.4-mini` (`store=false`, ~0,01 Cent pro Auftrag; Zugangsdaten werden ausgelassen und E-Mails/URLs/Tokens geschwärzt).
- Auf der Startseite und unter **Einstellungen → Kosten & Kontrolle** siehst du Tages-, 7-Tage- und Monatskosten sowie Audio-/Videominuten (pro Schlüssel oder gesamt). Du kannst Limits (Warnen / Vor Anruf bestätigen / API sperren mit Android-Stimme als Fallback), Auto-Auflegen bei Stille, optionalen Standby und Kamera-Erinnerungen einstellen.
- Hinweis zur Transparenz: OpenAI erlaubt `/v1/organization/costs` nur mit einem organisationsweiten Admin-Schlüssel (Projekt-Keys erhalten HTTP 403). Deshalb erfasst Purple Prompt aktive und pausierte Sekunden direkt aus den GPT-Live-Ereignissen (`session.usage.updated` / `session.closed`) plus lokaler Kamerazeit und bietet einen Direktlink zur OpenAI-Abrechnung.
- **Ohne API-Schlüssel** funktioniert die Direktverbindung kostenlos mit **Android-Stimme** (abwechselnd sprechen und zuhören).

## Alternative: Sprachdienst mit ChatGPT via Codex

Du hast T3 Code, mindestens ein Projekt, Codex CLI und einen systemd-Benutzerdienst auf Linux? Melde dich auf diesem Rechner mit dem Linux-Konto an, unter dem T3 läuft. Aktiviere in T3 Code unter **Settings → Sharing & access** den eingebauten MCP-Zugang. **Wir empfehlen [Tailscale](https://tailscale.com/download) auf Handy und Rechner.** Verbinde beide mit demselben Tailnet. Purple Prompt kann dann eine private HTTPS-Adresse über [Tailscale Serve](https://tailscale.com/kb/1312/serve) einrichten. Der T3-MCP-Port bleibt lokal.

```sh
curl -fL https://github.com/ssalentin/purpleprompt/releases/latest/download/Purple-Prompt-linux.tar.gz -o Purple-Prompt-linux.tar.gz &&
tar -xzf Purple-Prompt-linux.tar.gz &&
cd Purple-Prompt &&
./install.sh
```

1. Der Installer prüft das Paket, T3 und die Codex-Anmeldung. Falls erforderlich bietet er die Geräteanmeldung für ChatGPT an. Bestätige die vorgeschlagene private Adresse und die T3-Rechte. Die Vorgabe ist `full-access` für jedes gekoppelte Gerät.
2. Nach dem Start prüft der Installer die T3-Projekte, den lokalen Dienst, die HTTPS-Weiterleitung und den APK-Download. Bei einem Fehler erklärt er den nächsten Schritt. Ein fehlgeschlagenes Update stellt die vorherige Dienstversion wieder her.
3. Scanne den QR-Code mit der Handykamera. Lade die APK, installiere sie und kehre zu dieser Seite zurück. Wähle **Purple Prompt öffnen**, prüfe die Adresse und bestätige. Alternativ kopiere den Link und wähle in der App **Purple Prompt einrichten → Kopplungslink einfügen**.
4. Wähle dein Projekt aus und tippe auf das Mikrofon. Erlaube den Zugriff und frage „Welche Projekte habe ich in T3?“. Die Android-Assistenzrolle ist optional.

| Im entpackten Ordner | Zweck |
| --- | --- |
| `./install.sh --check` | Voraussetzungen und laufende Installation prüfen. Ändert keine Einstellungen und öffnet keinen Sprachanruf. |
| `./install.sh --pair` | Einen weiteren einmaligen Link und QR-Code für zehn Minuten erzeugen. Beides vertraulich halten. |
| `./install.sh --help` | Alle Optionen, unter anderem `--url` für einen vorhandenen privaten HTTPS-Proxy und `--access` für andere T3-Rechte. |
| `./install.sh` aus einem neuen Paket | Dienst aktualisieren und die vorhandene Konfiguration samt Kopplungen behalten. Danach die gleich signierte APK über der alten installieren. |

Damit ist die Einrichtung abgeschlossen. Die folgenden Abschnitte erklären die Optionen und die manuelle Installation. [Projekte und Gesprächsverlauf](#projekte-und-gesprächsverlauf) · [Fehlersuche](#wenn-etwas-hakt)

## Kamera im Gespräch

Die [Übersicht zu GPT-Live 1.2](live-1.2.md) erklärt die Unterschiede zwischen ChatGPT und der API, den Antwortbeginn, die Stimmen und die Videokosten.

Aktualisiere zuerst den Sprachdienst und dann die App auf **0.9.4**. Wähle **GPT-Live 1.2**. Tippe im Gespräch neben dem Mikrofon auf die Kamera. Wähle **Mit Sprache und Taste** oder **Nur per Taste** und erlaube den Kamerazugriff in Android. Beim ersten Start nach dem Update fragt die App auch bei bestehender Kamerafreigabe nach der automatischen Bildprüfung. Du kannst die Auswahl unter **Stimme & Gespräch → Kamera** ändern.

- **„Kamera an“** öffnet die Frontkamera. Mit **„Rückkamera an“**, **„Frontkamera an“**, **„Kamera wechseln“** oder dem Pfeilsymbol wechselst du die Seite. **„Kamera aus“** oder die Kamerataste beendet die Übertragung.
- Sobald das erste Bild da ist, öffnet sich der Sprachring und umrahmt die Vorschau. Die Linien reagieren weiter auf deine Stimme und die Antwort. Beim Ausschalten stoppt das Bild sofort. Der Ring zieht sich wieder zusammen. Sind Animationen in Android deaktiviert, wechselt die Ansicht direkt.
- Über das Lampensymbol neben dem Kamerawechsel oder mit **„Kameralicht an“** und **„Kameralicht aus“** steuerst du das Dauerlicht einer unterstützten Rückkamera. Die Taste wird gelb, sobald die Kamera das Licht bestätigt. Beim Wechsel zur Frontkamera und beim Beenden geht es aus.
- Das Video geht direkt an OpenAI. **Live** bestätigt die Übertragung. Die API rechnet zum Videotarif ab und nutzt den laufenden Videokanal für Bildfragen.
- Mit **Bilder automatisch prüfen** kannst du im ChatGPT-Modus direkt fragen, etwa „Was steht auf dem Schild?“. Die erste Prüfung dauert meist einige Sekunden. **Bild geprüft** zeigt an, dass eine aktuelle Beschreibung vorliegt. Beim Wechsel des Motivs oder der Kamera prüft die App erneut, solange die Kamera an ist. Beim Schwenken erscheint **Kurz ruhig halten**. Sobald das Bild stabil ist, geht die Prüfung selbstständig weiter.
- Das Handy vergleicht kleine Vorschaubilder lokal. Für eine Prüfung sendet es ein einzelnes JPEG über den gekoppelten Server an eine temporäre Codex-Anfrage. Maximal sechs Prüfungen pro Minute nutzen dein ChatGPT-Kontingent. Purple Prompt speichert die Bilder nicht und übergibt sie keinem Projekt. Kurze Ereignisse und kleine Details können entgehen.
- Tippe unten in der Vorschau auf den Bildstatus. **Bild prüfen** fordert gezielt ein Bild an. **Änderungen ansagen** oder **„Szene beobachten“** lässt dir Änderungen mitteilen, bis du die Ansagen beendest, die Kamera wechselst oder ausschaltest. **„Beobachtung aus“** beendet nur die Ansagen. Ohne Automatik startest du jede Prüfung oder Beobachtung selbst.
- **Kamera-Delegation:** Im **OpenAI-API-Modus** bleiben reine Bildfragen (z. B. „Was steht da?“) direkt in GPT-Live, während konkrete Aufgaben, Websuchen oder Bestätigungen zu etwas Gezeigtem auch ohne „T3, …“ direkt an T3 übergeben werden — inklusive des letzten gesprochenen Kamera-Kontexts als zitierte Beobachtungsdaten. Im **ChatGPT/Codex-Modus** beginnen Projektaufträge bei aktiver Kamera weiterhin mit **„T3, …“** und senden keine zusätzlichen Gesprächsauszüge.
- Stummschalten, Navigationsansagen, Verbindungsabbrüche, App-Wechsel, Kompaktansicht und Auflegen beenden die Übertragung. Sie startet nie selbstständig neu. Bereits übertragene Bilder können im laufenden Gespräch berücksichtigt werden. Ein neuer Anruf beginnt ohne diese Bilder.

<p align="center">
  <img src="../assets/screens/camera-off.webp" width="31%" alt="Kamerataste neben dem Mikrofon im Gespräch">
  &nbsp;&nbsp;<img src="../assets/screens/camera-consent.webp" width="31%" alt="Freigabe für Sprache oder Tastenbedienung">
  &nbsp;&nbsp;<img src="../assets/screens/camera-on.webp" width="31%" alt="Rückkamera mit simuliertem Testbild, bestätigtem Bildbefund und eingeschaltetem Kameralicht">
</p>

[In sechs Sekunden vom Sprachring zum Kamerabild und wieder zurück](../assets/purpleprompt-camera.mp4) · Android-Ansicht mit einem simulierten Testmotiv

## Android-Stimme als Alternative

**Mit bestehender Kopplung** wählst du zwischen Gesprächen **Einstellungen → Sprachmodus → Android-Stimme**. Damit übernimmt Android das Hören und Sprechen, während der erreichbare Sprachdienst weiterhin die Aufträge an T3 übergibt. Die Kopplung und die gespeicherten Hauptthreads bleiben erhalten. Im selben Menü wechselst du zu **GPT-Live** zurück.

**Ohne Sprachdienst** installierst du die [signierte APK](https://github.com/ssalentin/purpleprompt/releases/latest/download/Purple-Prompt.apk). Kopiere in T3 Code unter **Settings → Sharing & access** die vom Handy erreichbare **MCP URL** mit HTTPS und `/mcp` am Ende. Ein HTTPS-Endpunkt im Tailnet oder eine T3-Connect-Adresse ist geeignet. Wähle in der App **Purple Prompt einrichten**, füge die Adresse über das Textfeld oder **Einfügen** ein und tippe auf **Mit T3 verbinden → Im Browser anmelden**. Prüfe Adresse und Rechte und bestätige sie im Browser. Zurück in Schritt 2 kannst du **Ohne Schlüssel fortfahren (Android-Stimme)** wählen. Der Direktzugang ersetzt eine bisherige Kopplung auf diesem Gerät und verwaltet eigene Hauptthread-Zuordnungen. Er braucht keinen GPT-Live-Zugang.

Android hört nach jeder Antwort erneut zu. Jeder gesprochene Auftrag geht an T3, auch im Modus „No Project“. Der installierte Android-Sprachdienst kann Anfragen online verarbeiten. Bei Problemen mit der Live-Verbindung wechselt die App nicht selbstständig den Sprachanbieter.

## Was wo läuft

| Komponente | Aufgabe | Verbindung |
| --- | --- | --- |
| Android ab 8.0 | Mikrofon, Wiedergabe, Assistenzrolle, Bedienung und Darstellung | HTTPS zum eigenen Dienst, WebRTC zu GPT-Live |
| Purple Prompt auf Linux | Geräte koppeln, den Sprachanruf vermitteln, Aufträge zuordnen und Status lesen | Lauscht auf `127.0.0.1:9130` |
| T3 Code | Projekte, Agenten, Modelle und laufende Threads | Standard-MCP auf `http://127.0.0.1:3773/mcp` |
| Codex oder OpenAI API | GPT-Live-Sitzung für das Handy einrichten | Auf dem Server angemeldeter Codex oder API-Schlüssel |

Die beiden Loopback-Adressen beziehen sich auf den Server. Das Handy braucht nur den privaten HTTPS-Namen des Sprachdienstes und Internet für GPT-Live. Der offizielle [MCP-Zugang von T3 Code](https://t3.codes/docs/outside-agents) liefert Projekte und Thread-Operationen. Ein eigener T3-Connect-Client ist dafür nicht nötig.

## Manuelle Installation aus dem Quellcode

Die folgenden Schritte gehen von einer Linux-Installation aus. Starte T3 Code, öffne seine MCP-Einstellungen und aktiviere den Zugriff für externe Clients. Führe die Befehle im Stammverzeichnis des Klons als derselbe Benutzer aus, der T3 startet.

```sh
node --version
t3 --version
codex --version
codex login status
```

Node.js 22.18 oder neuer ist erforderlich. Für `TALK_VOICE=chatgpt` muss Codex bei ChatGPT angemeldet sein. Bei Bedarf `codex login` oder auf einem Server ohne Browser `codex login --device-auth` verwenden. Getestet wurden T3 Code 0.1.15 und Codex CLI 0.177.1. Die [Codex-Echtzeitschnittstelle](https://github.com/openai/codex/blob/rust-v0.177.1/codex-rs/app-server-protocol/src/protocol/v2/realtime.rs) ist experimentell.

```sh
(cd server && npm ci --ignore-scripts && npm run build)
mkdir -p "$HOME/.config/t3talk"
test -e "$HOME/.config/t3talk/env" || install -m 600 server/.env.example "$HOME/.config/t3talk/env"
```

Bearbeite die neue Datei. Hier ist ein Beispiel für ein privates Netz.

```dotenv
TALK_URL=https://talk.example.net
TALK_PORT=9130
TALK_VOICE=chatgpt
T3_ACCESS=full-access
T3_PROJECT=personal-assistant
T3_PROJECT_HINTS='{"infra":["Server","Deployment"],"web-shop":["Checkout","Webshop"]}'
```

| Option | Bedeutung |
| --- | --- |
| `TALK_URL` | Vom Handy erreichbare URL. Ein Pfad wie `https://home.example.net/talk` ist möglich. Der Proxy muss das Präfix vor dem Weiterleiten entfernen. |
| `T3_PROJECT` | Name oder ID des Standardprojekts. Ohne Angabe sucht der Dienst nach `personal-assistant`. Gibt es keinen Treffer, nimmt er das erste reguläre Projekt. Das Handy kann eine eigene Vorgabe speichern. |
| `T3_PROJECT_HINTS` | Optionale JSON-Zuordnung von Projektnamen zu gebräuchlichen Begriffen. Im Modus „Automatisch“ zählt der eindeutige Treffer. |
| `T3_MODEL` und `T3_PROVIDER` | Expliziter Standard für neue Threads. Ohne Vorgabe greift T3. In der App gewählte Modelle haben Vorrang. |
| `T3_EFFORT` | Optionale Denkstufe für das Standardmodell neuer Threads (`lowest`, `default` oder eine konkrete Stufe wie `low`). Die App-Auswahl hat Vorrang. |
| `T3_ACCESS` | `full-access`, `auto` oder `approval-required`. Die Vorlage nutzt `full-access`. Fehlt die Variable vollständig, gilt `auto`. |
| `T3_BIN` und `CODEX_BIN` | Absolute Programmpfade, falls die Programme nur über das interaktive Shell-Profil verfügbar sind. |
| `T3_MCP_URL` und `T3_MCP_TOKEN` | Am lokalen Standardendpunkt werden die OAuth-Zugangsdaten automatisch ausgehandelt. Ein anderer Endpunkt muss HTTPS und ein passendes Bearer-Token verwenden. |
| `TALK_STATE` | Standardmäßig `~/.local/state/t3talk`. Das Verzeichnis muss dem Dienstbenutzer gehören und darf kein symbolischer Link sein. |
| `TALK_APK` | Absoluter Pfad zu einer signierten APK. Ist er gesetzt, bietet die private Einrichtungsseite sie zum Download an. |
| `TALK_PREWARM` | Mit `0` die Vorbereitung des Codex-Hilfsprozesses ausschalten. Die Vorbereitung startet kein Gespräch. |
| `TALK_VOICE` | `chatgpt` für Codex oder `api` für die [OpenAI Live API](https://developers.openai.com/api/docs/guides/live-conversations). Nur im Modus `api` zusätzlich `OPENAI_API_KEY` auf dem Server setzen. |

## Dauerhafter Betrieb bei manueller Installation

Mit systemd und Node.js unter `/usr/bin/node` kopiert der Installer den gebauten Dienst ins Benutzerverzeichnis und aktiviert ihn.

```sh
deploy/install-user.sh
systemctl --user status t3talk.service
curl -fsS http://127.0.0.1:9130/healthz
```

Erwartet wird `{"ok":true}`. Das ist eine Erreichbarkeitsprüfung. Die Verbindung zu T3 wird beim Laden der Projekte geprüft. Ist Node an anderer Stelle installiert, passe `ExecStart` in der [Unit](../deploy/t3talk.service) vor der Installation an. Für Betrieb nach dem Abmelden muss der Benutzer-Dienst weiterlaufen dürfen. Prüfe das mit `loginctl show-user "$USER" -p Linger`. Alternativ lässt sich der Dienst ohne systemd starten.

```sh
node --env-file="$HOME/.config/t3talk/env" server/dist/src/index.js
```

## HTTPS im privaten Netz

Am einfachsten ist eine eigene HTTPS-Adresse, die nur dein privates Netz erreicht. Mit Tailscale kannst du einen im Tailnet erreichbaren Reverse Proxy verwenden. Die [Caddy-Vorlage](../deploy/Caddyfile.example) enthält nur die Weiterleitung. Lege auch DNS, TLS-Zertifikat, Bind-Adresse und Netzwerkregeln passend zu deinem Netz fest. Für eine vorhandene private Domain mit Pfadpräfix eignet sich dieser Abschnitt innerhalb ihres Caddy-Siteblocks.

```caddy
redir /talk /talk/ 308
handle_path /talk/* {
    reverse_proxy 127.0.0.1:9130 {
        header_up -X-Talk-Handset
    }
}
```

Setze im Beispiel `TALK_URL=https://home.example.net/talk`. Prüfe im Browser auf dem Handy, dass `https://home.example.net/talk/healthz` funktioniert. Verwende ein vom Gerät akzeptiertes Zertifikat. Lasse die beiden Loopback-Ports lokal.

Standardmäßig erzeugt nur das Verwaltungsprogramm einen Kopplungslink. Es gibt eine optionale Ersteinrichtung für ein bestimmtes Gerät, siehe [Vertrauensgrenze am Proxy](../SECURITY.md#vertrauensgrenze-am-proxy).

## Android installieren

Nutze JDK 21, das Android SDK mit Plattform 36 und Build Tools 35.0.0 sowie 36.0.0. Setze `JAVA_HOME` und `ANDROID_HOME`. Die Befehle setzen eine Linux-Umgebung mit passenden nativen SDK-Werkzeugen voraus.

```sh
(cd android && ./gradlew :app:assembleDebug)
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
```

Die Debug-App hat den Paketnamen `dev.t3talk.debug` und einen eigenen Geräteschlüssel. Bei gleichzeitig installierter Release-App kann ein Kopplungslink eine App-Auswahl auslösen.

### Signierte APK

Behalte dieselbe Signatur für alle Updates. Erzeuge für deine eigene Installation einmalig einen Schlüssel außerhalb des Repositorys. Sichere ihn und das Passwort separat. Ein verlorener Schlüssel verhindert Updates über eine vorhandene Installation.

```sh
umask 077
mkdir -p "$HOME/.config/t3talk/signing"
export TALK_KEYSTORE="$HOME/.config/t3talk/signing/android.p12"
export TALK_STORE_PASS_FILE="$HOME/.config/t3talk/signing/key.pass"
if [ ! -e "$TALK_KEYSTORE" ] && [ ! -e "$TALK_STORE_PASS_FILE" ]; then
    openssl rand -hex 32 > "$TALK_STORE_PASS_FILE"
    keytool -genkeypair -keystore "$TALK_KEYSTORE" -storetype PKCS12 \
        -alias t3talk -keyalg RSA -keysize 3072 -validity 10000 \
        -dname "CN=Purple Prompt Android" -storepass:file "$TALK_STORE_PASS_FILE"
fi
(cd android && ./gradlew :app:assembleRelease)
scripts/sign-apk.sh
```

Das Skript prüft Signatur, Manifest, WebRTC-Bibliotheken und Alignment. Die Dateien stehen anschließend unter `dist/Purple-Prompt.apk` und `dist/Purple-Prompt.apk.sha256`. Bei einem vorhandenen Schlüssel mit anderem Alias setze `TALK_KEY_ALIAS`, bei separatem Schlüsselpasswort zusätzlich `TALK_KEY_PASS_FILE`.

Für eine bereits bekannte Serveradresse kannst du beim Build `-PtalkServer=https://talk.example.net` übergeben. Die Adresse ist dann in der APK sichtbar. Für eine allgemein verteilbare APK lässt du die Option weg.

## Koppeln und aktualisieren

Beim Wechsel von T3 Talk zu Purple Prompt installierst du einmalig die [neue APK](https://github.com/ssalentin/purpleprompt/releases/latest/download/Purple-Prompt.apk) von Hand über die alte App. Version 0.8.0 folgt der GitHub-Weiterleitung bei der Updateprüfung nicht. Die Android-Paketkennung, der Systemdienst und die bisherigen Verzeichnisse bleiben erhalten.

Unter **Einstellungen → Updates → Nach Updates suchen** vergleicht die App ihre Version und die des gekoppelten Dienstes mit der aktuellen stabilen GitHub-Veröffentlichung. Beim Direktzugang genügt die APK. Dienste bis einschließlich 0.7.0 melden keine Versionsnummer. Bei unbekannter Version kannst du den Dienst mit dem aktuellen Linux-Kit aktualisieren. Die App öffnet die Release-Seite auf Wunsch und installiert nichts automatisch.

Mit dem Linux-Paket genügt `./install.sh --pair`. Für die manuelle Installation aus dem gebauten Quellcode gilt der folgende Befehl.

```sh
node --env-file="$HOME/.config/t3talk/env" server/dist/src/admin.js pair
```

Der Link ist zehn Minuten gültig und kann einmal verwendet werden. Öffne ihn auf dem Handy oder kopiere die Variante mit `#pair=` und tippe in der App auf „Kopplungslink einfügen“. Prüfe die angezeigte Adresse und bestätige. Purple Prompt liest die Zwischenablage nur, wenn du eine Einfügen-Schaltfläche betätigst.

Starte ein Gespräch und frage „Welche Projekte gibt es in T3?“. Wähle anschließend unter **Einstellungen → Digitaler Assistent** die Android-Assistenzrolle. Einige Hersteller haben eine zusätzliche Einstellung für den langen Druck auf die Einschalttaste. Die App bietet eine kompakte Ansicht über dem aktuellen Bildschirm. Für die schwebende Karte beim Wechsel zwischen Apps braucht Android die gesonderte Erlaubnis „Über anderen Apps einblenden“.

Bei einer manuellen Installation baust du für ein Update den Dienst erneut, führst `deploy/install-user.sh` aus und installierst die neue, gleich signierte APK über die bisherige App. Die Kopplung bleibt so erhalten. Laufende Auto-Settle-Beobachtungen werden im Arbeitsspeicher gehalten. Bei einem Dienstneustart bleiben noch nicht abgelegte Threads in T3 sichtbar.

## Projekte und Gesprächsverlauf

Tippe oben auf den Projektnamen, um **Projekt & Thread** zu öffnen. Unter **Projekte** wählst du das Projekt für diesen Anruf. **Offene Threads** zeigt zuerst die offenen Verläufe des aktuellen Projekts. Über die Projektleiste kannst du ein anderes Projekt oder **Alle Projekte** anzeigen. Ein Filter ändert das Gesprächsziel erst, wenn du einen Thread oder einen separaten Auftrag auswählst.

Tippe auf einen Titel zum Auswählen oder auf das Mikrofon daneben, um direkt weiterzusprechen. Während eines Gesprächs öffnet das Symbol rechts den Verlauf. Die Auswahl eines Threads gilt bis zum Auflegen. Der gespeicherte Hauptthread bleibt bestehen. Die Karte unten zeigt die Aufträge und ihren Fortschritt.

<p align="center">
  <img src="../assets/screens/default.webp" width="31%" alt="Ein Standardprojekt wählen">
  &nbsp;&nbsp;<img src="../assets/screens/automatic.webp" width="31%" alt="Automatische Erkennung mit Webshop als persönlicher Vorgabe">
  &nbsp;&nbsp;<img src="../assets/screens/history.webp" width="31%" alt="Den Hauptthread öffnen, neu beginnen oder wechseln">
</p>

### Aufträge auf dem Sperrbildschirm

Erlaube Benachrichtigungen für Purple Prompt und den Kanal **Sprachgespräche** auf dem Sperrbildschirm. Ziehe die laufende Meldung auf, um Arbeitsschritt, Modell, Auftrag und Anzahl der laufenden oder abgeschlossenen Aufgaben zu sehen. Bei verborgenen privaten Inhalten zeigt Android je nach Einstellung nur den Gesprächsstatus und die Anzahl oder blendet die Meldung ganz aus.

### Standardprojekt festlegen

1. Öffne das Zahnrad und tippe auf **Standardprojekt**.
2. Wähle **Servervorgabe** für das Projekt aus `T3_PROJECT` oder ein Projekt aus deiner Liste. Das Handy merkt sich die Auswahl auch für Anrufe über die Seitentaste.
3. Aktiviere bei Bedarf **Projektnamen erkennen**. Dann gilt zuerst der genannte Projektname oder ein passendes Stichwort aus `T3_PROJECT_HINTS`. Bei Rückfragen bleibt das letzte Projekt des Gesprächs aktiv. Zu Beginn des nächsten Anrufs gilt deine persönliche Vorgabe wieder.

Beispiel mit „Personal Assistant“ als Standard und aktiver Erkennung. „Was steht heute im Kalender?“ geht an Personal Assistant. „Prüf im Webshop den Build“ wechselt zum Webshop. „Und wie weit ist er?“ bleibt dort. Eine reine T3-Statusabfrage ändert diese Zuordnung nicht.

Die Projektliste lädt beim Öffnen, alle 30 Sekunden bei geöffneter Liste und bei der Rückkehr zur App neu. Wenn die Verbindung ausfällt, bleiben die letzte Liste und das Gespräch erhalten.

Sag „Wechsle zu Webshop“ oder „Ich möchte das Projekt wechseln“ und nenne auf Nachfrage das Projekt. Das funktioniert auch ohne automatische Erkennung. Fehlt der Name in der Liste, fragt die App T3 erneut. Bei einer Rückfrage kannst du den Namen wiederholen, ein Projekt antippen oder „Abbrechen“ sagen.

Warte auf die Bestätigung. Das Projektfeld leuchtet kurz violett auf und ein geöffneter Chat wechselt mit. Sprich jetzt deinen Auftrag. Bei einem neuen Projekt startet damit der Hauptthread. Laufende Aufträge im bisherigen Projekt bleiben erhalten.

Die Auswahl oben im Gespräch gilt nur bis zum Auflegen. Änderst du im laufenden Gespräch den Standard, greift die Änderung beim nächsten Anruf. Beim Update von 0.2 übernimmt die App die vorherige Projektauswahl als Ausgangswert. **No Project** schaltet die automatische Zuordnung aus.

### Im Projekt weiterarbeiten

Für jedes gekoppelte Gerät und jedes reguläre Projekt gibt es höchstens einen zugeordneten Hauptthread. Wenn du das erste Mal eine inhaltliche Frage stellst, startet Purple Prompt über `t3_thread_launch` einen Thread im Stammverzeichnis des T3-Projekts. Dein T3-Agent bekommt den erkannten Wortlaut. Er kann die Projektdateien lesen und folgt seinen üblichen Regeln für Repo-Anweisungen, etwa [AGENTS.md bei Codex](https://developers.openai.com/codex/guides/agents-md/). Welche Dateien und Anweisungen ein Agent lädt, hängt vom jeweiligen Anbieter, dem Arbeitsverzeichnis und dessen Kontextgrenzen ab.

Beim nächsten Anruf im gleichen Projekt sendet Purple Prompt neue Beiträge mit `t3_thread_send` in denselben Thread. Android und der Sprachdienst können dazwischen neu starten. GPT-Live bekommt die Ergebnisse und Rückfragen des Agenten. Die App lädt kein ganzes Repository in die Sprachsitzung. Im ChatGPT-Modus übergibt die App auch einen abgeschlossenen Redebeitrag, für den GPT-Live keinen eigenen Delegationsauftrag gesendet hat. Beim API-Zugang erfolgt die Übergabe über die Delegationsereignisse von GPT-Live.

| Ziel | Bedienung |
| --- | --- |
| Den aktuellen Verlauf ansehen | Tippe oben auf den Projektnamen, dann **Offene Threads → Hauptthread → Hauptthread öffnen**. |
| Einen bereits vorhandenen Verlauf nutzen | **Offene Threads → Hauptthread → Anderen Thread auswählen**. Öffne den gewünschten Auftrag und tippe auf **Als Hauptthread verwenden**. Ein vorhandener Thread behält seinen Arbeitsbereich und sein Modell. |
| Mit frischem Kontext starten | **Offene Threads → Hauptthread → Neuen Hauptthread beginnen**. Erst der nächste Auftrag erstellt den neuen Thread. Der bisherige bleibt in T3 erhalten. |
| Für diesen Anruf in einem fremden Thread sprechen | Öffne den Auftrag und tippe **Hier weitersprechen**. Mit dem Auflegen endet die vorübergehende Auswahl. |
| Einen separaten Auftrag starten | Sage „Schau parallel nach, was heute im Kalender steht“ oder wähle **Offene Threads → Separater Auftrag** im gewünschten Projekt. Nach diesem Auftrag gilt dein bisheriges Gesprächsziel wieder. |
| Frei sprechen | Wähle das T3-Projekt **No Project**. Für allgemeine Fragen antwortet GPT-Live. Konkrete Aufträge kann es weitergeben. Es entsteht kein fester Hauptthread. |

Wenn die Zuordnung auf einen inzwischen archivierten, gelöschten oder verschobenen Thread zeigt, öffne **Projektverlauf** und wähle einen anderen oder beginne neu. Nach einer neuen Gerätekopplung kannst du einen früheren Thread wieder auswählen.

### Aufträge und Auto-Settle

Die Startseite bezieht sich auf das aktuelle oder zuletzt geführte Gespräch. Zwei Meldungen zu demselben Lauf zählen als ein Auftrag. In **Alle Projekte** siehst du die T3-weite Aktivität. Unteragenten und Rückfragen werden getrennt ausgewiesen. Kurze Fragen wie „Wie viele Threads laufen gerade in T3?“ werden direkt über MCP beantwortet. Sie erzeugen weder einen neuen Thread noch einen Eintrag in der Auftragszählung.

Unter **Einstellungen → Auto-Settle** kannst du nur kurze Auskünfte, alle abgeschlossenen Einzelaufträge oder keine auswählen. Betroffen sind neu gestartete Nebenaufträge und Aufträge aus No Project. Hauptthreads und bestehende Verläufe bleiben erhalten. Vor dem Ablegen prüft der Dienst unter anderem auf Fehler, Rückfragen, weitere Beiträge und offene Hintergrundarbeit. Die Erkennung kurzer Auskünfte verwendet Sprachmuster. Bei unklaren Formulierungen kann ein Thread offen bleiben. Abgelegte Threads sind in T3 weiterhin vorhanden.

Der Sprachdienst merkt sich die Kennungen offener Prüfungen bis zu 24 Stunden, sodass er nach einem Neustart weiterprüfen kann. Im direkten Android-Zugang läuft diese Prüfung auf dem Handy und wird bei erneuter Verbindung fortgesetzt. Die ursprüngliche Frist bleibt erhalten.

### Titel und T3-Einstellungen

Die große Überschrift unten gehört zum aktuellen Auftrag. Im ChatGPT-Modus verwendet die App möglichst den abgeschlossenen Redebeitrag zur passenden Gesprächsrunde. Fehlt er oder nutzt du die OpenAI API, setzt sie die erkannten Textstücke zusammen. Bei der Android-Stimme nimmt sie den ersten nicht leeren Vorschlag der Spracherkennung. Was bei T3 ankam, kannst du im Auftrag unter **Verlauf** nachlesen.

Für die Überschrift entfernt der Dienst oder beim Direktzugang die App Füllwörter und kürzt lange Sätze an einer Wortgrenze. Wenn du bei einer Frage neu ansetzt, kann zunächst „Bericht prüfen“ erscheinen. Sobald der Agent im selben Auftrag etwa „Ich prüfe, ob der PDF-Bericht bereits erstellt wurde“ schreibt, kann die App daraus „Wurde der PDF-Bericht bereits erstellt?“ machen. Ohne passenden Zwischenstand bleibt der kurze Titel stehen. Die App übernimmt keine vermuteten Firmennamen aus der Antwort.

Das ändert nur die Anzeige und die gesprochene Statusauskunft. Die App korrigiert das Diktat für T3 nicht und ruft für den Titel kein weiteres Modell auf.

Unter **Offene Threads** siehst du die Threadnamen aus T3. Für neue Threads übergibt Purple Prompt einen vorläufigen Titel und fordert die automatische Titelvergabe über `t3_thread_launch` mit `generateTitle: true` an. Weitere Aufträge ändern den Threadnamen nicht. Für eine bestimmte Sprache kannst du in T3 Code 0.1.15 unter **Settings → Threads → Thread title instructions** optional „Schreibe den Titel in der Sprache der Anfrage. Verwende drei bis acht Wörter. Nenne Thema und Aufgabe ohne Anrede und Füllwörter.“ eintragen. Das kann auch andere Threads betreffen. Purple Prompt ändert diese Einstellung nicht.

### Stimme und Audio

Die Sprache ist anfangs Deutsch. Unter **Stimme & Gespräch** kannst du die Begrüßung und die Reaktionen beim Zuhören einstellen. Für Stil, Tempo und Stimmlage erhält das Modell Sprachvorgaben. Der genaue Klang variiert. Eine Vorschau einer Stimme ändert noch keine Einstellung. Im ChatGPT-Modus gilt die übernommene Stimme für das ganze ChatGPT-Konto. Beim API-Zugang wählst du Stimme und Live-Modell pro Sprachsitzung.

Über **Audio-Boost** hebst du die empfangene Stimme am Handylautsprecher um 3 oder 6 dB an. Wechselst du auf einen anderen Ausgang, entfällt die Verstärkung. Das tatsächlich hörbare Ergebnis hängt vom Gerät ab. Bei vorübergehendem Audiofokusverlust, etwa während einer Navigationsansage, pausieren Mikrofon und Ausgabe. Bereits stummgeschaltete Mikrofone bleiben anschließend stumm.

„Tschüss“ schließt das Mikrofon und lässt den gesprochenen Abschied ausklingen. „Leg auf“ und die rote Taste beenden die Verbindung sofort. T3 arbeitet nach dem Auflegen weiter.

## Wenn etwas hakt

Öffne **Einstellungen → Diagnose**. Dort siehst du die Mikrofonfreigabe und bei Android-Stimme die installierten Sprachdienste. **Verbindung prüfen** fragt die Projektliste neu ab, auch wenn die Startseite noch ältere Daten anzeigt. Bei GPT-Live über ChatGPT prüft die App zusätzlich, ob Codex die Stimmenliste abrufen kann. Es wird kein Gespräch gestartet, kein Ton aufgenommen und kein Auftrag gesendet. Die Diagnose testet weder die Audioqualität noch das Sprachkontingent oder einen API-Schlüssel.

Starte mit `./install.sh --check`. Bei „T3 sign-in available“ mit einem Fehler teste als Dienstbenutzer `t3 auth pairing list --json >/dev/null`. Kann die CLI den Pfad zur Richtliniendatei nicht prüfen, lass den Administrator gezielt das Durchquerungsrecht auf dem Verzeichnis und gegebenenfalls das Leserecht für die Richtliniendatei prüfen. Schlüsseldateien müssen privat bleiben.

| Symptom | Erste Prüfung |
| --- | --- |
| Keine Verbindung | Am Handy das private Netz aktivieren und `/healthz` öffnen. Domain, TLS-Zertifikat und Pfadpräfix kontrollieren. |
| Kopplungslink abgelaufen | Einen neuen Link erzeugen. Bei „Verbindung nicht freigegeben“ die Startseite im Browser auf dem vorgesehenen Gerät neu öffnen. |
| Projektverlauf fehlt | Dienst und APK mindestens auf 0.3 aktualisieren, ein reguläres Projekt auswählen und die Verbindung aktualisieren. |
| Keine Projekte | T3-MCP aktivieren, `T3_BIN` und Benutzerkonto des Dienstes kontrollieren. |
| Sprache startet nicht | Als Dienstbenutzer `codex login status` prüfen oder bei API-Betrieb den Schlüssel und Zugang zu GPT-Live kontrollieren. |
| App ist im Gespräch zu leise | Während der Wiedergabe die Anruflautstärke regeln, den Ausgang prüfen, dann „Audio-Boost“ zunächst auf +3 dB stellen. Bei Verzerrung die Stufe reduzieren. |
| Keine Karte nach dem Appwechsel | „Beim Appwechsel anzeigen“ aktivieren, die Systemeinstellung für die Einblendung prüfen und auf einem entsperrten Bildschirm testen. |
| Bedienung per Taste unzuverlässig | Die Rolle und die Gesteneinstellung prüfen. Nur die gewünschte Variante von Purple Prompt als Standard wählen. Manche Hersteller beschränken Hintergrundstarts. |
| Auftrag wartet | Im Verlauf die Rückfrage ansehen. In T3 vorgeschriebene Freigaben und geschützte Eingaben in T3 Code erledigen. |
