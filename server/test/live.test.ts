import assert from "node:assert/strict";
import * as fs from "node:fs/promises";
import * as http from "node:http";
import * as net from "node:net";
import type { AddressInfo } from "node:net";
import * as os from "node:os";
import * as path from "node:path";
import { afterEach, describe, it } from "node:test";

import { loadConfig } from "../src/config.js";
import { Devices } from "../src/devices.js";
import { PublicError } from "../src/errors.js";
import { createLiveRuntime, createCall, prepareConnection, liveInstructions, voices, type LiveConfig } from "../src/live.js";
import { gateway } from "../src/server.js";
import { accountVoices, liveModels, speechOptions, spokenLanguage } from "../src/speech.js";
import { T3, type T3Transport } from "../src/t3.js";

const VALID_OFFER_SDP = [
  "v=0",
  "o=- 4611731400430051336 2 IN IP4 127.0.0.1",
  "s=-",
  "t=0 0",
  "m=audio 9 UDP/TLS/RTP/SAVPF 111",
  "a=mid:0",
  "m=application 9 UDP/DTLS/SCTP webrtc-datachannel",
  "a=mid:1",
  "",
].join("\r\n");

const VALID_ANSWER_SDP = [
  "v=0",
  "o=- 9999999 2 IN IP4 127.0.0.1",
  "s=-",
  "t=0 0",
  "m=audio 9 UDP/TLS/RTP/SAVPF 111",
  "m=application 9 UDP/DTLS/SCTP webrtc-datachannel",
  "",
].join("\r\n");

const SECRET_API_KEY = "placeholder-test-live-value-0011223344";

const tempDirs: string[] = [];
const activeServers: Array<http.Server | net.Server> = [];

afterEach(async () => {
  while (activeServers.length > 0) {
    const server = activeServers.pop()!;
    await new Promise<void>((resolve) => {
      server.close(() => resolve());
      if ("closeAllConnections" in server && typeof server.closeAllConnections === "function") {
        server.closeAllConnections();
      }
    });
  }
  while (tempDirs.length > 0) {
    const dir = tempDirs.pop()!;
    await fs.rm(dir, { recursive: true, force: true });
  }
});

async function makeTempDir(prefix = "t3talk-live-test-"): Promise<string> {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), prefix));
  tempDirs.push(dir);
  return dir;
}

type FakeCodexBehavior =
  | "ok"
  | "account_api_key"
  | "account_null"
  | "rpc_error_401"
  | "realtime_error_auth"
  | "rpc_error_429"
  | "realtime_error_limit"
  | "rpc_error_generic"
  | "eof_early"
  | "invalid_json"
  | "bad_sdp"
  | "hang_after_init";

interface CodexLogEntry {
  type: "start" | "msg";
  argv?: string[];
  cwd?: string;
  envKeys?: string[];
  lang?: string;
  pid?: number;
  data?: Record<string, unknown>;
}

async function createFakeCodex(options: {
  behavior: FakeCodexBehavior;
  answerSdp?: string;
  notifyPort?: number;
}) {
  const dir = await makeTempDir("t3talk-codex-");
  const logFile = path.join(dir, "codex.ndjson");
  const scriptPath = path.join(dir, "fake-codex.mjs");
  const cfg = {
    logFile,
    behavior: options.behavior,
    answerSdp: options.answerSdp ?? VALID_ANSWER_SDP,
    notifyPort: options.notifyPort ?? 0,
  };

  const script = `#!/usr/bin/env node
import * as fs from "node:fs";
import * as net from "node:net";
import { createInterface } from "node:readline";

const cfg = ${JSON.stringify(cfg)};
const log = (entry) => fs.appendFileSync(cfg.logFile, JSON.stringify(entry) + "\\n");
const send = (payload) => process.stdout.write(JSON.stringify(payload) + "\\n");

log({
  type: "start",
  argv: process.argv.slice(2),
  cwd: process.cwd(),
  envKeys: Object.keys(process.env),
  lang: process.env.LANG,
  pid: process.pid,
});

process.on("SIGTERM", () => process.exit(0));
process.stdin.on("end", () => process.exit(0));

const rl = createInterface({ input: process.stdin });
rl.on("line", (line) => {
  const m = JSON.parse(line);
  log({ type: "msg", data: m });

  if (m.id === 1 && m.method === "initialize") {
    if (cfg.behavior === "invalid_json") {
      process.stdout.write("not-valid-json\\n");
      process.exit(0);
    }
    if (cfg.behavior === "eof_early") {
      process.exit(0);
    }
    if (cfg.behavior === "hang_after_init") {
      if (cfg.notifyPort) {
        const sock = net.connect(cfg.notifyPort, "127.0.0.1", () => sock.end());
        sock.on("error", () => {});
      }
      return;
    }
    send({ id: 1, result: { serverInfo: { name: "fake-codex" } } });
    return;
  }

  if (m.id === 2 && m.method === "account/read") {
    if (cfg.behavior === "rpc_error_401") {
      send({ id: 2, error: { code: -32000, message: "401 Not authenticated" } });
      return;
    }
    if (cfg.behavior === "account_api_key") {
      send({ id: 2, result: { account: { type: "apiKey" } } });
      return;
    }
    if (cfg.behavior === "account_null") {
      send({ id: 2, result: { account: null } });
      return;
    }
    send({ id: 2, result: { account: { type: "chatgpt" } } });
    return;
  }

  if (m.id === 3 && m.method === "account/voiceSettings/read") {
    send({ id: 3, result: { selected: "sonna", accountSecret: "private-profile", voices: [
      { voice: "sonna", name: "Sonna", accent: "German", previewUrl: "https://persistent.oaistatic.com/voice/previews/sonna.de.demo.m4a" },
      { voice: "miko", name: "Miko", accent: "German", previewUrl: "https://untrusted.invalid/voice" },
    ] } });
    return;
  }
  if (m.id === 4 && m.method === "account/voiceSettings/write") {
    send({ id: 4, result: {} });
    return;
  }
  if (m.id === 5 && m.method === "config/read") {
    send({ id: 5, result: { config: { mcp_servers: { "example": { enabled: true, url: "not-forwarded" } } } } });
    return;
  }
  if (m.id === 3 && m.method === "thread/start") {
    if (cfg.behavior === "rpc_error_generic") {
      send({ id: 3, error: { code: -32000, message: "Internal codex error Bearer sk-codex-secret-999" } });
      return;
    }
    send({ id: 3, result: { thread: { id: "codex-thread-42" } } });
    return;
  }

  if (m.id === 4 && m.method === "turn/start") {
    const turnId = "image-turn", threadId = m.params.threadId;
    send({id: 4, result: {turn: {id: turnId}}});
    const item = {type: "agentMessage", text: JSON.stringify({description: "A card showing 7248."})};
    send({method:"item/completed", params: {threadId, turnId, item}});
    send({method:"item/completed", params: {threadId: "other", turnId, item: {...item, text:"ignored"}}});
    send({method:"turn/completed", params: {threadId, turn: {id:turnId, status:"completed"}}});
    return;
  }
  if (m.id === 4 && m.method === "thread/realtime/start") {
    if (cfg.behavior === "rpc_error_429") {
      send({ id: 4, error: { code: -32000, message: "HTTP 429 usage limit reached" } });
      return;
    }
    if (cfg.behavior === "realtime_error_auth") {
      send({ method: "thread/realtime/error", params: { message: "Please sign in with ChatGPT" } });
      return;
    }
    if (cfg.behavior === "realtime_error_limit") {
      send({ method: "thread/realtime/error", params: { message: "Rate limit exceeded" } });
      return;
    }
    if (cfg.behavior === "bad_sdp") {
      send({ method: "thread/realtime/sdp", params: { sdp: "not-a-valid-sdp" } });
      return;
    }
    // Emit an unrelated notification before the SDP to verify filtering.
    send({ method: "thread/realtime/started", params: { threadId: m.params?.threadId } });
    send({ method: "thread/realtime/sdp", params: { sdp: cfg.answerSdp } });
  }
});
`;

  await fs.writeFile(scriptPath, script, { mode: 0o700 });
  return {
    codexPath: scriptPath,
    async readLog(): Promise<CodexLogEntry[]> {
      try {
        const raw = await fs.readFile(logFile, "utf8");
        return raw
          .trim()
          .split("\n")
          .filter(Boolean)
          .map((line) => JSON.parse(line) as CodexLogEntry);
      } catch {
        return [];
      }
    },
  };
}

