import assert from "node:assert/strict";
import { mkdtempSync, readFileSync, rmSync, statSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterEach, describe, it } from "node:test";

import { loadConfig } from "../src/config.js";
import { McpError } from "../src/mcp.js";
import {
  AutoSettler,
  isQuickLookup,
  needsHumanFollowUp,
  shouldAutoSettle,
  type SettleSnapshot,
  type TimerHandle,
} from "../src/settle.js";
import { T3, type T3Transport } from "../src/t3.js";

interface ScheduledTask {
  readonly id: number;
  readonly dueAt: number;
  readonly fn: () => void;
  cancelled: boolean;
  unrefCalled: boolean;
}

class FakeClock {
  nowMs = 1_000_000;
  private seq = 0;
  readonly tasks: ScheduledTask[] = [];

  readonly now = (): number => this.nowMs;

  readonly setTimer = (fn: () => void, ms: number): TimerHandle => {
    const task: ScheduledTask = {
      id: ++this.seq,
      dueAt: this.nowMs + Math.max(0, ms),
      fn,
      cancelled: false,
      unrefCalled: false,
    };
    this.tasks.push(task);
    return {
      unref() {
        task.unrefCalled = true;
      },
    };
  };

  readonly clearTimer = (handle: TimerHandle): void => {
    // Match by order or mark earliest matching active handle when cancelled via clearTimer.
    // Store reference directly on handle for exact cancellation.
    const tagged = handle as TimerHandle & { __task?: ScheduledTask };
    if (tagged.__task) tagged.__task.cancelled = true;
  };

  constructor() {
    this.setTimer = (fn: () => void, ms: number): TimerHandle => {
      const task: ScheduledTask = {
        id: ++this.seq,
        dueAt: this.nowMs + Math.max(0, ms),
        fn,
        cancelled: false,
        unrefCalled: false,
      };
      this.tasks.push(task);
      const handle: TimerHandle & { __task: ScheduledTask } = {
        __task: task,
        unref() {
          task.unrefCalled = true;
        },
      };
      return handle;
    };
  }

  pendingDelays(): number[] {
    return this.tasks.filter(t => !t.cancelled).map(t => t.dueAt - this.nowMs);
  }

  async flushMicrotasks(turns = 8): Promise<void> {
    for (let i = 0; i < turns; i++) {
      await Promise.resolve();
    }
  }

  async advance(ms: number): Promise<void> {
    const target = this.nowMs + ms;
    while (true) {
      await this.flushMicrotasks();
      const ready = this.tasks
        .filter(t => !t.cancelled && t.dueAt <= target)
        .sort((a, b) => a.dueAt - b.dueAt || a.id - b.id)[0];
      if (!ready) break;
      ready.cancelled = true;
      this.nowMs = ready.dueAt;
      ready.fn();
    }
    this.nowMs = target;
    await this.flushMicrotasks();
  }
}

class MockTransport implements T3Transport {
  readonly calls: Array<{ name: string; args: Record<string, unknown> }> = [];
  private readonly handlers = new Map<
    string,
    (args: Record<string, unknown>) => unknown | Promise<unknown>
  >();

  constructor() {
    this.on("t3_project_list", () => ({
      projects: [
        { id: "proj-assistant", title: "Personal Assistant" },
        { id: "proj-code", title: "App Service" },
      ],
      nextCursor: null,
    }));
    this.on("orchestrator_capabilities", () => ({
      providers: [
        {
          providerInstanceId: "openai",
          canRunChildTask: true,
          models: [{ id: "gpt-5.4", label: "GPT-5.4" }],
        },
      ],
    }));
  }

  on(name: string, fn: (args: Record<string, unknown>) => unknown | Promise<unknown>): this {
    this.handlers.set(name, fn);
    return this;
  }

  async call<T>(name: string, args: Record<string, unknown>, signal?: AbortSignal): Promise<T> {
    signal?.throwIfAborted();
    this.calls.push({ name, args });
    const fn = this.handlers.get(name);
    if (!fn) throw new Error(`Unexpected tool call: ${name}`);
    return (await fn(args)) as T;
  }
}

function completedSnapshot(
  overrides: {
    threadId?: string;
    runId?: string;
    answer?: string;
    thread?: Record<string, unknown>;
    recentRuns?: SettleSnapshot["recentRuns"];
    items?: SettleSnapshot["items"];
    hasMore?: boolean;
  } = {},
): SettleSnapshot {
  const threadId = overrides.threadId ?? "thread-1";
  const runId = overrides.runId ?? "run-1";
  const answer = overrides.answer ?? "Heute stehen um 10:00 Uhr Team-Sync und um 15:00 Uhr Einkauf an.";
  return {
    thread: {
      threadId,
      status: "completed",
      activeRunId: null,
      latestRunId: runId,
      runCount: 1,
      itemCount: 2,
      pendingRequestCount: 0,
      settled: false,
      settledAt: null,
      archived: false,
      pinned: false,
      snoozed: false,
      blockedOnThreadWait: false,
      pendingBackgroundTasks: [],
      ...overrides.thread,
    },
    recentRuns: overrides.recentRuns ?? [
      { runId, status: "completed", completedAt: "2026-12-17T15:00:05.000Z" },
    ],
    items: overrides.items ?? [
      { position: 0, type: "user_message", status: "completed", runId, text: "Frage" },
      { position: 1, type: "assistant_message", status: "completed", runId, text: answer },
    ],
    hasMore: overrides.hasMore ?? false,
  };
}

const tempDirs: string[] = [];
afterEach(() => {
  while (tempDirs.length) rmSync(tempDirs.pop()!, { recursive: true, force: true });
});

function makeStateDir(prefix = "t3talk-settle-"): string {
  const dir = mkdtempSync(join(tmpdir(), prefix));
  tempDirs.push(dir);
  return dir;
}

function testConfig(stateDir?: string) {
  return loadConfig({
    ...(stateDir ? { TALK_STATE: stateDir } : {}),
    TALK_URL: "https://talk.example.test",
    TALK_VOICE: "api",
    OPENAI_API_KEY: "test-key-placeholder",
    T3_MCP_TOKEN: "test-mcp-token",
    T3_ACCESS: "auto",
  });
}

