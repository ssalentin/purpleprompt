import assert from "node:assert/strict";
import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterEach, describe, it } from "node:test";
import { loadConfig } from "../src/config.js";
import { type Thread } from "../src/routing.js";
import { AutoSettler, type TimerHandle } from "../src/settle.js";
import { T3, type Command, type T3Transport } from "../src/t3.js";

const NO_PROJECT_ID = "00000000-0000-4000-8000-000000000000";
const PERSONAL_ID = "6f2c9a10-4b7e-4d3a-9c1e-8a7b6c5d4e3f";
const SHOP_ID = "a1b2c3d4-5e6f-4a7b-8c9d-0e1f2a3b4c5d";
const SELECTED_ID = "99999999-1111-4222-8333-444444444444";
const projects = [{ id: NO_PROJECT_ID, title: "No project" }, { id: PERSONAL_ID, title: "Personal" }, { id: SHOP_ID, title: "Webshop" }];
type StoredThread = Thread & { runCount?: number; itemCount?: number; settled?: boolean };

class FakeClock {
  nowMs = 1_000_000;
  tasks: { due: number; fn: () => void; done?: boolean }[] = [];
  now = () => this.nowMs;
  setTimer = (fn: () => void, ms: number): TimerHandle => {
    const task = { due: this.nowMs + Math.max(0, ms), fn };
    this.tasks.push(task);
    return { task, unref() {} } as TimerHandle;
  };
  clearTimer = (h: TimerHandle) => {
    const tagged = h as TimerHandle & { task?: { done?: boolean } };
    if (tagged.task) tagged.task.done = true;
  };
  async advance(ms: number) {
    const end = this.nowMs + ms;
    while (true) {
      for (let i = 0; i < 6; i++) await Promise.resolve();
      const next = this.tasks.filter(t => !t.done && t.due <= end).sort((a, b) => a.due - b.due)[0];
      if (!next) break;
      next.done = true; this.nowMs = next.due; next.fn();
    }
    this.nowMs = end;
    for (let i = 0; i < 6; i++) await Promise.resolve();
  }
}

const tempDirs: string[] = [];
afterEach(() => { while (tempDirs.length) rmSync(tempDirs.pop()!, { recursive: true, force: true }); });