function minimalTransport(): T3Transport {
  return {
    async call<T>(name: string): Promise<T> {
      if (name === "t3_project_list") {
        return { projects: [{ id: "p1", title: "Personal Assistant" }], nextCursor: null } as T;
      }
      if (name === "orchestrator_capabilities") {
        return { providers: [] } as T;
      }
      throw new Error(`Unexpected call: ${name}`);
    },
  };
}

function httpPostJson(
  baseUrl: string,
  reqPath: string,
  payload: unknown,
  headers: Record<string, string> = {},
): Promise<{ status: number; text: string; json<T = Record<string, unknown>>(): T }> {
  return new Promise((resolve, reject) => {
    const url = new URL(reqPath, baseUrl);
    const body = Buffer.from(JSON.stringify(payload), "utf8");
    const req = http.request(
      {
        hostname: url.hostname,
        port: Number(url.port),
        path: url.pathname + url.search,
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "Content-Length": String(body.length),
          ...headers,
        },
        agent: false,
      },
      (res) => {
        const chunks: Buffer[] = [];
        res.on("data", (c: Buffer) => chunks.push(c));
        res.on("end", () => {
          const text = Buffer.concat(chunks).toString("utf8");
          resolve({
            status: res.statusCode ?? 0,
            text,
            json<T = Record<string, unknown>>() {
              return JSON.parse(text) as T;
            },
          });
        });
      },
    );
    req.on("error", reject);
    req.write(body);
    req.end();
  });
}

describe("createCall SDP and voice validation", () => {
  it("rejects malformed, oversized or incomplete SDP offers before touching upstream", async () => {
    let touched = false;
    const neverFetch: typeof fetch = async () => {
      touched = true;
      throw new Error("should not be called");
    };
    const neverCodex = async () => {
      touched = true;
      return VALID_ANSWER_SDP;
    };

    const badSdps = [
      "o=- 1 2\r\nm=audio 9\r\nm=application 9\r\n",
      VALID_OFFER_SDP + "a=pad:" + "x".repeat(65537),
      "v=0\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n",
      "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n",
      VALID_OFFER_SDP + "m=video 9 UDP/TLS/RTP/SAVPF 96\r\n",
    ];

    const apiCfg: LiveConfig = { mode: "api", codex: "codex", apiKey: SECRET_API_KEY };
    const chatgptCfg: LiveConfig = { mode: "chatgpt", codex: "codex" };

    for (const sdp of badSdps) {
      await assert.rejects(
        () => createCall(apiCfg, sdp, "cedar", new AbortController().signal, neverFetch, neverCodex),
        (err: unknown) => err instanceof PublicError && err.status === 400 && err.code === "bad_input",
      );
      await assert.rejects(
        () => createCall(chatgptCfg, sdp, "default", new AbortController().signal, neverFetch, neverCodex),
        (err: unknown) => err instanceof PublicError && err.status === 400 && err.code === "bad_input",
      );
    }
    assert.equal(touched, false);
  });

  it("negotiates a single optional send-only AVC transceiver only for 1.2", async () => {
    const video = "m=video 9 UDP/TLS/RTP/SAVPF 102\r\na=mid:2\r\na=sendonly\r\na=rtpmap:102 H264/90000\r\n";
    const controller = new AbortController();
    const settings: LiveConfig = { mode: "api", apiKey: SECRET_API_KEY, codex: "" };
    const offer = VALID_OFFER_SDP + video;
    let called = 0;
    const upstream: typeof fetch = async (_, init) => {
      called++;
      const { session, transport } = JSON.parse(String(init?.body));
      assert.equal(session.model, "gpt-live-1.2");
      assert.match(session.instructions, /Kameraregeln/);
      assert.equal(transport.sdp, offer);
      assert.deepEqual(session.delegation, { type: "client" });
      return new Response(JSON.stringify({ transport: { sdp: VALID_ANSWER_SDP } }));
    };
    await createCall(settings, offer, "marin", controller.signal, upstream);
    for (const bad of [video + video, video.replace("sendonly", "recvonly"), video.replace("H264", "VP8"),
      video.replace("map:102", "map:97"), video + "a=inactive\r\n", video.replace("9 UDP", "0 UDP"),
      "m=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n", "m=data 4 a\r\n"]) {
      await assert.rejects(createCall(settings, VALID_OFFER_SDP + bad, "marin", controller.signal, upstream), PublicError);
    }
    await assert.rejects(createCall({ ...settings, speech: speechOptions({model:"gpt-live-1.1"}, "api") },
      offer, "marin", controller.signal, upstream), PublicError);
    assert.equal(called, 1);
    const fake = await createFakeCodex({behavior:"ok"});
    await createCall({ mode:"chatgpt", codex: fake.codexPath }, offer, "default", controller.signal);
    const log = await fake.readLog();
    const params = log.find(m => m.data?.method === "thread/realtime/start")?.data?.params as Record<string, unknown>;
    assert.match(String(params.prompt), /Kameraregeln/);
    assert.equal(params.model, "gpt-live-1.2");
    assert.deepEqual(params.transport, { type:"webrtc", sdp: offer });
  });

  it("enforces voice allowlist per auth mode before touching upstream", async () => {
    let touched = false;
    const neverFetch: typeof fetch = async () => {
      touched = true;
      throw new Error("should not be called");
    };
    const neverCodex = async () => {
      touched = true;
      return VALID_ANSWER_SDP;
    };

    await assert.rejects(
      () =>
        createCall(
          { mode: "chatgpt", codex: "codex" },
          VALID_OFFER_SDP,
          "cedar",
          new AbortController().signal,
          neverFetch,
          neverCodex,
        ),
      (err: unknown) => err instanceof PublicError && err.status === 400 && err.code === "bad_input",
    );

    for (const invalidApiVoice of ["default", "unknown-voice", ""]) {
      await assert.rejects(
        () =>
          createCall(
            { mode: "api", codex: "codex", apiKey: SECRET_API_KEY },
            VALID_OFFER_SDP,
            invalidApiVoice,
            new AbortController().signal,
            neverFetch,
            neverCodex,
          ),
        (err: unknown) => err instanceof PublicError && err.status === 400 && err.code === "bad_input",
      );
    }
    assert.equal(touched, false);

    // Every voice declared in voices.api is accepted in API mode.
    const okFetch: typeof fetch = async () =>
      new Response(JSON.stringify({ transport: { sdp: VALID_ANSWER_SDP } }), { status: 200 });
    for (const voice of voices.api) {
      const res = await createCall(
        { mode: "api", codex: "codex", apiKey: SECRET_API_KEY },
        VALID_OFFER_SDP,
        voice,
        new AbortController().signal,
        okFetch,
      );
      assert.equal(res.mode, "api");
      assert.equal(res.sdp, VALID_ANSWER_SDP);
    }
  });
});

