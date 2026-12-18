import { join } from "node:path";
import { atomic, read } from "./devices.js";
import { McpError } from "./mcp.js";
import { normalize } from "./routing.js";
import type { T3Transport } from "./t3.js";

export type AutoSettleMode = "off" | "lookups" | "all";

export interface SettleThread {
  threadId: string;
  status: string;
  activeRunId?: string | null;
  latestRunId?: string | null;
  runCount?: number;
  itemCount?: number;
  pendingRequestCount?: number;
  settled?: boolean;
  settledAt?: string | null;
  archived?: boolean;
  archivedAt?: string | null;
  deletedAt?: string | null;
  pinned?: boolean;
  pinnedAt?: string | null;
  snoozed?: boolean;
  snoozedUntil?: string | null;
  autoSettleDisabled?: boolean;
  autoSettleDisabledAt?: string | null;
  blockedOnThreadWait?: boolean;
  hasActionableProposedPlan?: boolean;
  lastError?: unknown;
  parentThreadId?: string | null;
  relationshipToParent?: string | null;
  delegatedFrom?: unknown;
  linkedPullRequest?: unknown;
  openPullRequestCount?: number;
  pullRequests?: Array<{ state?: string | null; watching?: boolean }>;
  pendingBackgroundTasks?: Array<unknown>;
  runningSubagentCount?: number;
  pendingGuestMessageCount?: number;
  queuedCount?: number;
  titleRegeneration?: unknown;
}

export interface SettleRun {
  runId: string;
  status: string;
  completedAt?: string | null;
}

export interface SettleItem {
  type: string;
  status?: string;
  runId?: string;
  text?: string | null;
  textTruncated?: boolean;
  position?: number;
}

export interface SettleSnapshot {
  thread: SettleThread;
  recentRuns?: SettleRun[];
  items?: SettleItem[];
  hasMore?: boolean;
  queuedMessages?: unknown[];
}

export interface TimerHandle {
  unref?: () => unknown;
}

export interface SettleOptions {
  stateDir?: string;
  initialDelayMs?: number;
  maxDelayMs?: number;
  backoffFactor?: number;
  graceMs?: number;
  maxWaitMs?: number;
  maxErrors?: number;
  maxTracked?: number;
  now?: () => number;
  setTimer?: (fn: () => void, ms: number) => TimerHandle;
  clearTimer?: (timer: TimerHandle) => void;
}

const LEAD_IN_RE =
  /^(?:(?:aehm?|ähm?|mhm+|mm+|hm+|ah|ach(?: so)?|also|ja|gut|genau|na(?: gut)?|prima|danke|alles klar|super|und|dann|hey|hi|hallo|hello|guten (?:morgen|tag|abend)|servus|moin|okay|ok|du|sag mal|kurze frage|eine kurze frage|mal eine frage|quick question|excuse me|entschuldigung)(?: (?:t3(?: talk| code)?|purple prompt))?[\s,.:!]+)+/iu;

const PROJECT_PREFIX_RE =
  /^(?:(?:in|im|bei|unter|fuer|for) (?:dem projekt |projekt |project )?[\p{L}\d_-]+(?: [\p{L}\d_-]+){0,2}\s*[:,]\s*)/iu;

