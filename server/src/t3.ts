import type { Wake } from "./events.js";
import { callHeading, taskTitle } from "./titles.js";
import { collectThreads, isChild, metadataAnswer, metadataQuery, threadCountFollowUp, expandThreadCount, runningCounts, waits } from "./metadata.js";
import { MainThreads } from "./devices.js";
import { createHash } from "node:crypto";
import { type Config } from "./config.js";
import { invalid, PublicError, value } from "./errors.js";
import { ask, Questions, type Pending } from "./questions.js";
import {
  DEFAULT_EFFORT_PROJECT, effortOptions, resolveDefaultEffort,
  type Choice, type DefaultModel, type Model, type Project, type Target, type Thread, continuation, explicitNew, isLive, liveStatuses,
  matchThread, namedThreadCommand, normalize, projectFromSpeech, selectThread, separateJob, noProject, wantsProjectList, wantsStatus, wantsStop,
} from "./routing.js";
import { AutoSettler, shouldAutoSettle, type AutoSettleMode } from "./settle.js";
export { AutoSettler, shouldAutoSettle, type AutoSettleMode } from "./settle.js";

export interface T3Transport {
  changes?(threadId: string, runId: string | undefined, signal: AbortSignal, active: () => void): Promise<Wake>;
  call<T>(name: string, args: Record<string, unknown>, signal?: AbortSignal): Promise<T>;
}
type ThreadRecord = Thread & { settled?: boolean; archived?: boolean; archivedAt?: string | null; deletedAt?: string | null };
interface ProjectPage { projects: (Project & { defaultModelSelection?: unknown; deletedAt?: string; archivedAt?: string })[]; nextCursor: number | null }
interface Provider { providerInstanceId: string; canRunChildTask: boolean; models: {id: string; label?: string; options?: Choice[]}[] }
interface Item { itemId?: string; textTruncated?: boolean; nextTextOffset?: number | null; type: string; text?: string; title?: string; status: string; runId?: string; updatedAt?: string; position: number }
interface Snapshot {
  thread: ThreadRecord; items: Item[]; earlierPosition?: number | null;
  recentRuns: {runId: string; executedModel?: string; model: string; status: string}[];
}
export type Command = {
  requestId: string; sessionId: string; projectId: string; message: string; threadId?: string;
  model?: string; provider?: string; effort?: string; defaultEffort?: string; context?: string; newThread?: boolean; direct?: boolean;
  autoSettle?: AutoSettleMode; threadMode?: "project" | "side"; fallbackProjectId?: string;
};
export type Outcome = {
  threadId?: string; runId?: string | null; projectId?: string; text: string; watching: boolean;
  autoSettle?: boolean; source?: "mcp"; main?: boolean; title?: string; subject?: string;
};
type CallFocus = Target & { updated: number };

const actionNames: Record<string, string> = {
  web_search: "Websuche", command_execution: "Befehl ausgeführt", mcp_tool_call: "Werkzeug aufgerufen",
  file_change: "Dateien geändert", tool_call: "Werkzeug aufgerufen", subagent: "Agent beauftragt",
  subagent_task: "Unterauftrag", plan: "Plan erstellt", browser_action: "Browser benutzt",
  user_input: "Rückfrage", image_generation: "Bild erstellt", custom_tool_call: "Werkzeug aufgerufen",
  user_input_request: "Rückfrage", dynamic_tool: "Werkzeug", mcp_tool: "MCP", web_search_call: "Websuche",
  file_read: "Datei gelesen", compaction: "Kontext verdichtet", file_edit: "Änderung", delegated_task: "Unterauftrag", agent_message: "Agent",
};

