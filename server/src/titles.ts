import { normalize, type Project } from "./routing.js";

const labels: Record<string, string> = {
  "personal assistant": "Personal Assistant", "t3talk": "T3 Talk", "purpleprompt": "Purple Prompt", "no project": "No Project",
};

function projectLabel(project: Project, limit = 68) {
  const clean = project.title.replace(/\s+/g, " ").trim();
  const label = labels[normalize(clean)] || clean;
  return Array.from(label).slice(0, limit).join("").trim();
}

const days = new Map(["heute", "morgen", "übermorgen", "diese Woche", "nächste Woche", "Montag", "Dienstag", "Mittwoch",
  "Donnerstag", "Freitag", "Samstag", "Sonntag", "Wochenende"].map(day => [normalize(day), day]));
const periods = new Map(["früh", "Vormittag", "Mittag", "Nachmittag", "Abend", "Nacht"].map(s => [normalize(s), s]));
const datePattern = new RegExp("\\b(" + [...days.keys()].join("|") + ")(?: (" + [...periods.keys()].join("|") + "))?\\b");

function requestedDay(clean: string) {
  // "Guten Morgen" is a greeting. "Heute Morgen" refers to today.
  const text = clean.replace(/\b(?:guten|am|jeden) morgen\b/g, " ");
  const [, date, period] = datePattern.exec(text) ?? [];
  const day = (days.get(date) ?? "") + (period ? " " + periods.get(period) : "");
  return {
    time: !day ? "" : day === "Wochenende" ? " fürs Wochenende" : " für " + day,
    when: !day ? "" : (/^[A-Z]/.test(day) ? " am " : " ") + day,
  };
}

function mealTitle(clean: string, { when, time }: ReturnType<typeof requestedDay>) {
  const meal = /\b(fruehstueck|fruehstuecken)\b/.test(clean) ? "Frühstück"
    : /\b(mittagessen|zu mittag)\b/.test(clean) ? "Mittagessen"
    : /\b(abendessen|abendbrot|zu abend)\b/.test(clean) ? "Abendessen" : "";
  if (!meal) {
    if (/\bwas essen wir\b/.test(clean) || /\bwas gibts?\b/.test(clean) && /\bzu essen\b/.test(clean))
      return "Was gibt’s" + when + " zu essen?";
    return;
  }
  if (/\b(wann|wie spaet|wie viel uhr)\b/.test(clean) && /\b(gibt|gibts|ist|fruehstuecken)\b/.test(clean))
    return "Wann gibt’s" + when + " " + meal + "?";
  if (/\bwo\b/.test(clean) && /\b(gibt|gibts|fruehstuecken)\b/.test(clean))
    return "Wo gibt’s" + when + " " + meal + "?";
  if (/\b(einkaufen|besorgen)\b/.test(clean)) return "Einkauf fürs " + meal + when;
  if (/\b(ideen?|vorschlaege|vorschlagen|alternativen?|empfiehlst)\b/.test(clean) ||
      /\b(kann ich|koennen wir|koennten?|soll(?:te)?n?)\b/.test(clean) &&
      /\b(essen|kochen|machen|fruehstuecken)\b/.test(clean))
    return "Ideen fürs " + meal + when;
  if (/\b(was gibt|was gibts|was essen wir|was wir essen|zu essen|was fruehstuecken wir)\b/.test(clean))
    return "Was gibt’s" + when + " zum " + meal + "?";
  if (/\bplan(?:e|en)?\b/.test(clean)) return meal + time + " planen";
}

