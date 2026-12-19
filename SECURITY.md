# Security and privacy

[Setup](docs/voice-service.md) · [Deutsch](#datenschutz-und-zugriff)

Purple Prompt is for a personal T3 environment. Keep the service on loopback behind private HTTPS. We recommend [Tailscale Serve](https://tailscale.com/kb/1312/serve). The installer does not publish your T3 MCP endpoint. Every paired phone shares the service’s T3 identity. The guided installer defaults to `full-access`. Choose `--access auto` or `--access approval-required` on the initial installation if preferred.

- **Pairing** uses a private, single-use, ten-minute link. The QR code is generated locally. A small script on the pairing page reads the URL fragment on the phone and prepares an explicit app link. The fragment is not sent by the browser in the HTTP request. The Android app confirms the server before exchanging the code over HTTPS. Treat the entire link and screenshots of the QR code like a password.
- **GPT-Live** receives call audio from Android over WebRTC. Audio captured while the call is connecting stays briefly in memory and is discarded on mute or hangup. The voice service brokers session setup and receives task transcripts, project selections and results. Codex manages ChatGPT credentials. The optional OpenAI API key belongs in the server’s private settings file.
- **Camera sharing** starts off. After you allow access and switch it on, video goes directly to OpenAI over WebRTC. Leaving the call screen, muting or ending the call stops new frames. Earlier images may remain in the current conversation. Choose touch-only controls to prevent nearby speech from starting or switching cameras.
- **Image checks on ChatGPT** use a separate path. On first use, including after an upgrade, choose whether to check images automatically. While sharing, this option checks the first view, significant changes and visual questions. With it off, you can still request individual checks or spoken updates. The phone compares thumbnails locally. Each check sends a JPEG via the paired service to a temporary Codex request without T3 tools. Up to six checks per minute use your ChatGPT allowance. Descriptions go back to Live. Purple Prompt does not save these images or send them to T3. The provider’s own data policies apply. [Details](docs/voice-service.md#share-the-camera)
- **Android voice** uses the recognition and text-to-speech services configured on the phone. Depending on the provider and language packs they can process speech online. With a paired service, text requests keep using that service. With direct T3 access the phone is its own OAuth client and sends requests to your selected MCP server.
- **Stored data** includes encrypted Android credentials, an encrypted project catalog cache for up to 24 hours, device preferences and main-thread references. T3 retains its usual messages, activity and project history. Auto-Settle keeps thread and run identifiers, mode and start time for up to 24 hours to resume pending checks. Settling preserves thread history. Purple Prompt saves no call recordings.
- **Update checks** contact the public GitHub Releases API only when you tap Check for updates. GitHub sees your IP address and a generic Purple Prompt user agent. The request contains no credentials, project information, service address or installed versions. A paired service reports its own version over a separate authenticated connection. The app compares versions locally.
- **Lost phone**. [Revoke the device](docs/voice-service.md#updates-and-device-access) on the voice service, or revoke a direct OAuth session in T3 Code under **Settings → Sharing & access**. Remove the phone from your private network. Revocation prevents new requests. A previously negotiated call or running T3 job can continue until stopped.

For a security report, use a private reporting channel. Keep credentials, actual conversation text, server addresses and device identifiers out of public issues and screenshots.

# Datenschutz und Zugriff

[Einrichtung](docs/setup.md) · [Testverfahren](docs/testing.md)

Purple Prompt ist für eine persönliche T3-Installation in einem privaten Netz ausgelegt. Alle gekoppelten Geräte arbeiten als derselbe T3-Benutzer. Der Dienst bietet keine Trennung zwischen mehreren Mandanten.

## Wer erhält welche Daten?

| Empfänger | Daten und Zweck |
| --- | --- |
| GPT-Live | Mikrofon, Sprachwiedergabe und optionales Kameravideo über WebRTC. Gesprächswünsche, Bildbeschreibungen, Ergebnisse und Rückfragen für die Sprachausgabe. |
| Bildprüfung über ChatGPT | Mit Freigabe automatisch beim Kamerastart, bei Motivwechseln und Bildfragen oder auf ausdrückliche Anforderung. Der Sprachdienst leitet bis zu sechs JPEG-Bilder pro Minute an temporäre Codex-Anfragen weiter. |
| Eigener Sprachdienst | Verbindungsangebot und Antwort für WebRTC, Gerätekennung, Anfragetext, Auswahl von Projekt und Modell, bei Bedarf ein kurzer Gesprächsausschnitt und Statusdaten. Der Dienst vermittelt das Gespräch und bekommt im normalen Betrieb keinen Audiostream. |
| T3 Code und die gewählten Agenten | Arbeitsaufträge, Antworten auf Rückfragen und projektbezogener Kontext. Die App überträgt keine Kamerabilder an T3. Die vom jeweiligen T3-Agenten benutzten Werkzeuge und Anbieter gelten auch für Sprachaufträge. |
| Android | Lokale Einstellungen, der verschlüsselte Gerätezugang und während des Gesprächs der Status in der Benachrichtigung. |

Die [Kamera](docs/setup.md#kamera-im-gespräch) bleibt bis zum Einschalten aus. Bei Sprachbedienung kann auch eine andere Stimme in der Nähe die Kamera einschalten. **Nur per Taste** verhindert das. Beim Verlassen der Gesprächsansicht, Stummschalten oder Auflegen endet die Bildübertragung. Frühere Bilder können Teil des laufenden Gesprächs bleiben. Purple Prompt speichert keine Kamerabilder.

Der Sprachdienst speichert pro gekoppeltem Gerät die Zuordnung von Projekt-ID zu Hauptthread-ID im Verzeichnis `TALK_STATE`. Das Handy speichert das Standardprojekt und die Option zur Projekterkennung in seinen lokalen Einstellungen. Die Zuordnungen sind eine Komfortfunktion. Jedes gekoppelte Gerät kann über denselben T3-Benutzer andere Projekte und Threads erreichen.

Purple Prompt schreibt keine eigenen Audioaufnahmen und kein dauerhaftes Gesprächsprotokoll. Sprachaufträge und Antworten liegen wie andere Threads im T3-Verlauf. Auto-Settle markiert erledigte Threads als abgelegt. Es löscht keine Inhalte. Für die Aufbewahrung bei den angebundenen Diensten gelten deren eigene Einstellungen und Bedingungen.

Die App nutzt die Assistenzrolle ohne den Inhalt des Vordergrundfensters oder Screenshots anzufordern. Die optionale Einblendung über anderen Apps zeigt Gesprächs- und Auftragsinformationen. Text aus der Zwischenablage wird ausschließlich nach Antippen einer Einfügen-Schaltfläche gelesen.

Der verschlüsselte Projektkatalog auf dem Handy ist bis zu 24 Stunden nutzbar. Der Puffer für die ersten gesprochenen Worte liegt nur im Arbeitsspeicher. Auto-Settle speichert für ausstehende Prüfungen bis zu 24 Stunden lang Thread-ID, Lauf-ID, Modus und Startzeit. Der Installer erzeugt QR-Codes lokal. Ein kleines Skript auf der Kopplungsseite liest das URL-Fragment ausschließlich im Browser aus.

Im Modus **Android-Stimme** können die eingerichteten Android-Sprachdienste Sprache online verarbeiten. Bei vorhandener Kopplung laufen Textaufträge weiterhin über den Dienst. Im Direktmodus meldet sich das Handy selbst bei T3 an. Widerrufe diesen OAuth-Zugang bei Geräteverlust unter **Settings → Sharing & access** in T3 Code.

## Drei getrennte Anmeldungen

1. **Handy am Sprachdienst.** Ein zufälliger Einmallink ist zehn Minuten gültig. Die App zeigt den Zielserver vor der Kopplung an. Der dauerhafte Gerätezugang wird auf dem Handy mit AES-GCM und einem Schlüssel aus dem Android Keystore verschlüsselt. Der Server speichert einen Hash für die Prüfung. Wer den gültigen Gerätezugang besitzt, kann den Dienst als dieses Gerät nutzen.
2. **Sprachdienst bei T3.** Der Dienst führt lokal die OAuth-Anmeldung mit PKCE über die T3-CLI aus. Das MCP-Token liegt im Zustandsverzeichnis des Dienstbenutzers. Für eigene HTTPS-MCP-Endpunkte wird `T3_MCP_TOKEN` benötigt.
3. **Sprachanbieter.** Codex verwaltet den ChatGPT-Login. Im alternativen API-Betrieb liest nur der Dienst den OpenAI-Schlüssel. Die App enthält keinen fest eingebauten Anbieter- oder T3-Zugang. Die Konto-Stimme ändert sich erst mit „Im ChatGPT-Konto übernehmen“.

## Ausführungsrechte

Der Betreiber wählt `T3_ACCESS`. `full-access` erlaubt es, neue Threads mit vollen Rechten im jeweiligen T3-Laufzeitkontext zu starten. `auto` und `approval-required` folgen den entsprechenden T3-Modi. Purple Prompt filtert keine Themen aus Diktaten. Die in T3 tatsächlich verfügbaren Werkzeuge, Agenten und Freigabewege hängen von der jeweiligen Installation ab.

Ein erkannter Sprachbefehl kann Dateien ändern und externe Aktionen anstoßen. Ein laufendes Gespräch kann auch andere Stimmen in der Umgebung hören. Stummschalten sperrt das Mikrofon. Auflegen beendet die Audioverbindung, bereits übergebene Aufträge laufen unabhängig weiter. Über „Auftrag stoppen“ kannst du den zugehörigen Lauf unterbrechen.

## Vertrauensgrenze am Proxy

Lasse Purple Prompt auf Loopback lauschen und stelle nur die private HTTPS-Route bereit. Wir empfehlen Tailscale. Die Caddy-Vorlage entfernt den Header `X-Talk-Handset` vor der Weiterleitung. Den Standard-MCP-Port brauchst du für das Handy nicht zu veröffentlichen.

Optional kann ein vertrauenswürdiger Proxy genau ein vorab identifiziertes Gerät für die erste Kopplung freischalten. Aktiviere `TALK_HANDSET_CLAIM=1` nur mit einer passenden Proxy-Regel und einem eigenen zufälligen `TALK_HANDSET_PROOF`. Der Proxy muss einen vom Client angelieferten Header immer verwerfen, die Geräteidentität am privaten Netzzugang verifizieren und nur bei Übereinstimmung den eigenen Wert setzen. Verwende keine vom Browser frei gesetzten IP-Header als Identitätsnachweis. Ein Client mit Zugang zum Loopback-Port befindet sich innerhalb dieser Vertrauensgrenze.

Nach der ersten Kopplung ist die Ersteinrichtung gesperrt. Weitere Geräte erhalten eigene Einmallinks. Die Option `reopen-handset` funktioniert erst, wenn alle Geräte widerrufen sind.

## Ein Gerät entfernen

Auf dem Handy ist das unter **Einstellungen → Kopplung aufheben** möglich. Bei Geräteverlust verwende auf dem Server die ID aus der Geräteliste.

```sh
node --env-file="$HOME/.config/t3talk/env" server/dist/src/admin.js devices
node --env-file="$HOME/.config/t3talk/env" server/dist/src/admin.js revoke GERÄTE_ID
```

Der Widerruf stoppt neue Zugriffe und entfernt die Hauptthread-Zuordnungen dieses Geräts aus dem Sprachdienst. Die Threads selbst verbleiben in T3. Ein bereits ausgehandelter WebRTC-Anruf kann bis zu seinem Ende weiterlaufen. Prüfe bei Bedarf auch die aktiven Threads in T3 und entferne ein verlorenes Gerät aus deinem privaten Netz.

## Veröffentlichung und Fehlerberichte

Bewahre Signaturschlüssel, Zugangsdaten, Kopplungslinks, private Servernamen, Zustandsdateien und Backups außerhalb des Repositorys auf. Verwende für öffentliche Builds keine persönliche `talkServer`-Vorgabe. Die beiliegenden Bilder und Videos verwenden ausschließlich Beispieldaten. Die in der Demo gezeigte Karte ist gezeichnet.

Melde mögliche Sicherheitsprobleme dem Betreiber oder Maintainer privat. Beschreibe Version, betroffene Funktion und Schritte zur Reproduktion mit Beispieldaten. Entferne Token, vollständige SDP-Daten, Arbeitsaufträge und private Gesprächsinhalte aus Berichten.