const FILE_OR_PATH_RE =
  /\b[\w.-]+\.(?:ts|tsx|js|jsx|mjs|cjs|kt|kts|java|py|rb|go|rs|c|cc|cpp|h|hpp|cs|swift|php|sh|bash|zsh|json|ya?ml|toml|xml|html|css|scss|sql|gradle|md|dockerfile)\b|(?:^|[\s"'`(])(?:src|test|tests|server|android|app|lib|dist|packages|scripts|deploy)\/[\w./-]+/i;

const MULTI_ACTION_RE =
  /\b(?:und dann|danach|anschliessend|ausserdem|zusaetzlich|darueber hinaus|im anschluss|als naechstes|zuerst|and then|afterwards|after that|additionally|in addition|furthermore|once done|when done|and also)\b/;

const FIRST_THEN_RE = /\b(?:erst|first) .{2,60} \b(?:dann|und dann|then)\b/;

const CHAINED_VERB_RE =
  /\b(?:und|and|sowie|oder|or) (?:bitte |mal |kurz |auch |noch |please |also |just |quickly )*(?:schau|schaue|guck|gucke|sieh|pruef|pruefe|lies|zeig|zeige|sag|sage|gib|finde|such|suche|liste|nenne|check|look|show|tell|read|list|find|mach|mache|tu|lass)\b/;

const CONDITIONAL_MUTATION_RE =
  /\b(?:falls|wenn|sobald|if|when|once) .{2,70} \b(?:dann |then )?(?:schick\w*|send\w*|erstell\w*|trag\w*|loesch\w*|aender\w*|buch\w*|bestell\w*|ruf\w*|create|delete|update|cancel|book|notify|remind)\b/;

const OPEN_ENDED_RE =
  /^(?:bitte |please |kannst du (?:mir )?(?:bitte )?|(?:can|could) you (?:please )?)?(?:erklaer\w*|explain|brainstorm\w*|hilf mir|help me)\b|^(?:was|wie) soll(?:en|te|ten)? (?:ich|wir)\b|^(?:what|how) should (?:i|we)\b/;

const DE_MUTATION_VERBS_RE =
  /\b(?:erstell|erstelle|erstellen|anlegen|hinzufuegen|schreib|schreibe|schreiben|verfass|verfasse|verfassen|notier|notiere|notieren|speicher|speichere|speichern|eintragen|buche|buchen|bestell|bestelle|bestellen|reservier|reserviere|reservieren|plane|planen|einplanen|organisier|organisiere|organisieren|einrichten|generier|generiere|generieren|erzeug|erzeuge|erzeugen|entwirf|entwerfen|aender|aendere|aendern|abaendern|bearbeit|bearbeite|bearbeiten|editier|editiere|editieren|aktualisier|aktualisiere|aktualisieren|modifizier|modifiziere|modifizieren|anpassen|ersetz|ersetze|ersetzen|umbenennen|verschieb|verschiebe|verschieben|verleg|verlege|verlegen|konfigurier|konfiguriere|konfigurieren|umstellen|einstellen|aktivier|aktiviere|aktivieren|deaktivier|deaktiviere|deaktivieren|einschalten|ausschalten|umschalten|setz|setze|setzen|zuruecksetzen|loesch|loesche|loeschen|entfern|entferne|entfernen|stornier|storniere|stornieren|absagen|archivier|archiviere|archivieren|bereinig|bereinige|bereinigen|aufraeumen|leere|leeren|verwirf|verwerfen|kuendig|kuendige|kuendigen|sende|senden|schick|schicke|schicken|antworte|antworten|beantworte|beantworten|weiterleiten|ueberweis|ueberweise|ueberweisen|bezahl|bezahle|bezahlen|zahle|zahlen|kauf|kaufe|kaufen|erinnere|erinnern|benachrichtige|benachrichtigen|anrufen|poste|posten|veroeffentliche|veroeffentlichen|teile|teilen|abspielen|pausiere|pausieren|herunterladen|runterladen|hochladen|starte|starten|stopp|stoppe|stoppen|beende|beenden|unterbrich|unterbrechen|erledige|erledigen|bereite|vorbereiten)\b/;

const DE_SEPARABLE_MUTATION_RE: ReadonlyArray<RegExp> = [
  /\b(?:leg|lege) .{1,60} \ban\b/,
  /\b(?:fueg|fuege) .{1,60} \bhinzu\b/,
  /\b(?:trag|trage) .{1,60} \bein\b/,
  /\b(?:richt|richte) .{1,60} \bein\b/,
  /\b(?:pass|passe) .{1,60} \ban\b/,
  /\b(?:benenn|benenne) .{1,60} \bum\b/,
  /\b(?:stell|stelle) .{1,60} \b(?:ein|um|ab|an|aus|zurueck)\b/,
  /\b(?:schalt|schalte) .{1,60} \b(?:ein|aus|um|an)\b/,
  /\b(?:sag|sage) .{1,60} \bab\b/,
  /\b(?:raeum|raeume) .{1,60} \bauf\b/,
  /\b(?:leit|leite) .{1,60} \bweiter\b/,
  /\b(?:ruf|rufe) .{1,60} \ban\b/,
  /\b(?:spiel|spiele) .{1,60} \b(?:ab|vor)\b/,
  /\b(?:lad|lade) .{1,60} \b(?:herunter|runter|hoch)\b/,
  /\b(?:fuehr|fuehre) .{1,60} \baus\b/,
  /\b(?:mach|mache) (?!ich\b|wir\b|das sinn\b|es sinn\b)/,
];

const EN_MUTATION_VERBS_RE =
  /\b(?:create|creating|add|adding|write|writing|compose|composing|draft|drafting|save|saving|insert|inserting|reserve|reserving|reschedule|rescheduling|generate|generating|change|changing|edit|editing|modify|modifying|update|updating|adjust|adjusting|replace|replacing|rename|renaming|move|moving|configure|configuring|enable|enabling|disable|disabling|toggle|toggling|reset|resetting|delete|deleting|remove|removing|cancel|canceling|cancelling|archive|archiving|cleanup|purge|purging|discard|discarding|unsubscribe|revoke|revoking|send|sending|reply|replying|respond|responding|forward|forwarding|transfer|transferring|pay|paying|buy|buying|purchase|purchasing|remind|reminding|notify|notifying|publish|publishing|download|downloading|upload|uploading|pause|pausing|stop|stopping|start|starting|launch|launching|restart|restarting|reboot|kill|execute|executing|turn on|turn off|switch to|set up|clean up|put .{1,40} on)\b/;

const EN_CONTEXTUAL_MUTATION_RE =
  /(?:^(?:please |just |quickly )*|\b(?:can|could|would|will) you (?:please |quickly |just )*|\bplease |\blet s |\bi want you to |\bgo ahead and |\bto )(?:book|order|schedule|clear|play|post|set|make|run|email|message|call|share)\b/;

const CODING_OR_DEEP_WORK_RE =
  /\b(?:implement\w*|programmier\w*|coden|code|codebase|quellcode|fix|fixe|fixen|fixed|beheb\w*|reparier\w*|debug\w*|refactor\w*|refaktor\w*|optimier\w*|optimize|migrier\w*|migrate|migration|kompilier\w*|compile|build|baue|bauen|deploy\w*|install\w*|deinstall\w*|uninstall\w*|upgrad\w*|downgrad\w*|commit\w*|push\w*|merge\w*|rebase\w*|checkout|klon\w*|clone|formatier\w*|lint\w*|teste|testen|patch\w*|scaffold\w*|review|reviewe|reviewen|analysier\w*|analyze|analyse|untersuch\w*|investigate|audit\w*|konzipier\w*|dokumentier\w*|document|recherchier\w*|research|zusammenfass\w*|summarize|uebersetz\w*|translate|skript|script|bug|bugs|bugfix|hotfix|stacktrace|exception|segfault|regression|repository|repo|worktree|branch|pull request|merge request|unit tests?|integrationstests?|test suite|tests|pipeline|dockerfile|typescript|javascript|kotlin|python|rust|golang|sql|endpunkt|endpoint|oauth|funktion|methode|klasse|komponente|subagent\w*|workflow\w*|fehlschlaegt|fehlgeschlagen|syntaxfehler)\b/;

const POLITE_LEAD_RE = /^(?:(?:bitte|mal|kurz|eben|schnell|doch|please|just|quickly) )+/;

const DIRECT_QUESTION_STARTER_RE =
  /^(?:was|wann|wo|wohin|woher|wer|wem|wen|wessen|welche[rnsm]?|wie(?: ?viel(?:e)?)?|warum|wieso|weshalb|womit|woran|worauf|worueber|wofuer|gibt es|gab es|ist|sind|war|waren|wird|werden|habe ich|haben wir|hast du|hat|steht|stehen|liegt|liegen|laeuft|laufen|kommt|kommen|kam|faehrt|fahren|fliegt|beginnt|startet|endet|oeffnet|schliesst|stimmt es|weiss(?:t)? du|what|when|where|who|whom|whose|which|how|why|is|are|was|were|will|do i|do we|does|did|has|have i|have we|any)\b/;

const DE_LOOKUP_REQUEST_RE =
  /^(?:(?:kannst|koenntest|wuerdest|magst) du (?:mir )?(?:bitte |mal |kurz |eben |schnell )*(?:nachschauen|schauen|nachsehen|sehen|nachgucken|gucken|pruefen|checken|sagen|zeigen|vorlesen|auflisten|nennen|herausfinden|suchen|nachfragen)\b|(?:schau|schaue|guck|gucke|sieh) (?:bitte |mal |kurz |eben |schnell )*(?:nach\b|in\b|im\b|ins\b|auf\b|aufs\b|bei\b|beim\b|unter\b|ob\b|was\b|wann\b|wo\b|wer\b|wie\b|welche)|(?:nachschauen|nachsehen|nachgucken)\b|(?:pruef|pruefe|check|checke) (?:bitte |mal |kurz |eben |schnell )*(?:ob\b|wann\b|wo\b|was\b|wer\b|wie\b|welche|mein\w*\b|den\b|die\b|das\b)|(?:sag|sage|zeig|zeige|nenne|nenn|lies|liste) (?:mir )?(?:bitte |mal |kurz |eben |schnell )*(?!ab\b)|gib (?:mir )?(?:bitte |mal |kurz )*(?:bescheid|auskunft|einen? (?:kurzen? )?(?:ueberblick|uebersicht))|(?:find|finde) (?:mir )?(?:bitte |mal |kurz )*heraus|(?:such|suche) (?:mir )?(?:bitte |mal |kurz )*(?:nach\b|heraus\b|raus\b))/;

const EN_LOOKUP_REQUEST_RE =
  /^(?:(?:can|could|would|will) you (?:please |just |quickly )*)?(?:look up|check|tell me|show me|read me|list|find out|let me know|see if|see what|see when|see where|see who)\b/;

const EMBEDDED_LOOKUP_RE =
  /\b(?:(?:schau|schaue|guck|gucke|sieh) (?:bitte |mal |kurz |eben |schnell )*nach|nach(?:zu)?(?:schauen|sehen|gucken)|look up)\b/;

const FOLLOW_UP_PROMPT_RE =
  /\b(?:soll ich|moechtest du dass ich|willst du dass ich|darf ich|kannst du (?:mir )?(?:bitte )?(?:bestaetigen|sagen welch)|bitte bestaetig\w*|bitte gib (?:mir )?bescheid|sag (?:mir )?(?:bitte )?bescheid (?:ob|welch|wie|falls|wenn)|wie soll ich (?:weiter|fortfahren|vorgehen)|welch(?:e|en|er|es) (?:davon )?meinst du|should i|shall i|would you like me to|do you want me to|please confirm|let me know (?:if you want|whether i should|how you would like|which one)|how would you like (?:me )?to proceed|waiting for your (?:confirmation|approval|input|reply))\b/;

const ACTIVE_RUN_STATUSES = new Set(["preparing", "queued", "starting", "running"]);
const NON_SUCCESS_STATUSES = new Set([
  "failed",
  "cancelled",
  "interrupted",
  "rolled_back",
  "stopped",
  "error",
  "waiting",
]);
const BAD_ITEM_STATUSES = new Set([
  "pending",
  "running",
  "waiting",
  "in_progress",
  "failed",
  "error",
  "cancelled",
  "interrupted",
]);
const DISQUALIFYING_ITEM_TYPES = new Set([
  "user_input_request",
  "user_input",
  "approval_request",
  "proposed_plan",
  "plan",
  "secret_request",
  "link_request",
  "handoff_request",
  "feedback_request",
  "error",
  "run_interrupt_request",
  "run_interrupt_result",
  "fork",
  "thread_created",
]);

/**
 * Conservative classifier for short, single-intent German/English read-only voice lookups.
 * Rejects mutations, coding/debugging tasks, multi-action chains, and open-ended requests.
 */
export function isQuickLookup(message: string): boolean {
  const trimmed = message.trim();
  if (!trimmed) return false;

  const lines = trimmed.split(/\r?\n/).map(l => l.trim()).filter(Boolean);
  if (lines.length > 2 || /\n\s*(?:[-*•]|\d+[.)])\s/.test(trimmed)) return false;

  const collapsed = trimmed.replace(/\s+/g, " ");
  if (collapsed.length < 4 || collapsed.length > 220) return false;
  if (/`|\s--[a-z0-9]/i.test(collapsed) || /https?:\/\/\S+/i.test(collapsed)) return false;
  if (FILE_OR_PATH_RE.test(collapsed)) return false;

  let body = collapsed.replace(LEAD_IN_RE, "").trim()
    .replace(/^(?:(?:ich (?:wollte|möchte|moechte|würde) (?:gerne? |mal )*(?:wissen|fragen)|ich (?:hätte|haette) (?:da )?eine (?:kurze )?frage|sag mir (?:bitte )?mal)[\s,.:!]+)+/iu, "")
    .replace(/^(?:(?:bitte |in |einen? |einem |einer |als |im |(?:starte|mach|öffne|leg) )*(?:neue\w*|separate\w*|eigene\w*|parallele\w*) (?:thread|auftrag|aufgabe|chat)\b(?: an)?[\s,.:!\-–]+|(?:nebenbei|separat|parallel(?: dazu)?|in parallel)[\s,.:!]+|(?:as a |in a )?(?:new|separate) (?:thread|task)[\s,.:!]+)/iu, "")
    .replace(LEAD_IN_RE, "").trim();
  body = body.replace(PROJECT_PREFIX_RE, "").trim();
  if (!body) return false;

  if ((body.match(/\?/g)?.length ?? 0) > 1) return false;
  const withoutEndPunct = body.replace(/[.?!\s]+$/, "");
  // Reject multi-sentence utterances while allowing German date ordinals like "am 18. Dezember".
  if (/(?<!\b\d{1,2})[.!;]\s+\p{L}/u.test(withoutEndPunct)) return false;

  const clean = normalize(body);
  if (!clean) return false;
  const tokens = clean.split(" ").filter(Boolean);
  if (tokens.length < 2 || tokens.length > 30) return false;

  if (
    MULTI_ACTION_RE.test(clean) ||
    FIRST_THEN_RE.test(clean) ||
    CHAINED_VERB_RE.test(clean) ||
    CONDITIONAL_MUTATION_RE.test(clean) ||
    OPEN_ENDED_RE.test(clean) ||
    DE_MUTATION_VERBS_RE.test(clean) ||
    DE_SEPARABLE_MUTATION_RE.some(re => re.test(clean)) ||
    EN_MUTATION_VERBS_RE.test(clean) ||
    EN_CONTEXTUAL_MUTATION_RE.test(clean) ||
    CODING_OR_DEEP_WORK_RE.test(clean)
  ) {
    return false;
  }

  const core = clean.replace(POLITE_LEAD_RE, "")
    .replace(/^(?:ich wuerde gerne wissen|ich moechte wissen|ich wuesste gerne|i would like to know) /, "");
  if (
    DIRECT_QUESTION_STARTER_RE.test(core) ||
    DE_LOOKUP_REQUEST_RE.test(core) ||
    EN_LOOKUP_REQUEST_RE.test(core)
  ) {
    return true;
  }

  if (EMBEDDED_LOOKUP_RE.test(core) && tokens.length <= 24) return true;
  if (body.endsWith("?") && tokens.length <= 18) return true;
  return false;
}

export function shouldAutoSettle(message: string, mode: AutoSettleMode = "lookups"): boolean {
  if (mode === "off") return false;
  if (mode === "all") return message.trim().length > 0;
  return isQuickLookup(message);
}

/** Detect when an assistant reply asks the user a follow-up question or confirmation. */
export function needsHumanFollowUp(text: string): boolean {
  const trimmed = text.trim();
  if (!trimmed) return true;
  const tail = trimmed.replace(/[\s*_~`]+$/, "");
  if (tail.endsWith("?")) return true;

  const lastBlock = trimmed.split(/\n\s*\n/).at(-1) ?? trimmed;
  const closing = normalize(lastBlock.slice(-320));
  return FOLLOW_UP_PROMPT_RE.test(closing);
}