// Match complete verb forms so e.g. "Checkout" and "Suchfunktion" remain subjects.
const actions: [RegExp, string][] = [
  [/^(?:installier(?:e|en)?|einrichten|richte?)$/, "einrichten"],
  [/^(?:reparier|fix|beheb|korrigier)(?:e|en)?$/, "korrigieren"],
  [/^(?:(?:erstell|schreib|bau)(?:e|en)?|anlegen|entwirf)$/, "erstellen"],
  [/^(?:(?:recherchier|such|find)(?:e|en)?|raussuchen)$/, "recherchieren"],
  [/^(?:(?:ueber)?pruef|check|kontrollier)(?:e|en)?$/, "prüfen"],
  [/^verbesser(?:e|n)?$/, "verbessern"],
  [/^(?:aender(?:e|n)?|anpassen)$/, "anpassen"],
  [/^verschieb(?:e|en)?$/, "verschieben"],
  [/^plan(?:e|en)?$/, "planen"],
  [/^vergleich(?:e|en)?$/, "vergleichen"],
  [/^erklaer(?:e|en)?$/, "erklären"],
  [/^(?:fass(?:e|en)?|zusammenfassen)$/, "zusammenfassen"],
];
const filler = new Set((
  "the you can could would please quickly look tell show what there for and " +
  "ach aeh aehm also einfach ich bitte uns von die der diese dieser diesen das dem den des dann doch dir " +
  "ein eine einem einen einer einmal erst etwas fuer fuers gerne gleich gut hallo hast habe hey hier " +
  "jetzt kann kannst koenntest kurz lass mach mache mal mein meine meinen mir mich mhm nach nee " +
  "noch nun nur oder okay parallel separat nebenbei raus sag sage schau schaue schon sehr sein " +
  "und vor was welche welcher welchen wie wir soll wird zum zur ist sind hat dazu auch dass bei " +
  "eigenen neuen neue thread projekt team auf aus mit zeige zeig guck gib dies gerade grad " +
  "sonst ausserdem danke zuerst denn beim vom guten gibt gibts eigentlich eben genau vielleicht uebrigens " +
  "wuerde wuerdest wuerden koennen koennte koennten moechte brauche wollte will geht ueber warum wieso " +
  "wann wieviel welches wer naechste woche zusammen sagen zeigen vielen dank frage pass " +
  "sieht nochmal genauer damit weiter kommt funktioniert wieder besonders muss moechtest nicht sie ihn ihr"
).split(/\s+/));
const article = /^(?:der|die|das|den|dem|des)$/;
const question = /^(?:wie|wann|was|wo|wer|warum|wieso|welche\w*|kannst|koenntest)$/;
const connector = /^(?:fuers?|von|vom|beim|bei|im|in|mit|auf|zum|zur|aus|ueber|nach|und|oder|der|des)$/;
const boundary = /[.,!?;:]/;
const titleLimit = 60;

function shortSubject(text: string, time: string) {
  const tokens = text.match(/\p{L}[\p{L}\d]*(?:-[\p{L}\d]+)*|[.,?!;:·]/gu) ?? [];
  const keys = tokens.map(normalize);
  // "Suche nach …" is a request, "die Suche" is its object.
  const verbs = keys.map((key, i) => article.test(keys[i - 1]) ? undefined
    : actions.find(([pattern]) => pattern.test(key))?.[1]);
  // Prefer the clause with the action. An initial capital alone is weak
  // evidence, especially before a comma ("Ehrlich gesagt, …").
  const comparison = keys.findIndex((key, i) => key === "zwischen" && keys[i - 1] === "unterschied");
  const verb = verbs.findIndex(Boolean);
  const action = comparison >= 0 ? "vergleichen" : verbs[verb];
  const cue = comparison >= 0 ? comparison : verb >= 0 ? verb : keys.findIndex(key => question.test(key));
  const from = cue < 0 ? 0 : tokens.slice(0, cue).findLastIndex(token => boundary.test(token)) + 1;
  const next = tokens.findIndex((token, i) => i > cue && boundary.test(token));
  const all = keys.flatMap((key, i) => !verbs[i] && key.length >= 3 && !filler.has(key) &&
    !days.has(key) && !(time && periods.has(key)) ? [i] : []);
  const local = all.filter(i => cue >= 0 && i >= from && (next < 0 || i < next));
  const candidates = local.length ? local : all;
  const nouns = candidates.filter(i => /^\p{Lu}/u.test(tokens[i]));
  const topics = nouns.length ? nouns : candidates;
  const start = topics.find(i => i > cue) ?? topics[0];
  if (start == null) return { action, subject: "" };
  // Keep a connected phrase including its preposition and article. A clause
  // boundary or a removed private value always breaks the phrase.
  const head = tokens[start].replace(/^./u, letter => letter.toLocaleUpperCase());
  let end = start + 1;
  if (connector.test(keys[end])) {
    end++;
    if (article.test(keys[end])) end++;
  }
  const tail = topics.includes(end) && keys[start] !== keys[end] ? " " + tokens.slice(start + 1, end + 1).join(" ") : "";
  const limit = titleLimit - (action ? action.length + 1 : 0);
  const subject = [head + tail + time, head + tail, head].find(s => Array.from(s).length <= limit);
  return { action, subject };
}