describe("voice lookup heuristic", () => {
  it("recognizes short German and English read-only lookup questions", () => {
    const lookups = [
      "was steht heute in meinem Kalender?",
      "Was steht am 18. Dezember in meinem Kalender?",
      "Was steht heute und morgen in meinem Kalender?",
      "schau bitte nach, ob eine neue E-Mail da ist",
      "Schau mal kurz nach meinen Terminen für morgen.",
      "Guck bitte nach, wann der nächste Zug fährt",
      "Sieh bitte in meiner Einkaufsliste nach",
      "Kannst du kurz nachschauen, wie mein Kontostand ist?",
      "Wie wird das Wetter heute Nachmittag?",
      "Welche ungelesenen Nachrichten habe ich?",
      "Habe ich morgen früh schon etwas vor?",
      "Sag mir bitte kurz, wann das Paket kommt.",
      "Lies mir bitte die letzte Nachricht vor",
      "Prüf kurz meinen Kalender für Freitag",
      "Hey T3, kurze Frage: Was steht heute an?",
      "Im Projekt Personal Assistant: Schau bitte nach meinen heutigen Terminen",
      "What's on my calendar today?",
      "Can you check if I have any unread emails?",
      "Please look up my next dentist appointment",
      "Where is my recent package order?",
      "Which book did I borrow last week?",
      "What's on my schedule tomorrow morning?",
      "Is my afternoon clear?",
    ];

    for (const sample of lookups) {
      assert.equal(isQuickLookup(sample), true, `Expected lookup=true for: ${sample}`);
      assert.equal(shouldAutoSettle(sample, "lookups"), true, `Expected autoSettle=true for: ${sample}`);
    }
  });

  it("rejects modifications, coding tasks, and multi-action requests in lookups mode", () => {
    const nonLookups = [
      "",
      "   ",
      "Trag bitte morgen um 10 Uhr Zahnarzt in meinen Kalender ein.",
      "Kannst du für Freitag ein neues Meeting erstellen?",
      "Schick bitte eine E-Mail an Anna, dass ich später komme.",
      "Lösche bitte den Entwurf im Postfach.",
      "Verschieb meinen Termin von 10 auf 11 Uhr.",
      "Sag den Termin morgen bitte ab.",
      "Schalte das Licht im Wohnzimmer aus.",
      "Spiel bitte das Album ab.",
      "Füg Hafermilch auf die Einkaufsliste hinzu.",
      "Please schedule a call tomorrow at 2pm",
      "Can you book a table for two tonight?",
      "Order more coffee beans please",
      "Clear my drafts folder",
      "Send a reply thanking them",
      "Prüfe bitte die Tests in Purple Prompt",
      "Fix bitte den Login-Bug im Backend",
      "Implementiere den neuen Endpunkt für die Suche",
      "Kannst du server/src/t3.ts refaktorieren?",
      "Schau bitte nach, warum der Unit-Test fehlschlägt",
      "Erstelle einen Pull Request und merge den Branch",
      "Run the test suite and check the pipeline",
      "Was macht `AutoSettler` in `settle.ts`?",
      "Was steht heute in meinem Kalender und trag danach Mittagessen ein?",
      "Schau in meinen Kalender und lies mir danach meine E-Mails vor",
      "Was steht heute im Kalender? Und wie wird das Wetter am Wochenende?",
      "Wie soll ich diese Funktion am besten strukturieren?",
      "Erkläre mir ausführlich, wie WebRTC funktioniert.",
      "Was steht heute an " + "sehr langer Zusatztext ".repeat(12),
    ];

    for (const sample of nonLookups) {
      assert.equal(isQuickLookup(sample), false, `Expected lookup=false for: ${sample}`);
      assert.equal(shouldAutoSettle(sample, "lookups"), false, `Expected lookups mode=false for: ${sample}`);
    }
  });

  it("honors off and all modes explicitly", () => {
    assert.equal(shouldAutoSettle("was steht heute in meinem Kalender?", "off"), false);
    assert.equal(shouldAutoSettle("Fix bitte den Login-Bug in server/src/t3.ts", "all"), true);
    assert.equal(shouldAutoSettle("Trag morgen Zahnarzt ein und schick eine Mail", "all"), true);
    assert.equal(shouldAutoSettle("   ", "all"), false);
  });

  it("detects assistant replies that ask for further human follow-up", () => {
    assert.equal(needsHumanFollowUp("Heute stehen keine Termine in deinem Kalender."), false);
    assert.equal(needsHumanFollowUp('Um 12:30 Uhr steht der Eintrag "Lunch?" im Kalender.'), false);
    assert.equal(needsHumanFollowUp("Erledigt. Wenn du sonst noch etwas brauchst, sag Bescheid."), false);

    assert.equal(needsHumanFollowUp("Es gibt zwei Kalender. Welchen davon meinst du?"), true);
    assert.equal(needsHumanFollowUp("**Soll ich den Termin für dich absagen?**"), true);
    assert.equal(needsHumanFollowUp("Bitte bestätige kurz, bevor ich fortfahre."), true);
    assert.equal(needsHumanFollowUp("Would you like me to open that message?"), true);
    assert.equal(needsHumanFollowUp("Please let me know which one you prefer."), true);
  });

  it("handles German and English filler-word lead-ins and side-task cues without weakening mutation rejections", () => {
    const allowedWithFillers = [
      "Gut, was habe ich morgen für Termine?",
      "Ähm, also, was habe ich morgen für Termine?",
      "Mhm, genau, schau mal kurz nach meinen Terminen für morgen.",
      "Ach so, na gut, wie wird das Wetter heute?",
      "Alles klar, danke! Welche ungelesenen E-Mails habe ich?",
      "Prima, ich wollte gerne wissen: Wann fährt mein Zug?",
      "Ich möchte wissen, was morgen im Kalender steht.",
      "I would like to know what is on my calendar tomorrow",
      "Nebenbei: Gut, was habe ich morgen für Termine?",
      "Bitte in einem neuen Thread: Was steht morgen im Kalender?",
    ];
    for (const sample of allowedWithFillers) {
      assert.equal(isQuickLookup(sample), true, `Expected lookup=true for: ${sample}`);
      assert.equal(shouldAutoSettle(sample, "lookups"), true, `Expected autoSettle=true for: ${sample}`);
    }

    const rejectedWithFillers = [
      "Gut, trag bitte morgen um 10 Uhr Zahnarzt in meinen Kalender ein.",
      "Ähm, ach so, lösche bitte den Entwurf im Postfach.",
      "Also, fix bitte den Login-Bug im Backend.",
      "Mhm, schau in meinen Kalender und trag danach Mittagessen ein.",
      "Gut, was habe ich morgen für Termine? Und wie wird das Wetter?",
    ];
    for (const sample of rejectedWithFillers) {
      assert.equal(isQuickLookup(sample), false, `Expected lookup=false for: ${sample}`);
      assert.equal(shouldAutoSettle(sample, "lookups"), false, `Expected lookups mode=false for: ${sample}`);
    }
  });
});

