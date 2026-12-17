import { type Model, type Project, type Thread, liveStatuses, normalize, projectFromSpeech } from "./routing.js";

type Topic = "threads" | "projects" | "models";
type Filter = "live" | "waiting" | "done" | "failed" | "open" | "settled" | "all";
type Query = { topic: Topic; filter: Filter; count: boolean; project?: Project; children: boolean };
type Page = { threads: Thread[]; total: number; nextCursor: number | null };
type List = (args: Record<string, unknown>) => Promise<Page>;

const active = /\b(?:laeuf\w*|lauf\w*|arbeiten|arbeitend\w*|aktiv\w*|running|active|in arbeit|in bearbeitung)\b/;
const done = /\b(?:fertig\w*|erledigt\w*|abgeschlossen\w*|beendet\w*|completed|done|finished)\b/;
const waiting = /\b(?:wart\w*|rueckfragen?|freigaben?|pending|waiting|queued|warteschlange)\b/;
const child = /\b(?:unteragenten?|sub ?agents?|subagenten?)\b/;
const threads = /\b(?:threads?|threats?|treads?|freds?|chats?|laeufe|auftraege|aufgaben|jobs?|agenten?|tasks?|agents?)\b/;
const t3 = /\b(?:t|tee|ti|tier) ?(?:3|drei|three)(?: ?(?:code|kode))?\b/g;
const count = /\b(?:wie ?viel(?:e|en)?|anzahl|zaehle|how many|number of|count)\b/;
const introduction = /^(?:(?:aehm?|mhm+|hm+|ach|so|ja|genau|dann|und|du|okay|ok|also|gut|bitte|mal|kurz|hey|hallo|noch|eben|mir|einmal|denn|kannst du|koenntest du|wuerdest du|magst du|sag|sage|sagen|zeig|zeige|zeigen|nenn|nenne|nennen|gib|gibst du|guck|schau|schaue|sieh|nach|pruef|pruefe|verrate|please|can you|tell me|show me) )*/;
const request = /^(?:wie ?viel\w*|welche\w*|wie steht es um|wie ist (?:der )?status|wie sieht es|was|wer|sind|laufen|warten|hat|hast du|gibt es|liste|alle|eine liste|die anzahl|anzahl|zaehle|status|uebersicht|einen? ueberblick|eine uebersicht|list|how many|what|which|are|count|number of)\b/;
const extraAction = /\b(?:und dann|und (?:bitte|starte|oeffne|stoppe|beende|lege|setze|analysiere|schicke?|sende|erstelle|fasse|recherchiere|aendere|such\w*|schreib\w*|bearbeite|sag\w*|erklaere?|zeige?|mach\w*|pruefe?)|anschliessend|ausserdem|danach|loesche?|schliesse?|abbrechen|starte\w*|stoppen|beenden|erstellen|erzeugen|schreiben|loeschen|aendern|senden|zusammenfassen|and then|then|delete|create|start|stop|cancel|send|change|update|build|fix|fork)\b/;