type Verdict = "wait" | "ready" | "already_settled" | "disqualify" | "need_messages";

function latestAssistantMessage(items: SettleItem[], runId: string): SettleItem | undefined {
  let latest: SettleItem | undefined;
  for (const item of items) {
    if (item.type !== "assistant_message") continue;
    if (item.runId != null && item.runId !== runId) continue;
    if (!latest || (typeof item.position === "number" && typeof latest.position === "number"
      ? item.position >= latest.position : true)) {
      latest = item;
    }
  }
  return latest;
}

function evaluateSnapshot(
  snap: SettleSnapshot | null | undefined,
  threadId: string,
  runId: string,
  mode: "lookups" | "all",
): Verdict {
  const t = snap?.thread;
  if (!t || t.threadId !== threadId) return "disqualify";

  if (t.settled === true || (typeof t.settledAt === "string" && t.settledAt.length > 0)) {
    return "already_settled";
  }

  if (
    t.archived === true || t.archivedAt != null || t.deletedAt != null ||
    t.pinned === true || t.pinnedAt != null ||
    t.snoozed === true || t.snoozedUntil != null ||
    t.autoSettleDisabled === true || t.autoSettleDisabledAt != null ||
    t.parentThreadId != null || t.delegatedFrom != null || t.relationshipToParent === "subagent" ||
    t.linkedPullRequest != null || (t.openPullRequestCount ?? 0) > 0 ||
    (t.pullRequests?.some(pr => pr.watching === true || (pr.state !== "merged" && pr.state !== "closed")) ?? false) ||
    (t.pendingRequestCount ?? 0) > 0 ||
    t.hasActionableProposedPlan === true ||
    t.blockedOnThreadWait === true ||
    (t.pendingGuestMessageCount ?? 0) > 0 ||
    (t.queuedCount ?? 0) > 0 ||
    (Array.isArray(snap.queuedMessages) && snap.queuedMessages.length > 0) ||
    (typeof t.runCount === "number" && t.runCount > 1) ||
    (t.activeRunId != null && t.activeRunId !== runId) ||
    (t.latestRunId != null && t.latestRunId !== runId) ||
    t.lastError != null
  ) {
    return "disqualify";
  }

  const runs = Array.isArray(snap.recentRuns) ? snap.recentRuns : [];
  if (runs.some(r => r.runId !== runId)) return "disqualify";

  const targetRun = runs.find(r => r.runId === runId);
  if (NON_SUCCESS_STATUSES.has(t.status) || (targetRun && NON_SUCCESS_STATUSES.has(targetRun.status))) {
    return "disqualify";
  }

  const items = Array.isArray(snap.items) ? snap.items : [];
  for (const item of items) {
    if (item.runId != null && item.runId !== runId) return "disqualify";
    if (DISQUALIFYING_ITEM_TYPES.has(item.type)) return "disqualify";
    if (mode === "lookups" && (item.type === "file_change" || item.type === "file_edit")) {
      return "disqualify";
    }
  }

  if (
    t.activeRunId === runId ||
    ACTIVE_RUN_STATUSES.has(t.status) ||
    (targetRun && ACTIVE_RUN_STATUSES.has(targetRun.status)) ||
    (t.status === "idle" && t.latestRunId == null && !targetRun) ||
    t.titleRegeneration != null
  ) {
    return "wait";
  }

  if ((t.pendingBackgroundTasks?.length ?? 0) > 0 || (t.runningSubagentCount ?? 0) > 0) {
    return "disqualify";
  }

  if (t.activeRunId != null || t.status !== "completed") return "disqualify";
  if (t.latestRunId !== runId && targetRun?.runId !== runId) return "disqualify";
  if (targetRun && (targetRun.status !== "completed" || targetRun.completedAt === null)) {
    return "disqualify";
  }

  for (const item of items) {
    if (item.status && BAD_ITEM_STATUSES.has(item.status)) return "disqualify";
  }

  const answer = latestAssistantMessage(items, runId);
  if (answer) {
    if (answer.textTruncated) return "need_messages";
    if (!answer.text || needsHumanFollowUp(answer.text)) return "disqualify";
    return "ready";
  }

  if (snap.hasMore || (t.itemCount ?? 0) > 0) return "need_messages";
  if (items.length > 0) return "disqualify";
  return "ready";
}