describe("mocked GPT-Live API (mode: api)", () => {
  it("fails with 503 api_key when apiKey is missing without invoking fetch", async () => {
    let called = false;
    const fakeFetch: typeof fetch = async () => {
      called = true;
      return new Response("{}");
    };
    await assert.rejects(
      () =>
        createCall(
          { mode: "api", codex: "codex", apiKey: undefined },
          VALID_OFFER_SDP,
          "cedar",
          new AbortController().signal,
          fakeFetch,
        ),
      (err: unknown) => err instanceof PublicError && err.status === 503 && err.code === "api_key",
    );
    assert.equal(called, false);
  });

  it("posts the exact GPT-Live session payload and returns the validated answer SDP", async () => {
    let seenUrl = "";
    let seenInit: RequestInit | undefined;
    const fakeFetch: typeof fetch = async (input, init) => {
      seenUrl = String(input);
      seenInit = init;
      return new Response(JSON.stringify({ transport: { sdp: VALID_ANSWER_SDP } }), {
        status: 200,
        headers: { "Content-Type": "application/json" },
      });
    };

    const result = await createCall(
      { mode: "api", codex: "codex", apiKey: SECRET_API_KEY },
      VALID_OFFER_SDP,
      "marin",
      new AbortController().signal,
      fakeFetch,
    );

    assert.deepEqual(result, { sdp: VALID_ANSWER_SDP, mode: "api" });
    assert.equal(seenUrl, "https://api.openai.com/v1/live/sessions");
    assert.equal(seenInit?.method, "POST");
    assert.equal(seenInit?.redirect, "error");
    assert.ok(seenInit?.signal instanceof AbortSignal);
    const headers = seenInit?.headers as Record<string, string>;
    assert.equal(headers["Content-Type"], "application/json");
    assert.equal(headers.Authorization, `Bearer ${SECRET_API_KEY}`);

    const body = JSON.parse(String(seenInit?.body)) as {
      session: {
        model: string;
        instructions: string;
        audio: { output: { voice: string } };
        delegation: { type: string };
      };
      transport: { type: string; sdp: string };
    };
    assert.deepEqual(body, {
      session: {
        model: "gpt-live-1.2",
        speech_eagerness: "medium",
        store: false,
        instructions: liveInstructions,
        audio: { output: { voice: "marin" } },
        delegation: { type: "client" },
      },
      transport: { type: "webrtc", sdp: VALID_OFFER_SDP },
    });
  });

  it("offers the current API voices independently of the account catalogue", () => {
    assert.equal(new Set(voices.api).size, 48);
    for (const id of ["tanyang", "bailin", "senda", "lino", "yaz", "orkun", "sandeul", "aabha", "yomna", "nader"])
      assert.ok(voices.api.includes(id));
    assert.deepEqual(voices.chatgpt, ["default"]);
    assert.equal(accountVoices({selected: "noor", voices: [{voice: "noor", accent: "Arabic (Egypt)"}]}).voices[0].accent,
      "Arabisch · Ägypten");
    for (const code of ["zh", "ar-EG", "en-IN", "en-AU", "es-ES", "en-GB", "en-IE"])
      assert.equal(spokenLanguage(code), code.split("-")[0]);
  });

  it("sets native timing for 1.2, preserves legacy requests and keeps delegation client-owned", async () => {
    for (const model of liveModels.api) for (const eagerness of ["low", "medium", "high"]) {
      const speech = speechOptions({model, eagerness, reactions: "quiet"}, "api");
      await createCall({mode: "api", apiKey: SECRET_API_KEY, codex: "", speech}, VALID_OFFER_SDP, "nuri",
        new AbortController().signal, async (_url, init) => {
          const {session} = JSON.parse(String(init?.body));
          assert.equal(session.model, model);
          assert.equal(session.speech_eagerness, model === "gpt-live-1.2" ? eagerness : undefined);
          assert.deepEqual(session.delegation, {type:"client", acknowledgement_delay_ms:800});
          assert.equal(session.store, model === "gpt-live-1.2" ? false : undefined);
          return new Response(JSON.stringify({transport: {sdp: VALID_ANSWER_SDP}}));
        });
    }
    for (const eagerness of ["ultra", "constructor", 1, null])
      assert.throws(() => speechOptions({eagerness}, "api"), PublicError);
  });

  it("maps network, HTTP error, abort, and invalid answer payloads cleanly without echoing secrets", async () => {
    const cfg: LiveConfig = { mode: "api", codex: "codex", apiKey: SECRET_API_KEY };

    // Network error
    await assert.rejects(
      () =>
        createCall(cfg, VALID_OFFER_SDP, "cedar", new AbortController().signal, async () => {
          throw new Error(`ECONNREFUSED Bearer ${SECRET_API_KEY}`);
        }),
      (err: unknown) =>
        err instanceof PublicError &&
        err.status === 502 &&
        err.code === "live_network" &&
        !err.message.includes(SECRET_API_KEY),
    );

    // HTTP 401 -> 503 api_key and cancels response body
    let bodyCancelled = false;
    await assert.rejects(
      () =>
        createCall(cfg, VALID_OFFER_SDP, "cedar", new AbortController().signal, async () => {
          const stream = new ReadableStream({
            start(controller) {
              controller.enqueue(new TextEncoder().encode(`bad key ${SECRET_API_KEY}`));
            },
            cancel() {
              bodyCancelled = true;
            },
          });
          return new Response(stream, { status: 401 });
        }),
      (err: unknown) =>
        err instanceof PublicError &&
        err.status === 503 &&
        err.code === "api_key" &&
        !err.message.includes(SECRET_API_KEY),
    );
    assert.equal(bodyCancelled, true);

    // HTTP 429 -> 429 live_limit
    await assert.rejects(
      () =>
        createCall(cfg, VALID_OFFER_SDP, "cedar", new AbortController().signal, async () => {
          return new Response(`rate limit ${SECRET_API_KEY}`, { status: 429 });
        }),
      (err: unknown) =>
        err instanceof PublicError &&
        err.status === 429 &&
        err.code === "live_limit" &&
        !err.message.includes(SECRET_API_KEY),
    );

    // HTTP 503 -> 502 live_refused (mentions status, never upstream body/secret)
    await assert.rejects(
      () =>
        createCall(cfg, VALID_OFFER_SDP, "cedar", new AbortController().signal, async () => {
          return new Response(`upstream secret ${SECRET_API_KEY}`, { status: 503 });
        }),
      (err: unknown) =>
        err instanceof PublicError &&
        err.status === 502 &&
        err.code === "live_refused" &&
        err.message.includes("503") &&
        !err.message.includes(SECRET_API_KEY),
    );

    // Invalid answer SDP payloads -> 502 live_protocol
    const badAnswers = [
      {},
      { transport: {} },
      { transport: { sdp: "not-v0" } },
      { transport: { sdp: "v=0\r\n" + "a".repeat(262144) } },
    ];
    for (const payload of badAnswers) {
      await assert.rejects(
        () =>
          createCall(cfg, VALID_OFFER_SDP, "cedar", new AbortController().signal, async () => {
            return new Response(JSON.stringify(payload), { status: 200 });
          }),
        (err: unknown) => err instanceof PublicError && err.status === 502 && err.code === "live_protocol",
      );
    }

    // Caller abort propagates into fetch signal
    const ac = new AbortController();
    let passedSignal: AbortSignal | undefined;
    const pending = createCall(cfg, VALID_OFFER_SDP, "cedar", ac.signal, async (_url, init) => {
      passedSignal = init?.signal ?? undefined;
      return await new Promise<Response>((_resolve, reject) => {
        passedSignal?.addEventListener("abort", () => reject(new Error("aborted")), { once: true });
      });
    });
    assert.ok(passedSignal);
    assert.equal(passedSignal.aborted, false);
    ac.abort();
    assert.equal(passedSignal.aborted, true);
    await assert.rejects(
      () => pending,
      (err: unknown) => err instanceof PublicError && err.status === 502 && err.code === "live_network",
    );
  });

  it("integrates with gateway POST /v1/session using mocked GPT-Live API", async () => {
    const stateDir = await makeTempDir("t3talk-gw-api-");
    const config = loadConfig({
      TALK_STATE: stateDir,
      TALK_URL: "https://talk.example.test",
      TALK_VOICE: "api",
      OPENAI_API_KEY: SECRET_API_KEY,
    });

    let upstreamStatus = 200;
    const fakeFetch: typeof fetch = async () => {
      if (upstreamStatus !== 200) return new Response(`err ${SECRET_API_KEY}`, { status: upstreamStatus });
      return new Response(JSON.stringify({ transport: { sdp: VALID_ANSWER_SDP } }), { status: 200 });
    };

    const server = gateway(config, new T3(minimalTransport(), config), (cfg, sdp, voice, signal) =>
      createCall(cfg, sdp, voice, signal, fakeFetch),
    );
    activeServers.push(server);
    await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", () => resolve()));
    const baseUrl = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;

    const code = new Devices(stateDir).issue("admin");
    const pair = await httpPostJson(baseUrl, "/v1/pair", { code, name: "Phone" });
    assert.equal(pair.status, 201);
    const token = pair.json<{ token: string }>().token;
    const auth = { Authorization: `Bearer ${token}` };

    const ok = await httpPostJson(baseUrl, "/v1/session", { sdp: VALID_OFFER_SDP, voice: voices.api[0] }, auth);
    assert.equal(ok.status, 201);
    assert.deepEqual(ok.json(), { sdp: VALID_ANSWER_SDP, mode: "api" });
    assert.ok(!ok.text.includes(SECRET_API_KEY));

    const badVideo = await httpPostJson(
      baseUrl,
      "/v1/session",
      { sdp: VALID_OFFER_SDP + "m=video 9 UDP/TLS/RTP/SAVPF 96\r\n", voice: "cedar" },
      auth,
    );
    assert.equal(badVideo.status, 400);
    assert.equal(badVideo.json().error, "bad_input");

    upstreamStatus = 401;
    const unauth = await httpPostJson(baseUrl, "/v1/session", { sdp: VALID_OFFER_SDP, voice: "cedar" }, auth);
    assert.equal(unauth.status, 503);
    assert.equal(unauth.json().error, "api_key");
    assert.ok(!unauth.text.includes(SECRET_API_KEY));

    upstreamStatus = 429;
    const limited = await httpPostJson(baseUrl, "/v1/session", { sdp: VALID_OFFER_SDP, voice: "cedar" }, auth);
    assert.equal(limited.status, 429);
    assert.equal(limited.json().error, "live_limit");
    assert.ok(!limited.text.includes(SECRET_API_KEY));
  });
});