describe("AutoSettler watcher", () => {
  it("polls with bounded backoff, unrefs timers, re-verifies after grace, and settles once", async () => {
    const clock = new FakeClock();
    const transport = new MockTransport();
    let state: "running" | "completed" = "running";

    transport.on("t3_thread_read", () =>
      state === "running"
        ? {
            thread: {
              threadId: "t-lookup",
              status: "running",
              activeRunId: "r-1",
              latestRunId: "r-1",
              runCount: 1,
              pendingRequestCount: 0,
            },
            recentRuns: [{ runId: "r-1", status: "running", completedAt: null }],
            items: [],
          }
        : completedSnapshot({ threadId: "t-lookup", runId: "r-1" }),
    );
    transport.on("t3_thread_organize", () => ({ sequence: 7 }));

    const settler = new AutoSettler(transport, {
      initialDelayMs: 200,
      maxDelayMs: 600,
      backoffFactor: 2,
      graceMs: 300,
      now: clock.now,
      setTimer: clock.setTimer,
      clearTimer: clock.clearTimer,
    });

    assert.equal(settler.watch("t-lookup", "r-1", "lookups"), true);
    // Idempotent duplicate registration for the same thread & run.
    assert.equal(settler.watch("t-lookup", "r-1", "lookups"), true);
    assert.equal(settler.activeCount, 1);
    assert.deepEqual(clock.pendingDelays(), [200]);

    // Poll 1 at +200ms (running) -> schedules backoff +400ms
    await clock.advance(200);
    assert.deepEqual(clock.pendingDelays(), [400]);

    // Poll 2 at +400ms (still running) -> schedules capped backoff +600ms
    await clock.advance(400);
    assert.deepEqual(clock.pendingDelays(), [600]);

    // Run finishes before Poll 3; Poll 3 enters grace (+300ms) without settling yet.
    state = "completed";
    await clock.advance(600);
    assert.equal(transport.calls.filter(c => c.name === "t3_thread_organize").length, 0);
    assert.deepEqual(clock.pendingDelays(), [300]);

    // Grace expires -> re-reads thread and calls t3_thread_organize with action: "settle".
    await clock.advance(300);
    assert.equal(settler.activeCount, 0);

    const organizeCalls = transport.calls.filter(c => c.name === "t3_thread_organize");
    assert.equal(organizeCalls.length, 1);
    assert.deepEqual(organizeCalls[0].args, { threadId: "t-lookup", action: "settle" });
    assert.ok(clock.tasks.length >= 4 && clock.tasks.every(t => t.unrefCalled));

    // Re-watching an already settled threadId is a no-op.
    assert.equal(settler.watch("t-lookup", "r-1", "lookups"), false);
  });

  it("aborts during grace if a new/queued run, pin, or follow-up appears", async () => {
    const clock = new FakeClock();
    const transport = new MockTransport();
    let reads = 0;

    transport.on("t3_thread_read", () => {
      reads += 1;
      if (reads === 1) {
        return completedSnapshot({ threadId: "t-race", runId: "r-1" });
      }
      // During grace, user sent a follow-up that queued run-2.
      return completedSnapshot({
        threadId: "t-race",
        runId: "r-1",
        thread: { runCount: 2 },
        recentRuns: [
          { runId: "r-2", status: "queued", completedAt: null },
          { runId: "r-1", status: "completed", completedAt: "2026-12-17T15:00:05.000Z" },
        ],
      });
    });
    transport.on("t3_thread_organize", () => ({ sequence: 1 }));

    const settler = new AutoSettler(transport, {
      initialDelayMs: 100,
      graceMs: 250,
      now: clock.now,
      setTimer: clock.setTimer,
      clearTimer: clock.clearTimer,
    });

    assert.equal(settler.watch("t-race", "r-1", "lookups"), true);
    await clock.advance(100);
    assert.equal(settler.activeCount, 1);

    await clock.advance(250);
    assert.equal(settler.activeCount, 0);
    assert.equal(transport.calls.filter(c => c.name === "t3_thread_organize").length, 0);
  });

  it("never settles when disqualifying thread, run, or timeline flags are present", async () => {
    const cases: Array<{ name: string; snap: SettleSnapshot; mode?: "lookups" | "all" }> = [
      {
        name: "already settled",
        snap: completedSnapshot({ thread: { settled: true, settledAt: "2026-12-17T15:00:06.000Z" } }),
      },
      {
        name: "pinned by user",
        snap: completedSnapshot({ thread: { pinned: true } }),
      },
      {
        name: "archived",
        snap: completedSnapshot({ thread: { archived: true } }),
      },
      {
        name: "snoozed",
        snap: completedSnapshot({ thread: { snoozed: true, snoozedUntil: "2026-12-18T08:00:00.000Z" } }),
      },
      {
        name: "blocked on thread wait",
        snap: completedSnapshot({ thread: { blockedOnThreadWait: true } }),
      },
      {
        name: "pending background tasks",
        snap: completedSnapshot({ thread: { pendingBackgroundTasks: [{ taskId: "bg-1", kind: "subagent" }] } }),
      },
      {
        name: "pending user question / approval count",
        snap: completedSnapshot({ thread: { pendingRequestCount: 1 } }),
      },
      {
        name: "waiting status",
        snap: completedSnapshot({ thread: { status: "waiting" } }),
      },
      {
        name: "failed status",
        snap: completedSnapshot({
          thread: { status: "failed" },
          recentRuns: [{ runId: "run-1", status: "failed", completedAt: "2026-12-17T15:00:05.000Z" }],
        }),
      },
      {
        name: "interrupted run",
        snap: completedSnapshot({
          thread: { status: "interrupted" },
          recentRuns: [{ runId: "run-1", status: "interrupted", completedAt: "2026-12-17T15:00:05.000Z" }],
        }),
      },
      {
        name: "latestRunId belongs to a different run",
        snap: completedSnapshot({
          thread: { latestRunId: "run-2" },
          recentRuns: [{ runId: "run-2", status: "completed", completedAt: "2026-12-17T15:00:09.000Z" }],
        }),
      },
      {
        name: "watched pull request",
        snap: completedSnapshot({
          thread: { openPullRequestCount: 1, pullRequests: [{ state: "open", watching: true }] },
        }),
      },
      {
        name: "actionable proposed plan",
        snap: completedSnapshot({ thread: { hasActionableProposedPlan: true } }),
      },
      {
        name: "assistant asks follow-up question",
        snap: completedSnapshot({ answer: "Ich sehe zwei Kalender. Welchen soll ich prüfen?" }),
      },
      {
        name: "file_change item in lookups mode",
        snap: completedSnapshot({
          items: [
            { position: 0, type: "file_change", status: "completed", runId: "run-1" },
            { position: 1, type: "assistant_message", status: "completed", runId: "run-1", text: "Datei angepasst." },
          ],
        }),
        mode: "lookups",
      },
    ];

    for (const testCase of cases) {
      const clock = new FakeClock();
      const transport = new MockTransport();
      transport.on("t3_thread_read", () => testCase.snap);
      transport.on("t3_thread_organize", () => ({ sequence: 1 }));

      const settler = new AutoSettler(transport, {
        initialDelayMs: 50,
        graceMs: 50,
        now: clock.now,
        setTimer: clock.setTimer,
        clearTimer: clock.clearTimer,
      });

      assert.equal(settler.watch("thread-1", "run-1", testCase.mode ?? "lookups"), true, testCase.name);
      await clock.advance(200);
      assert.equal(settler.activeCount, 0, `Watcher should stop for: ${testCase.name}`);
      assert.equal(
        transport.calls.filter(c => c.name === "t3_thread_organize").length,
        0,
        `Should never call organize for: ${testCase.name}`,
      );
    }
  });

  it("allows file_change items when opt-in mode is 'all' and inspects full messages when truncated", async () => {
    const clock = new FakeClock();
    const transport = new MockTransport();

    transport.on("t3_thread_read", (args) => {
      if (args.view === "activity") {
        return completedSnapshot({
          threadId: "t-all",
          runId: "r-all",
          items: [
            { position: 0, type: "file_change", status: "completed", runId: "r-all" },
            {
              position: 1,
              type: "assistant_message",
              status: "completed",
              runId: "r-all",
              text: "Änderung umgesetzt und verifiziert",
              textTruncated: true,
            },
          ],
        });
      }
      return completedSnapshot({
        threadId: "t-all",
        runId: "r-all",
        items: [
          {
            position: 1,
            type: "assistant_message",
            status: "completed",
            runId: "r-all",
            text: "Änderung umgesetzt und alle Prüfungen erfolgreich abgeschlossen.",
            textTruncated: false,
          },
        ],
      });
    });
    transport.on("t3_thread_organize", () => ({ sequence: 9 }));

    const settler = new AutoSettler(transport, {
      initialDelayMs: 50,
      graceMs: 50,
      now: clock.now,
      setTimer: clock.setTimer,
      clearTimer: clock.clearTimer,
    });

    assert.equal(settler.watch("t-all", "r-all", "all"), true);
    await clock.advance(150);
    assert.equal(settler.activeCount, 0);
    assert.equal(transport.calls.filter(c => c.name === "t3_thread_read" && c.args.view === "messages").length, 2);
    assert.equal(transport.calls.filter(c => c.name === "t3_thread_organize").length, 1);
  });

  it("recovers safely from transient MCP errors and stops on permanent errors or deadline", async () => {
    const clock = new FakeClock();
    const transport = new MockTransport();
    let organizeAttempts = 0;

    transport.on("t3_thread_read", () => completedSnapshot({ threadId: "t-retry", runId: "r-retry" }));
    transport.on("t3_thread_organize", () => {
      organizeAttempts += 1;
      if (organizeAttempts === 1) throw new McpError("timeout", "MCP timed out");
      return { sequence: 4 };
    });

    const settler = new AutoSettler(transport, {
      initialDelayMs: 50,
      graceMs: 50,
      maxErrors: 2,
      now: clock.now,
      setTimer: clock.setTimer,
      clearTimer: clock.clearTimer,
    });

    assert.equal(settler.watch("t-retry", "r-retry", "lookups"), true);
    await clock.advance(50); // polling -> grace
    await clock.advance(50); // first organize times out -> schedules retry
    assert.equal(organizeAttempts, 1);
    assert.equal(settler.activeCount, 1);

    await clock.advance(100); // re-reads thread first, then retries organize -> succeeds
    assert.equal(organizeAttempts, 2);
    assert.equal(settler.activeCount, 0);

    // Permanent forbidden error stops immediately without retrying.
    const transportPerm = new MockTransport();
    transportPerm.on("t3_thread_read", () => {
      throw new McpError("forbidden", "denied");
    });
    const settlerPerm = new AutoSettler(transportPerm, {
      initialDelayMs: 50,
      now: clock.now,
      setTimer: clock.setTimer,
      clearTimer: clock.clearTimer,
    });
    settlerPerm.watch("t-denied", "r-1", "lookups");
    await clock.advance(200);
    assert.equal(settlerPerm.activeCount, 0);
    assert.equal(transportPerm.calls.filter(c => c.name === "t3_thread_read").length, 1);
  });

  it("waits on queued initial run or title regeneration, accelerates on completedRun, and settles cleanly", async () => {
    const clock = new FakeClock();
    const transport = new MockTransport();
    let stage: "queued" | "title" | "ready" = "queued";

    transport.on("t3_thread_read", () => {
      if (stage === "queued") {
        return {
          thread: {
            threadId: "t-queued",
            status: "queued",
            activeRunId: "r-q1",
            latestRunId: "r-q1",
            runCount: 1,
            queuedCount: 0,
            pendingRequestCount: 0,
          },
          recentRuns: [{ runId: "r-q1", status: "queued", completedAt: null }],
          items: [],
        };
      }
      if (stage === "title") {
        return completedSnapshot({
          threadId: "t-queued",
          runId: "r-q1",
          thread: { titleRegeneration: { status: "running" } },
        });
      }
      return completedSnapshot({ threadId: "t-queued", runId: "r-q1" });
    });
    transport.on("t3_thread_organize", () => ({ sequence: 2 }));

    const settler = new AutoSettler(transport, {
      initialDelayMs: 100,
      maxDelayMs: 10_000,
      backoffFactor: 5,
      graceMs: 200,
      now: clock.now,
      setTimer: clock.setTimer,
      clearTimer: clock.clearTimer,
    });

    assert.equal(settler.watch("t-queued", "r-q1", "lookups"), true);
    // Poll 1: initial run is queued -> wait (not disqualified), backoff 500ms.
    await clock.advance(100);
    assert.equal(settler.activeCount, 1);
    assert.deepEqual(clock.pendingDelays(), [500]);

    // Poll 2: completed, but titleRegeneration is active -> still wait, backoff 2500ms.
    stage = "title";
    await clock.advance(500);
    assert.equal(settler.activeCount, 1);
    assert.deepEqual(clock.pendingDelays(), [2500]);
    assert.equal(transport.calls.filter(c => c.name === "t3_thread_organize").length, 0);

    // Handset observes completion -> completedRun trims remaining 2500ms backoff to 0ms.
    stage = "ready";
    settler.completedRun("t-queued", "r-q1");
    assert.deepEqual(clock.pendingDelays(), [0]);

    // Immediate re-read enters grace (+200ms), then settles once after grace.
    await clock.advance(0);
    assert.equal(transport.calls.filter(c => c.name === "t3_thread_organize").length, 0);
    assert.deepEqual(clock.pendingDelays(), [200]);

    await clock.advance(200);
    assert.equal(settler.activeCount, 0);
    assert.deepEqual(
      transport.calls.filter(c => c.name === "t3_thread_organize").map(c => c.args),
      [{ threadId: "t-queued", action: "settle" }],
    );
  });
});