function evaluateMessagesFallback(
  msgs: SettleSnapshot | null | undefined,
  threadId: string,
  runId: string,
  mode: "lookups" | "all",
): "ready" | "already_settled" | "disqualify" | "wait" {
  const base = evaluateSnapshot(
    msgs ? { ...msgs, hasMore: false, thread: { ...msgs.thread, itemCount: 0 } } : msgs,
    threadId,
    runId,
    mode,
  );
  if (base !== "ready") return base === "need_messages" ? "disqualify" : base;

  const items = Array.isArray(msgs?.items) ? msgs.items : [];
  const answer = latestAssistantMessage(items, runId);
  if (!answer || answer.textTruncated || !answer.text || needsHumanFollowUp(answer.text)) {
    return "disqualify";
  }
  return "ready";
}

function isTransientError(err: unknown): boolean {
  if (err instanceof McpError) {
    return err.code === "timeout" || err.code === "unavailable";
  }
  if (err instanceof Error) {
    return /timeout|timed out|econnreset|econnrefused|fetch failed|unavailable/i.test(err.message);
  }
  return false;
}

interface WatchedJob {
  readonly threadId: string;
  readonly runId: string;
  readonly mode: "lookups" | "all";
  readonly startedAt: number;
  delayMs: number;
  phase: "polling" | "grace";
  errors: number;
  cancelled: boolean;
  timer?: TimerHandle;
  abort?: AbortController;
}

