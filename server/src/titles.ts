import { normalize, type Project } from "./routing.js";

const labels: Record<string, string> = {
  "personal assistant": "Personal Assistant", "t3talk": "T3 Talk", "no project": "No Project",
};

function projectLabel(project: Project) {
  const clean = project.title.replace(/\s+/g, " ").trim();
  const label = labels[normalize(clean)] || clean;
  return Array.from(label).slice(0, 68).join("").trim();
}

// A main thread spans many topics and calls. Its stable label must not drift with the first question.
export function mainTitle(project: Project) {
  return "T3 Talk · " + projectLabel(project);
}

const filler = new Set((
  "a an the me you can could would please quickly check look up tell show what is there my for in on of at and " +
  "ah aeh aehm also einfach ich bitte du uns von die der diese dieser diesen das dem den des dann doch dir " +
  "ein eine einem einen einer einmal erst es etwas fuer gerne gleich gut hallo hast habe hey hier ich im in " +
  "ja jetzt kann kannst koenntest kurz lass mach mache mal mein meine meinen mir mich mhm nach na ne nee " +
  "noch nun nur ob oder okay ok parallel separat mal nebenbei raus sag sage schau schaue schon sehr sein " +
  "so und vor was welche welcher welchen wie wir soll wird zu zum zur ist sind hat da dazu auch dass dann bei " +
  "eigenen neuen neue thread projekt team auf aus mit pruefe pruef zeige zeig guck gib dies gerade grad bitte"
).split(/\s+/));

/** T3 generates the actual title asynchronously. Keep a useful, private fallback while it works
 * and on installations that have no working title provider. Never put a transcript excerpt,
 * a pasted URL, a long identifier, or the user's conversation context in the fallback. */
export function taskTitle(message: string, project: Project): string {
  const text = message.replace(/(?:https?:\/\/|www\.|[\w.%+-]+@)\S+|\S{25,}|\b\d{5,}\b/giu, " ");
  const clean = normalize(text);
  const day = /\buebermorgen\b/.test(clean) ? "übermorgen" : /\bmorgen\b/.test(clean) ? "morgen"
    : /\bheute\b/.test(clean) ? "heute" : /\bnaechste woche\b/.test(clean) ? "nächste Woche" : "";
  const time = day ? " für " + day : "";
  if (/\b(kalender|termine?|meetings?)\b/.test(clean)) {
    if (/\b(absagen|stornieren)\b|\bsag(?:e|st)?\b.*\bab(?: bitte)?$/.test(clean)) return "Termin absagen";
    if (/\b(verschieb\w*|verleg\w*)\b/.test(clean)) return "Termin verschieben";
    if (/\b(trag|trage|eintragen|anlegen|plane|erstelle|buch\w*)\b/.test(clean)) return "Termin einplanen" + time;
    return "Termine" + (time || " im Kalender");
  }
  if (/\b(wetter|regen|temperatur|wettervorhersage)\b/.test(clean)) return "Wettervorhersage" + time;
  if (/\b(un(gelesene|gelesenen)|neue|neuen) (e mails?|emails?|mails?|nachrichten)\b/.test(clean))
    return "Neue Nachrichten im Posteingang";
  if (/\b(zug|bahn|s bahn|ice|bus)\b/.test(clean) && /\b(verspaetung|abfahrt|wann|faehrt)\b/.test(clean))
    return "Abfahrten und Verspätungen" + time;
  if (/\b(threads?|treads?|threats?)\b/.test(clean) && /\b(aktiv\w*|laufen\w*|wie viele)\b/.test(clean))
    return "Aktive Threads in T3 Code";

  const seen = new Set<string>();
  const terms: string[] = [];
  for (const word of text.match(/[\p{L}][\p{L}\d-]*/gu) ?? []) {
    const key = normalize(word);
    if (key.length < 3 || filler.has(key) || seen.has(key)) continue;
    if (/^(?:installier\w*|einrichten|richte|reparier\w*|fix\w*|beheb\w*|erstell\w*|anlegen|schreib\w*|entwirf|bau(?:e|en)?|recherchier\w*|such(?:e|en)?|find(?:e|en)?|pruef(?:e|en)?|check|kontrollier\w*)$/.test(key)) continue;
    seen.add(key);
    terms.push(word);
  }
  // Prefer named subjects anywhere in the request over the first words a caller said.
  const subjects = terms.filter(word => /^\p{Lu}/u.test(word) && !/^(?:Können|Würden|Würdest|Danke|Zuerst)$/.test(word));
  const short = (subjects.length ? subjects : terms).slice(0, 3).join(" ");
  const subject = short ? short.replace(/^./u, letter => letter.toLocaleUpperCase()) : projectLabel(project);
  if (!subject) return "Sprachauftrag";
  const action = /\b(installier\w*|einrichten|richte)\b/.test(clean) ? "einrichten"
    : /\b(reparier\w*|fix\w*|beheb\w*)\b/.test(clean) ? "korrigieren"
    : /\b(erstell\w*|anlegen|schreib\w*|erstelle|entwirf|bau\w*)\b/.test(clean) ? "erstellen"
    : /\b(recherchier\w*|such\w*|find\w*)\b/.test(clean) ? "recherchieren"
    : /\b(pruef\w*|check\w*|kontrollier\w*)\b/.test(clean) ? "prüfen" : "";
  return action ? subject + " " + action : short ? subject : "Sprachauftrag · " + subject;
}
