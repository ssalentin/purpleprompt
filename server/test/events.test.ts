import assert from "node:assert/strict";
import { after, afterEach, describe, it } from "node:test";

import { loadConfig } from "../src/config.js";
import { listen, type Milestone, type Wake } from "../src/events.js";
import { CORE_T3_TOOLS, McpClient, McpError } from "../src/mcp.js";
import { T3, type T3Transport } from "../src/t3.js";

const TEST_MCP_URL = "https://mcp.example.test/mcp";
const TEST_TOKEN = "test-placeholder-bearer-token";
const TEST_PROJECT_ID = "proj-test-1";
const TEST_THREAD_ID = "thread-test-1";
const TEST_RUN_ID = "run-test-1";

const originalFetch = globalThis.fetch;
const originalSetTimeout = globalThis.setTimeout;
const originalClearTimeout = globalThis.clearTimeout;
const originalDateNow = Date.now;

const unhandledRejections: Array<unknown> = [];
const onUnhandledRejection = (reason: unknown): void => {
  unhandledRejections.push(reason);
};
process.on("unhandledRejection", onUnhandledRejection);

after(() => {
  process.off("unhandledRejection", onUnhandledRejection);
});

const trackedStreams: Array<MockSseStream> = [];

afterEach(async () => {
  globalThis.fetch = originalFetch;
  globalThis.setTimeout = originalSetTimeout;
  globalThis.clearTimeout = originalClearTimeout;
  Date.now = originalDateNow;

  await flushMicrotasks(24);
  const lingering = trackedStreams.filter((s) => !s.settled);
  trackedStreams.length = 0;
  assert.equal(lingering.length, 0, `Expected all mock SSE streams to settle/cancel, found ${lingering.length} open`);

  const rejections = unhandledRejections.splice(0);
  assert.deepEqual(rejections, [], "Expected zero unhandled promise rejections");
});

const FAKE_TIMER_ID = Symbol("fake-timer-id");

interface FakeTimerEntry {
  readonly id: number;
  readonly dueAt: number;
  readonly fn: () => void;
  cancelled: boolean;
}

interface FakeClock {
  now(): number;
  activeCount(): number;
  tick(ms: number): Promise<void>;
  advanceNow(ms: number): void;
}

async function flushMicrotasks(turns = 16): Promise<void> {
  for (let i = 0; i < turns; i += 1) {
    await Promise.resolve();
  }
}

async function withFakeTimers<T>(
  fn: (clock: FakeClock) => Promise<T>,
  initialNow = 1_700_000_000_000,
): Promise<T> {
  let nowMs = initialNow;
  let seq = 0;
  const active = new Map<number, FakeTimerEntry>();

  Date.now = () => nowMs;
  globalThis.setTimeout = ((callback: (...args: Array<unknown>) => void, ms = 0, ...args: Array<unknown>) => {
    const id = ++seq;
    const delay = Number.isFinite(Number(ms)) ? Math.max(0, Number(ms)) : 0;
    const entry: FakeTimerEntry = {
      id,
      dueAt: nowMs + delay,
      fn: () => callback(...args),
      cancelled: false,
    };
    active.set(id, entry);
    const handle = {
      [FAKE_TIMER_ID]: id,
      ref() { return handle; },
      unref() { return handle; },
      hasRef() { return true; },
      refresh() { return handle; },
      [Symbol.toPrimitive]() { return id; },
    };
    return handle as unknown as NodeJS.Timeout;
  }) as unknown as typeof globalThis.setTimeout;

  globalThis.clearTimeout = ((handle: unknown) => {
    if (handle == null) return;
    const id =
      typeof handle === "number"
        ? handle
        : typeof handle === "object" && FAKE_TIMER_ID in handle
          ? (handle as { [FAKE_TIMER_ID]: number })[FAKE_TIMER_ID]
          : undefined;
    if (id !== undefined) {
      const entry = active.get(id);
      if (entry) {
        entry.cancelled = true;
        active.delete(id);
      }
    }
  }) as typeof globalThis.clearTimeout;

  const clock: FakeClock = {
    now: () => nowMs,
    activeCount: () => active.size,
    advanceNow(ms: number) {
      nowMs += Math.max(0, ms);
    },
    async tick(ms: number) {
      const target = nowMs + Math.max(0, ms);
      while (true) {
        await flushMicrotasks();
        let next: FakeTimerEntry | undefined;
        for (const entry of active.values()) {
          if (entry.cancelled || entry.dueAt > target) continue;
          if (!next || entry.dueAt < next.dueAt || (entry.dueAt === next.dueAt && entry.id < next.id)) {
            next = entry;
          }
        }
        if (!next) break;
        next.cancelled = true;
        active.delete(next.id);
        nowMs = next.dueAt;
        next.fn();
      }
      nowMs = target;
      await flushMicrotasks();
    },
  };

  let threw = false;
  try {
    return await fn(clock);
  } catch (err) {
    threw = true;
    throw err;
  } finally {
    const remaining = active.size;
    globalThis.setTimeout = originalSetTimeout;
    globalThis.clearTimeout = originalClearTimeout;
    Date.now = originalDateNow;
    if (!threw) {
      assert.equal(remaining, 0, `Expected zero leaked timers, found ${remaining}`);
    }
  }
}

interface Deferred<T> {
  readonly promise: Promise<T>;
  readonly resolve: (value: T) => void;
  readonly reject: (reason?: unknown) => void;
}

