export interface DefaultModel {
  provider: string;
  model: string;
  options?: Record<string, string | number | boolean>;
}
export interface Project { id: string; title: string; defaultModel?: DefaultModel }
export const noProject = (p: Project) => normalize(p.title) === "no project";
export interface Choice { id: string; values: string[]; default?: string }
export interface Model { provider: string; model: string; label: string; options?: Choice[] }

export const DEFAULT_EFFORT_LOWEST = "lowest";
export const DEFAULT_EFFORT_PROJECT = "default";

const PRIMARY_EFFORT_IDS = new Set(["thought_level", "reasoningEffort", "effort"]);
const META_EFFORTS = new Set(["auto", "default", "t3:default", "inherit"]);
const EFFORT_RANKS: Record<string, number> = {
  none: 0, off: 0,
  minimal: 1, min: 1,
  low: 2,
  normal: 3, medium: 3, med: 3, balanced: 3,
  high: 4,
  xhigh: 5, very_high: 5,
  max: 6,
  ultra: 7, ultrathink: 7,
  persistent: 8,
};

function effortRank(value: string): number | undefined {
  return EFFORT_RANKS[value.trim().toLowerCase()];
}

export function isMetaEffort(value: string): boolean {
  return META_EFFORTS.has(value.trim().toLowerCase());
}

export function effortOptions(options?: Choice[]): Choice[] {
  if (!options?.length) return [];
  const valid = options.filter(o => o.values?.length && o.values.every(x => typeof x === "string"));
  const primary = valid.filter(o => PRIMARY_EFFORT_IDS.has(o.id));
  if (primary.length) return primary;
  const variant = valid.filter(o => o.id === "variant" && o.values.some(v => effortRank(v) !== undefined));
  return variant;
}

export function lowestEffort(values: string[]): string | undefined {
  const concrete = values.filter(v => v.trim() && !isMetaEffort(v));
  if (!concrete.length) return undefined;
  let best: string | undefined;
  let bestRank = Number.POSITIVE_INFINITY;
  for (const level of concrete) {
    const rank = effortRank(level);
    if (rank !== undefined && rank < bestRank) {
      bestRank = rank;
      best = level;
    }
  }
  return best ?? concrete[0];
}

export function resolveDefaultEffort(policy: string | undefined, values: string[]): string | undefined {
  const clean = policy?.trim();
  if (!clean || clean.toLowerCase() === DEFAULT_EFFORT_PROJECT || !values.length) return undefined;
  if (clean.toLowerCase() === DEFAULT_EFFORT_LOWEST) return lowestEffort(values);
  const exact = values.find(v => v.toLowerCase() === clean.toLowerCase());
  if (exact) return exact;
  const targetRank = effortRank(clean);
  if (targetRank === undefined) return undefined;
  const concrete = values.filter(v => v.trim() && !isMetaEffort(v));
  let best: string | undefined;
  let bestDiff = Number.POSITIVE_INFINITY;
  let bestRank = Number.POSITIVE_INFINITY;
  for (const level of concrete) {
    const rank = effortRank(level);
    if (rank === undefined) continue;
    const diff = Math.abs(rank - targetRank);
    if (diff < bestDiff || (diff === bestDiff && rank < bestRank)) {
      bestDiff = diff;
      bestRank = rank;
      best = level;
    }
  }
  return best;
}
export interface Thread {
  threadId: string; projectId: string; title: string; model: string; status: string;
  relationshipToParent?: "fork" | "subagent" | null; blockedOnThreadWait?: boolean;
  activeRunId?: string | null; latestRunId?: string | null; link?: string | null;
  pendingRequestCount?: number; updatedAt?: string; createdAt?: string; parentThreadId?: string | null;
  pendingBackgroundTasks?: Array<{ description?: string; childThreadId?: string }>;
}
export type Target = { projectId: string; threadId?: string };

export const liveStatuses = ["preparing", "queued", "starting", "running", "waiting"];
export const isLive = (status: string) => liveStatuses.includes(status);

export function normalize(text: string) {
  return text.toLowerCase().replace(/ä/g, "ae").replace(/ö/g, "oe").replace(/ü/g, "ue")
    .replace(/ß/g, "ss").normalize("NFKD").replace(/\p{M}/gu, "")
    .replace(/[^\p{L}\d]+/gu, " ").trim();
}

function words(text: string) {
  return normalize(text).split(" ").filter(t => t.length >= 3);
}
const ordinary = new Set("der die das den dem ein eine einen einer von zum und mit auf nach bei fuer aus eine bitte ist sind was wie kann kannst aktuelle neuen thread projekt habe ueber".split(" "));