describe("AutoSettler pending-settles.json restart recovery", () => {
  it("persists minimal 0600 journal without prompts/titles, recovers across stop/restart, and never resumes grace from disk", async () => {
    const stateDir = makeStateDir();
    const journalPath = join(stateDir, "pending-settles.json");
    const clock = new FakeClock();
    const transport = new MockTransport();
    const states = new Map<string, SettleSnapshot>();
    let seq = 0;

    transport.on("t3_thread_launch", () => {
      seq += 1;
      const threadId = `t-persist-${seq}`;
      const runId = `r-persist-${seq}`;
      states.set(threadId, completedSnapshot({ threadId, runId }));
      return { threadId, runId };
    });
    transport.on("t3_thread_read", (args) => {
      const id = String(args.threadId);
      return states.get(id) ?? completedSnapshot({ threadId: id, runId: "r-persist-1" });
    });
    transport.on("t3_thread_organize", () => ({ sequence: 1 }));

    const settler1 = new AutoSettler(transport, {
      stateDir,
      initialDelayMs: 100,
      graceMs: 250,
      maxWaitMs: 60_000,
      now: clock.now,
      setTimer: clock.setTimer,
      clearTimer: clock.clearTimer,
    });
    const t3 = new T3(transport, testConfig(stateDir), settler1);

    const lookupPrompt = "Gut, was habe ich morgen für Termine?";
    const secretPrompt = "Prüfe Geheimwort998877 und https://private.example/secret-path";
    const res1 = await t3.dispatch("dev-1", {
      sessionId: "s-1",
      requestId: "req-p1",
      projectId: "proj-assistant",
      threadMode: "side",
      message: lookupPrompt,
      autoSettle: "lookups",
    });
    const res2 = await t3.dispatch("dev-1", {
      sessionId: "s-2",
      requestId: "req-p2",
      projectId: "proj-code",
      threadMode: "side",
      message: secretPrompt,
      autoSettle: "all",
    });
    assert.equal(res1.autoSettle, true);
    assert.equal(res2.autoSettle, true);

    // Privacy & permission assertions on persisted pending-settles.json.
    assert.equal(statSync(journalPath).mode & 0o777, 0o600);
    const rawBeforeStop = readFileSync(journalPath, "utf8");
    for (const forbidden of [
      lookupPrompt,
      secretPrompt,
      "Geheimwort998877",
      "private.example",
      "Termine für morgen",
      "grace",
      "phase",
    ]) {
      assert.equal(rawBeforeStop.includes(forbidden), false, `Journal leaked forbidden text: ${forbidden}`);
    }
    const parsedBeforeStop = JSON.parse(rawBeforeStop) as Array<Record<string, unknown>>;
    assert.equal(parsedBeforeStop.length, 2);
    for (const row of parsedBeforeStop) {
      assert.deepEqual(Object.keys(row).sort(), ["mode", "runId", "startedAt", "threadId"]);
    }
    assert.deepEqual(parsedBeforeStop, [
      { threadId: "t-persist-1", runId: "r-persist-1", mode: "lookups", startedAt: 1_000_000 },
      { threadId: "t-persist-2", runId: "r-persist-2", mode: "all", startedAt: 1_000_000 },
    ]);

    // Advance settler1 into grace phase (+100ms), then simulate service shutdown mid-grace.
    await clock.advance(100);
    assert.equal(transport.calls.filter(c => c.name === "t3_thread_organize").length, 0);
    assert.deepEqual(clock.pendingDelays(), [250, 250]);

    settler1.stop();
    assert.equal(settler1.activeCount, 0);
    // Journal keeps outstanding jobs across stop() and never stores grace state.
    assert.deepEqual(JSON.parse(readFileSync(journalPath, "utf8")), parsedBeforeStop);

    // Restart with a fresh AutoSettler reading the same stateDir.
    const transportAfter = new MockTransport();
    transportAfter.on("t3_thread_read", (args) => states.get(String(args.threadId))!);
    transportAfter.on("t3_thread_organize", () => ({ sequence: 2 }));

    const settler2 = new AutoSettler(transportAfter, {
      stateDir,
      initialDelayMs: 100,
      graceMs: 250,
      maxWaitMs: 60_000,
      now: clock.now,
      setTimer: clock.setTimer,
      clearTimer: clock.clearTimer,
    });
    assert.equal(settler2.activeCount, 2);
    assert.equal(settler2.isWatching("t-persist-1"), true);
    assert.equal(settler2.isWatching("t-persist-2"), true);

    // Poll 1 after restart MUST enter grace, NEVER settle immediately (grace is never resumed from disk).
    await clock.advance(100);
    assert.equal(transportAfter.calls.filter(c => c.name === "t3_thread_read").length, 2);
    assert.equal(transportAfter.calls.filter(c => c.name === "t3_thread_organize").length, 0);
    assert.deepEqual(clock.pendingDelays(), [250, 250]);

    // Poll 2 after post-restart grace verifies again and settles each thread once.
    await clock.advance(250);
    assert.equal(settler2.activeCount, 0);
    assert.deepEqual(
      transportAfter.calls.filter(c => c.name === "t3_thread_organize").map(c => c.args),
      [
        { threadId: "t-persist-1", action: "settle" },
        { threadId: "t-persist-2", action: "settle" },
      ],
    );
    assert.deepEqual(JSON.parse(readFileSync(journalPath, "utf8")), []);
    assert.equal(statSync(journalPath).mode & 0o777, 0o600);

    // A subsequent restart sees an empty journal and makes zero MCP calls.
    const transportThird = new MockTransport();
    const settler3 = new AutoSettler(transportThird, {
      stateDir,
      initialDelayMs: 100,
      graceMs: 250,
      maxWaitMs: 60_000,
      now: clock.now,
      setTimer: clock.setTimer,
      clearTimer: clock.clearTimer,
    });
    assert.equal(settler3.activeCount, 0);
    await clock.advance(1_000);
    assert.equal(transportThird.calls.length, 0);
  });

  it("keeps pending-settles.json intact when stop() interrupts an in-flight read", async () => {
    const stateDir = makeStateDir();
    const journalPath = join(stateDir, "pending-settles.json");
    const clock = new FakeClock();
    let releaseRead!: () => void;
    const readBlocked = new Promise<void>(resolve => {
      releaseRead = resolve;
    });

    const transport1 = new MockTransport();
    transport1.on("t3_thread_read", async () => {
      await readBlocked;
      return completedSnapshot({ threadId: "t-inflight", runId: "r-inflight" });
    });

    const settler1 = new AutoSettler(transport1, {
      stateDir,
      initialDelayMs: 50,
      graceMs: 50,
      now: clock.now,
      setTimer: clock.setTimer,
      clearTimer: clock.clearTimer,
    });
    assert.equal(settler1.watch("t-inflight", "r-inflight", "lookups"), true);
    await clock.advance(50); // read is now in-flight
    settler1.stop();
    releaseRead();
    await clock.flushMicrotasks();

    // Outstanding job remains persisted and settles cleanly after restart.
    const stored = JSON.parse(readFileSync(journalPath, "utf8")) as Array<{ threadId: string }>;
    assert.deepEqual(stored.map(r => r.threadId), ["t-inflight"]);

    const transport2 = new MockTransport();
    transport2.on("t3_thread_read", () => completedSnapshot({ threadId: "t-inflight", runId: "r-inflight" }));
    transport2.on("t3_thread_organize", () => ({ sequence: 1 }));
    const settler2 = new AutoSettler(transport2, {
      stateDir,
      initialDelayMs: 50,
      graceMs: 50,
      now: clock.now,
      setTimer: clock.setTimer,
      clearTimer: clock.clearTimer,
    });
    await clock.advance(150);
    assert.equal(settler2.activeCount, 0);
    assert.deepEqual(
      transport2.calls.filter(c => c.name === "t3_thread_organize").map(c => c.args),
      [{ threadId: "t-inflight", action: "settle" }],
    );
  });

  it("rejects pinned, changed, followup, and waiting threads after restart without settling", async () => {
    const postRestartCases: Array<{
      name: string;
      mode?: "lookups" | "all";
      snap: (readCount: number) => SettleSnapshot;
    }> = [
      {
        name: "pinned after restart",
        snap: () => completedSnapshot({ threadId: "t-case", runId: "r-1", thread: { pinned: true } }),
      },
      {
        name: "pinnedAt set after restart",
        snap: () =>
          completedSnapshot({
            threadId: "t-case",
            runId: "r-1",
            thread: { pinnedAt: "2026-12-17T18:00:00.000Z" },
          }),
      },
      {
        name: "changed run (new runCount / latestRunId) after restart",
        snap: () =>
          completedSnapshot({
            threadId: "t-case",
            runId: "r-1",
            thread: { runCount: 2, latestRunId: "r-2" },
            recentRuns: [
              { runId: "r-2", status: "completed", completedAt: "2026-12-17T18:01:00.000Z" },
              { runId: "r-1", status: "completed", completedAt: "2026-12-17T18:00:05.000Z" },
            ],
          }),
      },
      {
        name: "changed files (file_change item in lookups mode) after restart",
        mode: "lookups",
        snap: () =>
          completedSnapshot({
            threadId: "t-case",
            runId: "r-1",
            items: [
              { position: 0, type: "file_change", status: "completed", runId: "r-1" },
              { position: 1, type: "assistant_message", status: "completed", runId: "r-1", text: "Geändert." },
            ],
          }),
      },
      {
        name: "changed during post-restart grace window (pinned on second read)",
        snap: (readCount) =>
          readCount === 1
            ? completedSnapshot({ threadId: "t-case", runId: "r-1" })
            : completedSnapshot({ threadId: "t-case", runId: "r-1", thread: { pinned: true } }),
      },
      {
        name: "assistant followup question after restart",
        snap: () =>
          completedSnapshot({
            threadId: "t-case",
            runId: "r-1",
            answer: "Es gibt zwei Kalender. Soll ich beide für morgen prüfen?",
          }),
      },
      {
        name: "queued user followup message on T3 after restart",
        snap: () => ({
          ...completedSnapshot({
            threadId: "t-case",
            runId: "r-1",
            thread: { queuedCount: 1 },
          }),
          queuedMessages: [{ id: "q-1" }],
        }),
      },
      {
        name: "waiting status after restart",
        snap: () => completedSnapshot({ threadId: "t-case", runId: "r-1", thread: { status: "waiting" } }),
      },
      {
        name: "waiting on pending user request after restart",
        snap: () => completedSnapshot({ threadId: "t-case", runId: "r-1", thread: { pendingRequestCount: 1 } }),
      },
      {
        name: "blocked on thread wait after restart",
        snap: () =>
          completedSnapshot({ threadId: "t-case", runId: "r-1", thread: { blockedOnThreadWait: true } }),
      },
    ];

    for (const testCase of postRestartCases) {
      const stateDir = makeStateDir();
      const journalPath = join(stateDir, "pending-settles.json");
      const clock = new FakeClock();

      // Persist active watch before shutdown.
      const before = new AutoSettler(new MockTransport(), {
        stateDir,
        initialDelayMs: 50,
        graceMs: 100,
        now: clock.now,
        setTimer: clock.setTimer,
        clearTimer: clock.clearTimer,
      });
      assert.equal(before.watch("t-case", "r-1", testCase.mode ?? "lookups"), true, testCase.name);
      before.stop();

      // Restart against T3 reporting the disqualifying post-restart state.
      let reads = 0;
      const transportAfter = new MockTransport();
      transportAfter.on("t3_thread_read", () => testCase.snap(++reads));
      transportAfter.on("t3_thread_organize", () => ({ sequence: 1 }));

      const after = new AutoSettler(transportAfter, {
        stateDir,
        initialDelayMs: 50,
        graceMs: 100,
        now: clock.now,
        setTimer: clock.setTimer,
        clearTimer: clock.clearTimer,
      });
      assert.equal(after.isWatching("t-case"), true, `Expected restored watch for: ${testCase.name}`);

      await clock.advance(300);
      assert.equal(after.activeCount, 0, `Watcher should finish for: ${testCase.name}`);
      assert.equal(
        transportAfter.calls.filter(c => c.name === "t3_thread_organize").length,
        0,
        `Should never settle after restart for: ${testCase.name}`,
      );
      assert.deepEqual(
        JSON.parse(readFileSync(journalPath, "utf8")),
        [],
        `Disqualified entry should be cleared from journal for: ${testCase.name}`,
      );
    }

    // Explicit user follow-up via T3.dispatch after restart immediately cancels the restored watcher.
    const stateDir = makeStateDir();
    const journalPath = join(stateDir, "pending-settles.json");
    const clock = new FakeClock();
    const before = new AutoSettler(new MockTransport(), {
      stateDir,
      initialDelayMs: 100,
      graceMs: 100,
      now: clock.now,
      setTimer: clock.setTimer,
      clearTimer: clock.clearTimer,
    });
    assert.equal(before.watch("t-user-follow", "r-1", "lookups"), true);
    before.stop();

    const transportAfter = new MockTransport();
    transportAfter.on("t3_thread_read", () =>
      completedSnapshot({
        threadId: "t-user-follow",
        runId: "r-1",
        thread: { projectId: "proj-assistant", title: "Termine für morgen" },
      }),
    );
    transportAfter.on("t3_thread_send", () => ({ runId: "r-2", delivery: "started" }));
    transportAfter.on("t3_thread_organize", () => ({ sequence: 1 }));

    const settlerAfter = new AutoSettler(transportAfter, {
      stateDir,
      initialDelayMs: 100,
      graceMs: 100,
      now: clock.now,
      setTimer: clock.setTimer,
      clearTimer: clock.clearTimer,
    });
    assert.equal(settlerAfter.isWatching("t-user-follow"), true);

    const t3After = new T3(transportAfter, testConfig(stateDir), settlerAfter);
    const sent = await t3After.dispatch("dev-1", {
      sessionId: "s-after",
      requestId: "req-follow",
      projectId: "proj-assistant",
      threadId: "t-user-follow",
      message: "Und zeig mir die Details zum ersten Termin.",
    });
    assert.equal(sent.threadId, "t-user-follow");
    assert.equal(settlerAfter.isWatching("t-user-follow"), false);
    assert.deepEqual(JSON.parse(readFileSync(journalPath, "utf8")), []);

    await clock.advance(500);
    assert.equal(transportAfter.calls.filter(c => c.name === "t3_thread_organize").length, 0);
  });

  it("rejects expired and malformed entries on restart and enforces original startedAt maxWaitMs", async () => {
    // 1. Entry already past maxWaitMs at restart is rejected and pruned from disk immediately without any MCP calls.
    {
      const stateDir = makeStateDir();
      const journalPath = join(stateDir, "pending-settles.json");
      const clock = new FakeClock();
      const before = new AutoSettler(new MockTransport(), {
        stateDir,
        initialDelayMs: 100,
        graceMs: 200,
        maxWaitMs: 5_000,
        now: clock.now,
        setTimer: clock.setTimer,
        clearTimer: clock.clearTimer,
      });
      assert.equal(before.watch("t-expired", "r-exp", "lookups"), true);
      before.stop();

      await clock.advance(5_000);
      const transportAfter = new MockTransport();
      const after = new AutoSettler(transportAfter, {
        stateDir,
        initialDelayMs: 100,
        graceMs: 200,
        maxWaitMs: 5_000,
        now: clock.now,
        setTimer: clock.setTimer,
        clearTimer: clock.clearTimer,
      });
      assert.equal(after.isWatching("t-expired"), false);
      assert.equal(after.activeCount, 0);
      assert.deepEqual(JSON.parse(readFileSync(journalPath, "utf8")), []);
      assert.equal(statSync(journalPath).mode & 0o777, 0o600);
      await clock.advance(5_000);
      assert.equal(transportAfter.calls.length, 0);
    }

    // 2. Entry restored close to maxWaitMs keeps original startedAt and aborts instead of settling past deadline.
    {
      const stateDir = makeStateDir();
      const journalPath = join(stateDir, "pending-settles.json");
      const clock = new FakeClock();
      const before = new AutoSettler(new MockTransport(), {
        stateDir,
        initialDelayMs: 100,
        graceMs: 300,
        maxWaitMs: 5_000,
        now: clock.now,
        setTimer: clock.setTimer,
        clearTimer: clock.clearTimer,
      });
      assert.equal(before.watch("t-near-exp", "r-near", "lookups"), true);
      before.stop();

      await clock.advance(4_750); // Only 250ms left; poll (+100ms) + grace (+300ms) exceeds 5_000ms.
      const transportAfter = new MockTransport();
      transportAfter.on("t3_thread_read", () => completedSnapshot({ threadId: "t-near-exp", runId: "r-near" }));
      transportAfter.on("t3_thread_organize", () => ({ sequence: 1 }));

      const after = new AutoSettler(transportAfter, {
        stateDir,
        initialDelayMs: 100,
        graceMs: 300,
        maxWaitMs: 5_000,
        now: clock.now,
        setTimer: clock.setTimer,
        clearTimer: clock.clearTimer,
      });
      assert.equal(after.isWatching("t-near-exp"), true);
      await clock.advance(500);
      assert.equal(after.activeCount, 0);
      assert.equal(transportAfter.calls.filter(c => c.name === "t3_thread_organize").length, 0);
      assert.deepEqual(JSON.parse(readFileSync(journalPath, "utf8")), []);
    }

    // 3. Mixed expired / future / invalid rows alongside one valid row: only the valid row restores and settles.
    {
      const stateDir = makeStateDir();
      const journalPath = join(stateDir, "pending-settles.json");
      const clock = new FakeClock();
      writeFileSync(
        journalPath,
        JSON.stringify([
          { threadId: "t-old", runId: "r-old", mode: "lookups", startedAt: clock.nowMs - 6_000 },
          { threadId: "t-future", runId: "r-future", mode: "lookups", startedAt: clock.nowMs + 1_000 },
          { threadId: "t-bad-mode", runId: "r-bm", mode: "off", startedAt: clock.nowMs - 100 },
          { threadId: "t-missing-run", mode: "lookups", startedAt: clock.nowMs - 100 },
          null,
          { threadId: "t-valid", runId: "r-valid", mode: "lookups", startedAt: clock.nowMs - 500 },
        ]),
        { mode: 0o600 },
      );

      const transport = new MockTransport();
      transport.on("t3_thread_read", () => completedSnapshot({ threadId: "t-valid", runId: "r-valid" }));
      transport.on("t3_thread_organize", () => ({ sequence: 1 }));

      const settler = new AutoSettler(transport, {
        stateDir,
        initialDelayMs: 50,
        graceMs: 50,
        maxWaitMs: 5_000,
        now: clock.now,
        setTimer: clock.setTimer,
        clearTimer: clock.clearTimer,
      });
      assert.equal(settler.activeCount, 1);
      assert.equal(settler.isWatching("t-valid"), true);
      assert.equal(settler.isWatching("t-old"), false);
      assert.equal(settler.isWatching("t-future"), false);
      assert.equal(settler.isWatching("t-bad-mode"), false);
      // Restore immediately prunes expired/malformed rows on disk while preserving 0600 permissions.
      assert.deepEqual(JSON.parse(readFileSync(journalPath, "utf8")), [
        { threadId: "t-valid", runId: "r-valid", mode: "lookups", startedAt: clock.nowMs - 500 },
      ]);
      assert.equal(statSync(journalPath).mode & 0o777, 0o600);

      await clock.advance(200);
      assert.equal(settler.activeCount, 0);
      assert.deepEqual(
        transport.calls.filter(c => c.name === "t3_thread_organize").map(c => c.args),
        [{ threadId: "t-valid", action: "settle" }],
      );
      assert.deepEqual(JSON.parse(readFileSync(journalPath, "utf8")), []);
      assert.equal(statSync(journalPath).mode & 0o777, 0o600);
    }

    // 4. Corrupt or non-array journal never crashes startup.
    const origWarn = console.warn;
    console.warn = () => {};
    try {
      for (const raw of ["{corrupt-json", '{"not":"an-array"}']) {
        const stateDir = makeStateDir();
        writeFileSync(join(stateDir, "pending-settles.json"), raw, { mode: 0o600 });
        const clock = new FakeClock();
        const settler = new AutoSettler(new MockTransport(), {
          stateDir,
          initialDelayMs: 50,
          graceMs: 50,
          now: clock.now,
          setTimer: clock.setTimer,
          clearTimer: clock.clearTimer,
        });
        assert.equal(settler.activeCount, 0);
      }
    } finally {
      console.warn = origWarn;
    }
  });
});