function deferred<T>(): Deferred<T> {
  let resolve!: (value: T) => void;
  let reject!: (reason?: unknown) => void;
  const promise = new Promise<T>((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

function makeAbortError(reason?: unknown): Error {
  if (reason instanceof Error) return reason;
  const err = new Error("Aborted");
  err.name = "AbortError";
  return err;
}

class MockSseStream {
  readonly stream: ReadableStream<Uint8Array>;
  private controller!: ReadableStreamDefaultController<Uint8Array>;
  private readonly encoder = new TextEncoder();
  private cleanupSignal?: () => void;

  cancelled = false;
  closed = false;
  errored = false;
  aborted = false;
  cancelCount = 0;

  constructor(signal?: AbortSignal | null) {
    trackedStreams.push(this);
    this.stream = new ReadableStream<Uint8Array>({
      start: (controller) => {
        this.controller = controller;
      },
      cancel: () => {
        this.cancelled = true;
        this.cancelCount += 1;
        this.cleanupSignal?.();
      },
    });

    if (signal) {
      const onAbort = (): void => {
        this.aborted = true;
        this.cleanupSignal?.();
        if (!this.settled) {
          this.errored = true;
          try {
            this.controller.error(makeAbortError(signal.reason));
          } catch {
            // Stream may already be closed/cancelled.
          }
        }
      };
      if (signal.aborted) {
        onAbort();
      } else {
        signal.addEventListener("abort", onAbort, { once: true });
        this.cleanupSignal = () => {
          signal.removeEventListener("abort", onAbort);
          this.cleanupSignal = undefined;
        };
      }
    }
  }

  get settled(): boolean {
    return this.cancelled || this.closed || this.errored;
  }

  pushBytes(bytes: Uint8Array): void {
    if (this.settled) return;
    this.controller.enqueue(bytes);
  }

  push(text: string): void {
    this.pushBytes(this.encoder.encode(text));
  }

  pushFrame(message: unknown, eol: "\n" | "\r\n" = "\n"): void {
    this.push(`data: ${JSON.stringify(message)}${eol}${eol}`);
  }

  pushActive(params: Record<string, unknown> = {}, eol: "\n" | "\r\n" = "\n"): void {
    this.pushFrame({ jsonrpc: "2.0", method: "notifications/events/active", params }, eol);
  }

  pushHeartbeat(eol: "\n" | "\r\n" = "\n"): void {
    this.pushFrame({ jsonrpc: "2.0", method: "notifications/events/heartbeat", params: {} }, eol);
  }

  pushEvent(name: string, data: Record<string, unknown> | null, eol: "\n" | "\r\n" = "\n"): void {
    this.pushFrame(
      { jsonrpc: "2.0", method: "notifications/events/event", params: { name, data } },
      eol,
    );
  }

  close(): void {
    if (this.settled) return;
    this.closed = true;
    this.cleanupSignal?.();
    this.controller.close();
  }

  error(err: unknown): void {
    if (this.settled) return;
    this.errored = true;
    this.cleanupSignal?.();
    this.controller.error(err);
  }

  toResponse(status = 200, contentType: string | null = "text/event-stream; charset=utf-8"): Response {
    const headers = new Headers();
    if (contentType !== null) headers.set("content-type", contentType);
    return new Response(this.stream, { status, headers });
  }
}

interface CapturedRequest {
  readonly url: string;
  readonly method: string;
  readonly redirect: RequestInit["redirect"];
  readonly headers: Headers;
  readonly rawBody: string;
  readonly jsonBody: Record<string, unknown>;
  readonly signal: AbortSignal | null | undefined;
}

function captureRequest(input: string | URL | Request, init?: RequestInit): CapturedRequest {
  const url = typeof input === "string" ? input : input instanceof URL ? input.href : input.url;
  const rawBody = typeof init?.body === "string" ? init.body : "";
  return {
    url,
    method: init?.method ?? "GET",
    redirect: init?.redirect,
    headers: new Headers(init?.headers),
    rawBody,
    jsonBody: rawBody ? (JSON.parse(rawBody) as Record<string, unknown>) : {},
    signal: init?.signal,
  };
}

function makeAbortablePendingFetch(
  signal: AbortSignal | null | undefined,
  gate: Promise<Response>,
): Promise<Response> {
  if (signal?.aborted) {
    return Promise.reject(makeAbortError(signal.reason));
  }
  return new Promise<Response>((resolve, reject) => {
    const onAbort = (): void => reject(makeAbortError(signal?.reason));
    signal?.addEventListener("abort", onAbort, { once: true });
    gate.then(
      (res) => {
        signal?.removeEventListener("abort", onAbort);
        if (signal?.aborted) {
          void res.body?.cancel().catch(() => undefined);
          reject(makeAbortError(signal.reason));
          return;
        }
        resolve(res);
      },
      (err) => {
        signal?.removeEventListener("abort", onAbort);
        reject(err);
      },
    );
  });
}

function testConfig() {
  return loadConfig({
    TALK_URL: "https://talk.example.test",
    TALK_VOICE: "api",
    OPENAI_API_KEY: "test-key-placeholder",
    T3_MCP_URL: TEST_MCP_URL,
    T3_MCP_TOKEN: TEST_TOKEN,
    T3_ACCESS: "auto",
    TALK_STATE: "/nonexistent/t3talk-events-test-state",
  });
}

interface ThreadSnapshotOptions {
  readonly threadId?: string;
  readonly runId?: string;
  readonly status?: string;
  readonly activeRunId?: string | null;
  readonly latestRunId?: string;
  readonly pendingRequestCount?: number;
  readonly text?: string;
  readonly includeAssistantMessage?: boolean;
}

function makeSnapshot(opts: ThreadSnapshotOptions = {}) {
  const threadId = opts.threadId ?? TEST_THREAD_ID;
  const runId = opts.runId ?? TEST_RUN_ID;
  const status = opts.status ?? "running";
  const latestRunId = opts.latestRunId ?? runId;
  const activeRunId =
    opts.activeRunId !== undefined
      ? opts.activeRunId
      : status === "running"
        ? runId
        : null;
  const includeAssistant = opts.includeAssistantMessage ?? opts.text !== undefined;
  return {
    thread: {
      threadId,
      projectId: TEST_PROJECT_ID,
      title: "Testauftrag",
      model: "gpt-5.4",
      status,
      activeRunId,
      latestRunId,
      pendingRequestCount: opts.pendingRequestCount ?? 0,
      blockedOnThreadWait: false,
      pendingBackgroundTasks: [],
      updatedAt: "2026-12-17T18:00:00.000Z",
      link: `t3://thread/${threadId}`,
    },
    recentRuns: [{ runId: latestRunId, model: "gpt-5.4", status }],
    items: [
      { position: 0, type: "user_message", status: "completed", runId: latestRunId, text: "Mach was" },
      ...(includeAssistant
        ? [{ position: 1, type: "assistant_message", status, runId: latestRunId, text: opts.text ?? "" }]
        : []),
    ],
  };
}

const MUTATING_TOOLS = new Set([
  "t3_thread_send",
  "t3_thread_launch",
  "t3_thread_interrupt",
  "t3_thread_organize",
  "t3_thread_update",
]);

function assertNoMutatingCalls(calls: ReadonlyArray<{ name: string; args: Record<string, unknown> }>): void {
  for (const call of calls) {
    assert.equal(MUTATING_TOOLS.has(call.name), false, `Unexpected mutating tool call: ${call.name}`);
    if (call.name === "t3_pending_request") {
      assert.notEqual(call.args.action, "respond", "watch must never respond to pending requests");
    }
  }
}

class MockWatchTransport implements T3Transport {
  readonly calls: Array<{ name: string; args: Record<string, unknown>; signal?: AbortSignal }> = [];
  readonly callOrder: Array<string> = [];
  private readonly handlers = new Map<
    string,
    (args: Record<string, unknown>, signal?: AbortSignal) => unknown | Promise<unknown>
  >();
  changes?: (
    threadId: string,
    runId: string | undefined,
    signal: AbortSignal,
    active: () => void,
  ) => Promise<Wake>;

  constructor() {
    this.on("t3_project_list", () => ({
      projects: [{ id: TEST_PROJECT_ID, title: "Test Projekt" }],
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

  on(
    name: string,
    fn: (args: Record<string, unknown>, signal?: AbortSignal) => unknown | Promise<unknown>,
  ): this {
    this.handlers.set(name, fn);
    return this;
  }

  async call<T>(name: string, args: Record<string, unknown>, signal?: AbortSignal): Promise<T> {
    signal?.throwIfAborted();
    this.calls.push({ name, args, signal });
    this.callOrder.push(name);
    const fn = this.handlers.get(name);
    if (!fn) throw new Error(`Unexpected tool call: ${name}`);
    return (await fn(args, signal)) as T;
  }
}

describe("events.listen", () => {
  it("sends stateless events/stream request headers and body and wakes on thread.run_settled", async () => {
    const captured: Array<CapturedRequest> = [];
    let activeCalls = 0;
    let stream!: MockSseStream;
    const ac = new AbortController();

    const resultPromise = listen(
      TEST_MCP_URL,
      TEST_TOKEN,
      "thread.run_settled",
      TEST_THREAD_ID,
      TEST_RUN_ID,
      ac.signal,
      () => { activeCalls += 1; },
      async (input, init) => {
        captured.push(captureRequest(input, init));
        stream = new MockSseStream(init?.signal);
        return stream.toResponse(200, "TEXT/EVENT-STREAM; charset=utf-8");
      },
    );

    await flushMicrotasks();
    assert.equal(captured.length, 1);
    const req = captured[0]!;
    assert.equal(req.url, TEST_MCP_URL);
    assert.equal(req.method, "POST");
    assert.equal(req.redirect, "error");
    assert.equal(req.headers.get("authorization"), `Bearer ${TEST_TOKEN}`);
    assert.equal(req.headers.get("content-type"), "application/json");
    assert.equal(req.headers.get("accept"), "application/json, text/event-stream");
    assert.equal(req.headers.get("mcp-method"), "events/stream");
    assert.equal(req.headers.get("mcp-name"), "thread.run_settled");
    assert.equal(req.headers.get("mcp-protocol-version"), "2026-07-28");
    assert.equal(req.headers.get("mcp-session-id"), null);
    assert.deepEqual(req.jsonBody, {
      jsonrpc: "2.0",
      id: 1,
      method: "events/stream",
      params: {
        _meta: {
          "io.modelcontextprotocol/protocolVersion": "2026-07-28",
          "io.modelcontextprotocol/clientCapabilities": {},
          "io.modelcontextprotocol/clientInfo": { name: "purpleprompt", version: "0.10.0" },
        },
        name: "thread.run_settled",
        arguments: { threadIds: [TEST_THREAD_ID], includeSubagentChildren: true },
      },
    });

    stream.pushActive();
    await flushMicrotasks();
    assert.equal(activeCalls, 1);

    stream.pushEvent("thread.run_settled", { threadId: TEST_THREAD_ID, runId: TEST_RUN_ID });
    assert.equal(await resultPromise, "settled");
    assert.equal(stream.cancelled, true);
  });

  it("handles CRLF split data frames, multi-line data continuation, comments, and split UTF-8 bytes", async () => {
    let activeCalls = 0;
    let stream!: MockSseStream;
    const ac = new AbortController();

    const resultPromise = listen(
      TEST_MCP_URL,
      TEST_TOKEN,
      "thread.run_settled",
      TEST_THREAD_ID,
      TEST_RUN_ID,
      ac.signal,
      () => { activeCalls += 1; },
      async (_input, init) => {
        stream = new MockSseStream(init?.signal);
        return stream.toResponse(200, "text/event-stream");
      },
    );

    await flushMicrotasks();

    // SSE comment frame with CRLF split across chunks.
    stream.push(": keepalive comment\r");
    stream.push("\n\r");
    stream.push("\n");

    // Multi-line data: frame for active, split mid-prefix and mid-CRLF delimiter.
    stream.push("event: message\r\nid: 1\r\nda");
    stream.push('ta: {"jsonrpc":"2.0",\r\n');
    stream.push('data:   "method":"notifications/events/active",\r\n');
    stream.push('data:"params":{}}\r\n\r');
    await flushMicrotasks();
    assert.equal(activeCalls, 0);

    // Finish delimiter + start event frame containing a multi-byte UTF-8 sequence split across chunks.
    stream.push("\n");
    await flushMicrotasks();
    assert.equal(activeCalls, 1);

    const eventJson = JSON.stringify({
      jsonrpc: "2.0",
      method: "notifications/events/event",
      params: {
        name: "thread.run_settled",
        data: { threadId: TEST_THREAD_ID, runId: TEST_RUN_ID, note: "Prüfung 🚀" },
      },
    });
    const encoded = new TextEncoder().encode(`data: ${eventJson}\r\n\r\n`);
    const rocketIdx = encoded.findIndex((b) => b === 0xf0);
    assert.ok(rocketIdx > 0, "Expected 4-byte UTF-8 rocket sequence");

    // Split directly inside the 4-byte UTF-8 sequence and again inside the trailing \r\n\r\n.
    stream.pushBytes(encoded.subarray(0, rocketIdx + 2));
    await flushMicrotasks();
    stream.pushBytes(encoded.subarray(rocketIdx + 2, encoded.length - 1));
    await flushMicrotasks();
    stream.pushBytes(encoded.subarray(encoded.length - 1));

    assert.equal(await resultPromise, "settled");
    assert.equal(activeCalls, 1);
    assert.equal(stream.cancelled, true);
  });

  it("ignores heartbeats before and after active without waking or failing", async () => {
    let activeCalls = 0;
    let stream!: MockSseStream;
    const ac = new AbortController();

    const resultPromise = listen(
      TEST_MCP_URL,
      TEST_TOKEN,
      "thread.needs_input",
      TEST_THREAD_ID,
      TEST_RUN_ID,
      ac.signal,
      () => { activeCalls += 1; },
      async (_input, init) => {
        stream = new MockSseStream(init?.signal);
        return stream.toResponse();
      },
    );

    await flushMicrotasks();
    let settled = false;
    void resultPromise.then(() => { settled = true; });

    stream.pushHeartbeat("\r\n");
    await flushMicrotasks();
    assert.equal(activeCalls, 0);
    assert.equal(settled, false);

    stream.pushActive({}, "\r\n");
    await flushMicrotasks();
    assert.equal(activeCalls, 1);
    assert.equal(settled, false);

    stream.pushHeartbeat("\n");
    stream.pushHeartbeat("\r\n");
    await flushMicrotasks();
    assert.equal(settled, false);

    stream.pushEvent("thread.needs_input", { threadId: TEST_THREAD_ID }, "\r\n");
    assert.equal(await resultPromise, "input");
    assert.equal(stream.cancelled, true);
  });

  it("wakes on both milestone types and matches any runId when runId is undefined", async () => {
    const ac = new AbortController();

    // thread.run_settled without runId filter accepts any runId for the thread.
    const settledWake = await listen(
      TEST_MCP_URL,
      TEST_TOKEN,
      "thread.run_settled",
      TEST_THREAD_ID,
      undefined,
      ac.signal,
      () => {},
      async (_input, init) => {
        const s = new MockSseStream(init?.signal);
        s.pushActive();
        s.pushEvent("thread.run_settled", { threadId: TEST_THREAD_ID, runId: "any-run-99" });
        return s.toResponse();
      },
    );
    assert.equal(settledWake, "settled");

    // thread.needs_input wakes even when runId differs or is omitted in event data.
    const inputWake = await listen(
      TEST_MCP_URL,
      TEST_TOKEN,
      "thread.needs_input",
      TEST_THREAD_ID,
      TEST_RUN_ID,
      ac.signal,
      () => {},
      async (_input, init) => {
        const s = new MockSseStream(init?.signal);
        s.pushActive();
        s.pushEvent("thread.needs_input", { threadId: TEST_THREAD_ID, runId: "other-run" });
        return s.toResponse();
      },
    );
    assert.equal(inputWake, "input");
  });

  it("ignores events before active, wrong threadId, wrong milestone name, and wrong/missing runId", async () => {
    let activeCalls = 0;
    let stream!: MockSseStream;
    const ac = new AbortController();

    const resultPromise = listen(
      TEST_MCP_URL,
      TEST_TOKEN,
      "thread.run_settled",
      TEST_THREAD_ID,
      TEST_RUN_ID,
      ac.signal,
      () => { activeCalls += 1; },
      async (_input, init) => {
        stream = new MockSseStream(init?.signal);
        return stream.toResponse();
      },
    );

    await flushMicrotasks();
    let resolved = false;
    void resultPromise.then(() => { resolved = true; });

    // Matching event before active is ignored.
    stream.pushEvent("thread.run_settled", { threadId: TEST_THREAD_ID, runId: TEST_RUN_ID });
    await flushMicrotasks();
    assert.equal(activeCalls, 0);
    assert.equal(resolved, false);

    stream.pushActive();
    await flushMicrotasks();
    assert.equal(activeCalls, 1);

    // Wrong thread, wrong milestone name, missing/wrong runId, null data.
    stream.pushEvent("thread.run_settled", { threadId: "other-thread", runId: TEST_RUN_ID });
    stream.pushEvent("thread.needs_input", { threadId: TEST_THREAD_ID, runId: TEST_RUN_ID });
    stream.pushEvent("thread.run_settled", { threadId: TEST_THREAD_ID, runId: "wrong-run" });
    stream.pushEvent("thread.run_settled", { threadId: TEST_THREAD_ID });
    stream.pushEvent("thread.run_settled", null);
    await flushMicrotasks();
    assert.equal(resolved, false);

    // Matching thread + run wakes.
    stream.pushEvent("thread.run_settled", { threadId: TEST_THREAD_ID, runId: TEST_RUN_ID });
    assert.equal(await resultPromise, "settled");
    assert.equal(stream.cancelled, true);

    // thread.needs_input also ignores wrong threadId and wrong milestone name.
    let inputStream!: MockSseStream;
    const inputPromise = listen(
      TEST_MCP_URL,
      TEST_TOKEN,
      "thread.needs_input",
      TEST_THREAD_ID,
      TEST_RUN_ID,
      ac.signal,
      () => {},
      async (_input, init) => {
        inputStream = new MockSseStream(init?.signal);
        return inputStream.toResponse();
      },
    );
    await flushMicrotasks();
    let inputResolved = false;
    void inputPromise.then(() => { inputResolved = true; });

    // Deliver active + wrong events in a single coalesced CRLF chunk.
    inputStream.push(
      `data: ${JSON.stringify({ jsonrpc: "2.0", method: "notifications/events/active", params: {} })}\r\n\r\n` +
      `data: ${JSON.stringify({ jsonrpc: "2.0", method: "notifications/events/event", params: { name: "thread.needs_input", data: { threadId: "child-thread-2" } } })}\r\n\r\n` +
      `data: ${JSON.stringify({ jsonrpc: "2.0", method: "notifications/events/event", params: { name: "thread.run_settled", data: { threadId: TEST_THREAD_ID, runId: TEST_RUN_ID } } })}\r\n\r\n`,
    );
    await flushMicrotasks();
    assert.equal(inputResolved, false);

    inputStream.pushEvent("thread.needs_input", { threadId: TEST_THREAD_ID }, "\r\n");
    assert.equal(await inputPromise, "input");
    assert.equal(inputStream.cancelled, true);
  });

  it("returns gap on truncated active and on duplicate active notification without double-announcing", async () => {
    const ac = new AbortController();

    let truncatedActiveCalls = 0;
    let truncatedStream!: MockSseStream;
    const truncatedWake = await listen(
      TEST_MCP_URL,
      TEST_TOKEN,
      "thread.run_settled",
      TEST_THREAD_ID,
      TEST_RUN_ID,
      ac.signal,
      () => { truncatedActiveCalls += 1; },
      async (_input, init) => {
        truncatedStream = new MockSseStream(init?.signal);
        truncatedStream.pushActive({ truncated: true });
        return truncatedStream.toResponse();
      },
    );
    assert.equal(truncatedWake, "gap");
    assert.equal(truncatedActiveCalls, 0);
    assert.equal(truncatedStream.cancelled, true);

    let dupActiveCalls = 0;
    let dupStream!: MockSseStream;
    const dupWake = await listen(
      TEST_MCP_URL,
      TEST_TOKEN,
      "thread.run_settled",
      TEST_THREAD_ID,
      TEST_RUN_ID,
      ac.signal,
      () => { dupActiveCalls += 1; },
      async (_input, init) => {
        dupStream = new MockSseStream(init?.signal);
        dupStream.pushActive();
        dupStream.pushActive();
        return dupStream.toResponse();
      },
    );
    assert.equal(dupWake, "gap");
    assert.equal(dupActiveCalls, 1);
    assert.equal(dupStream.cancelled, true);
  });

  it("fails closed as unsupported on malformed JSON, invalid UTF-8, and invalid JSON-RPC envelopes", async () => {
    const ac = new AbortController();
    const badFrames: Array<{ label: string; push: (s: MockSseStream) => void }> = [
      { label: "malformed JSON", push: (s) => s.push("data: {not-valid-json\n\n") },
      { label: "invalid UTF-8", push: (s) => s.pushBytes(new Uint8Array([0xff, 0xfe, 0x0a, 0x0a])) },
      { label: "JSON null", push: (s) => s.pushFrame(null) },
      { label: "JSON primitive", push: (s) => s.pushFrame(42) },
      { label: "wrong jsonrpc version", push: (s) => s.pushFrame({ jsonrpc: "1.0", method: "notifications/events/heartbeat" }) },
      { label: "JSON-RPC error object", push: (s) => s.pushFrame({ jsonrpc: "2.0", error: { code: -32601, message: "nope" } }) },
      { label: "non-null id", push: (s) => s.pushFrame({ jsonrpc: "2.0", id: 1, method: "notifications/events/active", params: {} }) },
      { label: "id zero", push: (s) => s.pushFrame({ jsonrpc: "2.0", id: 0, result: {} }) },
      { label: "unknown method", push: (s) => s.pushFrame({ jsonrpc: "2.0", method: "notifications/unknown", params: {} }) },
    ];

    for (const tc of badFrames) {
      let stream!: MockSseStream;
      const wake = await listen(
        TEST_MCP_URL,
        TEST_TOKEN,
        "thread.run_settled",
        TEST_THREAD_ID,
        TEST_RUN_ID,
        ac.signal,
        () => {},
        async (_input, init) => {
          stream = new MockSseStream(init?.signal);
          tc.push(stream);
          return stream.toResponse();
        },
      );
      assert.equal(wake, "unsupported", `Expected unsupported for ${tc.label}`);
      assert.equal(stream.cancelled, true, `Expected reader cancelled for ${tc.label}`);
    }
  });

  it("enforces the 256 KiB bounded reader and returns gap without reading unboundedly", async () => {
    const ac = new AbortController();

    // Exact 256 KiB boundary (valid comments + active + event fitting in <= 262,144 bytes) succeeds.
    const activeBytes = new TextEncoder().encode(
      `data: ${JSON.stringify({ jsonrpc: "2.0", method: "notifications/events/active", params: {} })}\n\n`,
    );
    const eventBytes = new TextEncoder().encode(
      `data: ${JSON.stringify({ jsonrpc: "2.0", method: "notifications/events/event", params: { name: "thread.run_settled", data: { threadId: TEST_THREAD_ID, runId: TEST_RUN_ID } } })}\n\n`,
    );
    const exactPadLen = 256 * 1024 - activeBytes.length - eventBytes.length;
    assert.ok(exactPadLen > 4);
    const padChunk = new TextEncoder().encode(`:${"a".repeat(exactPadLen - 3)}\n\n`);
    assert.equal(padChunk.length + activeBytes.length + eventBytes.length, 256 * 1024);

    let boundaryStream!: MockSseStream;
    const okWake = await listen(
      TEST_MCP_URL,
      TEST_TOKEN,
      "thread.run_settled",
      TEST_THREAD_ID,
      TEST_RUN_ID,
      ac.signal,
      () => {},
      async (_input, init) => {
        boundaryStream = new MockSseStream(init?.signal);
        boundaryStream.pushBytes(padChunk);
        boundaryStream.pushBytes(activeBytes);
        boundaryStream.pushBytes(eventBytes);
        return boundaryStream.toResponse();
      },
    );
    assert.equal(okWake, "settled");
    assert.equal(boundaryStream.cancelled, true);

    // 256 KiB + 1 byte without any frame boundary returns "gap" immediately and cancels the reader.
    let pulledChunks = 0;
    let cancelled = false;
    const boundedStream = new ReadableStream<Uint8Array>({
      pull(controller) {
        pulledChunks += 1;
        controller.enqueue(new Uint8Array(64 * 1024).fill(0x78)); // 64 KiB of 'x'
      },
      cancel() {
        cancelled = true;
      },
    });
    const gapWake = await listen(
      TEST_MCP_URL,
      TEST_TOKEN,
      "thread.run_settled",
      TEST_THREAD_ID,
      TEST_RUN_ID,
      ac.signal,
      () => {},
      async () => new Response(boundedStream, { status: 200, headers: { "content-type": "text/event-stream" } }),
    );
    assert.equal(gapWake, "gap");
    assert.equal(cancelled, true);
    assert.ok(pulledChunks <= 6, `Expected bounded pull count, saw ${pulledChunks}`);

    // Oversized single chunk (256 KiB + 1 byte, even with invalid UTF-8) stops before decoding and returns "gap".
    let oversizedStream!: MockSseStream;
    const oversizedWake = await listen(
      TEST_MCP_URL,
      TEST_TOKEN,
      "thread.run_settled",
      TEST_THREAD_ID,
      TEST_RUN_ID,
      ac.signal,
      () => {},
      async (_input, init) => {
        oversizedStream = new MockSseStream(init?.signal);
        oversizedStream.pushBytes(new Uint8Array(256 * 1024 + 1).fill(0xff));
        return oversizedStream.toResponse();
      },
    );
    assert.equal(oversizedWake, "gap");
    assert.equal(oversizedStream.cancelled, true);
  });

  it("returns unsupported and cancels bodies for non-OK statuses, wrong/missing content-type, null body, network errors, and clean EOF", async () => {
    const ac = new AbortController();

    // Non-OK statuses with body (404, 401, 500)
    for (const status of [404, 401, 500]) {
      let errStream!: MockSseStream;
      const errWake = await listen(
        TEST_MCP_URL, TEST_TOKEN, "thread.run_settled", TEST_THREAD_ID, TEST_RUN_ID, ac.signal, () => {},
        async (_input, init) => {
          errStream = new MockSseStream(init?.signal);
          return errStream.toResponse(status, "text/event-stream");
        },
      );
      assert.equal(errWake, "unsupported", `Expected unsupported for HTTP ${status}`);
      assert.equal(errStream.cancelled, true, `Expected cancelled body for HTTP ${status}`);
    }

    // Wrong and missing content-type
    for (const ct of ["application/json", "text/event-stream-other", null]) {
      let badCtStream!: MockSseStream;
      const badCtWake = await listen(
        TEST_MCP_URL, TEST_TOKEN, "thread.run_settled", TEST_THREAD_ID, TEST_RUN_ID, ac.signal, () => {},
        async (_input, init) => {
          badCtStream = new MockSseStream(init?.signal);
          return badCtStream.toResponse(200, ct);
        },
      );
      assert.equal(badCtWake, "unsupported", `Expected unsupported for content-type ${String(ct)}`);
      assert.equal(badCtStream.cancelled, true, `Expected cancelled body for content-type ${String(ct)}`);
    }

    // Missing body (204 / null body)
    const nullBodyWake = await listen(
      TEST_MCP_URL, TEST_TOKEN, "thread.run_settled", TEST_THREAD_ID, TEST_RUN_ID, ac.signal, () => {},
      async () => new Response(null, { status: 204, headers: { "content-type": "text/event-stream" } }),
    );
    assert.equal(nullBodyWake, "unsupported");

    // Network/redirect rejection from fetch
    const networkWake = await listen(
      TEST_MCP_URL, TEST_TOKEN, "thread.run_settled", TEST_THREAD_ID, TEST_RUN_ID, ac.signal, () => {},
      async () => { throw new TypeError("fetch failed"); },
    );
    assert.equal(networkWake, "unsupported");

    // Clean EOF before event
    let eofStream!: MockSseStream;
    const eofWake = await listen(
      TEST_MCP_URL, TEST_TOKEN, "thread.run_settled", TEST_THREAD_ID, TEST_RUN_ID, ac.signal, () => {},
      async (_input, init) => {
        eofStream = new MockSseStream(init?.signal);
        eofStream.close();
        return eofStream.toResponse();
      },
    );
    assert.equal(eofWake, "unsupported");
    assert.equal(eofStream.closed, true);
    const disconnected = await listen(
      TEST_MCP_URL, TEST_TOKEN, "thread.run_settled", TEST_THREAD_ID, TEST_RUN_ID, ac.signal, () => {},
      async (_input, init) => {
        const stream = new MockSseStream(init?.signal);
        stream.pushFrame({ jsonrpc: "2.0", method: "notifications/events/active", params: {} });
        stream.close();
        return stream.toResponse();
      },
    );
    assert.equal(disconnected, "gap", "An established stream should reconnect immediately after EOF");
  });

  it("handles pre-aborted signals, abort during fetch, and abort mid-stream without leaking readers", async () => {
    // 1. Pre-aborted signal never calls request.
    let called = false;
    const preAborted = new AbortController();
    preAborted.abort();
    const wake1 = await listen(
      TEST_MCP_URL, TEST_TOKEN, "thread.run_settled", TEST_THREAD_ID, TEST_RUN_ID, preAborted.signal, () => {},
      async () => {
        called = true;
        throw new Error("should not be called");
      },
    );
    assert.equal(wake1, "timeout");
    assert.equal(called, false);

    // 2. Abort while request promise is pending.
    const ac2 = new AbortController();
    const pendingGate = deferred<Response>();
    const p2 = listen(
      TEST_MCP_URL, TEST_TOKEN, "thread.run_settled", TEST_THREAD_ID, TEST_RUN_ID, ac2.signal, () => {},
      (_input, init) => makeAbortablePendingFetch(init?.signal, pendingGate.promise),
    );
    await flushMicrotasks();
    ac2.abort();
    assert.equal(await p2, "timeout");

    // 3. Abort mid-stream after active.
    const ac3 = new AbortController();
    let stream3!: MockSseStream;
    let active3 = 0;
    const p3 = listen(
      TEST_MCP_URL, TEST_TOKEN, "thread.run_settled", TEST_THREAD_ID, TEST_RUN_ID, ac3.signal,
      () => { active3 += 1; },
      async (_input, init) => {
        stream3 = new MockSseStream(init?.signal);
        return stream3.toResponse();
      },
    );
    await flushMicrotasks();
    stream3.pushActive();
    await flushMicrotasks();
    assert.equal(active3, 1);

    ac3.abort();
    assert.equal(await p3, "timeout");
    assert.equal(stream3.aborted, true);
    assert.equal(stream3.settled, true);
  });
});

describe("McpClient.changes", () => {
  it("opens both milestone streams statelessly, fires ready only after both activate, and cancels sibling on settled or input", async () => {
    const client = new McpClient({ url: TEST_MCP_URL, token: TEST_TOKEN });

    for (const winningMilestone of ["thread.run_settled", "thread.needs_input"] as const) {
      const requests: Array<CapturedRequest> = [];
      const streams = new Map<Milestone, MockSseStream>();
      globalThis.fetch = async (input, init) => {
        const req = captureRequest(input, init);
        requests.push(req);
        const name = req.headers.get("mcp-name") as Milestone;
        const s = new MockSseStream(init?.signal);
        streams.set(name, s);
        return s.toResponse();
      };

      const ac = new AbortController();
      let readyCount = 0;
      const wakePromise = client.changes(TEST_THREAD_ID, TEST_RUN_ID, ac.signal, () => {
        readyCount += 1;
      });

      await flushMicrotasks();
      assert.equal(requests.length, 2);
      assert.deepEqual(
        requests.map((r) => r.headers.get("mcp-name")).sort(),
        ["thread.needs_input", "thread.run_settled"],
      );
      for (const req of requests) {
        assert.equal(req.headers.get("mcp-method"), "events/stream");
        assert.equal(req.headers.get("authorization"), `Bearer ${TEST_TOKEN}`);
        assert.equal(req.headers.get("mcp-session-id"), null);
      }

      const settledStream = streams.get("thread.run_settled")!;
      const inputStream = streams.get("thread.needs_input")!;

      // Only one active -> ready must NOT fire yet.
      settledStream.pushActive();
      await flushMicrotasks();
      assert.equal(readyCount, 0);

      // Both active -> ready fires once.
      inputStream.pushActive();
      await flushMicrotasks();
      assert.equal(readyCount, 1);

      if (winningMilestone === "thread.run_settled") {
        settledStream.pushEvent("thread.run_settled", { threadId: TEST_THREAD_ID, runId: TEST_RUN_ID });
        assert.equal(await wakePromise, "settled");
        await flushMicrotasks();
        assert.equal(settledStream.cancelled, true);
        assert.equal(inputStream.aborted, true);
      } else {
        inputStream.pushEvent("thread.needs_input", { threadId: TEST_THREAD_ID });
        assert.equal(await wakePromise, "input");
        await flushMicrotasks();
        assert.equal(inputStream.cancelled, true);
        assert.equal(settledStream.aborted, true);
      }
    }
  });

  it("resolves early if one stream wakes before the sibling finishes activating and aborts the sibling", async () => {
    const client = new McpClient({ url: TEST_MCP_URL, token: TEST_TOKEN });
    const siblingGate = deferred<Response>();
    let settledStream!: MockSseStream;
    let siblingAborted = false;

    globalThis.fetch = (input, init) => {
      const req = captureRequest(input, init);
      if (req.headers.get("mcp-name") === "thread.run_settled") {
        settledStream = new MockSseStream(init?.signal);
        settledStream.pushActive();
        settledStream.pushEvent("thread.run_settled", { threadId: TEST_THREAD_ID, runId: TEST_RUN_ID });
        return Promise.resolve(settledStream.toResponse());
      }
      init?.signal?.addEventListener("abort", () => { siblingAborted = true; }, { once: true });
      return makeAbortablePendingFetch(init?.signal, siblingGate.promise);
    };

    const ac = new AbortController();
    let readyCount = 0;
    const wake = await client.changes(TEST_THREAD_ID, TEST_RUN_ID, ac.signal, () => {
      readyCount += 1;
    });

    assert.equal(wake, "settled");
    assert.equal(readyCount, 0);
    assert.equal(settledStream.cancelled, true);
    assert.equal(siblingAborted, true);
  });

  it("cools down for 60s after unsupported streams and retries once cooldown elapses", async () => {
    await withFakeTimers(async (clock) => {
      const client = new McpClient({ url: TEST_MCP_URL, token: TEST_TOKEN });
      let fetchCalls = 0;
      let allowStreams = false;

      globalThis.fetch = async (input, init) => {
        fetchCalls += 1;
        const req = captureRequest(input, init);
        const s = new MockSseStream(init?.signal);
        if (!allowStreams) {
          return s.toResponse(404, "application/json");
        }
        s.pushActive();
        if (req.headers.get("mcp-name") === "thread.run_settled") {
          s.pushEvent("thread.run_settled", { threadId: TEST_THREAD_ID, runId: TEST_RUN_ID });
        }
        return s.toResponse();
      };

      const ac = new AbortController();
      assert.equal(await client.changes(TEST_THREAD_ID, TEST_RUN_ID, ac.signal, () => {}), "unsupported");
      const callsAfterFirst = fetchCalls;
      assert.equal(callsAfterFirst, 2);

      // Within 60s cooldown: zero fetches.
      clock.advanceNow(59_999);
      assert.equal(await client.changes(TEST_THREAD_ID, TEST_RUN_ID, ac.signal, () => {}), "unsupported");
      assert.equal(fetchCalls, callsAfterFirst);

      // After 60s cooldown expires: retries and succeeds.
      allowStreams = true;
      clock.advanceNow(1);
      assert.equal(await client.changes(TEST_THREAD_ID, TEST_RUN_ID, ac.signal, () => {}), "settled");
      assert.equal(fetchCalls, callsAfterFirst + 2);
    });
  });

  it("does not cool down after gap (truncation) or caller abort, and aborts both streams cleanly", async () => {
    await withFakeTimers(async () => {
      const client = new McpClient({ url: TEST_MCP_URL, token: TEST_TOKEN });
      let round = 0;
      const openStreams: Array<MockSseStream> = [];

      globalThis.fetch = async (input, init) => {
        const req = captureRequest(input, init);
        const name = req.headers.get("mcp-name") as Milestone;
        const s = new MockSseStream(init?.signal);
        openStreams.push(s);
        if (round === 1) {
          if (name === "thread.run_settled") s.pushActive({ truncated: true });
          else s.pushActive();
        } else if (round === 2) {
          s.pushActive();
        } else if (round === 3) {
          s.pushActive();
          if (name === "thread.run_settled") {
            s.pushEvent("thread.run_settled", { threadId: TEST_THREAD_ID, runId: TEST_RUN_ID });
          }
        }
        return s.toResponse();
      };

      // Round 1: truncated -> "gap", no cooldown.
      round = 1;
      assert.equal(
        await client.changes(TEST_THREAD_ID, TEST_RUN_ID, new AbortController().signal, () => {}),
        "gap",
      );
      await flushMicrotasks();
      assert.equal(openStreams.length, 2);
      assert.equal(openStreams.every((s) => s.settled), true);

      // Round 2: immediate reconnect -> caller aborts -> "timeout", no cooldown.
      round = 2;
      const ac = new AbortController();
      let readyCount = 0;
      const aborting = client.changes(TEST_THREAD_ID, TEST_RUN_ID, ac.signal, () => {
        readyCount += 1;
      });
      await flushMicrotasks();
      assert.equal(readyCount, 1);
      ac.abort();
      assert.equal(await aborting, "timeout");
      await flushMicrotasks();
      assert.equal(openStreams.length, 4);
      assert.equal(openStreams.every((s) => s.settled), true);

      // Round 3: pre-aborted signal makes zero fetches and does not trigger cooldown.
      const preAc = new AbortController();
      preAc.abort();
      assert.equal(
        await client.changes(TEST_THREAD_ID, TEST_RUN_ID, preAc.signal, () => {}),
        "timeout",
      );
      assert.equal(openStreams.length, 4);

      // Round 4: immediate reconnect succeeds with no cooldown.
      round = 3;
      assert.equal(
        await client.changes(TEST_THREAD_ID, TEST_RUN_ID, new AbortController().signal, () => {}),
        "settled",
      );
      assert.equal(openStreams.length, 6);
    });
  });

  it("aborts the active sibling stream and triggers 60s cooldown when only one milestone stream is unsupported", async () => {
    await withFakeTimers(async (clock) => {
      const client = new McpClient({ url: TEST_MCP_URL, token: TEST_TOKEN });
      let fetchCalls = 0;
      let activeSibling!: MockSseStream;

      globalThis.fetch = async (input, init) => {
        fetchCalls += 1;
        const req = captureRequest(input, init);
        const s = new MockSseStream(init?.signal);
        if (req.headers.get("mcp-name") === "thread.run_settled") {
          activeSibling = s;
          s.pushActive();
          return s.toResponse();
        }
        return s.toResponse(404, "application/json");
      };

      const wake = await client.changes(TEST_THREAD_ID, TEST_RUN_ID, new AbortController().signal, () => {});
      assert.equal(wake, "unsupported");
      await flushMicrotasks();
      assert.equal(activeSibling.aborted, true);
      assert.equal(fetchCalls, 2);

      // Cooldown active immediately after single-stream unsupported.
      clock.advanceNow(30_000);
      assert.equal(await client.changes(TEST_THREAD_ID, TEST_RUN_ID, new AbortController().signal, () => {}), "unsupported");
      assert.equal(fetchCalls, 2);
    });
  });

  it("respects allowedTools gate on t3_thread_read and includes t3_thread_wait in CORE_T3_TOOLS", async () => {
    assert.equal(CORE_T3_TOOLS.includes("t3_thread_wait"), true);

    let fetchCalls = 0;
    globalThis.fetch = async () => {
      fetchCalls += 1;
      throw new Error("fetch should not be called");
    };

    const restricted = new McpClient({
      url: TEST_MCP_URL,
      token: TEST_TOKEN,
      allowedTools: ["t3_project_list"],
    });
    const wake = await restricted.changes(TEST_THREAD_ID, TEST_RUN_ID, new AbortController().signal, () => {});
    assert.equal(wake, "unsupported");
    assert.equal(fetchCalls, 0);
  });
});

describe("T3.watch", () => {
  it("subscribes before reading, wakes on settled, returns fresh authoritative snapshot, and runs no actions", async () => {
    await withFakeTimers(async () => {
      const transport = new MockWatchTransport();
      const wakeGate = deferred<Wake>();
      let readCount = 0;
      let streamSignal!: AbortSignal;

      transport.changes = async (_threadId, _runId, signal, active) => {
        transport.callOrder.push("changes");
        streamSignal = signal;
        active();
        return wakeGate.promise;
      };
      transport.on("t3_thread_read", () => {
        readCount += 1;
        return readCount === 1
          ? makeSnapshot({ status: "running", text: "Zwischenstand" })
          : makeSnapshot({ status: "completed", text: "Endgültige Antwort aus T3." });
      });

      const t3 = new T3(transport, testConfig());
      const ac = new AbortController();
      const watchPromise = t3.watch(TEST_THREAD_ID, TEST_RUN_ID, 4000, ac.signal);

      await flushMicrotasks();
      assert.equal(readCount, 1);
      assert.ok(
        transport.callOrder.indexOf("changes") < transport.callOrder.indexOf("t3_thread_read"),
        `Expected changes before t3_thread_read, got ${transport.callOrder.join(" -> ")}`,
      );

      wakeGate.resolve("settled");
      const detail = await watchPromise;

      assert.equal(readCount, 2);
      assert.equal(detail.status, "completed");
      assert.equal(detail.text, "Endgültige Antwort aus T3.");
      assert.equal(streamSignal.aborted, true);
      assert.equal(transport.calls.some((c) => c.name === "t3_thread_wait"), false);
      assertNoMutatingCalls(transport.calls);
    });
  });

  it("wakes on input, fetches authoritative pending question, and performs no respond or mutating actions", async () => {
    await withFakeTimers(async () => {
      const transport = new MockWatchTransport();
      const wakeGate = deferred<Wake>();
      let activityReads = 0;

      transport.changes = async (_threadId, _runId, _signal, active) => {
        active();
        return wakeGate.promise;
      };
      transport.on("t3_thread_read", (args) => {
        if (args.view === "activity") activityReads += 1;
        if (activityReads === 1) {
          return makeSnapshot({ status: "running", pendingRequestCount: 0, text: "Läuft noch" });
        }
        return makeSnapshot({ status: "running", pendingRequestCount: 1, includeAssistantMessage: false });
      });
      transport.on("t3_pending_request", (args) => {
        if (args.action === "list") return { requestIds: ["req-1"] };
        if (args.action === "read") {
          return {
            requestId: "req-1",
            questions: [
              { id: "q1", question: "Soll ich deployen?", options: [{ label: "Ja" }, { label: "Nein" }] },
            ],
          };
        }
        throw new Error(`Unexpected pending_request action: ${String(args.action)}`);
      });

      const t3 = new T3(transport, testConfig());
      const watchPromise = t3.watch(TEST_THREAD_ID, TEST_RUN_ID, 4000, new AbortController().signal);
      await flushMicrotasks();
      assert.equal(activityReads, 1);

      wakeGate.resolve("input");
      const detail = await watchPromise;

      assert.equal(activityReads, 2);
      assert.equal(detail.waiting, true);
      assert.match(detail.text, /Soll ich deployen\?/);
      assert.ok(detail.question);
      assert.equal(transport.calls.some((c) => c.name === "t3_thread_wait"), false);
      assertNoMutatingCalls(transport.calls);
    });
  });

  it("reads a fresh authoritative snapshot on gap (truncation/reconnect) without calling t3_thread_wait", async () => {
    await withFakeTimers(async () => {
      const transport = new MockWatchTransport();
      const wakeGate = deferred<Wake>();
      let reads = 0;

      transport.changes = async (_threadId, _runId, _signal, active) => {
        active();
        return wakeGate.promise;
      };
      transport.on("t3_thread_read", () => {
        reads += 1;
        return reads === 1
          ? makeSnapshot({ status: "running", text: "Läuft" })
          : makeSnapshot({ status: "completed", text: "Nach Gap gelesen." });
      });

      const t3 = new T3(transport, testConfig());
      const watchPromise = t3.watch(TEST_THREAD_ID, TEST_RUN_ID, 4000, new AbortController().signal);
      await flushMicrotasks();
      wakeGate.resolve("gap");

      const detail = await watchPromise;
      assert.equal(reads, 2);
      assert.equal(detail.status, "completed");
      assert.equal(detail.text, "Nach Gap gelesen.");
      assert.equal(transport.calls.some((c) => c.name === "t3_thread_wait"), false);
      assertNoMutatingCalls(transport.calls);

      // Immediate gap during connect (truncated active before ready) reads once and returns without fallback.
      const transport2 = new MockWatchTransport();
      let reads2 = 0;
      transport2.changes = async () => "gap";
      transport2.on("t3_thread_read", () => {
        reads2 += 1;
        return makeSnapshot({ status: "running", text: "Direkt nach Truncation gelesen." });
      });

      const t3b = new T3(transport2, testConfig());
      const detail2 = await t3b.watch(TEST_THREAD_ID, TEST_RUN_ID, 4000, new AbortController().signal);
      assert.equal(reads2, 1);
      assert.equal(detail2.text, "Direkt nach Truncation gelesen.");
      assert.equal(transport2.calls.some((c) => c.name === "t3_thread_wait"), false);
      assertNoMutatingCalls(transport2.calls);
    });
  });

  it("returns immediately on early settled or early waiting snapshots and aborts open streams", async () => {
    await withFakeTimers(async () => {
      // Case 1: Already completed on first authoritative read.
      const transport1 = new MockWatchTransport();
      let stream1Aborted = false;
      let reads1 = 0;
      transport1.changes = (_threadId, _runId, signal, active) => {
        active();
        return new Promise<Wake>((resolve) => {
          signal.addEventListener("abort", () => {
            stream1Aborted = true;
            resolve("timeout");
          }, { once: true });
        });
      };
      transport1.on("t3_thread_read", () => {
        reads1 += 1;
        return makeSnapshot({ status: "completed", text: "War schon fertig." });
      });

      const t3a = new T3(transport1, testConfig());
      const detail1 = await t3a.watch(TEST_THREAD_ID, TEST_RUN_ID, 5000, new AbortController().signal);
      assert.equal(detail1.status, "completed");
      assert.equal(detail1.text, "War schon fertig.");
      assert.equal(reads1, 1);
      assert.equal(stream1Aborted, true);
      assert.equal(transport1.calls.some((c) => c.name === "t3_thread_wait"), false);
      assertNoMutatingCalls(transport1.calls);

      // Case 2: Already waiting for user input on first read.
      const transport2 = new MockWatchTransport();
      let stream2Aborted = false;
      transport2.changes = (_threadId, _runId, signal, active) => {
        active();
        return new Promise<Wake>((resolve) => {
          signal.addEventListener("abort", () => {
            stream2Aborted = true;
            resolve("timeout");
          }, { once: true });
        });
      };
      transport2.on("t3_thread_read", () =>
        makeSnapshot({ status: "running", pendingRequestCount: 1, text: "Rückfrage offen" }),
      );
      transport2.on("t3_pending_request", (args) =>
        args.action === "list"
          ? { requestIds: ["req-early"] }
          : { requestId: "req-early", questions: [{ id: "q1", question: "Weiter?", options: [] }] },
      );

      const t3b = new T3(transport2, testConfig());
      const detail2 = await t3b.watch(TEST_THREAD_ID, TEST_RUN_ID, 5000, new AbortController().signal);
      assert.equal(detail2.waiting, true);
      assert.match(detail2.text, /Weiter\?/);
      assert.equal(stream2Aborted, true);
      assert.equal(transport2.calls.some((c) => c.name === "t3_thread_wait"), false);
      assertNoMutatingCalls(transport2.calls);

      // Case 3: Wake resolves before active() fires (e.g. settled arrived before sibling activated).
      const transport3 = new MockWatchTransport();
      let reads3 = 0;
      transport3.changes = async () => "settled";
      transport3.on("t3_thread_read", () => {
        reads3 += 1;
        return makeSnapshot({ status: "running", text: "Noch kurz live" });
      });

      const t3c = new T3(transport3, testConfig());
      const detail3 = await t3c.watch(TEST_THREAD_ID, TEST_RUN_ID, 5000, new AbortController().signal);
      assert.equal(reads3, 1);
      assert.equal(detail3.text, "Noch kurz live");
      assert.equal(transport3.calls.some((c) => c.name === "t3_thread_wait"), false);
      assertNoMutatingCalls(transport3.calls);
    });
  });

  it("returns a changed live step immediately and closes both event streams", async () => {
    await withFakeTimers(async () => {
      const t = new MockWatchTransport();
      let text = "Suche nach Terminen";
      let aborted = false;
      t.on("t3_thread_read", () => makeSnapshot({ status: "running", text }));
      t.changes = (_id, _run, signal, active) => {
        active();
        return new Promise<Wake>(resolve => signal.addEventListener("abort", () => {
          aborted = true;
          resolve("timeout");
        }, { once: true }));
      };
      const service = new T3(t, testConfig());
      const initial = await service.detail(TEST_THREAD_ID, TEST_RUN_ID);
      assert.match(initial.revision, /^[a-f0-9]{16}$/);
      text = "Vergleiche die Kalender";
      const changed = await service.watch(TEST_THREAD_ID, TEST_RUN_ID, 1400,
        new AbortController().signal, initial.revision);
      assert.notEqual(changed.revision, initial.revision);
      assert.equal(changed.text, text);
      assert.equal(aborted, true);
      assertNoMutatingCalls(t.calls);
    });
  });

  it("returns current snapshot without extra read when watch waitMs times out", async () => {
    await withFakeTimers(async (clock) => {
      const transport = new MockWatchTransport();
      let reads = 0;
      let streamAborted = false;

      transport.changes = (_threadId, _runId, signal, active) => {
        active();
        return new Promise<Wake>((resolve) => {
          signal.addEventListener("abort", () => {
            streamAborted = true;
            resolve("timeout");
          }, { once: true });
        });
      };
      transport.on("t3_thread_read", () => {
        reads += 1;
        return makeSnapshot({ status: "running", text: "Arbeitet weiter" });
      });

      const t3 = new T3(transport, testConfig());
      const watchPromise = t3.watch(TEST_THREAD_ID, TEST_RUN_ID, 1500, new AbortController().signal);
      await flushMicrotasks();
      assert.equal(reads, 1);

      await clock.tick(1500);
      const detail = await watchPromise;

      assert.equal(reads, 1);
      assert.equal(streamAborted, true);
      assert.equal(detail.status, "running");
      assert.equal(detail.text, "Arbeitet weiter");
      assert.equal(transport.calls.some((c) => c.name === "t3_thread_wait"), false);
      assertNoMutatingCalls(transport.calls);
    });
  });

  it("falls back to older t3_thread_wait (with capped timeoutMs and fresh read) when streams are unsupported or absent", async () => {
    await withFakeTimers(async () => {
      // Older T3 #1: changes() returns "unsupported", t3_thread_wait exists.
      const transport1 = new MockWatchTransport();
      let reads1 = 0;
      const waitCalls1: Array<Record<string, unknown>> = [];

      transport1.changes = async () => "unsupported";
      transport1.on("t3_thread_read", () => {
        reads1 += 1;
        return reads1 === 1
          ? makeSnapshot({ status: "running", text: "Noch offen" })
          : makeSnapshot({ status: "completed", text: "Autoritative Antwort nach wait." });
      });
      transport1.on("t3_thread_wait", (args) => {
        waitCalls1.push(args);
        // Deliberately return non-authoritative text to verify T3.watch ignores it.
        return { status: "completed", text: "SPOOFED WAIT PAYLOAD" };
      });

      const t3a = new T3(transport1, testConfig());
      const detail1 = await t3a.watch(TEST_THREAD_ID, TEST_RUN_ID, 5000, new AbortController().signal);
      assert.equal(reads1, 2);
      assert.deepEqual(waitCalls1, [{ threadId: TEST_THREAD_ID, runId: TEST_RUN_ID, timeoutMs: 1200 }]);
      assert.equal(detail1.status, "completed");
      assert.equal(detail1.text, "Autoritative Antwort nach wait.");
      assertNoMutatingCalls(transport1.calls);

      // Older T3 #2: transport.changes is undefined and runId is undefined; remaining < 1200 caps timeoutMs.
      const transport2 = new MockWatchTransport();
      let reads2 = 0;
      const waitCalls2: Array<Record<string, unknown>> = [];

      transport2.on("t3_thread_read", () => {
        reads2 += 1;
        return reads2 === 1
          ? makeSnapshot({ status: "running", text: "Startet" })
          : makeSnapshot({ status: "completed", text: "Ohne runId fertig." });
      });
      transport2.on("t3_thread_wait", (args) => {
        waitCalls2.push(args);
        return { ok: true };
      });

      const t3b = new T3(transport2, testConfig());
      const detail2 = await t3b.watch(TEST_THREAD_ID, undefined, 450, new AbortController().signal);
      assert.equal(reads2, 2);
      assert.equal(waitCalls2.length, 1);
      assert.equal(waitCalls2[0]!.threadId, TEST_THREAD_ID);
      assert.equal("runId" in waitCalls2[0]!, false);
      assert.equal(waitCalls2[0]!.timeoutMs, 450);
      assert.equal(detail2.text, "Ohne runId fertig.");
      assertNoMutatingCalls(transport2.calls);

      // Older T3 #3: stream drops to "unsupported" AFTER active -> falls back to t3_thread_wait -> fresh read.
      const transport3 = new MockWatchTransport();
      const wake3 = deferred<Wake>();
      let reads3 = 0;
      let waitCount3 = 0;
      transport3.changes = async (_t, _r, _s, active) => {
        active();
        return wake3.promise;
      };
      transport3.on("t3_thread_read", () => {
        reads3 += 1;
        return reads3 === 1
          ? makeSnapshot({ status: "running", text: "Aktiv" })
          : makeSnapshot({ status: "completed", text: "Über Fallback fertig." });
      });
      transport3.on("t3_thread_wait", () => {
        waitCount3 += 1;
        return {};
      });

      const t3c = new T3(transport3, testConfig());
      const p3 = t3c.watch(TEST_THREAD_ID, TEST_RUN_ID, 2000, new AbortController().signal);
      await flushMicrotasks();
      wake3.resolve("unsupported");
      const detail3 = await p3;
      assert.equal(waitCount3, 1);
      assert.equal(reads3, 2);
      assert.equal(detail3.text, "Über Fallback fertig.");
      assertNoMutatingCalls(transport3.calls);
    });
  });

  it("degrades gracefully when neither streams nor t3_thread_wait are supported, or when waitMs budget is too small", async () => {
    await withFakeTimers(async (clock) => {
      // Very old T3: changes() throws and t3_thread_wait is unavailable.
      const transport1 = new MockWatchTransport();
      let reads1 = 0;
      transport1.changes = async () => { throw new McpError("unavailable", "boom"); };
      transport1.on("t3_thread_read", () => {
        reads1 += 1;
        return makeSnapshot({ status: "running", text: "Noch in Arbeit" });
      });
      transport1.on("t3_thread_wait", () => {
        throw new McpError("forbidden", "MCP tool is not available on this server");
      });

      const t3a = new T3(transport1, testConfig());
      const detail1 = await t3a.watch(TEST_THREAD_ID, TEST_RUN_ID, 1500, new AbortController().signal);
      assert.equal(reads1, 1);
      assert.equal(detail1.status, "running");
      assert.equal(detail1.text, "Noch in Arbeit");
      assertNoMutatingCalls(transport1.calls);

      // Remaining budget < 30ms skips t3_thread_wait entirely.
      const transport2 = new MockWatchTransport();
      let waitCalled2 = false;
      transport2.changes = async () => "unsupported";
      transport2.on("t3_thread_read", () => makeSnapshot({ status: "running", text: "Kurz" }));
      transport2.on("t3_thread_wait", () => {
        waitCalled2 = true;
        return {};
      });

      const t3b = new T3(transport2, testConfig());
      const detail2 = await t3b.watch(TEST_THREAD_ID, TEST_RUN_ID, 20, new AbortController().signal);
      assert.equal(waitCalled2, false);
      assert.equal(detail2.text, "Kurz");
      assertNoMutatingCalls(transport2.calls);

      // Internal watch timeout aborting t3_thread_wait returns current snapshot cleanly (no throw).
      const transport3 = new MockWatchTransport();
      let reads3 = 0;
      let waitAborted = false;
      transport3.changes = async () => "unsupported";
      transport3.on("t3_thread_read", () => {
        reads3 += 1;
        return makeSnapshot({ status: "running", text: "Wartet" });
      });
      transport3.on("t3_thread_wait", (_args, signal) => new Promise((_resolve, reject) => {
        signal?.addEventListener("abort", () => {
          waitAborted = true;
          reject(new McpError("aborted", "aborted"));
        }, { once: true });
      }));

      const t3c = new T3(transport3, testConfig());
      const p3 = t3c.watch(TEST_THREAD_ID, TEST_RUN_ID, 300, new AbortController().signal);
      await flushMicrotasks();
      await clock.tick(300);
      const detail3 = await p3;
      assert.equal(waitAborted, true);
      assert.equal(reads3, 1);
      assert.equal(detail3.text, "Wartet");
      assertNoMutatingCalls(transport3.calls);
    });
  });

  it("caps slow stream negotiation with the 90ms grace period and falls back cleanly without leaking", async () => {
    await withFakeTimers(async (clock) => {
      const transport = new MockWatchTransport();
      let reads = 0;
      let slowStreamAborted = false;
      let waitCalled = false;

      transport.changes = (_threadId, _runId, signal) => new Promise<Wake>((resolve) => {
        signal.addEventListener("abort", () => {
          slowStreamAborted = true;
          resolve("timeout");
        }, { once: true });
      });
      transport.on("t3_thread_read", () => {
        reads += 1;
        return reads === 1
          ? makeSnapshot({ status: "running", text: "Läuft" })
          : makeSnapshot({ status: "completed", text: "Nach Grace fertig." });
      });
      transport.on("t3_thread_wait", () => {
        waitCalled = true;
        return {};
      });

      const t3 = new T3(transport, testConfig());
      const watchPromise = t3.watch(TEST_THREAD_ID, TEST_RUN_ID, 2000, new AbortController().signal);
      await flushMicrotasks();
      assert.equal(reads, 0, "Should wait up to grace period before first read");

      await clock.tick(90);
      const detail = await watchPromise;

      assert.equal(waitCalled, true);
      assert.equal(reads, 2);
      assert.equal(slowStreamAborted, true);
      assert.equal(detail.status, "completed");
      assert.equal(detail.text, "Nach Grace fertig.");
      assertNoMutatingCalls(transport.calls);

      // Slow stream + already settled snapshot returns right at 90ms grace without calling t3_thread_wait.
      const transport2 = new MockWatchTransport();
      let slowStream2Aborted = false;
      let waitCalled2 = false;
      transport2.changes = (_threadId, _runId, signal) => new Promise<Wake>((resolve) => {
        signal.addEventListener("abort", () => {
          slowStream2Aborted = true;
          resolve("timeout");
        }, { once: true });
      });
      transport2.on("t3_thread_read", () => makeSnapshot({ status: "failed", text: "Fehlgeschlagen." }));
      transport2.on("t3_thread_wait", () => {
        waitCalled2 = true;
        return {};
      });

      const t3b = new T3(transport2, testConfig());
      const p2 = t3b.watch(TEST_THREAD_ID, TEST_RUN_ID, 2000, new AbortController().signal);
      await flushMicrotasks();
      await clock.tick(90);
      const detail2 = await p2;

      assert.equal(waitCalled2, false);
      assert.equal(slowStream2Aborted, true);
      assert.equal(detail2.status, "failed");
      assert.match(detail2.text, /Fehlgeschlagen\./);
      assertNoMutatingCalls(transport2.calls);
    });
  });

  it("propagates caller abort immediately before work, during stream wait, and during t3_thread_wait without leaking timers", async () => {
    await withFakeTimers(async () => {
      // 1. Pre-aborted caller signal makes zero calls.
      const transport1 = new MockWatchTransport();
      let changesCalled1 = false;
      transport1.changes = async () => {
        changesCalled1 = true;
        return "unsupported";
      };
      const t3a = new T3(transport1, testConfig());
      const preAc = new AbortController();
      const preReason = new Error("caller-pre-abort");
      preAc.abort(preReason);
      await assert.rejects(
        () => t3a.watch(TEST_THREAD_ID, TEST_RUN_ID, 5000, preAc.signal),
        (err) => err === preReason,
      );
      assert.equal(changesCalled1, false);
      assert.equal(transport1.calls.length, 0);

      // 2. Caller aborts while awaiting stream wake after initial read.
      const transport2 = new MockWatchTransport();
      let reads2 = 0;
      let stream2Aborted = false;
      transport2.changes = (_t, _r, signal, active) => {
        active();
        return new Promise<Wake>((resolve) => {
          signal.addEventListener("abort", () => {
            stream2Aborted = true;
            resolve("timeout");
          }, { once: true });
        });
      };
      transport2.on("t3_thread_read", () => {
        reads2 += 1;
        return makeSnapshot({ status: "running", text: "Läuft" });
      });

      const t3b = new T3(transport2, testConfig());
      const ac2 = new AbortController();
      const reason2 = new Error("caller-stream-abort");
      const p2 = t3b.watch(TEST_THREAD_ID, TEST_RUN_ID, 5000, ac2.signal);
      await flushMicrotasks();
      assert.equal(reads2, 1);

      ac2.abort(reason2);
      await assert.rejects(() => p2, (err) => err === reason2);
      assert.equal(stream2Aborted, true);
      assert.equal(reads2, 1, "Caller abort must not trigger a second read");
      assert.equal(transport2.calls.some((c) => c.name === "t3_thread_wait"), false);

      // 3. Caller aborts while awaiting t3_thread_wait fallback.
      const transport3 = new MockWatchTransport();
      let reads3 = 0;
      let wait3Aborted = false;
      transport3.changes = async () => "unsupported";
      transport3.on("t3_thread_read", () => {
        reads3 += 1;
        return makeSnapshot({ status: "running", text: "Läuft" });
      });
      transport3.on("t3_thread_wait", (_args, signal) => new Promise((_resolve, reject) => {
        signal?.addEventListener("abort", () => {
          wait3Aborted = true;
          reject(new McpError("aborted", "aborted"));
        }, { once: true });
      }));

      const t3c = new T3(transport3, testConfig());
      const ac3 = new AbortController();
      const reason3 = new Error("caller-wait-abort");
      const p3 = t3c.watch(TEST_THREAD_ID, TEST_RUN_ID, 5000, ac3.signal);
      await flushMicrotasks();
      assert.equal(reads3, 1);

      ac3.abort(reason3);
      await assert.rejects(() => p3, (err) => err === reason3);
      assert.equal(wait3Aborted, true);
      assert.equal(reads3, 1, "Caller abort during fallback must not trigger a second read");

      // 4. Caller aborts while stream negotiation is pending (before active or grace).
      const transport4 = new MockWatchTransport();
      let stream4Aborted = false;
      transport4.changes = (_t, _r, signal) => new Promise<Wake>((resolve) => {
        signal.addEventListener("abort", () => {
          stream4Aborted = true;
          resolve("timeout");
        }, { once: true });
      });
      transport4.on("t3_thread_read", () => makeSnapshot({ status: "running", text: "Läuft" }));

      const t3d = new T3(transport4, testConfig());
      await t3d.catalog(); // pre-warm catalog
      const ac4 = new AbortController();
      const reason4 = new Error("caller-connect-abort");
      const p4 = t3d.watch(TEST_THREAD_ID, TEST_RUN_ID, 5000, ac4.signal);
      await flushMicrotasks();

      ac4.abort(reason4);
      await assert.rejects(() => p4, (err) => err === reason4);
      assert.equal(stream4Aborted, true);
      assert.equal(transport4.calls.some(c => c.name === "t3_thread_read"), false);
      assert.equal(transport4.calls.some((c) => c.name === "t3_thread_wait"), false);
    });
  });

  it("integrates events.ts + McpClient.changes + T3.watch in-memory with stateless streams, spoofed event text ignored, cooldown fallback, and no actions", async () => {
    await withFakeTimers(async (clock) => {
      const toolCalls: Array<{ name: string; args: Record<string, unknown> }> = [];
      const streamRequests: Array<CapturedRequest> = [];
      const sseStreams = new Map<Milestone, MockSseStream>();
      let streamMode: "live" | "unsupported" = "live";
      let threadReads = 0;
      let waitCalls = 0;

      const mcpJson = (id: unknown, result: unknown, extraHeaders: Record<string, string> = {}): Response =>
        new Response(JSON.stringify({ jsonrpc: "2.0", id, result }), {
          status: 200,
          headers: {
            "content-type": "application/json",
            "mcp-protocol-version": "2025-06-18",
            ...extraHeaders,
          },
        });

      globalThis.fetch = async (input, init) => {
        const req = captureRequest(input, init);
        const method = req.jsonBody.method;

        if (method === "events/stream") {
          streamRequests.push(req);
          assert.equal(req.headers.get("mcp-session-id"), null, "events/stream must stay stateless even after MCP session exists");
          const s = new MockSseStream(init?.signal);
          if (streamMode === "unsupported") {
            return s.toResponse(404, "application/json");
          }
          const name = req.headers.get("mcp-name") as Milestone;
          sseStreams.set(name, s);
          s.pushActive({}, "\r\n");
          return s.toResponse();
        }

        if (method === "initialize") {
          return mcpJson(
            req.jsonBody.id,
            { protocolVersion: "2025-06-18", capabilities: {}, serverInfo: { name: "mock-t3", version: "1.0.0" } },
            { "mcp-session-id": "sess-e2e-1" },
          );
        }

        if (method === "notifications/initialized") {
          return new Response(null, { status: 202, headers: { "mcp-protocol-version": "2025-06-18" } });
        }

        if (method === "tools/list") {
          return mcpJson(req.jsonBody.id, {
            tools: [...CORE_T3_TOOLS, "orchestrator_capabilities"].map((name) => ({ name })),
          });
        }

        if (method === "tools/call") {
          const params = req.jsonBody.params as { name: string; arguments: Record<string, unknown> };
          toolCalls.push({ name: params.name, args: params.arguments });
          if (params.name === "t3_project_list") {
            return mcpJson(req.jsonBody.id, {
              structuredContent: { projects: [{ id: TEST_PROJECT_ID, title: "Test Projekt" }], nextCursor: null },
            });
          }
          if (params.name === "orchestrator_capabilities") {
            return mcpJson(req.jsonBody.id, {
              structuredContent: {
                providers: [{ providerInstanceId: "openai", canRunChildTask: true, models: [{ id: "gpt-5.4" }] }],
              },
            });
          }
          if (params.name === "t3_thread_read") {
            threadReads += 1;
            const snap =
              threadReads === 1
                ? makeSnapshot({ status: "running", text: "In Arbeit" })
                : threadReads === 2
                  ? makeSnapshot({ status: "completed", text: "Echte Antwort nach SSE." })
                  : threadReads === 3
                    ? makeSnapshot({ status: "running", runId: "run-2", text: "Lauf 2 startet" })
                    : makeSnapshot({ status: "completed", runId: "run-2", text: "Echte Antwort nach Fallback." });
            return mcpJson(req.jsonBody.id, { structuredContent: snap });
          }
          if (params.name === "t3_thread_wait") {
            waitCalls += 1;
            return mcpJson(req.jsonBody.id, { structuredContent: { status: "completed", text: "UNTRUSTED WAIT TEXT" } });
          }
          throw new Error(`Unexpected tool call: ${params.name}`);
        }

        throw new Error(`Unexpected MCP method: ${String(method)}`);
      };

      const client = new McpClient({ url: TEST_MCP_URL, token: TEST_TOKEN });
      const t3 = new T3(client, testConfig());

      // Establish MCP tools session first so we prove events/stream never leaks Mcp-Session-Id.
      await t3.catalog();

      // Part 1: Live SSE stream wakes T3.watch with CRLF + heartbeat + spoofed event text.
      const watch1 = t3.watch(TEST_THREAD_ID, TEST_RUN_ID, 4000, new AbortController().signal);
      await flushMicrotasks(24);
      assert.equal(threadReads, 1);
      assert.equal(streamRequests.length, 2);

      const settledSse = sseStreams.get("thread.run_settled")!;
      settledSse.pushHeartbeat("\r\n");
      settledSse.pushEvent(
        "thread.run_settled",
        { threadId: TEST_THREAD_ID, runId: TEST_RUN_ID, text: "SPOOFED EVENT TEXT" },
        "\r\n",
      );

      const res1 = await watch1;
      assert.equal(res1.status, "completed");
      assert.equal(res1.text, "Echte Antwort nach SSE.");
      assert.equal(waitCalls, 0);

      // Part 2: Server downgrades / rejects events/stream -> falls back to t3_thread_wait and cools down streams.
      streamMode = "unsupported";
      const res2 = await t3.watch(TEST_THREAD_ID, "run-2", 4000, new AbortController().signal);
      assert.equal(res2.status, "completed");
      assert.equal(res2.text, "Echte Antwort nach Fallback.");
      assert.equal(waitCalls, 1);
      const streamCountAfterDowngrade = streamRequests.length;
      assert.equal(streamCountAfterDowngrade, 4);

      // Part 3: Next watch within 60s skips events/stream (cooldown) and reads authoritative completed state directly.
      clock.advanceNow(10_000);
      const res3 = await t3.watch(TEST_THREAD_ID, "run-2", 4000, new AbortController().signal);
      assert.equal(res3.status, "completed");
      assert.equal(streamRequests.length, streamCountAfterDowngrade);
      assertNoMutatingCalls(toolCalls);
    });
  });
});