function safeRequest(message: string) {
  return message.replace(/\S+/gu, token =>
    token.length >= 25 || /https?:\/\/|www\.|@|\d{5}|=|\w+_\w+/iu.test(token) ? "·" : token);
}
const credentials = /\b(passwort|kennwort|password|pin|token|secret|api (?:key|schluessel))\b/;

const headingLimit = 64;
const groupedNumber = /\+?\b\d{1,6}(?: \d{1,6}){2,}\b/gu;
const preamble = /^[^,]{1,60} (?:gut|super|prima|perfekt), (?:nur|aber) /iu;
const leadIn = /^(?:ähm?|aehm?|hallo|hey|guten (?:morgen|tag|abend)|also|okay|ok|ja|gut|danke|vielen dank|ach so|alles klar|außerdem|ehrlich gesagt|und|bitte|nebenbei|parallel(?: dazu)?|please|thanks|well)(?:[\s,.!:]+|$)/iu;
const polite = /^(?:(?:kannst|könntest|würdest) du |(?:can|could|would) you )(?:(?:mir|uns|bitte|doch|einmal|mal|kurz|please|just|quickly) )*/iu;
const requestStart = /^(?:wie|was|wer|wo|wann|warum|wieso|welche\w*|kannst|könntest|würdest|prüfe?|ändere?|zeige?|suche?|erstelle?|schreibe?|erkläre?|vergleiche?|what|how|why|where|when|who|can|could|would) /iu;

const restart = /\b(?:der|die|das|den|dem|ein|eine|einen|einem),? (?:ähm?|aehm?|öhm?|also),? (?=(?:der|die|das|den|dem|ein|eine|einen|einem)[, ])|\b(?:the|an?),? (?:uh|um),? (?=(?:the|an?)[, ])/giu;
const repeatedStart = /^(\p{L}{1,15} \p{L}{1,15}),? (?:ähm?|aehm?|öhm?|uh|um),? \1 /iu;
const hesitation = /,? (?:ähm?|aehm?|öhm?|uh),?(?= |$)/giu;
const germanCheck = /^(?:wurden?|wird|werden|ist|sind|war|waren|hat|haben|ob) (?:(?:schon|bereits|denn|eigentlich|jetzt|heute) ){0,3}(?:der|die|das|ein|eine) (\p{L}[\p{L}-]{2,23})(?= |[?,!]|$)/iu;
const englishCheck = /^(?:has|have|is|are|was|were|did|whether|if) (?:the|an?) ([a-z][a-z-]{2,23})(?= |[?,!]|$)/iu;
const preserve = /\d|\b(?:nicht|nichts|nie|niemals|kein(?:e[nrms]?|s)?|ohne|weder|not|never|no|without)\b/iu;
const acronym = /(?:^| )[A-Z]{2,}(?=[ ,.!?-]|$)/u;
const qualifier = /^(?:für|bei|von|vom|zur|zum|for|from|about|ich meine|ich meinte|i mean) /iu;
const correction = /^(?:ich meine|ich meinte|i mean) (?:(?:der|die|das|den|the) )?(\p{L}[\p{L}\d-]{1,22})$/iu;
const namedQualifier = /^(?:für|bei|von|vom|zur|zum|for|from|about) (?:(?:der|die|das|den|the) )?(\p{L}{2,12}\d{1,4})(?:-\p{L}+)?$/iu;