/** Only short standalone control-plane questions. Free-form work always keeps its original prompt. */
export function metadataQuery(text: string, projects: Project[], hints: Record<string, string[]> = {}): Query | undefined {
  if (text.length > 360 || /\?(?:\s+)\p{L}/u.test(text)) return;
  const source = normalize(text);
  // Keep the original text for dispatch. Repair speech homophones only when the other
  // half of a T3 status question is unambiguous. Never reinterpret an unrelated noun.
  let explicit = source.replace(t3, "t3");
  if (/\bt3\b/.test(explicit)) explicit = explicit.replace(/\b(?:triads?|trets?|treds?|threds?|threats?|freads?|frets?|thrads?)\b/g, "threads");
  else if (/\bthreads?\b/.test(explicit) && (active.test(explicit) || waiting.test(explicit) || done.test(explicit))) {
    explicit = explicit.replace(/\b(?:in|bei|auf) (?:dem |den )?i ?code\b/, "in t3");
  }
  // The ASR can join the subject to "laufen" or substitute a sport. Only normalize
  // a complete running-status query ending at T3. Never change a prompt sent to an agent.
  const status = /^(wie ?viele|welche) (?:threads?|threats?|treads?|threds?|treds?|triads?|triaths?|triathlons?) ?laufen (?:jetzt |gerade |grade |aktuell )*in t3$/.exec(explicit.replace(introduction, ""));
  if (status) explicit = status[1] + " threads laufen in t3";
  const inT3 = /\bt3\b/.test(explicit);
  const clean = explicit.replace(introduction, "").replace(/^(?:in |bei |auf )?t3 (?:bitte )?/, "")
    .replace(/^(?:nach |einmal )?(?:ob |denn )?(?=wie |welche |was )/, "")
    .replace(/^(liste .+) auf$/, "$1");
  if (!clean || extraAction.test(clean) || /\b(?:prozessor|cpu|prozess|linux|python|java|kubernetes|docker|discord|instagram|reddit|slack|twitter|email|gmail|social media|entwickeln|bauen|erstellung|verarbeiten|empfehlen)\b/.test(clean)) return;
  if (!request.test(clean) && !(/^(?:aktive|laufende|wartende|offene|abgeschlossene) (?:t3 )?threads?$/.test(clean))) return;
  const total = count.test(clean);
  const withChildren = child.test(clean);
  const threadTopic = threads.test(clean) || withChildren;
  const project = projectFromSpeech(text, projects, hints);
  const common = { filter: "all" as const, count: total, children: false };
  if (!threadTopic && /\b(?:projekte\w*|projects?)\b/.test(clean) &&
      !/\b(?:laufen|stand|darin|inhalt|gearbeitet|git|codebasis|dateien|technologien|verwend\w*|nutzen|erledigen)\b/.test(clean) &&
      /^(?:wie ?viele?|welche|liste|alle|die anzahl|anzahl|how many|list|what|which|gibt es|eine liste|eine uebersicht|einen ueberblick)\b/.test(clean) &&
      (inT3 || /^(?:(?:wie ?viele?|welche|liste|alle|gibt es) )(?:(?:meine|alle|verfuegbaren|hinterlegten|bekannten|aktiven|die|der) )*projekte(?: (?:gibt es|habe ich|hast du|siehst du|kennst du|hier|insgesamt|aktuell|gerade|sind|da|verfuegbar|eingerichtet|angelegt|registriert|auf|bitte))*$/.test(clean))) {
    return { topic: "projects", ...common };
  }
  if (!threadTopic && /\b(?:modelle|models)\b/.test(clean) &&
      (inT3 || /\b(?:zur verfuegung|auswaehlen|verfuegbar|installiert|nutzbar)\b/.test(clean)) &&
      !/\b(?:kosten|vergleich|besser|warum|gut|fuer mich|trainiert)\b/.test(clean)) {
    return { topic: "models", ...common };
  }
  if (!threadTopic && !(inT3 && /\b(?:was|wer)\b/.test(clean) && active.test(clean))) return;
  if (/\b(?:in diesem gespraech|in dieser unterhaltung|in diesem anruf|heute|gestern|seit|diese woche|letzte woche|letzten \d+ (?:tagen|stunden))\b/.test(clean)) return;
  if (!inT3 && !project && !withChildren && !/\b(?:threads?|treads?|threats?|freds?|chats?|agenten?|auftraege|jobs)\b/.test(clean)) return;
  if (!inT3 && !project && /\b(?:im|in|bei|auf|fuer)\b/.test(clean) &&
      !/\b(?:in (?:arbeit|bearbeitung|der warteschlange)|im moment|im hintergrund|auf eingabe|auf mich|auf eine freigabe)\b/.test(clean)) return;
  const filter: Filter = /\b(?:settled|abgelegt\w*)\b/.test(clean) ? "settled"
    : /\b(?:fehlgeschlagen\w*|fehlerhaft\w*|failed)\b/.test(clean) ? "failed"
    : active.test(clean) && waiting.test(clean) ? "live"
    : waiting.test(clean) ? "waiting" : done.test(clean) ? "done"
    : active.test(clean) || /\b(?:gerade|momentan|status|derzeit)\b/.test(clean) ? "live"
    : /\b(?:offen\w*|unsettled)\b/.test(clean) ? "open" : "all";
  if (filter === "all" && !inT3 && !project && !withChildren && !/\bthreads?\b/.test(clean)) return;
  if (filter === "all" && !total && !/\b(?:liste|alle|gibt es|anzahl|list|welche threads (?:gibt|habe|hast))\b/.test(clean)) return;
  return { topic: "threads", filter, count: total, project, children: withChildren };
}

// A short elided follow-up may refer to a T3 count from this call. Never carry the
// subject across conversations or turn a second instruction into a metadata lookup.
export function expandThreadCount(text: string) {
  return "Wie viele Threads " + normalize(text).replace(introduction, "");
}

export function threadCountFollowUp(text: string) {
  if (text.length > 110) return false;
  const core = normalize(text).replace(introduction, "");
  return /^(?:(?:wie ?viele?|welche|how many|which) )?(?:(?:davon|sind|sind es|gerade|jetzt|aktuell|momentan|noch|denn|auch|im moment|are|of those) )*(?:aktiv\w*|laufen\w*|wart\w*|offen\w*|abgeschlossen\w*|erledigt\w*|fertig\w*|fehlgeschlagen\w*|active|running|done|waiting)(?: (?:sind|davon|es|gerade|noch|jetzt|bitte))*$/.test(core);
}