const defaultSetTimer = (fn: () => void, ms: number): TimerHandle => {
  const handle = setTimeout(fn, ms);
  handle.unref?.();
  return handle;
};

const defaultClearTimer = (timer: TimerHandle): void => {
  clearTimeout(timer as ReturnType<typeof setTimeout>);
};

/**
 * Dedicated server-side watcher that settles newly launched T3 voice threads once their initial
 * run reaches a verified clean completion and remains untouched across a short grace window.
 */
export class AutoSettler {
  private readonly initialDelayMs: number;
  private readonly maxDelayMs: number;
  private readonly backoffFactor: number;
  private readonly graceMs: number;
  private readonly maxWaitMs: number;
  private readonly maxErrors: number;
  private readonly maxTracked: number;
  private readonly now: () => number;
  private readonly setTimer: (fn: () => void, ms: number) => TimerHandle;
  private readonly clearTimer: (timer: TimerHandle) => void;

  private readonly jobs = new Map<string, WatchedJob>();
  private readonly file?: string;
  private restoring = false;
  private readonly completed = new Map<string, number>();

  constructor(private readonly transport: T3Transport, options: SettleOptions = {}) {
    this.initialDelayMs = Math.max(0, options.initialDelayMs ?? 250);
    this.maxDelayMs = Math.max(Math.max(1, this.initialDelayMs), options.maxDelayMs ?? 5_000);
    this.backoffFactor = Math.max(1, options.backoffFactor ?? 1.8);
    this.graceMs = Math.max(0, options.graceMs ?? 350);
    this.maxWaitMs = Math.max(1_000, options.maxWaitMs ?? 10 * 60_000);
    this.maxErrors = Math.max(0, options.maxErrors ?? 3);
    this.maxTracked = Math.max(1, options.maxTracked ?? 64);
    this.now = options.now ?? Date.now;
    this.setTimer = options.setTimer ?? defaultSetTimer;
    this.clearTimer = options.clearTimer ?? defaultClearTimer;
    if (options.stateDir) {
      this.file = join(options.stateDir, "pending-settles.json");
      this.restore();
    }
  }