describe("fake Codex RPC (mode: chatgpt)", () => {
  it("runs the full Codex app-server handshake, isolates child env, and returns the SDP answer", async () => {
    const fake = await createFakeCodex({ behavior: "ok" });
    const prevApiKey = process.env.OPENAI_API_KEY;
    const prevMcpToken = process.env.T3_MCP_TOKEN;
    const prevCanary = process.env.T3TALK_TEST_SECRET_CANARY;
    process.env.OPENAI_API_KEY = SECRET_API_KEY;
    process.env.T3_MCP_TOKEN = "mcp-secret-must-not-leak";
    process.env.T3TALK_TEST_SECRET_CANARY = "canary-secret";

    try {
      const result = await createCall(
        { mode: "chatgpt", codex: fake.codexPath },
        VALID_OFFER_SDP,
        "default",
        new AbortController().signal,
      );
      assert.deepEqual(result, { sdp: VALID_ANSWER_SDP, mode: "chatgpt" });
    } finally {
      if (prevApiKey === undefined) delete process.env.OPENAI_API_KEY;
      else process.env.OPENAI_API_KEY = prevApiKey;
      if (prevMcpToken === undefined) delete process.env.T3_MCP_TOKEN;
      else process.env.T3_MCP_TOKEN = prevMcpToken;
      if (prevCanary === undefined) delete process.env.T3TALK_TEST_SECRET_CANARY;
      else process.env.T3TALK_TEST_SECRET_CANARY = prevCanary;
    }

    const entries = await fake.readLog();
    const start = entries.find((e) => e.type === "start");
    assert.ok(start);
    assert.deepEqual(start.argv, ["app-server", "--stdio", "--disable", "apps", "--disable", "plugins",
      "--disable", "remote_plugin", "--disable", "shell_snapshot", "--disable", "hooks",
      "--disable", "code_mode_host", "--enable", "skip_host_skill_discovery"]);
    assert.equal(start.cwd, os.tmpdir());
    assert.equal(start.lang, "C.UTF-8");
    assert.ok(!start.envKeys?.includes("OPENAI_API_KEY"));
    assert.ok(!start.envKeys?.includes("T3_MCP_TOKEN"));
    assert.ok(!start.envKeys?.includes("T3TALK_TEST_SECRET_CANARY"));

    const msgs = entries.filter((e) => e.type === "msg").map((e) => e.data!);
    assert.equal(msgs.length, 6);
    assert.deepEqual(msgs.splice(3, 1)[0], { id: 5, method: "config/read", params: { includeLayers: false, cwd: os.tmpdir() } });
    assert.equal(msgs[0].id, 1);
    assert.equal(msgs[0].method, "initialize");
    assert.deepEqual(msgs[0].params, {
      clientInfo: { name: "purpleprompt", version: "0.9.3" },
      capabilities: { experimentalApi: true },
    });
    assert.deepEqual(msgs[1], { method: "initialized" });
    assert.deepEqual(msgs[2], { id: 2, method: "account/read", params: { refreshToken: false } });
    assert.equal(msgs[3].id, 3);
    assert.equal(msgs[3].method, "thread/start");
    assert.deepEqual(msgs[3].params, {
      cwd: os.tmpdir(),
      ephemeral: true,
      sandbox: "read-only",
      approvalPolicy: "never",
      environments: [],
      config: { mcp_servers: { example: { enabled: false } }, web_search: "disabled" },
      developerInstructions: "Transport setup only. T3 Code handles all work in separate threads.",
    });
    assert.equal(msgs[4].id, 4);
    assert.equal(msgs[4].method, "thread/realtime/start");
    assert.deepEqual(msgs[4].params, {
      threadId: "codex-thread-42",
      clientManagedHandoffs: true,
      version: "v3",
      transport: { type: "webrtc", sdp: VALID_OFFER_SDP },
      prompt: liveInstructions,
      initialItems: [{ role: "developer", text: liveInstructions.split("\nDelegation policy:")[0] }],
      delegationAckFiller: true,
      includeStartupContext: false,
      model: "gpt-live-1.2",
      outputModality: "audio",
    });
  });

  it("maps Codex auth, rate-limit, protocol, process, and spawn errors cleanly without echoing secrets", async () => {
    const cases: Array<{ behavior: FakeCodexBehavior; status: number; code: string }> = [
      { behavior: "account_api_key", status: 503, code: "chatgpt_login" },
      { behavior: "account_null", status: 503, code: "chatgpt_login" },
      { behavior: "rpc_error_401", status: 503, code: "chatgpt_login" },
      { behavior: "realtime_error_auth", status: 503, code: "chatgpt_login" },
      { behavior: "rpc_error_429", status: 429, code: "live_limit" },
      { behavior: "realtime_error_limit", status: 429, code: "live_limit" },
      { behavior: "rpc_error_generic", status: 502, code: "live_codex" },
      { behavior: "eof_early", status: 502, code: "live_codex" },
      { behavior: "invalid_json", status: 502, code: "live_codex" },
      { behavior: "bad_sdp", status: 502, code: "live_protocol" },
    ];

    for (const c of cases) {
      const fake = await createFakeCodex({ behavior: c.behavior });
      await assert.rejects(
        () =>
          createCall(
            { mode: "chatgpt", codex: fake.codexPath },
            VALID_OFFER_SDP,
            "default",
            new AbortController().signal,
          ),
        (err: unknown) =>
          err instanceof PublicError &&
          err.status === c.status &&
          err.code === c.code &&
          !err.message.includes("sk-codex-secret-999"),
        `behavior=${c.behavior}`,
      );
    }

    // Missing binary (ENOENT) fails cleanly with 502 live_codex and no unhandled error event.
    const missingBin = path.join(await makeTempDir("t3talk-missing-bin-"), "no-such-codex");
    await assert.rejects(
      () =>
        createCall(
          { mode: "chatgpt", codex: missingBin },
          VALID_OFFER_SDP,
          "default",
          new AbortController().signal,
        ),
      (err: unknown) => err instanceof PublicError && err.status === 502 && err.code === "live_codex",
    );
  });

  it("terminates a hanging Codex process promptly when AbortSignal aborts", async () => {
    let markReady!: () => void;
    const ready = new Promise<void>((resolve) => {
      markReady = resolve;
    });
    const notifyServer = net.createServer((sock) => {
      sock.destroy();
      markReady();
    });
    activeServers.push(notifyServer);
    await new Promise<void>((resolve) => notifyServer.listen(0, "127.0.0.1", () => resolve()));
    const notifyPort = (notifyServer.address() as AddressInfo).port;

    const fake = await createFakeCodex({ behavior: "hang_after_init", notifyPort });
    const ac = new AbortController();

    const callPromise = createCall(
      { mode: "chatgpt", codex: fake.codexPath },
      VALID_OFFER_SDP,
      "default",
      ac.signal,
    );

    await ready;
    ac.abort();

    await assert.rejects(
      () => callPromise,
      (err: unknown) => err instanceof PublicError && err.status === 502 && err.code === "live_codex",
    );
  });

  it("integrates with gateway POST /v1/session using the real fake Codex RPC binary", async () => {
    const okCodex = await createFakeCodex({ behavior: "ok" });
    const stateDir = await makeTempDir("t3talk-gw-codex-");
    const config = loadConfig({
      TALK_STATE: stateDir,
      TALK_URL: "https://talk.example.test",
      TALK_VOICE: "chatgpt",
      CODEX_BIN: okCodex.codexPath,
    });

    const server = gateway(config, new T3(minimalTransport(), config));
    activeServers.push(server);
    await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", () => resolve()));
    const baseUrl = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;

    const code = new Devices(stateDir).issue("admin");
    const pair = await httpPostJson(baseUrl, "/v1/pair", { code, name: "Phone" });
    assert.equal(pair.status, 201);
    const auth = { Authorization: `Bearer ${pair.json<{ token: string }>().token}` };

    const ok = await httpPostJson(baseUrl, "/v1/session", { sdp: VALID_OFFER_SDP, voice: "default" }, auth);
    assert.equal(ok.status, 201);
    assert.deepEqual(ok.json(), { sdp: VALID_ANSWER_SDP, mode: "chatgpt" });

    // API voice is rejected in chatgpt mode without invoking Codex a second time.
    const wrongVoice = await httpPostJson(baseUrl, "/v1/session", { sdp: VALID_OFFER_SDP, voice: "cedar" }, auth);
    assert.equal(wrongVoice.status, 400);
    assert.equal(wrongVoice.json().error, "bad_input");
    const starts = (await okCodex.readLog()).filter((e) => e.type === "start");
    assert.equal(starts.length, 1);

    // Unauthenticated Codex maps to 503 chatgpt_login through gateway.
    const authFailCodex = await createFakeCodex({ behavior: "account_null" });
    const stateDir2 = await makeTempDir("t3talk-gw-codex-unauth-");
    const config2 = loadConfig({
      TALK_STATE: stateDir2,
      TALK_URL: "https://talk.example.test",
      TALK_VOICE: "chatgpt",
      CODEX_BIN: authFailCodex.codexPath,
    });
    const server2 = gateway(config2, new T3(minimalTransport(), config2));
    activeServers.push(server2);
    await new Promise<void>((resolve) => server2.listen(0, "127.0.0.1", () => resolve()));
    const baseUrl2 = `http://127.0.0.1:${(server2.address() as AddressInfo).port}`;
    const code2 = new Devices(stateDir2).issue("admin");
    const pair2 = await httpPostJson(baseUrl2, "/v1/pair", { code: code2, name: "Phone" });
    const auth2 = { Authorization: `Bearer ${pair2.json<{ token: string }>().token}` };

    const loginErr = await httpPostJson(baseUrl2, "/v1/session", { sdp: VALID_OFFER_SDP, voice: "default" }, auth2);
    assert.equal(loginErr.status, 503);
    assert.equal(loginErr.json().error, "chatgpt_login");
  });
});