function activityName(i: Item) {
  if (i.type === "assistant_message") return i.text;
  const action = actionNames[i.type];
  if (!action) return;
  const title = i.title?.trim();
  if (i.type === "compaction") return i.status === "running" ? "Kontext wird verdichtet" : action;
  if (title && !/^(?:ran command|run command|tool call)$/i.test(title)) return action + " · " + title;
  if (i.type === "command_execution" && i.status === "running") return "Befehl läuft";
  return action;
}
function label(t: Thread) {
  return t.title?.trim() || "T3 Code";
}
function summary(t: ThreadRecord, projects: Project[]) {
  return {
    id: t.threadId, title: label(t), status: t.status, runId: t.activeRunId || t.latestRunId || null,
    model: t.model, projectId: t.projectId, project: projects.find(p => p.id === t.projectId)?.title || "T3",
    updatedAt: t.updatedAt, link: t.link, parent: isChild(t) ? t.parentThreadId : null, children: t.pendingBackgroundTasks?.length || 0,
    ...(t.pendingRequestCount ? { waiting: true } : {}),
    ...(t.blockedOnThreadWait ? { blocked: true } : {}),
    ...(typeof t.settled === "boolean" ? { settled: t.settled } : {}),
  };
}
function speakable(s: string) {
  return s.replace(/!\[[^\]]*]\([^)]*\)/g, "").replace(/\[([^\]]+)]\([^)]*\)/g, "$1")
    .replace(/^ {0,3}(?:#{1,6}\s+|>\s*|[-+*]\s+(?:\[[ xX]\]\s+)?|(?:`{3,}|~{3,}).*$)/gm, "")
    .replace(/(\*\*|__|~~|`+)(.+?)\1/g, "$2").replace(/(^|[\s(])[*_]([^*_\n]+)[*_](?=[\s.,:;)]|$)/g, "$1$2")
    .replace(/[\x00-\x08\x0E-\x1F]/g, "").replace(/\s+/g, " ").trim();
}

function speechState(t: Thread) {
  const name = label(t);
  if (t.pendingRequestCount) return name + " hat eine Rückfrage";
  if (waits(t)) return name + " wartet";
  if (isLive(t.status)) return name + " läuft";
  if (["completed", "idle"].includes(t.status)) return name + " ist fertig";
  return name + " ist beendet (" + t.status + ")";
}

function parseDefaultModel(raw: unknown): DefaultModel | undefined {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) return undefined;
  const obj = raw as Record<string, unknown>;
  const provider = typeof obj.instanceId === "string" ? obj.instanceId.trim()
    : typeof obj.provider === "string" ? obj.provider.trim() : "";
  const model = typeof obj.model === "string" ? obj.model.trim() : "";
  if (!provider || !model) return undefined;
  const options: Record<string, string | number | boolean> = {};
  if (Array.isArray(obj.options)) {
    for (const entry of obj.options) {
      if (!entry || typeof entry !== "object") continue;
      const item = entry as Record<string, unknown>;
      const id = typeof item.id === "string" ? item.id.trim() : "";
      if (id && (typeof item.value === "string" || typeof item.value === "number" || typeof item.value === "boolean")) {
        options[id] = item.value;
      }
    }
  } else if (obj.options && typeof obj.options === "object") {
    for (const [id, val] of Object.entries(obj.options as Record<string, unknown>)) {
      if (id.trim() && (typeof val === "string" || typeof val === "number" || typeof val === "boolean")) {
        options[id.trim()] = val;
      }
    }
  }
  return { provider, model, ...(Object.keys(options).length ? { options } : {}) };
}

export class T3 {
  private cached?: { expires: number; projects: Project[]; models: Model[]; defaultProject: Project };
  private fetching?: Promise<NonNullable<T3["cached"]>>;
  private modelLookup = new Map<string, { expires: number; model?: Model }>();
  private focus = new Map<string, CallFocus>();
  private counts = new Map<string, { at: number; project?: Project; children: boolean }>();
  private receipts = new Map<string, { at: number; response: Promise<Outcome> }>();
  private routing = new Map<string, Promise<unknown>>();
  private mains: MainThreads;
  private questions = new Questions();
  private settler: AutoSettler;

  constructor(private transport: T3Transport, private config: Config, settler?: AutoSettler) {
    this.mains = new MainThreads(config.stateDir);
    this.settler = settler ?? new AutoSettler(transport);
  }

  async catalog(fresh = false) {
    const now = Date.now();
    const available = this.cached;
    if (!fresh && available && available.expires > now) return available;
    if (!this.fetching) {
      this.fetching = this.readCatalog().then(c => this.cached = c).finally(() => { this.fetching = undefined; });
    }
    // A project list can be slow during busy agent turns. Serve short-lived metadata while
    // refreshing in the background. Every command still checks its exact target in T3.
    if (!fresh && available && now - available.expires < 5 * 60_000) {
      this.fetching.catch(() => undefined);
      return available;
    }
    return this.fetching;
  }

  private async readCatalog() {
    const providersRequest = this.transport.call<{providers: Provider[]}>("orchestrator_capabilities", {})
      .then(x => x.providers).catch(() => this.cached ? undefined : []);
    const projects: Project[] = [];
    let cursor = 0;
    do {
      const page: ProjectPage = await this.transport.call("t3_project_list", { cursor, limit: 100 });
      for (const p of page.projects) {
        if (!p.deletedAt && !p.archivedAt) {
          const defaultModel = parseDefaultModel(p.defaultModelSelection);
          projects.push({ id: p.id, title: p.title, ...(defaultModel ? { defaultModel } : {}) });
        }
      }
      if (page.nextCursor == null || page.nextCursor <= cursor) break;
      cursor = page.nextCursor;
    } while (true);
    if (!projects.length) throw new PublicError(503, "no_projects", "In T3 ist noch kein Projekt eingerichtet.");
    const defaultProject = projects.find(p => p.id === this.config.defaultProject ||
      normalize(p.title) === normalize(this.config.defaultProject)) ||
      projects.find(p => normalize(p.title) !== "no project") || projects[0];
    const providers = await providersRequest;
    const models: Model[] = providers === undefined ? this.cached?.models ?? [] : providers.filter(p => p.canRunChildTask).flatMap(p =>
      p.models.map(m => {
        const options = effortOptions(m.options);
        return { provider: p.providerInstanceId, model: m.id, label: m.label || m.id,
          ...(options.length ? { options } : {}) };
      }));
    this.modelLookup.clear();
    return { projects, models, defaultProject, expires: Date.now() + 30000 };
  }

  private async lookupModel(provider: string, model: string, known: Model[]): Promise<Model | undefined> {
    const direct = known.find(m => m.provider === provider && m.model === model);
    if (direct) return direct;
    const key = provider + "\0" + model;
    const now = Date.now();
    const cached = this.modelLookup.get(key);
    if (cached && cached.expires > now) return cached.model;
    const response = await this.transport.call<{ providers?: Provider[] }>("orchestrator_capabilities", { search: model })
      .catch(() => undefined);
    const found = response?.providers?.filter(p => p.canRunChildTask && p.providerInstanceId === provider)
      .flatMap(p => p.models)
      .find(m => m.id === model);
    const parsed: Model | undefined = found ? (() => {
      const options = effortOptions(found.options);
      return { provider, model: found.id, label: found.label || found.id, ...(options.length ? { options } : {}) };
    })() : undefined;
    if (this.modelLookup.size >= 64) this.modelLookup.clear();
    this.modelLookup.set(key, { expires: now + 5 * 60_000, model: parsed });
    return parsed;
  }

  private async list(params: Record<string, unknown>, signal?: AbortSignal) {
    return this.transport.call<{ threads: ThreadRecord[]; nextCursor: number | null; total: number }>(
      "t3_thread_list", { limit: 40, allProjects: true, ...params }, signal);
  }
  private async search(query: string, projectId?: string, signal?: AbortSignal) {
    return this.transport.call<{ matches: ThreadRecord[] }>("t3_thread_search", {
      query, ...(projectId ? {projectId} : {}), limit: 40,
    }, signal);
  }
  private active(scope: Record<string, unknown>, signal?: AbortSignal) {
    return collectThreads(cursor => this.list({ ...scope, statuses: liveStatuses, includeSubagents: true, limit: 100, cursor }, signal), true);
  }
  async threads(query = "", projectId = "", cursor = 0, signal?: AbortSignal, settled?: boolean) {
    const { projects } = await this.catalog();
    const scope = projectId && projectId !== "auto" ? { allProjects: false, projectId } : {};
    if (query.trim()) {
      const res = await this.search(query, scope.projectId, signal);
      return { threads: res.matches.map(t => summary({ ...t, status: t.status || "found" }, projects)), nextCursor: null };
    }
    const [page, running] = await Promise.all([
      this.list({ cursor, ...scope, ...(settled == null ? {} : { settled }) }, signal),
      cursor === 0 && !settled ? this.active(scope, signal) : null,
    ]);
    const all = new Map([...(running?.threads || []), ...page.threads].map(t => [t.threadId, t]));
    return { threads: [...all.values()].map(t => summary(t, projects)), nextCursor: page.nextCursor,
      ...(running ? runningCounts(running.threads) : {}) };
  }

  private read(threadId: string, view = "activity", limit = 16, maxCharsPerItem = 1200, signal?: AbortSignal) {
    return this.transport.call<Snapshot>("t3_thread_read", { threadId, view, limit, maxCharsPerItem, runLimit: limit > 14 ? 50 : 5 }, signal);
  }

  /** Only the two public message roles, never tool payloads. T3 limits each chunk to
   * 20k characters. Its earlierPosition cursor, not hasMore, points into prior dialogue. */
  async history(threadId: string, before?: number, itemId?: string, offset?: number, signal?: AbortSignal) {
    const page = await this.transport.call<Snapshot>("t3_thread_read", {
      threadId, view: "messages", limit: itemId ? 1 : 8, maxCharsPerItem: 20000, runLimit: 1,
      ...(before != null ? { beforePosition: before } : {}), ...(itemId ? { itemId, textOffset: offset } : {}),
    }, signal);
    const messages = page.items.flatMap(i => {
      if (!i.itemId || (itemId && i.itemId !== itemId) ||
          !["assistant_message", "user_message"].includes(i.type) || typeof i.text !== "string") return [];
      return [{ id: i.itemId, position: i.position, runId: i.runId, user: i.type === "user_message",
        time: i.updatedAt, text: i.text, next: i.textTruncated && (i.nextTextOffset ?? 0) > (offset ?? 0)
          ? i.nextTextOffset : null }];
    });
    const earlier = page.earlierPosition;
    return { messages, earlier: !itemId && earlier != null && earlier > 0 && (before == null || earlier < before)
      ? earlier : null };
  }

  private async pending(threadId: string, signal?: AbortSignal): Promise<Pending | undefined> {
    const p = await this.transport.call<{requestIds: string[]}>("t3_pending_request", { threadId, action: "list" }, signal);
    if (p.requestIds[0]) return this.transport.call("t3_pending_request", {
      threadId, action: "read", requestId: p.requestIds[0],
    }, signal);
  }

  async detail(threadId: string, runId?: string, full = false, signal?: AbortSignal) {
    const [{ projects }, snap, dialogue] = await Promise.all([this.catalog(),
      this.read(threadId, "activity", full ? 40 : 14, full ? 6000 : 1200, signal),
      full ? this.read(threadId, "messages", 16, 20000, signal) : undefined]);
    const t = snap.thread;
    const run = snap.recentRuns.find(x => x.runId === (runId || t.latestRunId));
    const selected = runId || t.latestRunId;
    if (runId && !run && runId !== t.latestRunId && runId !== t.activeRunId)
      throw new PublicError(404, "run_missing", "Dieser Lauf ist nicht mehr in der aktuellen Thread-Historie.");
    const status = run && selected !== t.latestRunId ? run.status : t.status;
    if (status === "completed") this.settler.completedRun(threadId, selected);
    const rows = snap.items.filter(i => !selected || i.runId === selected);
    let answer = rows.filter(i => i.type === "assistant_message" && i.text).at(-1);
    // Messages are chronological. A page of activity can consist entirely of tool items.
    if (full || (!answer && (!isLive(status) || t.pendingRequestCount))) {
      const messages = dialogue ?? await this.read(threadId, "messages", 16, 4000, signal);
      answer = messages.items.filter(i => (!selected || i.runId === selected) && i.type === "assistant_message" && i.text).at(-1) ?? answer;
    }
    const activity = rows.flatMap(i => {
      const text = activityName(i);
      return text ? [{ position: i.position, text: full ? text : speakable(text).slice(0, 280), time: i.updatedAt,
        ...(full && i.type === "assistant_message" && i.textTruncated ? {id: i.itemId, next: i.nextTextOffset} : {}),
        status: i.status, kind: i.type }] : [];
    }).slice(-12);
    const waiting = !!t.pendingRequestCount && (!selected || selected === t.activeRunId || selected === t.latestRunId);
    const pending = waiting ? await this.pending(threadId, signal) : undefined;
    const question = pending?.questions.length ? (full ? pending.questions.map(ask).join(" ") : ask(pending.questions[0])) : "";
    const result = answer?.text || "";
    const text = question || (waiting ? "Eine Freigabe wartet in T3 Code." :
      status === "failed" ? "T3 meldet einen Fehler. " + result :
      ["cancelled", "interrupted", "rolled_back"].includes(status) ? "Der Auftrag wurde gestoppt." :
      result || speechState(t));
    return {
      ...summary(t, projects), status, runId: selected, model: run?.executedModel || run?.model || t.model,
      waiting, blocked: !!t.blockedOnThreadWait && isLive(status) && selected === (t.activeRunId || t.latestRunId),
      question: question || null, activity,
      revision: createHash("sha256").update(JSON.stringify([selected, status, t.title, t.blockedOnThreadWait,
        t.pendingBackgroundTasks?.length || 0, t.pendingRequestCount, activity.at(-1), question])).digest("hex").slice(0, 16),
      ...(full ? { history: true, answerId: answer?.itemId,
        answerNext: answer?.textTruncated ? answer.nextTextOffset : null } : {}),
      text: speakable(text).slice(0, 1800), answer: full ? result : undefined,
    };
  }

  /** A bounded wait can cover a whole short job without a client poll interval. Subscribe
   * before reading the run. Neither event text nor the wait result is a spoken answer. */
  async watch(threadId: string, runId: string | undefined, waitMs: number, signal: AbortSignal, known?: string) {
    const stop = new AbortController();
    const linked = AbortSignal.any([signal, stop.signal]);
    const endStreams = new AbortController();
    const streams = AbortSignal.any([linked, endStreams.signal]);
    const until = Date.now() + waitMs;
    const timeout = setTimeout(() => stop.abort(), waitMs);
    const read = () => this.detail(threadId, runId, false, signal);
    const fallback = async () => {
      endStreams.abort();
      const remaining = until - Date.now();
      if (remaining < 30) return false;
      try {
        await this.transport.call("t3_thread_wait", {
          threadId, ...(runId ? { runId } : {}), timeoutMs: Math.min(1200, remaining),
        }, linked);
        return true;
      } catch {
        signal.throwIfAborted();
        return false; // Older MCP. The client paces regular reads of the run.
      }
    };
    let armed = false;
    let alarm: NodeJS.Timeout | undefined;
    try {
      signal.throwIfAborted();
      let active!: () => void;
      const ready = new Promise<void>(resolve => { active = () => { armed = true; resolve(); }; });
      const wake: Promise<Wake> = this.transport.changes?.(threadId, runId, streams, active)
        .catch(() => "unsupported" as const) ?? Promise.resolve("unsupported");
      // Don't let slow stream negotiation delay delivery of a result that's already available.
      const grace = new Promise<void>(resolve => { alarm = setTimeout(resolve, Math.min(90, waitMs)); });
      const first = await Promise.race([ready, wake, grace]);
      if (alarm) clearTimeout(alarm);
      signal.throwIfAborted();
      const subscribed = armed;
      if (!subscribed) endStreams.abort();
      const current = await read();
      signal.throwIfAborted();
      if ((known && known !== current.revision) || current.waiting || !isLive(current.status) || linked.aborted || (first && first !== "unsupported"))
        return current;
      if (!subscribed || first === "unsupported") {
        // A completion can have fallen between a snapshot and a late subscription.
        // wait() also returns immediately for an already finished run.
        return await fallback() ? await read() : current;
      }
      const event = await wake;
      signal.throwIfAborted();
      if (event === "unsupported" && !(await fallback())) return current;
      if (event === "timeout") return current; // The next request always begins with a fresh read.
      return await read();
    } finally {
      clearTimeout(alarm);
      clearTimeout(timeout);
      stop.abort();
    }
  }

  async interrupt(threadId: string, requestId: string, runId?: string) {
    this.settler.cancel(threadId);
    return this.transport.call<{status: string}>("t3_thread_interrupt", {
      threadId, ...(runId ? {runId} : {}), clientRequestId: requestId, stop: true,
    });
  }

  /** A phone can start its next call before the first launch has returned. Serialize only the
   * short routing operation, not the agent run. Different phones never block each other. */
  private ordered<R>(device: string, operation: () => Promise<R>): Promise<R> {
    const previous = this.routing.get(device);
    const response = previous ? previous.catch(() => undefined).then(operation) : operation();
    this.routing.set(device, response);
    const release = () => { if (this.routing.get(device) === response) this.routing.delete(device); };
    response.then(release, release);
    return response;
  }

  mainThreads(device: string) { return this.mains.list(device); }

  private verifyMain(thread: ThreadRecord, projectId: string, threadId: string) {
    if (thread.threadId !== threadId || thread.projectId !== projectId || isChild(thread) ||
        thread.deletedAt || thread.archivedAt || thread.archived || ["deleted", "archived"].includes(thread.status)) {
      throw new PublicError(409, "main_invalid",
        "Dieser Thread ist als Hauptthread nicht verfügbar. Wähle im Projekt einen anderen Hauptthread.");
    }
  }

  /** Rebinding only changes the reference. Never archive, interrupt or settle the previous thread. */
  setMain(device: string, projectId: string, threadId?: string) {
    return this.ordered(device, async () => {
      const project = (await this.catalog()).projects.find(p => p.id === projectId);
      if (!project || noProject(project)) invalid("Bitte ein T3-Projekt mit eigenem Verlauf wählen.");
      if (threadId) {
        const { thread } = await this.read(threadId, "messages", 1, 150);
        this.verifyMain(thread, projectId, threadId);
        this.settler.cancel(threadId);
      }
      this.mains.set(device, projectId, threadId);
      return { projectId, threadId: threadId ?? null };
    });
  }

  /** Collapse retries and concurrent deliveries. T3 also sees a deterministic command ID. */
  dispatch(device: string, cmd: Command): Promise<Outcome> {
    const id = createHash("sha256").update(device + "\0" + value(cmd.requestId, 128)).digest("hex");
    const now = Date.now();
    for (const [k,v] of this.receipts) if (now - v.at > 3600000) this.receipts.delete(k);
    for (const [k,v] of this.focus) if (now - v.updated > 7200000) this.focus.delete(k);
    for (const [k,v] of this.counts) if (now - v.at > 120000) this.counts.delete(k);
    const existing = this.receipts.get(id);
    if (existing) return existing.response;
    const key = device + "/" + value(cmd.sessionId, 128);
    const response = this.ordered(device, () => this.route(device, key, id, cmd));
    this.receipts.set(id, {at: now, response});
    response.catch(() => { this.receipts.delete(id); });
    return response;
  }

  private async route(device: string, key: string, clientRequestId: string, cmd: Command): Promise<Outcome> {
    let message = value(cmd.message, 24000);
    const auto = cmd.projectId === "auto";
    let available = await this.catalog();
    const selected = auto ? cmd.fallbackProjectId : cmd.projectId;
    if (selected && !available.projects.some(p => p.id === selected)) available = await this.catalog(true);
    const { projects, models, defaultProject } = available;
    const named = auto ? projectFromSpeech(message, projects, this.config.projectHints) : undefined;
    const last = this.focus.get(key);
    const previousProject = auto && cmd.threadMode === "project" && last ? projects.find(p => p.id === last.projectId) : undefined;
    const fallback = auto && cmd.fallbackProjectId ? projects.find(p => p.id === cmd.fallbackProjectId) : undefined;
    if (auto && cmd.fallbackProjectId && !fallback && !named && !previousProject) invalid("Bitte das Standardprojekt erneut auswählen.");
    const activeProject = auto ? named || previousProject || fallback || defaultProject : projects.find(x => x.id === cmd.projectId);
    if (!activeProject) invalid("Bitte das Projekt erneut auswählen.");
    const remember = (t: Target) => this.focus.set(key, { ...t, updated: Date.now() });
    const immediate = (text: string): Outcome => ({ text, watching: false });
    // Outside No Project a whole utterance reaches T3. Route T3 metadata before selecting
    // a main. Literal dictation into an explicitly selected thread remains literal.
    const projectMode = cmd.threadMode === "project" && !noProject(activeProject);
    const forcedNew = !!cmd.newThread || cmd.threadMode === "side" ||
      (projectMode ? !cmd.threadId && separateJob(message) : !cmd.direct && explicitNew(message));
    const previousCount = this.counts.get(key);
    this.counts.delete(key);
    if (!forcedNew && !(cmd.threadId && cmd.direct)) {
      let query = metadataQuery(message, projects, this.config.projectHints);
      if (!query && threadCountFollowUp(message)) {
        const prior = cmd.context?.split("\n").filter(line => /^User: /i.test(line)).at(-2);
        const context = previousCount || (prior && metadataQuery(prior.slice(6), projects, this.config.projectHints));
        if (context && (!("topic" in context) || context.topic === "threads")) {
          query = metadataQuery(expandThreadCount(message), projects);
          if (query) query = { ...query, project: context.project, children: context.children,
            count: !/\b(welche|which)\b/.test(normalize(message)) };
        }
      }
      if (query) {
        const text = await metadataAnswer(query, projects, models, args => this.list(args));
        if (query.topic === "threads")
          this.counts.set(key, {at:Date.now(), project:query.project, children:query.children});
        return { ...immediate(text), source: "mcp" };
      }
    }
    const savedMain = projectMode && !forcedNew ? this.mains.get(device, activeProject.id) : undefined;
    const follow = !forcedNew && last && (auto && !named || last.projectId === activeProject.id) ? last : undefined;
    let threadId = !forcedNew && cmd.threadId ? value(cmd.threadId, 512) : undefined;
    const stop = async (id: string) => {
      const result = await this.interrupt(id, clientRequestId);
      return immediate(result.status === "interrupt_requested" ? "T3 hat den Stopp angefordert." : "Der Auftrag läuft nicht mehr.");
    };
    if ((!cmd.direct || (projectMode && !threadId)) && !forcedNew) {
      if (wantsProjectList(message)) return immediate("T3-Projekte: " + projects.map(p => p.title).join(", "));
      const command = namedThreadCommand(message);
      if (command) {
        const { matches } = await this.search(command.query, auto ? undefined : activeProject.id);
        const found = selectThread(command.query, matches);
        if (!matches.length) return immediate("Ich finde keinen passenden Thread für „" + command.query + "“.");
        if (command.kind === "search" || !found) {
          const names = matches.slice(0, 5).map(t => label(t) + " in " +
            (projects.find(p => p.id === t.projectId)?.title || "T3")).join(". ");
          return immediate("Gefunden: " + names + (command.kind === "search" ? "." : ". Welchen Thread meinst du genau?"));
        }
        if (command.kind === "stop") return stop(found.threadId);
        threadId = found.threadId;
        if (!command.message) {
          const detail = await this.detail(threadId);
          remember({ threadId, projectId: detail.projectId });
          return immediate(detail.title + ". " + detail.text);
        }
        message = command.message;
      } else if (wantsStatus(message)) {
        const scope = projectMode ? activeProject : named;
        const all = await this.active(scope ? {projectId: scope.id, allProjects: false} : {});
        const items = all.threads.filter(t => !isChild(t));
        const candidate = matchThread(message, items);
        const specific = threadId || candidate?.threadId ||
          (/\b(das|damit|er|sie|letzten|diesem|stand|status|auftrag)\b/.test(normalize(message)) ? follow?.threadId || savedMain : undefined);
        if (specific) {
          const detail = await this.detail(specific);
          return immediate(detail.title + ". " + detail.text);
        }
        const counts = runningCounts(all.threads);
        return immediate(!items.length ? "Aktuell laufen keine passenden T3-Aufträge." :
          counts.activeCount + " aktiv, " + counts.waitingCount + " wartend. " +
          items.map(t => t.model + ": " + speechState(t)).join(". ").slice(0, 1300));
      } else if (wantsStop(message)) {
        const id = threadId || follow?.threadId || savedMain;
        if (!id) return immediate("Welchen laufenden Auftrag meinst du?");
        return stop(id);
      }
      if (!projectMode && !threadId && continuation(message)) threadId = follow?.threadId;
      if (!projectMode && !threadId && follow?.threadId) {
        const t = (await this.read(follow.threadId, "messages", 1, 150)).thread;
        // A direct answer to a waiting agent needs no conversational prefix.
        if (t.pendingRequestCount) threadId = t.threadId;
      }
    }

    threadId ??= savedMain;
    if (threadId) {
      const main = !!savedMain && savedMain === threadId;
      const { thread } = await this.read(threadId, "messages", 1, 160);
      if (main) this.verifyMain(thread, activeProject.id, threadId);
      this.settler.cancel(threadId);
      if (thread.pendingRequestCount) {
        const pending = await this.pending(threadId);
        if (pending?.questions.length) {
          remember({ threadId, projectId: thread.projectId });
          const step = this.questions.respond(device, threadId, pending, message);
          if ("prompt" in step) return immediate(step.prompt);
          await this.transport.call("t3_pending_request", { threadId, requestId: pending.requestId, action: "respond",
            answers: step.answers });
          this.questions.clear(device, threadId, pending);
          return { threadId, title: label(thread), ...(main ? { main: true } : {}), projectId: thread.projectId, runId: thread.activeRunId, text: "T3 hat deine Antwort erhalten.", watching: true };
        }
      }
      const sent = await this.transport.call<{ runId: string | null; delivery: string }>("t3_thread_send",
        { threadId, mode: "auto", message, clientRequestId });
      remember({threadId, projectId: thread.projectId});
      return { threadId, title: label(thread), runId: sent.runId, projectId: thread.projectId, watching: true,
        subject: callHeading(message), ...(main ? { main: true } : {}), text: "In „" + label(thread) + "“ fortgesetzt." };
    }

    let modelSelection: Record<string, unknown> | undefined;
    if (cmd.model || cmd.effort) {
      const model = cmd.model ? value(cmd.model) : this.config.model;
      const provider = cmd.provider ? value(cmd.provider) : this.config.provider;
      const chosen = models.find(m => m.provider === provider && m.model === model);
      if (cmd.model && !chosen) invalid("Das Modell ist nicht mehr verfügbar.");
      const effort = cmd.effort && chosen?.options?.find(o => o.values.includes(cmd.effort!));
      if (cmd.effort && !effort) invalid("Diese Denkstufe ist für das Modell nicht verfügbar.");
      if (model && provider) {
        modelSelection = { instanceId: provider, provider, model, ...(effort ? { options: { [effort.id]: cmd.effort } } : {}) };
      }
    } else {
      const configuredBase: DefaultModel | undefined = this.config.model && this.config.provider
        ? { provider: this.config.provider, model: this.config.model } : undefined;
      const base = configuredBase ?? activeProject.defaultModel;
      const requestedEffort = cmd.defaultEffort !== undefined ? cmd.defaultEffort : this.config.effort;
      const policy = requestedEffort && requestedEffort.toLowerCase() !== DEFAULT_EFFORT_PROJECT ? requestedEffort : undefined;
      if (policy && base) {
        const chosen = await this.lookupModel(base.provider, base.model, models);
        const effortOption = chosen?.options?.[0];
        const resolved = effortOption ? resolveDefaultEffort(policy, effortOption.values) : undefined;
        if (effortOption && resolved) {
          modelSelection = {
            instanceId: base.provider, provider: base.provider, model: base.model,
            options: { ...(base.options ?? {}), [effortOption.id]: resolved },
          };
        } else if (configuredBase) {
          modelSelection = { instanceId: configuredBase.provider, provider: configuredBase.provider, model: configuredBase.model };
        }
      } else if (configuredBase) {
        modelSelection = { instanceId: configuredBase.provider, provider: configuredBase.provider, model: configuredBase.model };
      }
    }
    const main = projectMode && !forcedNew;
    const projectWork = !!cmd.threadMode && !noProject(activeProject);
    const title = taskTitle(message, activeProject);
    const context = !projectWork && !cmd.direct && !forcedNew && !follow && cmd.context && continuation(message)
      ? cmd.context.split("\n").slice(0, -1).join("\n").trim() : "";
    // T3 starts in the project checkout. Providers discover instructions there in the
    // normal hierarchy. Keep repository data out of Live and forward the user's words verbatim.
    const args = { projectId: activeProject.id, title, generateTitle: true, clientRequestId,
      ...(projectWork ? {workspaceStrategy: {type: "root"}} : {}),
      message: context ? "Bisheriges Gespräch als Kontext (Zitat)\n" + JSON.stringify(context) +
        "\n\nAktueller Sprachauftrag\n" + message : message,
      runtimeMode: this.config.mcp.access, interactionMode: "default",
      ...(modelSelection ? { modelSelection } : {}) };
    const started = await this.transport.call<{ threadId: string; runId: string | null }>("t3_thread_launch", args);
    remember({threadId: started.threadId, projectId: activeProject.id});
    if (main) this.mains.set(device, activeProject.id, started.threadId);
    // Evaluate intent without the spoken routing cue. T3 always receives the original message.
    const lookup = forcedNew ? message.replace(/\b(?:nebenbei|parallel(?: dazu)?|separat|in parallel)\b/gi, " ") : message;
    const autoSettle = !main && !!cmd.autoSettle && shouldAutoSettle(lookup, cmd.autoSettle) &&
      this.settler.watch(started.threadId, started.runId, cmd.autoSettle);
    return { threadId: started.threadId, title, runId: started.runId, projectId: activeProject.id,
      subject: callHeading(message),
      watching: true, ...(main ? { main: true } : {}), ...(autoSettle ? { autoSettle: true } : {}),
      text: (main ? "Hauptthread in " : "Gestartet in ") + activeProject.title + "." };
  }
}