  private restore() {
    if (!this.file) return;
    this.restoring = true;
    let prune = false;
    try {
      const rows = read<unknown>(this.file);
      if (!Array.isArray(rows)) return;
      for (const row of rows.slice(-this.maxTracked)) {
        const { threadId, runId, mode, startedAt } = row ?? {};
        if (typeof threadId !== "string" || !threadId || threadId.length > 512 ||
            typeof runId !== "string" || !runId || runId.length > 512 ||
            !Number.isSafeInteger(startedAt) || startedAt > this.now() ||
            this.now() - startedAt >= this.maxWaitMs || (mode !== "lookups" && mode !== "all")) continue;
        // Never resume a grace decision from disk. Check the current T3 state twice again.
        this.watch(threadId, runId, mode, startedAt);
      }
      prune = rows.length !== this.jobs.size;
    } catch {
      console.warn("Purple Prompt could not load pending settlements.");
    } finally {
      this.restoring = false;
      if (prune) this.save();
    }
  }

  private save() {
    if (!this.file || this.restoring) return;
    try {
      atomic(this.file, Array.from(this.jobs.values(), ({threadId, runId, mode, startedAt}) =>
        ({threadId, runId, mode, startedAt})));
    } catch {
      // The launch has already succeeded. Never tell a phone to retry the actual command.
      console.warn("Pending settlements could not be saved. Continuing in memory.");
    }
  }