/** Most specific spoken project name wins. Preserve the original utterance for T3. */
export function projectFromSpeech(text: string, projects: Project[], hints: Record<string, string[]> = {}) {
  const spoken = " " + normalize(text) + " ";
  // Bound both sides so a project like "market" does not match "supermarket".
  const joined = (term: string) => {
    let candidate = "";
    const tokens = spoken.trim().split(" ");
    for (let i = 0; i < tokens.length; i++) {
      candidate = "";
      for (let j = i; j < tokens.length && candidate.length < term.length; j++) {
        candidate += tokens[j];
        if (candidate === term) return true;
        if (!term.startsWith(candidate)) break;
      }
    }
    return false;
  };
  let best: Project | undefined;
  let score = 0;
  let ambiguous = false;
  for (const p of projects) {
    const name = normalize(p.title);
    const compact = name.replaceAll(" ", "");
    if (!name || name === "no project") continue;
    let s = spoken.includes(" " + name + " ") ? 200 + name.length :
      compact.length >= 4 && joined(compact) ? 180 + compact.length : 0;
    for (const [title, terms] of Object.entries(hints)) {
      if (title !== p.id && normalize(title) !== name) continue;
      for (const t of terms.map(normalize)) {
        if (t && spoken.includes(" " + t + " ")) s = Math.max(s, 80 + Math.min(t.length, 75));
      }
    }
    for (const part of words(name)) {
      if (part.length >= 4 && !ordinary.has(part) && spoken.includes(" " + part + " ")) s += part.length;
    }
    if (s > score) { best = p; score = s; ambiguous = false; }
    else if (s > 0 && s === score) ambiguous = true;
  }
  return ambiguous ? undefined : best;
}

export function matchThread(text: string, threads: Thread[]) {
  const tokens = new Set(words(text).filter(w => !ordinary.has(w)));
  const matches = threads.map(t => ({
    thread: t, hits: [...new Set(words(t.title))].filter(w => tokens.has(w) && !ordinary.has(w)).length,
  })).filter(x => x.hits).sort((a, b) => b.hits - a.hits);
  if (!matches.length || matches[0].hits === matches[1]?.hits) return undefined;
  return matches[0].thread;
}

export function wantsStatus(text: string) {
  const clean = normalize(text);
  // A generic question about film, entertainment or the local machine is not a T3 status request.
  if (/\b(?:kino|fernsehen|radio|netflix|tv|spotify|prozesse|linux|computer|cpu|docker|kalender)\b/.test(clean)) return false;
  // A multi-part request belongs to the project agent. Never swallow a second action.
  if (/\b(?:und (?:dann|bitte|mach|pruef|sende|starte|erstelle|finde|suche|erledige|schick|lass|aendere|beende|bau)|danach|anschliessend|ausserdem|zusaetzlich)\w*\b/.test(clean)) return false;
  if (/^wie (?:ist|steht) (?:der stand|der status|es um) (?:von |mit |bei |in |der |dem |des )/.test(clean) &&
      !/\b(?:auftrag|thread|aufgabe|agenten|job|projekt|t3|lauf|build|letzten|aktuell)\b/.test(clean)) return false;
  return /^(?:(?:und|bitte|sag mir|zeig mir|hey|okay|ok|kannst du mir (?:sagen|zeigen)) )*(?:(?:was|wer) (?:laeuft|arbeitet|ist (?:noch )?aktiv)(?= (?:noch|gerade|aktuell|derzeit|momentan|parallel|bei|in|im|an|auf t3|jetzt|denn|so)|$)|welche (?:auftraege|threads|agenten|aufgaben) (?:laufen|arbeiten|sind (?:noch )?(?:aktiv|offen))|wie (?:ist|steht) (?:es um|der stand|der status|es damit)|wie weit (?:ist (?:der auftrag|der agent|das projekt)|bist du|sind (?:wir|die agenten))|gib mir (?:ein|den) (?:status|zwischenstand)|ist (?:er|sie|es|das|der auftrag) (?:schon )?fertig|status(?:update)?$|what s running|what is running)\b/.test(clean);
}

export function explicitNew(text: string) {
  return /\b(?:(?:neue[rsnm]?|separate[rsnm]?|weitere[rsnm]?|parallel(?:e[rsnm]?)?|andere[rsnm]?) (?:thread|auftrag|aufgabe|agent|thema|chat)|unabhaengig davon|ausserdem|zusaetzlich|nebenbei|new thread|in parallel)\b/.test(normalize(text));
}