export function isChild(t: Thread) {
  return t.relationshipToParent === "subagent" || (!!t.parentThreadId && !t.relationshipToParent);
}
export function waits(t: Thread) {
  return t.status === "waiting" || t.status === "queued" || !!t.pendingRequestCount || !!t.blockedOnThreadWait;
}

/** A listing may move as runs start and finish. Count each thread once across cursor pages. */
export async function collectThreads(request: (cursor: number) => Promise<Page>, exhaust: boolean) {
  let page = await request(0);
  const total = page.total;
  const rows = new Map(page.threads.map(t => [t.threadId, t]));
  let cursor = 0;
  while (exhaust && page.nextCursor != null && page.nextCursor > cursor) {
    cursor = page.nextCursor;
    page = await request(cursor);
    for (const t of page.threads) rows.set(t.threadId, t);
  }
  return { threads: [...rows.values()], total };
}

export function runningCounts(threads: Thread[]) {
  const ordinary = threads.filter(t => !isChild(t));
  const pending = ordinary.filter(waits);
  return {
    activeCount: ordinary.length - pending.length,
    waitingCount: pending.length,
    subagentCount: threads.filter(t => isChild(t) && !waits(t)).length,
  };
}
function names(rows: Thread[]) {
  return rows.length ? " " + rows.slice(0, 5).map(t => (t.title || "Thread").slice(0, 95) +
    (t.model ? " mit " + t.model : "")).join(". ") + (rows.length > 5 ? ". Und weitere." : ".") : "";
}

/** Read-only MCP. Counts refer to T3 projects, not the current phone conversation. */
export async function metadataAnswer(query: Query, projects: Project[], models: Model[], list: List) {
  const { topic, filter, count, project, children } = query;
  if (topic !== "threads") {
    const labels = topic === "projects" ? projects.map(p => p.title) : models.map(m => m.label);
    return "In T3 sind " + labels.length + (topic === "projects" ? " Projekte" : " Modelle") +
      " verfügbar." + (count ? "" : " " + labels.join(", ").slice(0, 1250));
  }
  const scope = project ? {projectId: project.id, allProjects: false} : {allProjects: true};
  const where = project ? "In " + project.title : "In T3";
  const live = filter === "live" || filter === "waiting";
  const options = live ? {statuses: liveStatuses} :
    filter === "done" ? {statuses: ["completed"]} : filter === "failed" ? {statuses: ["failed"]} :
    filter === "open" || filter === "settled" ? {settled: filter === "settled"} : {};
  const request = (cursor: number) => list({...scope, ...options, cursor, includeSubagents: live || children, limit: 100});
  const {threads: all, total} = await collectThreads(request, live || children);
  const subs = all.filter(isChild);
  const selected = children ? subs : all.filter(t => !isChild(t));
  const noun = children ? "Unteragent" : "Hauptthread";
  const plural = children ? "Unteragenten" : "Hauptthreads";
  if (!live) {
    const n = children ? selected.length : total;
    const label = {done: "abgeschlossen", failed: "fehlgeschlagen", open: "offen", settled: "abgelegt", all: "vorhanden"}[filter];
    return where + " " + (n === 1 ? "ist 1 " + noun : "sind " + n + " " + plural) + " " + label + "." +
      (count ? "" : names(selected));
  }
  const running = selected.filter(t => !waits(t));
  const waiting = selected.filter(waits);
  if (filter === "waiting") {
    return where + (waiting.length === 1 ? " wartet 1 " + noun : " warten " + waiting.length + " " + plural) +
      " auf Eingabe oder Ausführung." + (count ? "" : names(waiting));
  }
  const main = where + (running.length === 1 ? " läuft 1 " + noun : " laufen " + running.length + " " + plural) + ".";
  const more = waiting.length ? " " + waiting.length + (waiting.length === 1 ? " wartet." : " warten.") : "";
  const busySubs = subs.filter(t => !waits(t)).length;
  const waitingSubs = subs.length - busySubs;
  const related = children || !subs.length ? "" :
    (busySubs === 1 ? " Separat ist 1 Unteragent aktiv." : " Separat sind " + busySubs + " Unteragenten aktiv.") +
    (waitingSubs ? " " + waitingSubs + (waitingSubs === 1 ? " Unteragent wartet." : " Unteragenten warten.") : "");
  return main + more + related + (count ? "" : names(running));
}