  get activeCount(): number {
    return this.jobs.size;
  }

  isWatching(threadId: string): boolean {
    return this.jobs.has(threadId);
  }

  watch(
    threadId: string | undefined,
    runId: string | null | undefined,
    mode: AutoSettleMode = "lookups",
    startedAt = this.now(),
  ): boolean {
    if (mode === "off") return false;
    const tid = threadId?.trim();
    const rid = runId?.trim();
    if (!tid || !rid) return false;

    this.pruneCompleted();
    if (this.completed.has(tid)) return false;

    const existing = this.jobs.get(tid);
    if (existing) {
      if (existing.runId === rid) return true;
      this.finish(tid);
      return false;
    }

    while (this.jobs.size >= this.maxTracked) {
      const oldest = this.jobs.keys().next().value;
      if (oldest === undefined) break;
      this.finish(oldest);
    }

    const job: WatchedJob = {
      threadId: tid,
      runId: rid,
      mode,
      startedAt,
      delayMs: Math.min(this.maxDelayMs, Math.round(Math.max(1, this.initialDelayMs) * this.backoffFactor)),
      phase: "polling",
      errors: 0,
      cancelled: false,
    };
    this.jobs.set(tid, job);
    this.save();
    this.arm(job, this.initialDelayMs);
    return true;
  }

  cancel(threadId: string): boolean {
    return this.finish(threadId);
  }

  /** Detach local timers on service shutdown. Outstanding work stays in the journal. */
  stop(): void {
    for (const job of this.jobs.values()) {
      job.cancelled = true;
      if (job.timer !== undefined) this.clearTimer(job.timer);
      job.abort?.abort();
    }
    this.jobs.clear();
  }

  /** A completion observed by a handset removes the remainder of exponential backoff. */
  completedRun(threadId: string, runId?: string | null) {
    const job = this.jobs.get(threadId);
    if (job && job.runId === runId && job.phase === "polling" && !job.abort) this.arm(job, 0);
  }