/** Explicitly separate work only. "Kann der Build parallel laufen?" is a question for the main thread. */
export function separateJob(text: string) {
  const spoken = normalize(text);
  if (/\b(?:nicht|kein|keine|keinen|keinem|ohne|not|don t|no) (?:noch |einen? )?(?:separat\w*|nebenbei|eigen\w*|neu\w*|parallel\w*)\b/.test(spoken)) return false;
  return /\b(?:(?:neue[rsnm]?|separate[rsnm]?|eigene[rsnm]?|weitere[rsnm]?|parallele[rsnm]?) (?:thread|auftrag|aufgabe|agent|chat)|unabhaengig davon|in einem anderen thread|new thread|separate (?:task|thread)|as a side task)\b/.test(spoken) ||
    /^(?:(?:und|bitte|mach|mache|das|noch|mal|doch|kannst du|starte|pruefe?|recherchiere?|schau|erledige|suche?|frag|lass|auch|dazu|jetzt) )*(?:nebenbei|parallel(?: dazu)?|separat|in parallel)\b/.test(spoken);
}

export function continuation(text: string) {
  return /^(?:und|aber|ja|nein|ok|okay|dann|dazu|nutze (?:dafuer|stattdessen)|mach (?:das|es|damit|weiter)|weiter|ergaenze|korrigiere|aendere|stattdessen|ich meinte|ich meine|warum|wieso|was bedeutet|was heisst|wie meinst|wie sieht es damit|kannst du (?:das|ihm|ihr)|kannst du (?:die|den) (?:gleiche|selbe|vorige|letzte)|sag (?:ihm|ihr|dem)|gib (?:ihm|ihr)|schick (?:ihm|ihr)|frag (?:ihn|sie)|bitte (?:noch|auch|stattdessen|damit)|in (?:dem|diesem|demselben) thread|in dem chat|yes|no|also|actually|continue)\b/.test(normalize(text));
}

export function wantsStop(text: string) {
  return /^(?:bitte )?(?:stopp(?:e)?|beende|unterbrich|brich) (?:bitte )?(?:den |die |das |meinen? |diesen? )?(?:laufenden? |letzten? |aktuellen? )?(?:auftrag|aufgabe|thread|agenten?|lauf|job)(?: (?:jetzt|bitte|ab))*$/.test(normalize(text));
}

export function wantsProjectList(text: string) {
  return /^(?:welche (?:t3 )?projekte (?:gibt es|habe ich|hast du|sind (?:da|verfuegbar))|(?:liste|zeig mir|nenne mir) (?:alle |meine |die )?(?:t3 )?projekte)(?: (?:auf|in t3|bitte))*$/.test(normalize(text));
}


/** Recognize explicit thread navigation. Free-form work stays with the T3 agent. */
export function namedThreadCommand(text: string) {
  const cleaned = text.trim().replace(/^(?:bitte |kannst du (?:bitte )?)/i, "").replace(/[.?!\s]+$/, "");
  const action = /^(öffne|oeffne|zeige? mir|suche?|lies|wechsle? zu|wechsel zu|wie (?:ist|steht) (?:der )?(?:status|stand) (?:im|von|vom)|stoppe?|beende|unterbrich|schreibe? (?:in|an)|sage? (?:dem|in)|frage?)(?: bitte)? (?:den |dem |im |in den |zum )?(?:t3[- ]?)?(?:thread|auftrag|chat|lauf|job)(?: (?:namens|mit dem (?:titel|namen)))?\s+(.+)$/i.exec(cleaned);
  if (!action) return;
  const verb = normalize(action[1]);
  const kind = /^(?:stopp|beende|unterbrich)/.test(verb) ? "stop" :
    /^(?:schreib|sag|frag)/.test(verb) ? "message" : /^such/.test(verb) ? "search" : "read";
  let query = action[2].trim();
  let message: string | undefined;
  if (kind === "message") {
    const parts = /^(?:[„“”"](.+?)[„“”"]|(.+?))\s*(?:[:,]|\bdass\b)\s*(.+)$/i.exec(query);
    if (!parts) return;
    query = parts[1] || parts[2];
    message = parts[3].trim();
  } else if (/(?:\sund\s|[:,])/.test(query) && !/^[„“”"].+[„“”"]$/.test(query)) return;
  query = query.replace(/^[„“”"]|[„“”"]$/g, "").trim();
  if (query.length < 2 || query.length > 200 || /^(bitte|jetzt|ab|jetzt ab|bitte ab|jetzt bitte)$/i.test(query)) return;
  return { kind, query, message };
}

/** A clear match may be addressed by title. Message-body hits alone only appear in search. */
export function selectThread(query: string, options: Thread[]) {
  const name = normalize(query);
  const exact = options.filter(t => normalize(t.title) === name);
  if (exact.length === 1) return exact[0];
  const bounded = options.filter(t => (" " + normalize(t.title) + " ").includes(" " + name + " "));
  return bounded.length === 1 ? bounded[0] : undefined;
}