describe("Phone speech settings and ChatGPT voice scope", () => {
  async function paired() {
    const fake = await createFakeCodex({behavior: "ok"});
    const dir = await makeTempDir();
    const config = loadConfig({
      TALK_STATE: dir, TALK_URL: "https://talk.example.test", TALK_VOICE: "chatgpt", CODEX_BIN: fake.codexPath,
    });
    const server = gateway(config, new T3(minimalTransport(), config));
    activeServers.push(server);
    await new Promise<void>(ready => server.listen(0, "127.0.0.1", ready));
    const base = "http://127.0.0.1:" + (server.address() as AddressInfo).port;
    const devices = new Devices(dir);
    const auth = {Authorization: "Bearer " + devices.exchange(devices.issue("admin"), "Test phone", false).token};
    const messages = async (name: string) => (await fake.readLog())
      .flatMap(e => e.data?.method === name ? [e.data.params as Record<string, unknown>] : []);
    return { base, auth, messages };
  }

  it("accepts only a paired, explicit one-shot image and returns a bounded description", async () => {
    const {base, auth, messages} = await paired();
    const path = "/v1/camera/describe";
    // SOI, baseline 16x16, SOS and EOI markers. The fake Codex process never decodes the dummy pixels.
    const jpeg = Buffer.from("ffd8ffc0000b080010001001011100ffda0008010100003f0001ffd9", "hex");
    const image = jpeg.toString("base64");
    const frame = { image, intent: "describe-frame" };
    assert.equal((await httpPostJson(base, path, frame)).status, 401);
    for (const data of [{image}, {...frame, prompt: "run a command"}, {...frame, image: "https://example.org"},
      {...frame, image: Buffer.concat([jpeg.subarray(0, 7), Buffer.from([0xff, 0xff]), jpeg.subarray(9)]).toString("base64")}]) {
      assert.equal((await httpPostJson(base, path, data, auth)).status, 400);
    }
    assert.equal((await messages("turn/start")).length, 0);
    const response = await httpPostJson(base, path, frame, auth);
    assert.equal(response.status, 200);
    assert.deepEqual(response.json(), {description:"A card showing 7248."});
    const [thread] = await messages("thread/start");
    assert.equal(thread.ephemeral, true);
    assert.equal(thread.sandbox, "read-only");
    assert.equal(thread.approvalPolicy, "never");
    assert.deepEqual(thread.environments, []);
    assert.deepEqual(thread.config, {mcp_servers:{example:{enabled:false}}, web_search:"disabled"});
    const [turn] = await messages("turn/start");
    assert.deepEqual(turn.environments, []);
    assert.deepEqual((turn.input as unknown[])[1], {type:"image", url:"data:image/jpeg;base64," + image});
    assert.equal((await messages("thread/realtime/start")).length, 0);
    assert.equal((await httpPostJson(base, path, {...frame, image: "A".repeat(699060)}, auth)).status, 400);
    assert.equal((await httpPostJson(base, path, frame, auth)).status, 429);
  });

  it("only sends supported session preferences, with separate control of backchannels and interruptions", async () => {
    const {base, auth, messages} = await paired();
    const invite = {sdp: VALID_OFFER_SDP, voice: "default"};
    for (const speech of [
      null, [], {language: "constructor"}, {language: "abc"}, {pace: 7}, {style: false}, {pitch: "17"},
      {model: "gpt-live-1"}, {interject: "yes"}, {reactions: "__proto__"}, {custom: "b".repeat(801)},
    ]) {
      assert.equal((await httpPostJson(base, "/v1/session", {...invite, speech}, auth)).status, 400);
    }
    const speech = {language: "fr", style: "warm", pace: "fast", pitch: "low", reactions: "quiet",
      interject: true, model: "gpt-live-1.1-codex", custom: "Use short questions."};
    assert.equal((await httpPostJson(base, "/v1/session", {...invite, speech, direct: true}, auth)).status, 201);
    const starts = await messages("thread/realtime/start");
    assert.equal(starts.length, 1);
    const start = starts[0];
    assert.equal(start.delegationAckFiller, false);
    assert.equal(start.includeStartupContext, false);
    for (const part of ["French", "warm", "briskly", "lower", "Stay silent", "briefly interject",
      "Use short questions.", "Direktmodus"]) assert.ok(String(start.prompt).includes(part), part);
    assert.equal((await messages("account/voiceSettings/write")).length, 0);
  });

  it("uses the Codex prompt for reply timing and leaves account settings alone", async () => {
    const {base, auth, messages} = await paired();
    const meta = await (await fetch(base + "/v1/bootstrap", {headers: auth})).json() as { liveModels: string[] };
    assert.deepEqual(meta.liveModels, ["gpt-live-1.2", "gpt-live-1.1-codex"]);
    const result = await httpPostJson(base, "/v1/session", {sdp: VALID_OFFER_SDP, voice: "default",
      speech: {language: "en-IN", eagerness: "low"}}, auth);
    assert.equal(result.status, 201);
    const [start] = await messages("thread/realtime/start");
    assert.equal(start.model, "gpt-live-1.2");
    assert.match(String(start.prompt), /Indian English/);
    assert.match(String(start.prompt), /Wait through thinking pauses/);
    assert.equal(start.speech_eagerness, undefined);
    assert.equal(start.speechEagerness, undefined);
    assert.equal((await messages("account/voiceSettings/write")).length, 0);
  });

  it("fetches localized previews without credentials and requires a separate account selection", async () => {
    const {base, auth, messages} = await paired();
    const path = "/v1/voices?language=de-AT";
    assert.equal((await fetch(base + path)).status, 401);
    const list = await fetch(base + path, {headers: auth});
    assert.equal(list.status, 200);
    assert.deepEqual(await list.json(), {
      scope: "account", selected: "sonna", voices: [
        {id: "sonna", name: "Sonna", accent: "Deutsch", preview: "https://persistent.oaistatic.com/voice/previews/sonna.de.demo.m4a"},
        {id: "miko", name: "Miko", accent: "Deutsch"},
      ],
    });
    assert.deepEqual(await messages("account/voiceSettings/read"), [{spokenLanguage: "de"}]);
    const apply = (voice: string, scope?: string) => httpPostJson(base, "/v1/voice", {voice, scope, language: "de"}, auth);
    assert.equal((await apply("miko")).status, 400);
    assert.equal((await apply("miko", "session")).status, 400);
    assert.equal((await apply("unknown", "chatgpt-account")).status, 400);
    assert.equal((await apply("sonna", "chatgpt-account")).status, 200);
    assert.equal((await messages("account/voiceSettings/write")).length, 0);
    const change = await apply("miko", "chatgpt-account");
    assert.equal(change.status, 200);
    assert.equal(change.json().selected, "miko");
    assert.deepEqual(await messages("account/voiceSettings/write"), [{voice: "miko"}]);
    assert.deepEqual(await messages("thread/start"), []);
  });
});