  private pruneCompleted(): void {
    const cutoff = this.now() - 3_600_000;
    for (const [id, at] of this.completed) {
      if (at < cutoff) this.completed.delete(id);
    }
    while (this.completed.size > 512) {
      const first = this.completed.keys().next().value;
      if (first === undefined) break;
      this.completed.delete(first);
    }
  }

  private arm(job: WatchedJob, delayMs: number): void {
    if (job.cancelled || this.jobs.get(job.threadId) !== job) return;
    if (job.timer !== undefined) {
      this.clearTimer(job.timer);
      job.timer = undefined;
    }
    const timer = this.setTimer(() => {
      job.timer = undefined;
      void this.step(job);
    }, Math.max(0, delayMs));
    timer.unref?.();
    if (!job.cancelled && this.jobs.get(job.threadId) === job) {
      job.timer = timer;
    } else {
      this.clearTimer(timer);
    }
  }

  private finish(threadId: string): boolean {
    const job = this.jobs.get(threadId);
    if (!job) return false;
    job.cancelled = true;
    if (job.timer !== undefined) {
      this.clearTimer(job.timer);
      job.timer = undefined;
    }
    job.abort?.abort();
    job.abort = undefined;
    this.jobs.delete(threadId);
    this.save();
    this.completed.set(threadId, this.now());
    return true;
  }

  private async step(job: WatchedJob): Promise<void> {
    if (job.cancelled || this.jobs.get(job.threadId) !== job) return;
    if (this.now() - job.startedAt > this.maxWaitMs) {
      this.finish(job.threadId);
      return;
    }

    const abort = new AbortController();
    job.abort = abort;
    try {
      const snap = await this.transport.call<SettleSnapshot>(
        "t3_thread_read",
        { threadId: job.threadId, view: "activity", limit: 24, maxCharsPerItem: 1600, runLimit: 10 },
        abort.signal,
      );
      if (job.cancelled || this.jobs.get(job.threadId) !== job) return;

      let verdict: Exclude<Verdict, "need_messages">;
      const initial = evaluateSnapshot(snap, job.threadId, job.runId, job.mode);
      if (initial === "need_messages") {
        const msgs = await this.transport.call<SettleSnapshot>(
          "t3_thread_read",
          { threadId: job.threadId, view: "messages", limit: 6, maxCharsPerItem: 8000, runLimit: 10 },
          abort.signal,
        );
        if (job.cancelled || this.jobs.get(job.threadId) !== job) return;
        verdict = evaluateMessagesFallback(msgs, job.threadId, job.runId, job.mode);
      } else {
        verdict = initial;
      }

      if (verdict === "already_settled" || verdict === "disqualify") {
        this.finish(job.threadId);
        return;
      }

      if (verdict === "wait") {
        job.errors = 0;
        job.phase = "polling";
        const elapsed = this.now() - job.startedAt;
        if (elapsed >= this.maxWaitMs) {
          this.finish(job.threadId);
          return;
        }
        const delay = Math.min(job.delayMs, Math.max(1, this.maxWaitMs - elapsed));
        job.delayMs = Math.min(this.maxDelayMs, Math.round(Math.max(1, job.delayMs) * this.backoffFactor));
        this.arm(job, delay);
        return;
      }

      // verdict === "ready"
      if (job.phase === "polling") {
        job.errors = 0;
        job.phase = "grace";
        const elapsed = this.now() - job.startedAt;
        if (elapsed + this.graceMs > this.maxWaitMs) {
          this.finish(job.threadId);
          return;
        }
        this.arm(job, this.graceMs);
        return;
      }

      // Post-grace verification also passed: settle via standard T3 MCP tool (never archive/delete).
      if (job.cancelled || this.jobs.get(job.threadId) !== job) return;
      await this.transport.call(
        "t3_thread_organize",
        { threadId: job.threadId, action: "settle" },
        abort.signal,
      );
      this.finish(job.threadId);
    } catch (err) {
      if (job.cancelled || this.jobs.get(job.threadId) !== job) return;
      if (!isTransientError(err)) {
        this.finish(job.threadId);
        return;
      }
      job.errors += 1;
      const elapsed = this.now() - job.startedAt;
      if (job.errors > this.maxErrors || elapsed >= this.maxWaitMs) {
        this.finish(job.threadId);
        return;
      }
      const delay = Math.min(job.delayMs, Math.max(1, this.maxWaitMs - elapsed));
      job.delayMs = Math.min(this.maxDelayMs, Math.round(Math.max(1, job.delayMs) * this.backoffFactor));
      this.arm(job, delay);
    } finally {
      if (job.abort === abort) job.abort = undefined;
    }
  }
}