// Only shorten a disrupted status question. A date, a product number or
// negation can change the question, so keep those sentences intact.
function checkTitle(text: string, next: string) {
  if (preserve.test(text) || acronym.test(text)) return;
  const question = text.replace(polite, "").replace(/^(?:sagen|prüfen|nachsehen|schauen|check|tell me),? /iu, "");
  const noun = germanCheck.exec(question)?.[1];
  const subject = englishCheck.exec(question)?.[1];
  const title = noun && /^\p{Lu}/u.test(noun) ? noun + " prüfen" : subject ? "Check " + subject : undefined;
  const corrected = correction.exec(next)?.[1];
  const name = corrected && /^\p{Lu}|\d/u.test(corrected) ? corrected : namedQualifier.exec(next)?.[1];
  return title && name ? name + " · " + title : title;
}

function spokenRequest(message: string) {
  const sentences = safeRequest(message.replace(groupedNumber, "·")).replace(/\s+/gu, " ").trim().split(/(?<=[!?]|[^\d]\.) /u)
    .map(sentence => {
      let text = sentence.replace(preamble, "");
      while (leadIn.test(text)) text = text.replace(leadIn, "");
      return text.replace(/[.!]+$/u, "");
    }).filter(text => /\p{L}/u.test(text));
  // "Die App stürzt ab. Kannst du das beheben?" – the first sentence carries the topic.
  const selected = sentences.find(s => (requestStart.test(s) || s.endsWith("?")) &&
    !/^(?:(?:das|es|dies) (?:bitte )?(?:beheben|machen|ändern|prüfen|reparieren)|(?:fix|check) (?:it|that))\??$/iu.test(s.replace(polite, ""))) ?? sentences[0];
  if (!selected) return { text: "" };
  const next = sentences[sentences.indexOf(selected) + 1] ?? "";
  const repaired = selected.replace(restart, "");
  const text = repaired.replace(repeatedStart, "$1 ").replace(hesitation, "");
  const disrupted = repaired !== selected || text !== selected && text.length > headingLimit || qualifier.test(next);
  const check = disrupted ? checkTitle(text, next) : undefined;
  return { text, check };
}

/** The call card describes one run, even when the thread has a different native title. */
export function callHeading(message: string): string {
  if (credentials.test(normalize(message))) return "Zugangsdaten";
  const request = spokenRequest(message);
  if (request.check) return request.check;
  let text = request.text;
  if (polite.test(text)) {
    text = text.replace(polite, "").replace(/^sagen,? /iu, "").replace(/\?$/u, "");
  }
  text = text.replace(/,? (?:bitte|please)(?=\??$)/iu, "").replace(/·(?: ·)*/gu, "…").trim();
  if (!/\p{L}/u.test(text)) return "Sprachauftrag";
  text = text.replace(/^./u, letter => letter.toUpperCase());
  if (text.length <= headingLimit) return text;
  return text.slice(0, headingLimit).replace(/ [^ ]*$/u, "")
    .replace(/ (?:vom|von|für|mit|der|die|das|den|dem|des|und|oder|im|in|am|auf|zum|zur)$/iu, "").replace(/[,;:]$/u, "") + "…";
}

/** Temporary thread name while T3 generates its own title. */
export function taskTitle(message: string, project: Project): string {
  const text = safeRequest(message);
  const clean = normalize(text);
  if (credentials.test(clean)) return "Zugangsdaten";
  if (message.search(hesitation) >= 0 || message.search(restart) >= 0 || /[?.!]\s/.test(message)) {
    const { check } = spokenRequest(message);
    if (check) return check;
  }
  const date = requestedDay(clean);
  const { time } = date;
  if (/\b(kalender|termine?|meetings?)\b/.test(clean)) {
    if (/\b(absagen|stornieren)\b/.test(clean) || /\bsag(?:e|st)?\b/.test(clean) && /\bab(?: bitte)?$/.test(clean))
      return "Termin absagen";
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

  const meal = mealTitle(clean, date);
  if (meal) return meal;
  const { action, subject } = shortSubject(text, time);
  if (subject) return action ? subject + " " + action : subject;
  if (/\b(sonst|warum|wieso|noch was|noch ?mal|wie sieht|weiter)\b/.test(clean)) return "Rückfrage";
  const label = projectLabel(project, titleLimit - (action ? action.length + 1 : "Sprachauftrag · ".length));
  if (!label) return "Sprachauftrag";
  return action ? label + " " + action : "Sprachauftrag · " + label;
}