describe("T3 voice dispatch integration", () => {
  it("schedules auto-settle only for newly created voice jobs, preserves prompt/permissions, and exposes settled", async () => {
    const clock = new FakeClock();
    const transport = new MockTransport();
    const config = testConfig();
    let seq = 0;
    const threadStates = new Map<string, SettleSnapshot>();

    transport.on("t3_thread_launch", (args) => {
      seq += 1;
      const threadId = `thread-${seq}`;
      const runId = `run-${seq}`;
      threadStates.set(threadId, completedSnapshot({ threadId, runId }));
      return { threadId, runId, args };
    });
    transport.on("t3_thread_read", (args) => {
      const id = String(args.threadId);
      return (
        threadStates.get(id) ??
        completedSnapshot({ threadId: id, runId: "run-1" })
      );
    });
    transport.on("t3_thread_send", () => ({ runId: "run-followup", delivery: "started" }));
    transport.on("t3_thread_interrupt", () => ({ status: "interrupt_requested" }));
    transport.on("t3_thread_list", () => ({
      threads: [
        {
          threadId: "thread-1",
          projectId: "proj-assistant",
          title: "Kalender",
          model: "gpt-5.4",
          status: "completed",
          latestRunId: "run-1",
          settled: true,
        },
        {
          threadId: "thread-legacy",
          projectId: "proj-assistant",
          title: "Ohne Feld",
          model: "gpt-5.4",
          status: "completed",
          latestRunId: "run-0",
        },
      ],
      nextCursor: null,
      total: 2,
    }));
    transport.on("t3_thread_organize", (args) => {
      const id = String(args.threadId);
      const snap = threadStates.get(id);
      if (snap) snap.thread.settled = true;
      return { sequence: 10 };
    });

    const settler = new AutoSettler(transport, {
      initialDelayMs: 50,
      graceMs: 50,
      now: clock.now,
      setTimer: clock.setTimer,
      clearTimer: clock.clearTimer,
    });
    const t3 = new T3(transport, config, settler);

    // 1. Voice quick lookup -> launches unchanged prompt & runtimeMode, returns autoSettle: true, settles after phone hangup.
    const prompt = "Was steht heute in meinem Kalender?";
    const voiceLookup = await t3.dispatch("dev-1", {
      sessionId: "call-1",
      requestId: "req-1",
      projectId: "auto",
      message: prompt,
      autoSettle: "lookups",
    });
    assert.equal(voiceLookup.threadId, "thread-1");
    assert.equal(voiceLookup.autoSettle, true);
    const launchCall = transport.calls.find(c => c.name === "t3_thread_launch");
    assert.equal(launchCall?.args.message, prompt);
    assert.equal(launchCall?.args.runtimeMode, "auto");
    assert.equal(launchCall?.args.interactionMode, "default");

    await clock.advance(150);
    assert.deepEqual(
      transport.calls.filter(c => c.name === "t3_thread_organize").map(c => c.args),
      [{ threadId: "thread-1", action: "settle" }],
    );

    // 2. Non-voice dispatch (autoSettle omitted) -> does NOT schedule auto-settle.
    const typedLookup = await t3.dispatch("dev-1", {
      sessionId: "typed-1",
      requestId: "req-2",
      projectId: "auto",
      message: "Was steht morgen in meinem Kalender?",
      direct: true,
    });
    assert.equal(typedLookup.threadId, "thread-2");
    assert.equal("autoSettle" in typedLookup, false);
    await clock.advance(150);
    assert.equal(transport.calls.filter(c => c.name === "t3_thread_organize").length, 1);

    // 3. Voice coding request in 'lookups' mode -> does NOT schedule; in 'all' mode -> DOES schedule.
    const voiceCodingDefault = await t3.dispatch("dev-1", {
      sessionId: "call-2",
      requestId: "req-3",
      projectId: "proj-code",
      message: "Fix bitte den Login-Bug im Backend",
      newThread: true,
      autoSettle: "lookups",
    });
    assert.equal("autoSettle" in voiceCodingDefault, false);

    const voiceCodingAll = await t3.dispatch("dev-1", {
      sessionId: "call-2",
      requestId: "req-4",
      projectId: "proj-code",
      message: "Fix bitte den Login-Bug im Backend",
      newThread: true,
      autoSettle: "all",
    });
    assert.equal(voiceCodingAll.threadId, "thread-4");
    assert.equal(voiceCodingAll.autoSettle, true);

    // 4. Follow-up continuation on thread-4 BEFORE grace expires cancels auto-settle immediately.
    const followup = await t3.dispatch("dev-1", {
      sessionId: "call-2",
      requestId: "req-5",
      projectId: "proj-code",
      threadId: "thread-4",
      message: "Und ergänze bitte noch Tests dafür",
      autoSettle: "all",
    });
    assert.equal(followup.threadId, "thread-4");
    assert.equal("autoSettle" in followup, false);
    assert.equal(settler.isWatching("thread-4"), false);
    await clock.advance(150);
    assert.equal(transport.calls.filter(c => c.name === "t3_thread_organize").length, 1);

    // 5. Explicit interrupt cancels an active watcher immediately.
    const interrupted = await t3.dispatch("dev-1", {
      sessionId: "call-3",
      requestId: "req-6",
      projectId: "auto",
      message: "Wann fährt mein nächster Zug?",
      newThread: true,
      autoSettle: "lookups",
    });
    assert.equal(interrupted.threadId, "thread-5");
    assert.equal(interrupted.autoSettle, true);
    assert.equal(settler.isWatching("thread-5"), true);
    await t3.interrupt("thread-5", "stop-req-5", "run-5");
    assert.equal(settler.isWatching("thread-5"), false);
    await clock.advance(150);
    assert.equal(transport.calls.filter(c => c.name === "t3_thread_organize").length, 1);

    // 6. Answering a pending question on an existing thread never schedules auto-settle.
    threadStates.set(
      "thread-question",
      completedSnapshot({
        threadId: "thread-question",
        runId: "run-q",
        thread: { status: "waiting", activeRunId: "run-q", pendingRequestCount: 1 },
      }),
    );
    transport.on("t3_pending_request", (args) => {
      if (args.action === "list") return { requestIds: ["req-q1"] };
      if (args.action === "read") {
        return {
          requestId: "req-q1",
          questions: [{ id: "cal", question: "Welcher Kalender?", options: [{ label: "Privat", value: "priv" }] }],
        };
      }
      return { sequence: 11 };
    });
    const answered = await t3.dispatch("dev-1", {
      sessionId: "call-4",
      requestId: "req-7",
      projectId: "proj-assistant",
      threadId: "thread-question",
      message: "Privat",
      autoSettle: "all",
    });
    assert.equal(answered.threadId, "thread-question");
    assert.equal("autoSettle" in answered, false);
    assert.equal(settler.isWatching("thread-question"), false);

    // 7. threads() and detail() expose settled: boolean when supported, and omit when absent.
    const listed = await t3.threads();
    const t1Summary = listed.threads.find(t => t.id === "thread-1");
    const legacySummary = listed.threads.find(t => t.id === "thread-legacy");
    assert.equal(t1Summary?.settled, true);
    assert.equal(legacySummary && "settled" in legacySummary, false);

    const detail = await t3.detail("thread-1");
    assert.equal(detail.settled, true);
  });

  it("stops watching if maxWaitMs elapses while a job stays running", async () => {
    const clock = new FakeClock();
    const transport = new MockTransport();
    transport.on("t3_thread_read", () => ({
      thread: {
        threadId: "t-slow",
        status: "running",
        activeRunId: "r-slow",
        latestRunId: "r-slow",
        runCount: 1,
      },
      recentRuns: [{ runId: "r-slow", status: "running", completedAt: null }],
      items: [],
    }));
    transport.on("t3_thread_organize", () => ({ sequence: 1 }));

    const settler = new AutoSettler(transport, {
      initialDelayMs: 250,
      maxDelayMs: 500,
      maxWaitMs: 1_200,
      now: clock.now,
      setTimer: clock.setTimer,
      clearTimer: clock.clearTimer,
    });

    assert.equal(settler.watch("t-slow", "r-slow", "all"), true);
    await clock.advance(2_000);
    assert.equal(settler.activeCount, 0);
    assert.equal(transport.calls.filter(c => c.name === "t3_thread_organize").length, 0);
  });

  it("settles end-to-end with real Node timers (unref'd) without hanging", async () => {
    const transport = new MockTransport();
    let reads = 0;
    transport.on("t3_thread_read", () => {
      reads += 1;
      if (reads === 1) {
        return {
          thread: {
            threadId: "t-real-timer",
            status: "running",
            activeRunId: "r-real",
            latestRunId: "r-real",
            runCount: 1,
          },
          recentRuns: [{ runId: "r-real", status: "running", completedAt: null }],
          items: [],
        };
      }
      return completedSnapshot({ threadId: "t-real-timer", runId: "r-real" });
    });

    let settledResolve!: () => void;
    const settledPromise = new Promise<void>(resolve => {
      settledResolve = resolve;
    });
    transport.on("t3_thread_organize", () => {
      settledResolve();
      return { sequence: 1 };
    });

    const settler = new AutoSettler(transport, {
      initialDelayMs: 10,
      maxDelayMs: 25,
      graceMs: 15,
    });
    assert.equal(settler.watch("t-real-timer", "r-real", "lookups"), true);

    // Because AutoSettler unrefs its timers so background watchers never block process exit,
    // keep a ref'd test guard while awaiting the background settlement callback.
    await new Promise<void>((resolve, reject) => {
      const guard = setTimeout(() => reject(new Error("Timed out waiting for auto-settle")), 2_000);
      settledPromise.then(
        () => {
          clearTimeout(guard);
          resolve();
        },
        (err) => {
          clearTimeout(guard);
          reject(err);
        },
      );
    });
    // Let AutoSettler's post-await finish() cleanup run in the current microtask turn.
    await Promise.resolve();

    assert.equal(settler.activeCount, 0);
    assert.deepEqual(
      transport.calls.filter(c => c.name === "t3_thread_organize").map(c => c.args),
      [{ threadId: "t-real-timer", action: "settle" }],
    );

    // Leave a long watcher armed at test exit: because its timer is unref'd, node --test exits immediately.
    transport.on("t3_thread_read", () => ({
      thread: { threadId: "t-unref-exit", status: "running", activeRunId: "r-unref" },
      recentRuns: [],
      items: [],
    }));
    assert.equal(settler.watch("t-unref-exit", "r-unref", "lookups"), true);
  });
});
