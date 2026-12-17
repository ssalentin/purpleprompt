import assert from "node:assert/strict";
import { describe, it } from "node:test";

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

function testConfig() {
  return loadConfig({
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
      "Prüfe bitte die Tests in T3 Talk",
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
