# Änderungen

[Einrichtung und Aktualisierung](docs/setup.md#koppeln-und-aktualisieren) · [English overview](README.en.md)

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
