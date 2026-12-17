# Datenschutz und Zugriff

[Einrichtung](docs/setup.md) · [Testverfahren](docs/testing.md)

T3 Talk ist für eine persönliche T3-Installation in einem privaten Netz ausgelegt. Alle gekoppelten Geräte arbeiten als derselbe T3-Benutzer. Der Dienst bietet keine Trennung zwischen mehreren Mandanten.

## Wer erhält welche Daten?

| Empfänger | Daten und Zweck |
| --- | --- |
| GPT-Live | Mikrofon und Sprachwiedergabe über WebRTC, Gesprächswünsche sowie Ergebnisse und Rückfragen, die gesprochen werden sollen. |
| Eigener Talk-Dienst | Verbindungsangebot und Antwort für WebRTC, Gerätekennung, Anfragetext, Auswahl von Projekt und Modell, bei Bedarf ein kurzer Gesprächsausschnitt und Statusdaten. Der Dienst vermittelt das Gespräch und bekommt im normalen Betrieb keinen Audiostream. |
| T3 Code und die gewählten Agenten | Arbeitsaufträge, Antworten auf Rückfragen und projektbezogener Kontext. Die vom jeweiligen T3-Agenten benutzten Werkzeuge und Anbieter gelten auch für Sprachaufträge. |
| Android | Lokale Einstellungen, der verschlüsselte Gerätezugang und während des Gesprächs der Status in der Benachrichtigung. |

Der Talk-Dienst speichert pro gekoppeltem Gerät die Zuordnung von Projekt-ID zu Hauptthread-ID im Verzeichnis `TALK_STATE`. Das Handy speichert das Standardprojekt und die Option zur Projekterkennung in seinen lokalen Einstellungen. Die Zuordnungen sind eine Komfortfunktion. Jedes gekoppelte Gerät kann über denselben T3-Benutzer andere Projekte und Threads erreichen.

T3 Talk schreibt keine eigenen Audioaufnahmen und kein dauerhaftes Gesprächsprotokoll. Sprachaufträge und Antworten liegen wie andere Threads im T3-Verlauf. Auto-Settle markiert erledigte Threads als abgelegt. Es löscht keine Inhalte. Für die Aufbewahrung bei den angebundenen Diensten gelten deren eigene Einstellungen und Bedingungen.

Die App nutzt die Assistenzrolle ohne den Inhalt des Vordergrundfensters oder Screenshots anzufordern. Die optionale Einblendung über anderen Apps zeigt Gesprächs- und Auftragsinformationen. Text aus der Zwischenablage wird ausschließlich nach Antippen einer Einfügen-Schaltfläche gelesen.

## Drei getrennte Anmeldungen

1. **Handy am Talk-Dienst.** Ein zufälliger Einmallink ist zehn Minuten gültig. Die App zeigt den Zielserver vor der Kopplung an. Der dauerhafte Gerätezugang wird auf dem Handy mit AES-GCM und einem Schlüssel aus dem Android Keystore verschlüsselt. Der Server speichert einen Hash für die Prüfung. Wer den gültigen Gerätezugang besitzt, kann den Dienst als dieses Gerät nutzen.
2. **Talk-Dienst bei T3.** Der Dienst führt lokal die OAuth-Anmeldung mit PKCE über die T3-CLI aus. Das MCP-Token liegt im Zustandsverzeichnis des Dienstbenutzers. Für eigene HTTPS-MCP-Endpunkte wird `T3_MCP_TOKEN` benötigt.
3. **Sprachanbieter.** Codex verwaltet den ChatGPT-Login. Im alternativen API-Betrieb liest nur der Dienst den OpenAI-Schlüssel. Die App enthält keinen fest eingebauten Anbieter- oder T3-Zugang. Die Konto-Stimme ändert sich erst mit „Im ChatGPT-Konto übernehmen“.

## Ausführungsrechte

Der Betreiber wählt `T3_ACCESS`. `full-access` erlaubt es, neue Threads mit vollen Rechten im jeweiligen T3-Laufzeitkontext zu starten. `auto` und `approval-required` folgen den entsprechenden T3-Modi. T3 Talk filtert keine Themen aus Diktaten. Die in T3 tatsächlich verfügbaren Werkzeuge, Agenten und Freigabewege hängen von der jeweiligen Installation ab.

Ein erkannter Sprachbefehl kann Dateien ändern und externe Aktionen anstoßen. Ein laufendes Gespräch kann auch andere Stimmen in der Umgebung hören. Stummschalten sperrt das Mikrofon. Auflegen beendet die Audioverbindung, bereits übergebene Aufträge laufen unabhängig weiter. Über „Auftrag stoppen“ kannst du den zugehörigen Lauf unterbrechen.

## Vertrauensgrenze am Proxy

Lasse Talk auf Loopback lauschen und stelle nur die private HTTPS-Route bereit. Die Standardkonfiguration entfernt den Header `X-Talk-Handset` vor der Weiterleitung. Den Standard-MCP-Port brauchst du für das Handy nicht zu veröffentlichen.

Optional kann ein vertrauenswürdiger Proxy genau ein vorab identifiziertes Gerät für die erste Kopplung freischalten. Aktiviere `TALK_HANDSET_CLAIM=1` nur mit einer passenden Proxy-Regel und einem eigenen zufälligen `TALK_HANDSET_PROOF`. Der Proxy muss einen vom Client angelieferten Header immer verwerfen, die Geräteidentität am privaten Netzzugang verifizieren und nur bei Übereinstimmung den eigenen Wert setzen. Verwende keine vom Browser frei gesetzten IP-Header als Identitätsnachweis. Ein Client mit Zugang zum Loopback-Port befindet sich innerhalb dieser Vertrauensgrenze.

Nach der ersten Kopplung ist die Ersteinrichtung gesperrt. Weitere Geräte erhalten eigene Einmallinks. Die Option `reopen-handset` funktioniert erst, wenn alle Geräte widerrufen sind.

## Ein Gerät entfernen

Auf dem Handy ist das unter **Einstellungen → Kopplung aufheben** möglich. Bei Geräteverlust verwende auf dem Server die ID aus der Geräteliste.

```sh
node --env-file="$HOME/.config/t3talk/env" server/dist/src/admin.js devices
node --env-file="$HOME/.config/t3talk/env" server/dist/src/admin.js revoke GERÄTE_ID
```

Der Widerruf stoppt neue Zugriffe und entfernt die Hauptthread-Zuordnungen dieses Geräts aus dem Talk-Dienst. Die Threads selbst verbleiben in T3. Ein bereits ausgehandelter WebRTC-Anruf kann bis zu seinem Ende weiterlaufen. Prüfe bei Bedarf auch die aktiven Threads in T3 und entferne ein verlorenes Gerät aus deinem privaten Netz.

## Veröffentlichung und Fehlerberichte

Bewahre Signaturschlüssel, Zugangsdaten, Kopplungslinks, private Servernamen, Zustandsdateien und Backups außerhalb des Repositorys auf. Verwende für öffentliche Builds keine persönliche `talkServer`-Vorgabe. Die beiliegenden Bilder und Videos verwenden ausschließlich Beispieldaten. Die in der Demo gezeigte Karte ist gezeichnet.

Melde mögliche Sicherheitsprobleme dem Betreiber oder Maintainer privat. Beschreibe Version, betroffene Funktion und Schritte zur Reproduktion mit Beispieldaten. Entferne Token, vollständige SDP-Daten, Arbeitsaufträge und private Gesprächsinhalte aus Berichten.