describe("ChatGPT transport standby", () => {
  async function eventually(fn: () => boolean | Promise<boolean>) {
    const end = Date.now() + 5000;
    while (!(await fn())) {
      if (Date.now() > end) assert.fail("Fake Codex transport did not reach the expected state");
      await new Promise(resolve => setTimeout(resolve, 10));
    }
  }

  it("only starts realtime with a real SDP and gives concurrent phones separate one-shot processes", async () => {
    const fake = await createFakeCodex({behavior:"ok"});
    const live: LiveConfig = {mode:"chatgpt", codex:fake.codexPath};
    const runtime = createLiveRuntime(live);
    const methods = async (name: string) => (await fake.readLog()).filter(e=>e.data?.method === name);
    const signal = new AbortController().signal;
    try {
      await eventually(()=>runtime.ready);
      runtime.warm();
      runtime.warm();
      assert.equal((await methods("thread/start")).length, 1);
      assert.equal((await methods("thread/realtime/start")).length, 0);
      await assert.rejects(runtime.call(live, "v=123", "default", signal));
      assert.equal(runtime.ready, true);
      assert.equal((await methods("thread/realtime/start")).length, 0);
      const offers = [VALID_OFFER_SDP, VALID_OFFER_SDP.replace("s=-", "s=other")];
      const data = await Promise.all(offers.map(sdp=>runtime.call(live, sdp, "default", signal)));
      assert.equal(data.length, 2);
      assert.ok(data.every(value=>value.sdp===VALID_ANSWER_SDP));
      await eventually(()=>runtime.ready);
      const starts = (await methods("thread/realtime/start")).map(e=>
        (e.data!.params as {transport:{sdp:string}}).transport.sdp);
      assert.deepEqual(starts.sort(), offers.sort());
      assert.equal((await methods("thread/start")).length, 3);
      assert.equal((await fake.readLog()).filter(e=>e.type === "start").length, 3);
    } finally {
      runtime.close();
    }
    await assert.rejects(runtime.call(live, VALID_OFFER_SDP, "default", signal));
    assert.equal(runtime.ready, false);
  });

  it("leaves API and disabled installations cold, and never retries a submitted offer", async () => {
    const fake = await createFakeCodex({behavior:"rpc_error_429"});
    const live: LiveConfig = {mode:"chatgpt", codex:fake.codexPath};
    for (const runtime of [createLiveRuntime(live,false), createLiveRuntime({...live,mode:"api"})]) {
      runtime.warm();
      assert.equal(runtime.ready, false);
      runtime.close();
    }
    assert.deepEqual(await fake.readLog(), []);
    const runtime = createLiveRuntime(live);
    try {
      await eventually(()=>runtime.ready);
      await assert.rejects(runtime.call(live, VALID_OFFER_SDP, "default", new AbortController().signal),
        (err: unknown)=>err instanceof PublicError && err.status===429);
      await eventually(()=>runtime.ready);
      assert.equal((await fake.readLog()).filter(e=>e.data?.method==="thread/realtime/start").length, 1);
    } finally { runtime.close(); }
  });

  it("closes a waiting helper on shutdown and sends no SDP after cancellation", async () => {
    const fake = await createFakeCodex({behavior:"hang_after_init"});
    const live: LiveConfig = {mode:"chatgpt", codex:fake.codexPath};
    const runtime = createLiveRuntime(live);
    try {
      await eventually(async ()=> (await fake.readLog()).some(e=>e.data?.method==="initialize"));
      const call = runtime.call(live,VALID_OFFER_SDP,"default",new AbortController().signal);
      runtime.close();
      await assert.rejects(call, (err: unknown)=>err instanceof PublicError);
      assert.equal((await fake.readLog()).some(e=>e.data?.method==="thread/realtime/start"), false);
    } finally {runtime.close();}
  });
});