function setup(extraEnv: Record<string, string> = {}) {
  const stateDir = mkdtempSync(join(tmpdir(), "t3talk-continuity-"));
  tempDirs.push(stateDir);
  const calls: { name: string; args: Record<string, unknown> }[] = [];
  const clock = new FakeClock();
  let serial = 0, launchGate: Promise<void> | undefined;
  const seed = (id: string, projectId: string, title: string, status: string, sub = false): [string, StoredThread] => [
    id, { threadId: id, projectId, title, model: "gpt-5.4", status, latestRunId: "run-" + id.slice(-4),
      ...(sub ? { parentThreadId: "11111111-0000-4000-8000-000000000001", relationshipToParent: "subagent" as const } : {}) },
  ];
  const threads = new Map<string, StoredThread>([
    seed(SELECTED_ID, PERSONAL_ID, "Manueller Thread", "idle"),
    seed("11111111-0000-4000-8000-000000000001", SHOP_ID, "Checkout", "running"),
    seed("11111111-0000-4000-8000-000000000002", PERSONAL_ID, "Reise", "waiting"),
    seed("11111111-0000-4000-8000-000000000003", SHOP_ID, "Worker", "running", true),
  ]);
  const transport: T3Transport = {
    async call<T>(name: string, args: Record<string, unknown>) {
      calls.push({ name, args });
      if (name === "t3_project_list") return { projects, nextCursor: null } as T;
      if (name === "orchestrator_capabilities") {
        return { providers: [{ canRunChildTask: true, providerInstanceId: "openai", models: [{ id: "gpt-5.4", label: "GPT-5.4" }] }] } as T;
      }
      if (name === "t3_thread_list") {
        const statuses = args.statuses as string[] | undefined;
        const rows = [...threads.values()].filter(t => (!args.projectId || t.projectId === args.projectId) &&
          (!statuses || statuses.includes(t.status)) && (args.includeSubagents !== false || !t.parentThreadId));
        return { threads: rows, total: rows.length, nextCursor: null } as T;
      }
      if (name === "t3_thread_read") {
        const t = threads.get(String(args.threadId));
        if (!t) throw Error("Unknown thread: " + args.threadId);
        const runId = t.latestRunId || "run-0";
        return { thread: t, hasMore: false,
          recentRuns: [{ runId, model: t.model, status: t.status, completedAt: t.status === "completed" ? "2026-12-17T17:00:00.000Z" : null }],
          items: [{ position: 1, type: "assistant_message", status: "completed", runId, text: "Erledigt." }] } as T;
      }
      if (name === "t3_thread_launch") {
        if (launchGate) await launchGate;
        const n = String(++serial).padStart(12, "0");
        const threadId = "10000000-0000-4000-8000-" + n, runId = "20000000-0000-4000-8000-" + n;
        threads.set(threadId, { threadId, projectId: String(args.projectId), title: String(args.title || "Thread"),
          model: "gpt-5.4", status: "completed", activeRunId: null, latestRunId: runId, runCount: 1, itemCount: 1, settled: false });
        return { threadId, runId } as T;
      }
      if (name === "t3_thread_send") {
        const t = threads.get(String(args.threadId));
        if (!t) throw Error("Unknown thread: " + args.threadId);
        const runId = "30000000-0000-4000-8000-" + String(++serial).padStart(12, "0");
        t.latestRunId = runId; t.runCount = (t.runCount ?? 1) + 1;
        return { runId, delivery: "started" } as T;
      }
      if (name === "t3_thread_organize") {
        const t = threads.get(String(args.threadId));
        if (t) t.settled = true;
        return { sequence: 1 } as T;
      }
      throw Error("Unexpected call: " + name);
    },
  };
  const makeConfig = () => loadConfig({ TALK_STATE: stateDir, T3_PROJECT: "personal", T3_ACCESS: "full-access", ...extraEnv });
  const makeSettler = () => new AutoSettler(transport, { initialDelayMs: 20, graceMs: 20, now: clock.now, setTimer: clock.setTimer, clearTimer: clock.clearTimer });
  const settler = makeSettler();
  return { calls, clock, settler, t3: new T3(transport, makeConfig(), settler),
    makeT3: () => new T3(transport, makeConfig(), makeSettler()), holdLaunch: (p?: Promise<void>) => { launchGate = p; } };
}

