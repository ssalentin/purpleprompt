import assert from "node:assert/strict";
import { mkdtempSync, rmSync } from "node:fs";
import * as http from "node:http";
import type { AddressInfo } from "node:net";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterEach, describe, it } from "node:test";
import { loadConfig } from "../src/config.js";
import { Devices } from "../src/devices.js";
import { threadCountFollowUp } from "../src/metadata.js";
import { type Thread } from "../src/routing.js";
import { gateway } from "../src/server.js";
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
const activeServers: http.Server[] = [];
afterEach(async () => {
  while (activeServers.length) {
    const server = activeServers.pop()!;
    await new Promise<void>(resolve => {
      server.close(() => resolve());
      server.closeAllConnections?.();
    });
  }
  while (tempDirs.length) rmSync(tempDirs.pop()!, { recursive: true, force: true });
});

function httpJson(
  baseUrl: string,
  method: string,
  reqPath: string,
  options: { headers?: Record<string, string>; json?: unknown } = {},
): Promise<{ status: number; body: Record<string, unknown> }> {
  return new Promise((resolve, reject) => {
    const url = new URL(reqPath, baseUrl);
    const headers: Record<string, string> = { ...(options.headers ?? {}) };
    let payload: Buffer | undefined;
    if (options.json !== undefined) {
      payload = Buffer.from(JSON.stringify(options.json), "utf8");
      headers["Content-Type"] = "application/json";
      headers["Content-Length"] = String(payload.length);
    }
    const req = http.request(
      { hostname: url.hostname, port: Number(url.port), path: url.pathname + url.search, method, headers, agent: false },
      res => {
        const chunks: Buffer[] = [];
        res.on("data", (c: Buffer) => chunks.push(c));
        res.on("end", () => {
          resolve({ status: res.statusCode ?? 0, body: JSON.parse(Buffer.concat(chunks).toString("utf8")) });
        });
        res.on("error", reject);
      },
    );
    req.on("error", reject);
    if (payload) req.write(payload);
    req.end();
  });
}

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
  return { stateDir, makeConfig, transport, calls, clock, settler, t3: new T3(transport, makeConfig(), settler),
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

  it("sets generateTitle=false with stable main title vs generateTitle=true with friendly fallback for side, keeping messages verbatim", async () => {
    const { t3, calls } = setup();
    const germanQ = "Gut, was habe ich morgen für Termine?";
    const main = await t3.dispatch("phone-1", {
      threadMode: "project",
      projectId: PERSONAL_ID,
      sessionId: "t-1",
      requestId: "main-title",
      message: germanQ,
      autoSettle: "lookups",
    });
    assert.equal(main.main, true);
    assert.equal(main.title, "T3 Talk · Personal");
    assert.equal(main.autoSettle, undefined);
    const mainLaunch = calls.find(c => c.name === "t3_thread_launch")!.args;
    assert.equal(mainLaunch.generateTitle, false);
    assert.equal(mainLaunch.title, "T3 Talk · Personal");
    assert.equal(mainLaunch.message, germanQ);

    const sideDe = await t3.dispatch("phone-1", {
      threadMode: "side",
      projectId: PERSONAL_ID,
      sessionId: "t-1",
      requestId: "side-de",
      message: germanQ,
      autoSettle: "lookups",
    });
    assert.equal(sideDe.main, undefined);
    assert.equal(sideDe.title, "Termine für morgen");
    assert.equal(sideDe.autoSettle, true);
    const sideDeLaunch = calls.filter(c => c.name === "t3_thread_launch").at(-1)!.args;
    assert.equal(sideDeLaunch.generateTitle, true);
    assert.equal(sideDeLaunch.title, "Termine für morgen");
    assert.equal(sideDeLaunch.message, germanQ);

    const englishQ = "Can you please check my calendar?";
    const sideEn = await t3.dispatch("phone-1", {
      threadMode: "side",
      projectId: PERSONAL_ID,
      sessionId: "t-1",
      requestId: "side-en",
      message: englishQ,
      autoSettle: "lookups",
    });
    assert.equal(sideEn.title, "Calendar prüfen");
    assert.equal(sideEn.autoSettle, true);
    const sideEnLaunch = calls.filter(c => c.name === "t3_thread_launch").at(-1)!.args;
    assert.equal(sideEnLaunch.generateTitle, true);
    assert.equal(sideEnLaunch.title, "Calendar prüfen");
    assert.equal(sideEnLaunch.message, englishQ);

    // Main thread remains bound and stable after side jobs.
    const nextMain = await t3.dispatch("phone-1", {
      threadMode: "project",
      projectId: PERSONAL_ID,
      sessionId: "t-2",
      requestId: "main-again",
      message: "Und zeig mir die Notizen dazu.",
    });
    assert.equal(nextMain.threadId, main.threadId);
    assert.equal(nextMain.main, true);
    assert.equal(nextMain.title, "T3 Talk · Personal");
    assert.equal(calls.at(-1)?.name, "t3_thread_send");
    assert.equal(calls.at(-1)?.args.message, "Und zeig mir die Notizen dazu.");
  });

  it("scopes elided thread-count follow-ups like 'Ja, wie viele aktive?' to the same device and session", async () => {
    assert.equal(threadCountFollowUp("Ja, wie viele aktive?"), true);
    assert.equal(threadCountFollowUp("Und welche laufen gerade?"), true);
    assert.equal(threadCountFollowUp("How many are running?"), true);
    assert.equal(threadCountFollowUp("Gut, was habe ich morgen für Termine?"), false);

    const { t3, makeT3, calls } = setup();

    // Filler-word lead-ins on standalone T3 metadata queries still answer via MCP without launches.
    for (const [id, q] of [
      ["fill-1", "Ähm, ach so, genau, wie viele Threads laufen gerade in T3?"],
      ["fill-2", "Mhm, ja, wie viele Threads warten in T3?"],
    ]) {
      const res = await t3.dispatch("phone-1", {
        threadMode: "project",
        projectId: PERSONAL_ID,
        sessionId: "filler-" + id,
        requestId: id,
        message: q,
      });
      assert.equal(res.source, "mcp", q);
      assert.equal(res.watching, false);
    }
    assert.equal(calls.filter(c => c.name === "t3_thread_launch" || c.name === "t3_thread_send").length, 0);

    // 1. Project-scoped thread count query in (phone-1, sess-1), followed by 'Ja, wie viele aktive?' in same session.
    const first = await t3.dispatch("phone-1", {
      threadMode: "project",
      projectId: PERSONAL_ID,
      sessionId: "sess-1",
      requestId: "cnt-1",
      message: "Wie viele Threads sind im Webshop offen?",
    });
    assert.equal(first.source, "mcp");
    assert.match(first.text, /^In Webshop /);

    const followSame = await t3.dispatch("phone-1", {
      threadMode: "project",
      projectId: PERSONAL_ID,
      sessionId: "sess-1",
      requestId: "cnt-2",
      message: "Ja, wie viele aktive?",
    });
    assert.equal(followSame.source, "mcp");
    assert.equal(followSame.watching, false);
    assert.equal(followSame.threadId, undefined);
    assert.match(followSame.text, /In Webshop läuft 1 Hauptthread\..*1 Unteragent aktiv/);
    assert.equal(calls.filter(c => c.name === "t3_thread_list").at(-1)?.args.projectId, SHOP_ID);

    for (const message of ["Und bitte, wie viele aktive?", "Und dann, wie viele aktive?"]) {
      const afterFiller = await t3.dispatch("phone-1", {
        threadMode: "project", projectId: PERSONAL_ID, sessionId: "sess-1", requestId: message, message,
      });
      assert.equal(afterFiller.source, "mcp");
      assert.match(afterFiller.text, /In Webshop läuft 1 Hauptthread/);
    }

    // Chained follow-up using 'welche' lists names instead of counts only, still preserving Webshop scope.
    const followList = await t3.dispatch("phone-1", {
      threadMode: "project",
      projectId: PERSONAL_ID,
      sessionId: "sess-1",
      requestId: "cnt-3",
      message: "Und welche laufen gerade?",
    });
    assert.equal(followList.source, "mcp");
    assert.match(followList.text, /In Webshop .*Checkout/);
    assert.equal(calls.filter(c => c.name === "t3_thread_launch" || c.name === "t3_thread_send").length, 0);

    // 2. Subagent scope is preserved for 'Ja, wie viele aktive?' in the same session.
    const subFirst = await t3.dispatch("phone-1", {
      threadMode: "project",
      projectId: PERSONAL_ID,
      sessionId: "sess-sub",
      requestId: "sub-1",
      message: "Wie viele Unteragenten gibt es in T3?",
    });
    assert.equal(subFirst.source, "mcp");
    const subFollow = await t3.dispatch("phone-1", {
      threadMode: "project",
      projectId: PERSONAL_ID,
      sessionId: "sess-sub",
      requestId: "sub-2",
      message: "Ja, wie viele aktive?",
    });
    assert.equal(subFollow.source, "mcp");
    assert.match(subFollow.text, /In T3 läuft 1 Unteragent\./);
    assert.equal(calls.filter(c => c.name === "t3_thread_launch" || c.name === "t3_thread_send").length, 0);

    // 3. New device (phone-2), even with the exact same sessionId 'sess-1', must NOT inherit phone-1's count state.
    const newDevice = await t3.dispatch("phone-2", {
      threadMode: "project",
      projectId: PERSONAL_ID,
      sessionId: "sess-1",
      requestId: "dev2-1",
      message: "Ja, wie viele aktive?",
    });
    assert.equal(newDevice.source, undefined);
    assert.equal(newDevice.watching, true);
    assert.ok(newDevice.threadId);
    assert.equal(calls.at(-1)?.name, "t3_thread_launch");
    assert.equal(calls.at(-1)?.args.message, "Ja, wie viele aktive?");

    // 4. Different session on the same device (phone-1, sess-other) without context must NOT inherit sess-1's count state.
    const newSession = await t3.dispatch("phone-1", {
      threadMode: "project",
      projectId: PERSONAL_ID,
      sessionId: "sess-other",
      requestId: "sess2-1",
      message: "Ja, wie viele aktive?",
    });
    assert.equal(newSession.source, undefined);
    assert.equal(newSession.watching, true);
    assert.ok(newSession.threadId);
    assert.equal(calls.at(-1)?.name, "t3_thread_launch");
    assert.equal(calls.at(-1)?.args.message, "Ja, wie viele aktive?");

    // 5. An intervening non-metadata turn in the same session clears the remembered count state.
    const afterWork = await t3.dispatch("phone-1", {
      threadMode: "project",
      projectId: PERSONAL_ID,
      sessionId: "sess-1",
      requestId: "work-1",
      message: "Gut, was habe ich morgen für Termine?",
    });
    assert.equal(afterWork.source, undefined);
    assert.equal(afterWork.threadId, newSession.threadId);
    const staleFollow = await t3.dispatch("phone-1", {
      threadMode: "project",
      projectId: PERSONAL_ID,
      sessionId: "sess-1",
      requestId: "stale-1",
      message: "Ja, wie viele aktive?",
    });
    assert.equal(staleFollow.source, undefined);
    assert.equal(staleFollow.threadId, newSession.threadId);
    assert.equal(calls.at(-1)?.name, "t3_thread_send");
    assert.equal(calls.at(-1)?.args.message, "Ja, wie viele aktive?");

    // 6. Non-thread metadata query (projects) does NOT arm 'Ja, wie viele aktive?'.
    const projMeta = await t3.dispatch("phone-1", {
      threadMode: "project",
      projectId: PERSONAL_ID,
      sessionId: "sess-proj",
      requestId: "proj-1",
      message: "Welche Projekte gibt es in T3?",
    });
    assert.equal(projMeta.source, "mcp");
    const afterProj = await t3.dispatch("phone-1", {
      threadMode: "project",
      projectId: PERSONAL_ID,
      sessionId: "sess-proj",
      requestId: "proj-2",
      message: "Ja, wie viele aktive?",
      context: "User: Welche Projekte gibt es in T3?\nAssistant: In T3 sind 3 Projekte verfügbar.\nUser: Ja, wie viele aktive?",
    });
    assert.equal(afterProj.source, undefined);
    assert.equal(afterProj.threadId, newSession.threadId);

    // 7. After restart, same-call transcript context still resolves 'Ja, wie viele aktive?' via MCP,
    // while explicit direct dictation into a selected thread and explicit side jobs stay unaffected.
    const restarted = makeT3();
    const ctxFollow = await restarted.dispatch("phone-1", {
      threadMode: "project",
      projectId: PERSONAL_ID,
      sessionId: "sess-restarted",
      requestId: "restart-1",
      message: "Ja, wie viele aktive?",
      context: "User: Wie viele Threads sind im Webshop offen?\nAssistant: In Webshop ist 1 Hauptthread offen.\nUser: Ja, wie viele aktive?",
    });
    assert.equal(ctxFollow.source, "mcp");
    assert.match(ctxFollow.text, /In Webshop läuft 1 Hauptthread\./);

    const dictated = await restarted.dispatch("phone-1", {
      threadMode: "project",
      projectId: PERSONAL_ID,
      threadId: SELECTED_ID,
      direct: true,
      sessionId: "sess-restarted",
      requestId: "restart-dictate",
      message: "Ja, wie viele aktive?",
    });
    assert.equal(dictated.source, undefined);
    assert.equal(dictated.threadId, SELECTED_ID);
    assert.equal(calls.at(-1)?.name, "t3_thread_send");
  });

  it("defaults older no-mode HTTP /v1/dispatch requests to one reusable main per selected project while honoring explicit destinations", async () => {
    const { stateDir, makeConfig, calls, clock, t3 } = setup();
    const config = makeConfig();
    const server = gateway(config, t3, async () => {
      throw new Error("live call not expected");
    });
    activeServers.push(server);
    await new Promise<void>((resolve, reject) => {
      server.once("error", reject);
      server.listen(0, "127.0.0.1", () => resolve());
    });
    const baseUrl = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;

    const devices = new Devices(stateDir);
    const code = devices.issue("admin");
    const paired = await httpJson(baseUrl, "POST", "/v1/pair", { json: { code, name: "Legacy Phone" } });
    assert.equal(paired.status, 201);
    const auth = { Authorization: `Bearer ${paired.body.token as string}` };

    // 1. First no-mode request for selected project Personal creates its stable main thread.
    const firstPersonal = await httpJson(baseUrl, "POST", "/v1/dispatch", {
      headers: auth,
      json: {
        sessionId: "old-s1",
        requestId: "old-r1",
        projectId: PERSONAL_ID,
        message: "Gut, was habe ich morgen für Termine?",
      },
    });
    assert.equal(firstPersonal.status, 200);
    assert.equal(firstPersonal.body.main, true);
    assert.equal(firstPersonal.body.projectId, PERSONAL_ID);
    assert.equal(firstPersonal.body.title, "T3 Talk · Personal");
    assert.equal("autoSettle" in firstPersonal.body, false);
    const launchPersonal = calls.find(c => c.name === "t3_thread_launch")!.args;
    assert.equal(launchPersonal.generateTitle, false);
    assert.equal(launchPersonal.title, "T3 Talk · Personal");
    assert.equal(launchPersonal.message, "Gut, was habe ich morgen für Termine?");
    assert.deepEqual(launchPersonal.workspaceStrategy, { type: "root" });

    // 2. Second no-mode request in a NEW session for Personal reuses the same main thread.
    const secondPersonal = await httpJson(baseUrl, "POST", "/v1/dispatch", {
      headers: auth,
      json: {
        sessionId: "old-s2",
        requestId: "old-r2",
        projectId: PERSONAL_ID,
        message: "Prüfe bitte meine offenen Aufgaben.",
      },
    });
    assert.equal(secondPersonal.status, 200);
    assert.equal(secondPersonal.body.threadId, firstPersonal.body.threadId);
    assert.equal(secondPersonal.body.main, true);
    assert.equal(calls.at(-1)?.name, "t3_thread_send");
    assert.equal(calls.filter(c => c.name === "t3_thread_launch").length, 1);

    // 3. No-mode requests for a second selected project (Webshop) get their own independent reusable main.
    const firstShop = await httpJson(baseUrl, "POST", "/v1/dispatch", {
      headers: auth,
      json: {
        sessionId: "old-s3",
        requestId: "old-r3",
        projectId: SHOP_ID,
        message: "Prüfe die Versandarten.",
      },
    });
    assert.equal(firstShop.status, 200);
    assert.equal(firstShop.body.main, true);
    assert.equal(firstShop.body.projectId, SHOP_ID);
    assert.equal(firstShop.body.title, "T3 Talk · Webshop");
    assert.notEqual(firstShop.body.threadId, firstPersonal.body.threadId);
    assert.equal(calls.filter(c => c.name === "t3_thread_launch").at(-1)?.args.generateTitle, false);

    const secondShop = await httpJson(baseUrl, "POST", "/v1/dispatch", {
      headers: auth,
      json: {
        sessionId: "old-s4",
        requestId: "old-r4",
        projectId: SHOP_ID,
        message: "Zeig die Lieferzeiten.",
      },
    });
    assert.equal(secondShop.status, 200);
    assert.equal(secondShop.body.threadId, firstShop.body.threadId);
    assert.equal(secondShop.body.main, true);

    // Bootstrap exposes both saved mainThreads for the device.
    const boot = await httpJson(baseUrl, "GET", "/v1/bootstrap", { headers: auth });
    assert.equal(boot.status, 200);
    const mains = boot.body.mainThreads as Array<{ projectId: string; threadId: string }>;
    assert.equal(mains.find(m => m.projectId === PERSONAL_ID)?.threadId, firstPersonal.body.threadId);
    assert.equal(mains.find(m => m.projectId === SHOP_ID)?.threadId, firstShop.body.threadId);

    // 4. Explicit threadId destination is respected on no-mode requests without overwriting project main.
    const explicitDest = await httpJson(baseUrl, "POST", "/v1/dispatch", {
      headers: auth,
      json: {
        sessionId: "old-s5",
        requestId: "old-r5",
        projectId: PERSONAL_ID,
        threadId: SELECTED_ID,
        message: "Ergänze bitte noch diesen Punkt.",
      },
    });
    assert.equal(explicitDest.status, 200);
    assert.equal(explicitDest.body.threadId, SELECTED_ID);
    assert.equal("main" in explicitDest.body, false);

    // 5. Explicit newThread=true on no-mode request launches a side thread with generateTitle=true & default lookups auto-settle.
    const explicitSide = await httpJson(baseUrl, "POST", "/v1/dispatch", {
      headers: auth,
      json: {
        sessionId: "old-s6",
        requestId: "old-r6",
        projectId: PERSONAL_ID,
        newThread: true,
        message: "Gut, was habe ich morgen für Termine?",
      },
    });
    assert.equal(explicitSide.status, 200);
    assert.notEqual(explicitSide.body.threadId, firstPersonal.body.threadId);
    assert.equal("main" in explicitSide.body, false);
    assert.equal(explicitSide.body.title, "Termine für morgen");
    assert.equal(explicitSide.body.autoSettle, true);
    const sideLaunch = calls.filter(c => c.name === "t3_thread_launch").at(-1)!.args;
    assert.equal(sideLaunch.generateTitle, true);
    assert.equal(sideLaunch.message, "Gut, was habe ich morgen für Termine?");

    await clock.advance(200);
    assert.deepEqual(
      calls.filter(c => c.name === "t3_thread_organize").map(c => c.args),
      [{ threadId: explicitSide.body.threadId, action: "settle" }],
    );

    // 6. Explicit autoSettle='off' disables auto-settle even on no-mode newThread lookups.
    const sideOff = await httpJson(baseUrl, "POST", "/v1/dispatch", {
      headers: auth,
      json: {
        sessionId: "old-s7",
        requestId: "old-r7",
        projectId: PERSONAL_ID,
        newThread: true,
        autoSettle: "off",
        message: "Gut, was habe ich morgen für Termine?",
      },
    });
    assert.equal(sideOff.status, 200);
    assert.equal("autoSettle" in sideOff.body, false);

    // 7. Personal's saved main thread is still intact and reused afterwards.
    const backToPersonal = await httpJson(baseUrl, "POST", "/v1/dispatch", {
      headers: auth,
      json: {
        sessionId: "old-s8",
        requestId: "old-r8",
        projectId: PERSONAL_ID,
        message: "Zurück im Hauptthread.",
      },
    });
    assert.equal(backToPersonal.status, 200);
    assert.equal(backToPersonal.body.threadId, firstPersonal.body.threadId);
    assert.equal(backToPersonal.body.main, true);

    // 8. No project never binds a persistent main thread on no-mode requests.
    const noProj = await httpJson(baseUrl, "POST", "/v1/dispatch", {
      headers: auth,
      json: {
        sessionId: "old-s9",
        requestId: "old-r9",
        projectId: NO_PROJECT_ID,
        message: "Kurze Frage ohne Projekt.",
      },
    });
    assert.equal(noProj.status, 200);
    assert.equal("main" in noProj.body, false);
    const noProjLaunch = calls.filter(c => c.name === "t3_thread_launch").at(-1)!.args;
    assert.equal("workspaceStrategy" in noProjLaunch, false);
    assert.equal(noProjLaunch.generateTitle, true);
  });
});