describe("GPT-Live Instant Connect", () => {
  const invite = {mode: "api", sdp: VALID_OFFER_SDP, voice: "marin", direct: true,
    speech: {model: "gpt-live-1.2", eagerness: "high", reactions: "quiet"}};
  const config: LiveConfig = { mode: "api", apiKey: SECRET_API_KEY, codex: "", direct: true,
    speech: speechOptions(invite.speech, "api") };
  const ticket = () => ({ id: "server-only-id", expires_at: Math.floor(Date.now() / 1000) + 60,
    transport: {type: "webrtc", sdp: VALID_ANSWER_SDP} });

  it("uses the same settings, video and delegation policy on both paths and exposes no ticket ID", async () => {
    const offer = VALID_OFFER_SDP + "m=video 9 UDP/TLS/RTP/SAVPF 102\r\na=sendonly\r\na=rtpmap:102 H264/90000\r\n";
    const endpoints: string[] = [];
    const payloads: string[] = [];
    const upstream: typeof fetch = async (url, init) => {
      endpoints.push(String(url));
      assert.equal(init?.method, "POST");
      assert.equal(init?.redirect, "error");
      assert.equal(new Headers(init?.headers).get("Authorization"), "Bearer " + SECRET_API_KEY);
      payloads.push(String(init?.body));
      return Response.json(ticket(), { status: 201 });
    };
    const signal = new AbortController().signal;
    const result = await prepareConnection(config, offer, invite.voice, signal, upstream);
    assert.deepEqual(endpoints, ["https://api.openai.com/v1/live/connections"]);
    assert.deepEqual(Object.keys(result).sort(), ["sdp", "validForMs"]);
    assert.equal(result.sdp, VALID_ANSWER_SDP);
    assert.ok(result.validForMs && result.validForMs <= 60_000 && result.validForMs > 50_000);
    await createCall(config, offer, invite.voice, signal, upstream);
    assert.equal(endpoints[1], "https://api.openai.com/v1/live/sessions");
    assert.equal(payloads[0], payloads[1]);
    const {session, transport} = JSON.parse(payloads[0]);
    assert.deepEqual(transport, {type:"webrtc", sdp:offer});
    assert.equal(session.speech_eagerness, "high");
    assert.equal(session.store, false);
    assert.match(session.instructions, /Kameraregeln/);
    assert.match(session.instructions, /Direktmodus/);
  });

  it("rejects malformed, expired or unrecognized tickets and never retries on /sessions", async () => {
    const signal = new AbortController().signal;
    const valid = ticket();
    for (const ticketData of [null, {}, {...valid, id:""}, {...valid, expires_at:"tomorrow"},
      {...valid, expires_at: 1}, {...valid, expires_at: Math.ceil(Date.now() / 1000) + 2},
      {...valid, transport:{type:"websocket", sdp:VALID_ANSWER_SDP}},
      {...valid, transport:{type:"webrtc", sdp:"v=0"}}]) {
      const calls: string[] = [];
      await assert.rejects(prepareConnection(config, invite.sdp, invite.voice, signal, async url => {
        calls.push(String(url));
        return Response.json(ticketData, {status:201});
      }), (err: unknown) => err instanceof PublicError && err.code === "live_protocol");
      assert.deepEqual(calls, ["https://api.openai.com/v1/live/connections"]);
    }
    await assert.rejects(prepareConnection(config, invite.sdp, invite.voice, signal,
      async () => Response.json(valid, {status:200})), PublicError);
    const long = await prepareConnection(config, invite.sdp, invite.voice, signal,
      async () => Response.json({...ticket(), expires_at:valid.expires_at + 1000}, {status:201}));
    assert.equal(long.validForMs, 90_000);
    let touches = 0;
    const never: typeof fetch = async () => { touches++; throw Error(); };
    for (const settings of [{...config, mode:"chatgpt" as const, speech:undefined},
      {...config, speech:speechOptions({model:"gpt-live-1.1"}, "api")}, {...config, apiKey:undefined}])
      await assert.rejects(prepareConnection(settings, invite.sdp, invite.voice, signal, never), PublicError);
    await assert.rejects(prepareConnection(config, "invalid", invite.voice, signal, never), PublicError);
    await assert.rejects(prepareConnection(config, invite.sdp, "invalid", signal, never), PublicError);
    assert.equal(touches, 0);
  });

  it("gates preparation on authentication, account type and TALK_PREWARM, independently of call slots", async () => {
    for (const mode of ["api", "disabled", "chatgpt"]) {
      const settings = loadConfig({TALK_STATE: await makeTempDir(), TALK_VOICE: mode === "chatgpt" ? mode : "api",
        TALK_PREWARM: mode === "disabled" ? "0" : "1", OPENAI_API_KEY: SECRET_API_KEY});
      let release!: () => void, entered!: () => void;
      const wait = new Promise<void>(resolve => { release = resolve; });
      const inFlight = new Promise<void>(resolve => { entered = resolve; });
      let count = 0;
      const server = gateway(settings, new T3(minimalTransport(), settings),
        async () => ({sdp:VALID_ANSWER_SDP, mode:"api"}), undefined, async (cfg, sdp, voice, abort) => {
          count++;
          entered();
          await wait;
          return prepareConnection(cfg, sdp, voice, abort, async () => Response.json(ticket(), {status:201}));
        });
      activeServers.push(server);
      await new Promise<void>(resolve => server.listen(0, "127.0.0.1", resolve));
      const base = "http://127.0.0.1:" + (server.address() as AddressInfo).port;
      const code = new Devices(settings.stateDir).issue("admin");
      const pair = await httpPostJson(base, "/v1/pair", { code, name: "Phone" });
      const auth = { Authorization: "Bearer " + pair.json().token };
      const path = "/v1/connection";
      const caps = await (await fetch(base + "/v1/bootstrap", {headers:auth})).json() as {instantConnect:boolean};
      assert.equal(caps.instantConnect, mode === "api");
      assert.equal((await httpPostJson(base, path, invite)).status, 401);
      assert.equal((await httpPostJson(base, path, {...invite, mode:"chatgpt"}, auth)).status, 409);
      if (mode !== "api") {
        assert.equal((await httpPostJson(base, path, invite, auth)).status, 409);
        assert.equal(count, 0);
        continue;
      }
      const pending = fetch(base + path, { method:"POST", headers:{...auth, "Content-Type":"application/json"},
        body: JSON.stringify(invite) });
      try {
        await Promise.race([inFlight, pending.then(() => assert.fail("ticket was not prepared"))]);
        assert.equal((await httpPostJson(base, path, invite, auth)).status, 409);
        assert.equal((await httpPostJson(base, "/v1/session", invite, auth)).status, 201);
      } finally { release(); }
      const response = await pending;
      assert.equal(response.status, 201);
      assert.equal(response.headers.get("cache-control"), "private, no-store");
      const data = await response.text();
      assert.equal(JSON.parse(data).sdp, VALID_ANSWER_SDP);
      assert.ok(!data.includes(SECRET_API_KEY) && !data.includes(ticket().id));
      assert.equal(count, 1);
      for (let n = 0; n < 9; n++) assert.equal((await httpPostJson(base, path, invite, auth)).status, 201);
      assert.equal((await httpPostJson(base, path, invite, auth)).status, 429);
      assert.equal((await httpPostJson(base, "/v1/session", invite, auth)).status, 201);
    }
  });
});