describe("Project thread continuity", () => {
  it("answers direct T3 metadata queries with zero worker launches or sends even with direct=true", async () => {
    const { t3, calls } = setup();
    for (const direct of [false, true]) {
      const res = await t3.dispatch("phone-1", { threadMode: "project", projectId: PERSONAL_ID,
        sessionId: "m-" + direct, requestId: "m-" + direct, direct, message: "Wie viele Threads laufen jetzt gerade in T3?" });
      assert.equal(res.source, "mcp");
      assert.equal(res.watching, false);
      assert.equal(res.threadId, undefined);
      assert.match(res.text, /1 Hauptthread.*1 wartet.*1 Unteragent aktiv/);
    }
    assert.equal(calls.filter(c => c.name === "t3_thread_launch" || c.name === "t3_thread_send").length, 0);
  });

  it("reuses persistent main across sessions/restarts, isolates projects & devices, and never auto-settles main", async () => {
    const { t3, makeT3, calls, clock, settler } = setup({ T3_PROJECT_HINTS: JSON.stringify({ Webshop: ["Vertrieb"] }) });
    const speech1 = "Was steht heute im Kalender?";
    const first = await t3.dispatch("phone-1", { threadMode: "project", projectId: "auto", sessionId: "s1", requestId: "r1", message: speech1, autoSettle: "all" });
    assert.equal(first.projectId, PERSONAL_ID);
    assert.equal(first.autoSettle, undefined);
    assert.equal(settler.isWatching(first.threadId!), false);
    const launch1 = calls.find(c => c.name === "t3_thread_launch")!.args;
    assert.deepEqual(launch1.workspaceStrategy, { type: "root" });
    assert.ok(String(launch1.message).includes(speech1));
    await clock.advance(200);
    assert.equal(calls.filter(c => c.name === "t3_thread_organize").length, 0);

    const speech2 = "Prüfe bitte die offenen Aufgaben für morgen!";
    const second = await t3.dispatch("phone-1", { threadMode: "project", projectId: PERSONAL_ID, sessionId: "s2", requestId: "r2", message: speech2, autoSettle: "all" });
    assert.equal(second.threadId, first.threadId);
    assert.ok(String(calls.at(-1)?.args.message).includes(speech2));

    const afterRestart = await makeT3().dispatch("phone-1", { threadMode: "project", projectId: PERSONAL_ID, sessionId: "s3", requestId: "r3", message: "Weiter nach Neustart." });
    assert.equal(afterRestart.threadId, first.threadId);

    const shopByName = await t3.dispatch("phone-1", { threadMode: "project", projectId: "auto", sessionId: "s4", requestId: "r4", message: "Prüfe im Webshop die Versandarten." });
    assert.equal(shopByName.projectId, SHOP_ID);
    assert.notEqual(shopByName.threadId, first.threadId);
    const shopByHint = await t3.dispatch("phone-1", { threadMode: "project", projectId: "auto", sessionId: "s5", requestId: "r5", message: "Aktualisiere für den Vertrieb die Rabatte." });
    assert.equal(shopByHint.threadId, shopByName.threadId);

    const metaAfterMain = await t3.dispatch("phone-1", { threadMode: "project", projectId: PERSONAL_ID, direct: true, sessionId: "s6", requestId: "r6", message: "Welche Projekte gibt es in T3?" });
    assert.equal(metaAfterMain.source, "mcp");

    const otherDevice = await t3.dispatch("phone-2", { threadMode: "project", projectId: PERSONAL_ID, sessionId: "s7", requestId: "r7", message: "Zweites Telefon." });
    assert.notEqual(otherDevice.threadId, first.threadId);
    const phone1Again = await t3.dispatch("phone-1", { threadMode: "project", projectId: PERSONAL_ID, sessionId: "s8", requestId: "r8", message: "Erstes Telefon bleibt getrennt." });
    assert.equal(phone1Again.threadId, first.threadId);
  });

  it("prevents duplicate mains on overlap, keeps main intact on side jobs & selected threadId, and skips main for No project", async () => {
    const { t3, calls, clock, holdLaunch } = setup();
    let release!: () => void;
    holdLaunch(new Promise<void>(r => { release = r; }));
    const cmdA: Command = { threadMode: "project", projectId: PERSONAL_ID, sessionId: "c1", requestId: "dup", message: "Erster Start." };
    const cmdB: Command = { threadMode: "project", projectId: PERSONAL_ID, sessionId: "c2", requestId: "overlap", message: "Überlappender Ruf." };
    const pending = Promise.all([t3.dispatch("phone-1", cmdA), t3.dispatch("phone-1", cmdA), t3.dispatch("phone-1", cmdB)]);
    for (let i = 0; i < 8; i++) await Promise.resolve();
    release();
    const [a1, a2, b] = await pending;
    holdLaunch(undefined);
    assert.deepEqual(a1, a2);
    assert.equal(b.threadId, a1.threadId);
    assert.equal(calls.filter(c => c.name === "t3_thread_launch").length, 1);
    assert.equal(calls.filter(c => c.name === "t3_thread_send").length, 1);

    const side = await t3.dispatch("phone-1", { threadMode: "side", projectId: PERSONAL_ID, sessionId: "c3", requestId: "side-1", message: "Wie wird das Wetter morgen?", autoSettle: "all" });
    assert.notEqual(side.threadId, a1.threadId);
    assert.equal(side.autoSettle, true);
    assert.deepEqual(calls.at(-1)?.args.workspaceStrategy, { type: "root" });
    await clock.advance(200);
    assert.deepEqual(calls.filter(c => c.name === "t3_thread_organize").map(c => c.args.threadId), [side.threadId]);

    const picked = await t3.dispatch("phone-1", { threadMode: "project", projectId: PERSONAL_ID, threadId: SELECTED_ID, sessionId: "c3", requestId: "sel-0", message: "Ergänze hier ein Detail." });
    assert.equal(picked.threadId, SELECTED_ID);
    const dictated = await t3.dispatch("phone-1", { threadMode: "project", projectId: PERSONAL_ID, threadId: SELECTED_ID, direct: true, sessionId: "c3", requestId: "sel-1", message: "Wie viele Threads laufen in T3?" });
    assert.equal(dictated.threadId, SELECTED_ID);
    const backToMain = await t3.dispatch("phone-1", { threadMode: "project", projectId: PERSONAL_ID, sessionId: "c3", requestId: "main-again", message: "Zurück zum Hauptthread." });
    assert.equal(backToMain.threadId, a1.threadId);

    const np1 = await t3.dispatch("phone-1", { threadMode: "project", projectId: NO_PROJECT_ID, sessionId: "np1", requestId: "np-1", message: "Frage ohne Projekt." });
    assert.equal("workspaceStrategy" in calls.at(-1)!.args, false);
    const np2 = await t3.dispatch("phone-1", { threadMode: "project", projectId: NO_PROJECT_ID, sessionId: "np2", requestId: "np-2", message: "Zweite Frage ohne Projekt." });
    assert.notEqual(np2.threadId, np1.threadId);
  });
  it("keeps the spoken project for follow-ups, then restores the phone default on a new call", async () => {
    const { t3, calls } = setup();
    const ask = (sessionId: string, requestId: string, message: string) => t3.dispatch("phone",
      { sessionId, requestId, threadMode: "project", direct: true, projectId: "auto",
        fallbackProjectId: PERSONAL_ID, message });
    const web = await ask("a", "web", "Prüf im Webshop den Build.");
    assert.equal(web.projectId, SHOP_ID);
    const meta = await ask("a", "count", "Wie viele Threads laufen jetzt gerade in T3?");
    assert.equal(meta.source, "mcp");
    const follow = await ask("a", "follow", "Und wie weit ist er?");
    assert.equal(follow.threadId, web.threadId);
    assert.equal(calls.at(-1)?.name, "t3_thread_send");
    const personal = await ask("b", "next", "Was steht auf meiner Einkaufsliste?");
    assert.equal(personal.projectId, PERSONAL_ID);
    assert.notEqual(personal.threadId, web.threadId);
    assert.equal((await ask("b", "return", "Weiter im Webshop.")).threadId, web.threadId);
  });
  it("uses the chosen default for ambiguous auto requests and keeps explicitly parallel jobs separate", async () => {
    const { t3, calls } = setup();
    const ask = (requestId: string, message: string, projectId = "auto") => t3.dispatch("phone",
      {requestId, sessionId: requestId, threadMode:"project", direct:true, fallbackProjectId:SHOP_ID,
        projectId, message, autoSettle:"lookups"});
    const first = await ask("first", "Lies die Anweisungen im Repo und prüfe den Build.");
    assert.equal(first.projectId, SHOP_ID);
    assert.ok(first.main);
    assert.equal(calls.at(-1)?.args.message, "Lies die Anweisungen im Repo und prüfe den Build.");
    assert.deepEqual(calls.at(-1)?.args.workspaceStrategy, {type:"root"});
    const other = await ask("other", "Schau im Projekt Personal nach meinem Kalender.");
    assert.equal(other.projectId, PERSONAL_ID);
    assert.notEqual(other.threadId, first.threadId);
    const separate = await ask("parallel", "Schau parallel nach, was heute im Kalender steht.");
    assert.notEqual(separate.threadId, first.threadId);
    assert.ok(separate.autoSettle);
    assert.ok(!separate.main);
    assert.equal(calls.at(-1)?.args.message, "Schau parallel nach, was heute im Kalender steht.");
    for (const [id, message] of [
      ["ordinary", "Kann der Build parallel laufen?"], ["negative", "Bitte keinen neuen Thread aufmachen."],
      ["return", "Was war meine erste Frage?"],
    ]) {
      const result = await ask(id, message);
      assert.equal(result.threadId, first.threadId);
      assert.equal(calls.at(-1)?.name, "t3_thread_send");
    }
    const explicit = await ask("explicit", "Was weißt du noch?", PERSONAL_ID);
    assert.equal(explicit.threadId, other.threadId);
  });
});
