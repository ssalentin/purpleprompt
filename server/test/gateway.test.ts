import { setupPage } from "../src/setup.js";
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import * as fs from "node:fs/promises";
import * as http from "node:http";
import type { AddressInfo } from "node:net";
import * as os from "node:os";
import * as path from "node:path";
import { afterEach, describe, it } from "node:test";

import { loadConfig, type Config } from "../src/config.js";
import { Devices, pairingLink } from "../src/devices.js";
import { PublicError } from "../src/errors.js";
import { voices, type LiveConfig, type VoiceAuth } from "../src/live.js";
import { McpError, type McpErrorCode } from "../src/mcp.js";
import { gateway } from "../src/server.js";
import { T3, type T3Transport } from "../src/t3.js";

const SAMPLE_SDP_OFFER = [
  "v=0",
  "o=- 1 2 IN IP4 127.0.0.1",
  "s=-",
  "t=0 0",
  "m=audio 9 UDP/TLS/RTP/SAVPF 111",
  "m=application 9 UDP/DTLS/SCTP webrtc-datachannel",
  "",
].join("\r\n");

const SAMPLE_SDP_ANSWER = [
  "v=0",
  "o=- 9 2 IN IP4 127.0.0.1",
  "s=-",
  "t=0 0",
  "m=audio 9 UDP/TLS/RTP/SAVPF 111",
  "m=application 9 UDP/DTLS/SCTP webrtc-datachannel",
  "",
].join("\r\n");

const SECRET_OPENAI_KEY = "placeholder-test-openai-value-9988776655";
const SECRET_MCP_TOKEN = "mcp-secret-token-4433221100";

const tempDirs: string[] = [];
const activeServers: http.Server[] = [];

afterEach(async () => {
  while (activeServers.length > 0) {
    const server = activeServers.pop()!;
    await new Promise<void>((resolve) => {
      server.close(() => resolve());
      server.closeAllConnections?.();
    });
  }
  while (tempDirs.length > 0) {
    const dir = tempDirs.pop()!;
    await fs.rm(dir, { recursive: true, force: true });
  }
});

async function makeTempDir(prefix = "purpleprompt-gateway-test-"): Promise<string> {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), prefix));
  tempDirs.push(dir);
  return dir;
}

interface HttpResult {
  status: number;
  headers: http.IncomingHttpHeaders;
  body: Buffer;
  text: string;
  json<T = Record<string, unknown>>(): T;
}

function httpRequest(
  baseUrl: string,
  method: string,
  reqPath: string,
  options: {
    headers?: Record<string, string>;
    body?: string | Buffer;
    json?: unknown;
  } = {},
): Promise<HttpResult> {
  return new Promise((resolve, reject) => {
    const url = new URL(reqPath, baseUrl);
    const headers: Record<string, string> = { ...(options.headers ?? {}) };
    let payload: Buffer | undefined;
    if (options.json !== undefined) {
      payload = Buffer.from(JSON.stringify(options.json), "utf8");
      if (!Object.keys(headers).some((k) => k.toLowerCase() === "content-type")) {
        headers["Content-Type"] = "application/json";
      }
    } else if (options.body !== undefined) {
      payload = typeof options.body === "string" ? Buffer.from(options.body, "utf8") : options.body;
    }
    if (payload !== undefined && !Object.keys(headers).some((k) => k.toLowerCase() === "content-length")) {
      headers["Content-Length"] = String(payload.length);
    }

    let settled = false;
    const req = http.request(
      {
        hostname: url.hostname,
        port: Number(url.port),
        path: url.pathname + url.search,
        method,
        headers,
        agent: false,
      },
      (res) => {
        const chunks: Buffer[] = [];
        res.on("data", (chunk: Buffer) => chunks.push(chunk));
        res.on("end", () => {
          if (settled) return;
          settled = true;
          const body = Buffer.concat(chunks);
          const text = body.toString("utf8");
          resolve({
            status: res.statusCode ?? 0,
            headers: res.headers,
            body,
            text,
            json<T = Record<string, unknown>>() {
              return JSON.parse(text) as T;
            },
          });
        });
        res.on("error", (err) => {
          if (!settled) {
            settled = true;
            reject(err);
          }
        });
      },
    );
    req.on("error", (err) => {
      if (!settled) {
        settled = true;
        reject(err);
      }
    });
    if (payload !== undefined) {
      req.write(payload);
    }
    req.end();
  });
}

function assertSecurityHeaders(headers: http.IncomingHttpHeaders, html?: string) {
  assert.equal(headers["cache-control"], "no-store");
  assert.equal(headers["referrer-policy"], "no-referrer");
  assert.equal(headers["x-content-type-options"], "nosniff");
  const csp = String(headers["content-security-policy"] ?? "");
  assert.match(csp, /default-src 'none'/);
  assert.match(csp, /frame-ancestors 'none'/);
  assert.match(csp, /form-action 'self'/);
  assert.match(csp, /base-uri 'none'/);
  if (html !== undefined) {
    const scripts = [...html.matchAll(/<script>([\s\S]*?)<\/script>/g)];
    assert.equal(scripts.length, 1);
    const digest = createHash("sha256").update(scripts[0][1]).digest("base64");
    assert.deepEqual(csp.split(";").map(d => d.trim()).filter(d => d.startsWith("script-src")), ["script-src 'sha256-" + digest + "'"]);
  } else assert.doesNotMatch(csp, /script-src/);
}

interface TransportCall {
  name: string;
  args: Record<string, unknown>;
}

class FakeT3Transport implements T3Transport {
  readonly calls: TransportCall[] = [];
  private handlers = new Map<string, (args: Record<string, unknown>) => unknown | Promise<unknown>>();

  constructor() {
    this.on("t3_project_list", () => ({
      projects: [
        { id: "proj-default", title: "Personal Assistant" },
        { id: "proj-talk", title: "Purple Prompt" },
        { id: "proj-archived", title: "Old Project", archivedAt: "2026-01-01T00:00:00Z" },
        { id: "proj-deleted", title: "Deleted Project", deletedAt: "2026-01-02T00:00:00Z" },
      ],
      nextCursor: null,
    }));
    this.on("orchestrator_capabilities", () => ({
      providers: [
        {
          providerInstanceId: "openai",
          canRunChildTask: true,
          models: [
            { id: "gpt-5.4", label: "GPT-5.4" },
            { id: "gpt-5.4-mini" },
          ],
        },
        {
          providerInstanceId: "disabled-provider",
          canRunChildTask: false,
          models: [{ id: "hidden-model" }],
        },
      ],
    }));
    this.on("t3_thread_list", () => ({ threads: [], nextCursor: null, total: 0 }));
    this.on("t3_thread_search", () => ({ matches: [] }));
    this.on("t3_thread_launch", () => ({ threadId: "thread-1", runId: "run-1" }));
    this.on("t3_thread_send", () => ({ runId: "run-2", delivery: "queued" }));
    this.on("t3_thread_interrupt", () => ({ status: "interrupt_requested" }));
  }

  on(name: string, handler: (args: Record<string, unknown>) => unknown | Promise<unknown>) {
    this.handlers.set(name, handler);
    return this;
  }

  async call<T>(name: string, args: Record<string, unknown>): Promise<T> {
    this.calls.push({ name, args });
    const handler = this.handlers.get(name);
    if (!handler) throw new Error(`Unexpected transport tool call: ${name}`);
    return (await handler(args)) as T;
  }
}

type FakeLiveFn = (
  config: LiveConfig,
  sdp: string,
  voice: string,
  abort: AbortSignal,
) => Promise<{ sdp: string; mode: VoiceAuth }>;

async function startGateway(options: {
  env?: NodeJS.ProcessEnv;
  transport?: FakeT3Transport;
  live?: FakeLiveFn;
} = {}) {
  const stateDir = await makeTempDir("t3talk-state-");
  const baseEnv: NodeJS.ProcessEnv = {
    TALK_STATE: stateDir,
    TALK_URL: "https://talk.example.test",
    TALK_VOICE: "api",
    OPENAI_API_KEY: SECRET_OPENAI_KEY,
    T3_MCP_TOKEN: SECRET_MCP_TOKEN,
    T3_ACCESS: "auto",
    ...options.env,
  };
  const config: Config = loadConfig(baseEnv);
  const transport = options.transport ?? new FakeT3Transport();
  const liveCalls: Array<{ config: LiveConfig; sdp: string; voice: string; signal: AbortSignal }> = [];
  const liveFn: FakeLiveFn =
    options.live ??
    (async (liveCfg, sdp, voice, signal) => {
      liveCalls.push({ config: liveCfg, sdp, voice, signal });
      return { sdp: SAMPLE_SDP_ANSWER, mode: liveCfg.mode };
    });

  const server = gateway(config, new T3(transport, config), liveFn);
  activeServers.push(server);
  await new Promise<void>((resolve, reject) => {
    server.once("error", reject);
    server.listen(0, "127.0.0.1", () => resolve());
  });
  const port = (server.address() as AddressInfo).port;
  const listenUrl = `http://127.0.0.1:${port}`;
  const devices = new Devices(stateDir);

  async function pairAdmin(name = "Pixel 9"): Promise<{ token: string; id: string }> {
    const code = devices.issue("admin");
    const res = await httpRequest(listenUrl, "POST", "/v1/pair", {
      json: { code, name },
    });
    assert.equal(res.status, 201);
    const parsed = res.json<{ token: string; device: { id: string } }>();
    return { token: parsed.token, id: parsed.device.id };
  }

  return { config, stateDir, listenUrl, transport, liveCalls, devices, server, pairAdmin };
}

function sha256(raw: string): string {
  return createHash("sha256").update(raw).digest("hex");
}

function extractManualPairCode(html: string, baseUrl: string): string | undefined {
  const escapedBase = baseUrl.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
  const match = html.match(new RegExp(`<code>${escapedBase}/#pair=([A-Za-z0-9_-]+)</code>`));
  return match?.[1];
}

describe("loadConfig", () => {
  it("loads sane defaults and strips trailing slashes from TALK_URL", async () => {
    const stateDir = await makeTempDir("t3talk-cfg-");
    const cfg = loadConfig({ TALK_STATE: stateDir });
    assert.equal(cfg.port, 9130);
    assert.equal(cfg.baseUrl, "http://127.0.0.1:9130");
    assert.equal(cfg.stateDir, stateDir);
    assert.equal(cfg.live.mode, "chatgpt");
    assert.equal(cfg.live.codex, "codex");
    assert.equal(cfg.live.apiKey, undefined);
    assert.equal(cfg.mcp.access, "auto");
    assert.equal(cfg.mcp.url, "http://127.0.0.1:3773/mcp");
    assert.equal(cfg.defaultProject, "personal-assistant");
    assert.equal(cfg.handsetClaim, false);

    const httpsCfg = loadConfig({
      TALK_STATE: stateDir,
      TALK_PORT: "9443",
      TALK_URL: "https://talk.example.test///",
      TALK_VOICE: "api",
      OPENAI_API_KEY: SECRET_OPENAI_KEY,
      T3_ACCESS: "approval-required",
      TALK_HANDSET_CLAIM: "1",
      T3_PROJECT: "t3talk",
      T3_MODEL: "gpt-5.4",
      T3_PROVIDER: "openai",
      T3_EFFORT: "lowest",
    });
    assert.equal(httpsCfg.port, 9443);
    assert.equal(httpsCfg.baseUrl, "https://talk.example.test");
    assert.equal(httpsCfg.live.mode, "api");
    assert.equal(httpsCfg.live.apiKey, SECRET_OPENAI_KEY);
    assert.equal(httpsCfg.mcp.access, "approval-required");
    assert.equal(httpsCfg.handsetClaim, true);
    assert.equal(httpsCfg.defaultProject, "t3talk");
    assert.equal(httpsCfg.model, "gpt-5.4");
    assert.equal(httpsCfg.provider, "openai");
    assert.equal(httpsCfg.effort, "lowest");
  });

  it("drops OPENAI_API_KEY in chatgpt mode and only enables handsetClaim for exact '1'", async () => {
    const stateDir = await makeTempDir("t3talk-cfg-");
    const cfg = loadConfig({
      TALK_STATE: stateDir,
      TALK_VOICE: "chatgpt",
      OPENAI_API_KEY: SECRET_OPENAI_KEY,
      TALK_HANDSET_CLAIM: "true",
    });
    assert.equal(cfg.live.apiKey, undefined);
    assert.equal(cfg.handsetClaim, false);
  });

  it("accepts loopback HTTP URLs and rejects unsafe URLs, ports, access, and voice modes", async () => {
    const stateDir = await makeTempDir("t3talk-cfg-");
    for (const validUrl of [
      "http://localhost:9130",
      "http://127.0.0.1:9130",
      "http://[::1]:9130",
      "https://voice.example.test:8443/app",
    ]) {
      assert.equal(loadConfig({ TALK_STATE: stateDir, TALK_URL: validUrl }).baseUrl, validUrl);
    }

    for (const badUrl of [
      "http://talk.example.test",
      "http://127.0.0.2:9130",
      "ftp://talk.example.test",
      "https://user:pass@talk.example.test",
      "https://talk.example.test?debug=1",
      "https://talk.example.test#frag",
      "not-a-url",
    ]) {
      assert.throws(() => loadConfig({ TALK_STATE: stateDir, TALK_URL: badUrl }));
    }

    for (const badPort of ["0", "-1", "65536", "9130.5", "abc"]) {
      assert.throws(() => loadConfig({ TALK_STATE: stateDir, TALK_PORT: badPort }), /TALK_PORT/);
    }
    assert.throws(() => loadConfig({ TALK_STATE: stateDir, T3_ACCESS: "root" }), /T3_ACCESS/);
    assert.throws(() => loadConfig({ TALK_STATE: stateDir, TALK_VOICE: "invalid" }), /TALK_VOICE/);
    assert.throws(() => loadConfig({ TALK_STATE: stateDir, T3_EFFORT: "low high" }), /T3_EFFORT/);
    assert.throws(() => loadConfig({ TALK_STATE: stateDir, T3_EFFORT: "x".repeat(65) }), /T3_EFFORT/);
  });
});

describe("gateway health, security headers, and unknown routes", () => {
  it("serves GET /healthz with security headers even when browser headers are present", async () => {
    const gw = await startGateway();
    const res = await httpRequest(gw.listenUrl, "GET", "/healthz", {
      headers: { Origin: "https://evil.example", "Sec-Fetch-Site": "cross-site" },
    });
    assert.equal(res.status, 200);
    assertSecurityHeaders(res.headers);
    assert.deepEqual(res.json(), { ok: true });
    const instance = res.headers["x-t3-talk-instance"];
    assert.match(String(instance), /^[0-9a-f]{32}$/);
    const same = await httpRequest(gw.listenUrl, "GET", "/healthz");
    assert.equal(same.headers["x-t3-talk-instance"], instance);
    const other = await startGateway();
    const different = await httpRequest(other.listenUrl, "GET", "/healthz");
    assert.notEqual(different.headers["x-t3-talk-instance"], instance);
  });

  it("returns 401 for unauthenticated unknown routes and 404 when authenticated", async () => {
    const gw = await startGateway();
    const unauth = await httpRequest(gw.listenUrl, "GET", "/v1/does-not-exist");
    assert.equal(unauth.status, 401);
    assertSecurityHeaders(unauth.headers);
    assert.equal(unauth.json().error, "unpaired");

    const { token } = await gw.pairAdmin();
    const auth = await httpRequest(gw.listenUrl, "GET", "/v1/does-not-exist", {
      headers: { Authorization: `Bearer ${token}` },
    });
    assert.equal(auth.status, 404);
    assertSecurityHeaders(auth.headers);
    assert.equal(auth.json().error, "not_found");
  });
});

describe("pairing links, setup page, handset trust, and origin gate", () => {
  it("formats t3talk:// pairing links with URI-encoded server and code", () => {
    const link = pairingLink("https://talk.example.test:8443/a b", "abc+123/=");
    assert.equal(
      link,
      "t3talk://pair?server=https%3A%2F%2Ftalk.example.test%3A8443%2Fa%20b&code=abc%2B123%2F%3D",
    );
  });

  it("hides handset setup form and device-linked status from untrusted browsers", async () => {
    const gw = await startGateway({ env: { TALK_HANDSET_CLAIM: "0" } });

    const before = await httpRequest(gw.listenUrl, "GET", "/", {
      headers: { "X-Talk-Handset": "verified", "Sec-Fetch-Site": "none" },
    });
    assert.equal(before.status, 200);
    assertSecurityHeaders(before.headers, before.text);
    assert.match(String(before.headers["content-type"]), /^text\/html\b/i);
    assert.doesNotMatch(before.text, /action="\.\/setup"/);
    assert.doesNotMatch(before.text, /href="\.\/purpleprompt\.apk"/);
    assert.doesNotMatch(before.text, /#pair=/);

    // Pairing a device must not change the unverified setup page (no pairing-state oracle).
    await gw.pairAdmin();
    const after = await httpRequest(gw.listenUrl, "GET", "/", {
      headers: { "X-Talk-Handset": "verified" },
    });
    assert.equal(after.status, 200);
    assert.equal(after.text, before.text);

    // POST /setup is rejected when TALK_HANDSET_CLAIM is disabled.
    const postBlocked = await httpRequest(gw.listenUrl, "POST", "/setup", {
      headers: {
        "X-Talk-Handset": "verified",
        Origin: new URL(gw.config.baseUrl).origin,
      },
    });
    assert.equal(postBlocked.status, 403);
    assert.equal(postBlocked.json().error, "origin");
  });

  it("supports redacted Android browser origins only with the trusted phone and same-site evidence", async () => {
    const gw = await startGateway({ env: { TALK_HANDSET_CLAIM: "1", TALK_HANDSET_PROOF: "test-phone-only" } });
    const phone = { "X-Talk-Handset": "test-phone-only" };
    const page = await httpRequest(gw.listenUrl, "GET", "/?setup=2", { headers: phone });
    assert.equal(page.headers["referrer-policy"], "same-origin");
    const form = page.text.match(/name="form" value="([\w-]+)"/)?.[1];
    assert.ok(form);
    const submit = (headers: Record<string, string>, body = "") =>
      httpRequest(gw.listenUrl, "POST", "/setup", { headers: {
        "Content-Type": "application/x-www-form-urlencoded", Origin: "null", ...headers,
      }, body });
    assert.equal((await submit({ "Sec-Fetch-Site": "same-origin" })).status, 403);
    assert.equal((await submit({ ...phone, "Sec-Fetch-Site": "cross-site" }, "form=" + form)).status, 403);
    assert.equal((await submit({ ...phone, Origin: "https://other.invalid" }, "form=" + form)).status, 403);
    assert.equal((await submit(phone, "form=" + form)).status, 200);
    assert.equal((await submit(phone, "form=" + form)).status, 403);
    const current = await submit({ ...phone, "Sec-Fetch-Site": "same-origin" });
    assert.equal(current.status, 200);
    const code = extractManualPairCode(current.text, gw.config.baseUrl);
    assert.ok(code);
    const linked = await httpRequest(gw.listenUrl, "POST", "/v1/pair", { headers: phone, json: { code, name: "Phone" } });
    assert.equal(linked.status, 201);
    assert.ok(gw.devices.revoke(gw.devices.list()[0].id));
    assert.equal(gw.devices.claimed, true);
    gw.devices.reopenHandset();
    assert.equal(gw.devices.claimed, false);
  });

  it("enforces handset and origin checks on POST /setup, rotates codes, and locks out after first pair", async () => {
    const gw = await startGateway({ env: { TALK_HANDSET_CLAIM: "1" } });
    const expectedOrigin = new URL(gw.config.baseUrl).origin;

    // GET / without verified header has no form; with verified header renders the setup form.
    const untrustedGet = await httpRequest(gw.listenUrl, "GET", "/");
    assert.equal(untrustedGet.status, 200);
    assert.doesNotMatch(untrustedGet.text, /action="\.\/setup"/);

    const trustedGet = await httpRequest(gw.listenUrl, "GET", "/", {
      headers: { "X-Talk-Handset": "verified" },
    });
    assert.equal(trustedGet.status, 200);
    assert.match(trustedGet.text, /<form method="post" action="\.\/setup">/);

    // POST /setup requires both X-Talk-Handset: verified and exact Origin.
    const badSetupCases: Array<Record<string, string>> = [
      { Origin: expectedOrigin },
      { "X-Talk-Handset": "true", Origin: expectedOrigin },
      { "X-Talk-Handset": "VERIFIED", Origin: expectedOrigin },
      { "X-Talk-Handset": "verified" },
      { "X-Talk-Handset": "verified", Origin: "https://evil.example" },
      { "X-Talk-Handset": "verified", Origin: "http://talk.example.test" },
      { "X-Talk-Handset": "verified", Origin: "null" },
    ];
    for (const headers of badSetupCases) {
      const blocked = await httpRequest(gw.listenUrl, "POST", "/setup", { headers });
      assert.equal(blocked.status, 403);
      assert.equal(blocked.json().error, "origin");
    }

    // Valid POST /setup issues a one-time handset code in intent:// and #pair= fragment.
    const first = await httpRequest(gw.listenUrl, "POST", "/setup", {
      headers: { "X-Talk-Handset": "verified", Origin: expectedOrigin },
    });
    assert.equal(first.status, 200);
    const firstCode = extractManualPairCode(first.text, gw.config.baseUrl);
    assert.ok(firstCode && firstCode.length >= 20, "expected manual #pair= code");
    assert.ok(
      first.text.includes(
        `href="intent://pair?server=${encodeURIComponent(gw.config.baseUrl)}&amp;code=${encodeURIComponent(firstCode)}#Intent;scheme=t3talk;package=dev.t3talk;end"`,
      ),
    );

    // A second POST /setup rotates the handset ticket, invalidating the first code.
    const second = await httpRequest(gw.listenUrl, "POST", "/setup", {
      headers: { "X-Talk-Handset": "verified", Origin: expectedOrigin },
    });
    assert.equal(second.status, 200);
    const secondCode = extractManualPairCode(second.text, gw.config.baseUrl);
    assert.ok(secondCode && secondCode !== firstCode);

    const staleAttempt = await httpRequest(gw.listenUrl, "POST", "/v1/pair", {
      headers: { "X-Talk-Handset": "verified" },
      json: { code: firstCode, name: "Handset" },
    });
    assert.equal(staleAttempt.status, 401);
    assert.equal(staleAttempt.json().error, "invalid_code");

    // Handset code cannot be exchanged without X-Talk-Handset: verified.
    const unverifiedExchange = await httpRequest(gw.listenUrl, "POST", "/v1/pair", {
      json: { code: secondCode, name: "Handset" },
    });
    assert.equal(unverifiedExchange.status, 401);
    assert.equal(unverifiedExchange.json().error, "invalid_code");

    // Exchanging with X-Talk-Handset: verified succeeds.
    const paired = await httpRequest(gw.listenUrl, "POST", "/v1/pair", {
      headers: { "X-Talk-Handset": "verified" },
      json: { code: secondCode, name: "Handset" },
    });
    assert.equal(paired.status, 201);
    const token = paired.json<{ token: string }>().token;
    assert.match(token, /^[\w-]{43}$/);

    // Once linked, GET / and POST /setup no longer offer the form or emit pairing codes.
    const linkedGet = await httpRequest(gw.listenUrl, "GET", "/", {
      headers: { "X-Talk-Handset": "verified" },
    });
    assert.equal(linkedGet.status, 200);
    assert.doesNotMatch(linkedGet.text, /action="\.\/setup"/);
    assert.match(linkedGet.text, /class="done"/);

    const linkedPost = await httpRequest(gw.listenUrl, "POST", "/setup", {
      headers: { "X-Talk-Handset": "verified", Origin: expectedOrigin },
    });
    assert.equal(linkedPost.status, 200);
    assert.equal(extractManualPairCode(linkedPost.text, gw.config.baseUrl), undefined);
    assert.doesNotMatch(linkedPost.text, /intent:\/\/pair/);
    assert.match(linkedPost.text, /class="done"/);

    // Direct handset issue after pairing throws 409 linked.
    assert.throws(
      () => gw.devices.issue("handset"),
      (err: unknown) => err instanceof PublicError && err.status === 409 && err.code === "linked",
    );
  });

  it("invalidates a pending handset ticket if an admin device pairs first", async () => {
    const gw = await startGateway({ env: { TALK_HANDSET_CLAIM: "1" } });
    const setupRes = await httpRequest(gw.listenUrl, "POST", "/setup", {
      headers: {
        "X-Talk-Handset": "verified",
        Origin: new URL(gw.config.baseUrl).origin,
      },
    });
    const handsetCode = extractManualPairCode(setupRes.text, gw.config.baseUrl);
    assert.ok(handsetCode);

    // Pair first device via admin ticket.
    await gw.pairAdmin("Admin Phone");

    // The earlier handset ticket must now be rejected even with X-Talk-Handset: verified.
    const lateHandset = await httpRequest(gw.listenUrl, "POST", "/v1/pair", {
      headers: { "X-Talk-Handset": "verified" },
      json: { code: handsetCode, name: "Late Handset" },
    });
    assert.equal(lateHandset.status, 401);
    assert.equal(lateHandset.json().error, "invalid_code");
  });

  it("supports TALK_URL path prefixes while matching Origin without path on POST /setup", async () => {
    const gw = await startGateway({
      env: {
        TALK_HANDSET_CLAIM: "1",
        TALK_URL: "https://talk.example.test/voice/",
      },
    });
    const res = await httpRequest(gw.listenUrl, "POST", "/setup", {
      headers: {
        "X-Talk-Handset": "verified",
        Origin: "https://talk.example.test",
      },
    });
    assert.equal(res.status, 200);
    const code = extractManualPairCode(res.text, "https://talk.example.test/voice");
    assert.ok(code && code.length >= 20);
  });

  it("blocks browser Origin and Sec-Fetch-Site headers on every /v1/* endpoint", async () => {
    const gw = await startGateway();
    const { token } = await gw.pairAdmin();
    const expectedOrigin = new URL(gw.config.baseUrl).origin;

    const endpoints: Array<[string, string, unknown?]> = [
      ["POST", "/v1/pair", { code: "any", name: "phone" }],
      ["GET", "/v1/bootstrap"],
      ["GET", "/v1/version"],
      ["POST", "/v1/session", { sdp: SAMPLE_SDP_OFFER, voice: "cedar" }],
      ["GET", "/v1/threads"],
      ["GET", "/v1/thread?id=t1"],
      ["POST", "/v1/dispatch", { sessionId: "s1", requestId: "r1", projectId: "auto", message: "hi" }],
      ["POST", "/v1/interrupt", { threadId: "t1", requestId: "r1" }],
      ["DELETE", "/v1/device"],
    ];

    const browserHeaderCases: Array<Record<string, string>> = [
      { Origin: expectedOrigin },
      { Origin: "https://evil.example" },
      { Origin: "null" },
      { "Sec-Fetch-Site": "same-origin" },
      { "Sec-Fetch-Site": "cross-site" },
    ];
    for (const [method, endpoint, json] of endpoints) {
      for (const browserHeaders of browserHeaderCases) {
        const res = await httpRequest(gw.listenUrl, method, endpoint, {
          headers: { Authorization: `Bearer ${token}`, ...browserHeaders },
          json,
        });
        assert.equal(res.status, 403, `${method} ${endpoint} with ${JSON.stringify(browserHeaders)}`);
        assert.equal(res.json().error, "origin");
      }
    }

    // Device token must still work without browser headers (DELETE /v1/device was blocked above).
    const ok = await httpRequest(gw.listenUrl, "GET", "/v1/bootstrap", {
      headers: { Authorization: `Bearer ${token}` },
    });
    assert.equal(ok.status, 200);
  });
});

describe("pairing exchange, invalid/expired codes, auth, revoke, and on-disk storage", () => {
  it("supports multi-device admin pairing, single-use codes, name sanitization, and hashed disk state", async () => {
    const gw = await startGateway();
    const code1 = gw.devices.issue("admin");
    const longDirtyName = "Phone\u0000\u0007\u001f-" + "x".repeat(70);

    const res1 = await httpRequest(gw.listenUrl, "POST", "/v1/pair", {
      json: { code: code1, name: longDirtyName },
    });
    assert.equal(res1.status, 201);
    const body1 = res1.json<{ token: string; device: { id: string; name: string; created: number } }>();
    assert.match(body1.token, /^[\w-]{43}$/);
    assert.equal(body1.device.name.length, 60);
    assert.doesNotMatch(body1.device.name, /[\x00-\x1f\x7f]/);

    // Reusing the same code fails.
    const replay = await httpRequest(gw.listenUrl, "POST", "/v1/pair", {
      json: { code: code1, name: "Replay" },
    });
    assert.equal(replay.status, 401);
    assert.equal(replay.json().error, "invalid_code");

    // Unknown code fails.
    const unknown = await httpRequest(gw.listenUrl, "POST", "/v1/pair", {
      json: { code: "nonexistent-code", name: "Unknown" },
    });
    assert.equal(unknown.status, 401);
    assert.equal(unknown.json().error, "invalid_code");

    // Admin pairing still works for a second device.
    const code2 = gw.devices.issue("admin");
    const res2 = await httpRequest(gw.listenUrl, "POST", "/v1/pair", {
      json: { code: code2, name: "Tablet" },
    });
    assert.equal(res2.status, 201);
    const body2 = res2.json<{ token: string }>();
    assert.notEqual(body2.token, body1.token);

    // Plaintext pairing codes and bearer tokens must never appear on disk (filenames or contents).
    const files = await fs.readdir(gw.stateDir);
    assert.equal(files.filter((f) => f.startsWith("device-")).length, 2);
    assert.equal(files.filter((f) => f.startsWith("pair-")).length, 0);
    for (const file of files) {
      const fullPath = path.join(gw.stateDir, file);
      const stat = await fs.stat(fullPath);
      assert.equal(stat.mode & 0o777, 0o600);
      const content = await fs.readFile(fullPath, "utf8");
      for (const secret of [code1, code2, body1.token, body2.token]) {
        assert.ok(!file.includes(secret), "filename must not contain plaintext secret");
        assert.ok(!content.includes(secret), "file content must not contain plaintext secret");
      }
    }
  });

  it("rejects expired pairing codes deterministically via both Devices clock and HTTP POST /v1/pair", async () => {
    // 1) Unit/clock-injected check on Devices for exact 10-minute boundary.
    const dir = await makeTempDir("t3talk-clock-");
    let now = 1_700_000_000_000;
    const store = new Devices(dir, () => now);
    const codeA = store.issue("admin");
    now += 10 * 60 * 1000 - 1;
    assert.ok(store.exchange(codeA, "Just In Time", false).token);

    const codeB = store.issue("admin");
    now += 10 * 60 * 1000;
    assert.throws(
      () => store.exchange(codeB, "Expired", false),
      (err: unknown) => err instanceof PublicError && err.status === 401 && err.code === "invalid_code",
    );

    // 2) Full HTTP POST /v1/pair with ticket expired on disk (no wall-clock wait).
    const gw = await startGateway();
    const expiredCode = gw.devices.issue("admin");
    const ticketFile = path.join(gw.stateDir, `pair-${sha256(expiredCode)}.json`);
    await fs.writeFile(ticketFile, JSON.stringify({ expires: Date.now() - 1_000, source: "admin" }), {
      mode: 0o600,
    });

    const res = await httpRequest(gw.listenUrl, "POST", "/v1/pair", {
      json: { code: expiredCode, name: "Expired Phone" },
    });
    assert.equal(res.status, 401);
    assert.equal(res.json().error, "invalid_code");
  });

  it("enforces bearer auth format and isolates revocation to the target device", async () => {
    const gw = await startGateway();
    const devA = await gw.pairAdmin("Device A");
    const devB = await gw.pairAdmin("Device B");

    const badAuthHeaders = [
      undefined,
      "",
      "Basic dXNlcjpwYXNz",
      `Bearer ${devA.token.slice(0, 42)}`,
      `Bearer ${devA.token}x`,
      `Bearer ${"!".repeat(43)}`,
      `Bearer ${"a".repeat(43)}`,
    ];
    for (const auth of badAuthHeaders) {
      const headers: Record<string, string> = auth !== undefined ? { Authorization: auth } : {};
      const res = await httpRequest(gw.listenUrl, "GET", "/v1/bootstrap", { headers });
      assert.equal(res.status, 401);
      assert.equal(res.json().error, "unpaired");
    }

    // Revoke Device A via DELETE /v1/device.
    const rev = await httpRequest(gw.listenUrl, "DELETE", "/v1/device", {
      headers: { Authorization: `Bearer ${devA.token}` },
    });
    assert.equal(rev.status, 200);
    assert.deepEqual(rev.json(), { ok: true });

    // Device A is immediately rejected.
    const afterA = await httpRequest(gw.listenUrl, "GET", "/v1/bootstrap", {
      headers: { Authorization: `Bearer ${devA.token}` },
    });
    assert.equal(afterA.status, 401);
    assert.equal(afterA.json().error, "unpaired");

    // Device B remains authenticated.
    const afterB = await httpRequest(gw.listenUrl, "GET", "/v1/bootstrap", {
      headers: { Authorization: `Bearer ${devB.token}` },
    });
    assert.equal(afterB.status, 200);

    // Revoking an unknown device ID returns false.
    assert.equal(gw.devices.revoke("unknown-device-id"), false);
  });
});

describe("rate limits, single-flight session lock, and client abort", () => {
  it("enforces POST /setup rate limit of 10 per minute", async () => {
    const gw = await startGateway({ env: { TALK_HANDSET_CLAIM: "1" } });
    const headers = {
      "X-Talk-Handset": "verified",
      Origin: new URL(gw.config.baseUrl).origin,
    };
    for (let i = 0; i < 10; i++) {
      const res = await httpRequest(gw.listenUrl, "POST", "/setup", { headers });
      assert.equal(res.status, 200, `setup attempt ${i + 1}`);
    }
    const eleventh = await httpRequest(gw.listenUrl, "POST", "/setup", { headers });
    assert.equal(eleventh.status, 429);
    assert.equal(eleventh.json().error, "slow_down");
  });

  it("enforces POST /v1/pair rate limit of 20 per minute without counting origin-blocked requests", async () => {
    const gw = await startGateway();

    // Origin-blocked probes must fail before hitting the pair rate limiter.
    for (let i = 0; i < 5; i++) {
      const blocked = await httpRequest(gw.listenUrl, "POST", "/v1/pair", {
        headers: { Origin: "https://evil.example" },
        json: { code: "bad", name: "browser" },
      });
      assert.equal(blocked.status, 403);
    }

    for (let i = 0; i < 20; i++) {
      const res = await httpRequest(gw.listenUrl, "POST", "/v1/pair", {
        json: { code: `wrong-${i}`, name: "Phone" },
      });
      assert.equal(res.status, 401, `pair attempt ${i + 1}`);
    }

    const limited = await httpRequest(gw.listenUrl, "POST", "/v1/pair", {
      json: { code: "wrong-21", name: "Phone" },
    });
    assert.equal(limited.status, 429);
    assert.equal(limited.json().error, "slow_down");
  });

  it("enforces POST /v1/session per-device rate limit of 12 per minute", async () => {
    const gw = await startGateway();
    const devA = await gw.pairAdmin("Device A");
    const devB = await gw.pairAdmin("Device B");

    for (let i = 0; i < 12; i++) {
      const res = await httpRequest(gw.listenUrl, "POST", "/v1/session", {
        headers: { Authorization: `Bearer ${devA.token}` },
        json: { sdp: SAMPLE_SDP_OFFER, voice: "cedar" },
      });
      assert.equal(res.status, 201, `session attempt ${i + 1}`);
    }

    const throttledA = await httpRequest(gw.listenUrl, "POST", "/v1/session", {
      headers: { Authorization: `Bearer ${devA.token}` },
      json: { sdp: SAMPLE_SDP_OFFER, voice: "cedar" },
    });
    assert.equal(throttledA.status, 429);
    assert.equal(throttledA.json().error, "slow_down");

    // Device B has its own quota and still succeeds.
    const okB = await httpRequest(gw.listenUrl, "POST", "/v1/session", {
      headers: { Authorization: `Bearer ${devB.token}` },
      json: { sdp: SAMPLE_SDP_OFFER, voice: "cedar" },
    });
    assert.equal(okB.status, 201);
  });

  it("returns 409 connecting for concurrent POST /v1/session on the same device and clears lock on failure", async () => {
    let enteredFirst!: () => void;
    const firstEntered = new Promise<void>((resolve) => {
      enteredFirst = resolve;
    });
    let releaseFirst!: (fail: boolean) => void;
    let calls = 0;

    const gw = await startGateway({
      live: async (liveCfg, _sdp, voice) => {
        calls += 1;
        if (voice === "marin") {
          enteredFirst();
          const shouldFail = await new Promise<boolean>((resolve) => {
            releaseFirst = resolve;
          });
          if (shouldFail) throw new PublicError(502, "live_network", "offline");
        }
        return { sdp: SAMPLE_SDP_ANSWER, mode: liveCfg.mode };
      },
    });
    const devA = await gw.pairAdmin("Device A");
    const devB = await gw.pairAdmin("Device B");

    const inflightA = httpRequest(gw.listenUrl, "POST", "/v1/session", {
      headers: { Authorization: `Bearer ${devA.token}` },
      json: { sdp: SAMPLE_SDP_OFFER, voice: "marin" },
    });
    await firstEntered;

    // Concurrent session from the same device is rejected with 409 connecting.
    const duplicateA = await httpRequest(gw.listenUrl, "POST", "/v1/session", {
      headers: { Authorization: `Bearer ${devA.token}` },
      json: { sdp: SAMPLE_SDP_OFFER, voice: "cedar" },
    });
    assert.equal(duplicateA.status, 409);
    assert.equal(duplicateA.json().error, "connecting");

    // A different device is not blocked by Device A's in-flight call.
    const concurrentB = await httpRequest(gw.listenUrl, "POST", "/v1/session", {
      headers: { Authorization: `Bearer ${devB.token}` },
      json: { sdp: SAMPLE_SDP_OFFER, voice: "cedar" },
    });
    assert.equal(concurrentB.status, 201);

    // Fail the first call and verify the single-flight lock is released.
    releaseFirst(true);
    const failedFirst = await inflightA;
    assert.equal(failedFirst.status, 502);
    assert.equal(failedFirst.json().error, "live_network");

    const retryA = await httpRequest(gw.listenUrl, "POST", "/v1/session", {
      headers: { Authorization: `Bearer ${devA.token}` },
      json: { sdp: SAMPLE_SDP_OFFER, voice: "cedar" },
    });
    assert.equal(retryA.status, 201);
    assert.equal(calls, 3);
  });

  it("aborts the live AbortSignal when the client disconnects mid-session", async () => {
    let entered!: () => void;
    const liveEntered = new Promise<void>((resolve) => {
      entered = resolve;
    });
    let aborted!: () => void;
    const signalAborted = new Promise<void>((resolve) => {
      aborted = resolve;
    });

    const gw = await startGateway({
      live: async (_liveCfg, _sdp, _voice, signal) => {
        entered();
        await new Promise<void>((_resolve, reject) => {
          signal.addEventListener(
            "abort",
            () => {
              aborted();
              reject(new PublicError(502, "live_network", "aborted"));
            },
            { once: true },
          );
        });
        return { sdp: SAMPLE_SDP_ANSWER, mode: "api" };
      },
    });
    const { token } = await gw.pairAdmin();
    const url = new URL("/v1/session", gw.listenUrl);
    const payload = Buffer.from(JSON.stringify({ sdp: SAMPLE_SDP_OFFER, voice: "cedar" }));

    const req = http.request({
      hostname: url.hostname,
      port: Number(url.port),
      path: url.pathname,
      method: "POST",
      headers: {
        Authorization: `Bearer ${token}`,
        "Content-Type": "application/json",
        "Content-Length": String(payload.length),
      },
      agent: false,
    });
    req.on("error", () => {});
    req.write(payload);
    req.end();

    await liveEntered;
    req.destroy();
    await signalAborted;
  });
});

describe("APK download handling", () => {
  it("offers an update rather than pairing again to a linked handset", () => {
    const linked = setupPage("https://talk.example.org", true, true, true);
    assert.ok(linked.includes("Update für Android laden"));
    assert.ok(linked.includes('href="./purpleprompt.apk"'));
    assert.doesNotMatch(linked, /Kopplungslink erstellen|<form|#pair=|t3talk:\/\/pair/);
    const fresh = setupPage("https://talk.example.org", true, true, false);
    assert.match(fresh, /Kopplungslink erstellen/);
    assert.doesNotMatch(fresh, /Update für Android laden/);
  });

  it("serves legacy HEAD and new GET downloads with exact binary content even with browser headers", async () => {
    const dir = await makeTempDir("t3talk-apk-");
    const apkPath = path.join(dir, "sample.apk");
    const apkBytes = Buffer.from([0x50, 0x4b, 0x03, 0x04, 0xde, 0xad, 0xbe, 0xef, 0x00, 0x01]);
    await fs.writeFile(apkPath, apkBytes);

    const gw = await startGateway({ env: { TALK_APK: apkPath } });

    const page = await httpRequest(gw.listenUrl, "GET", "/");
    assert.equal(page.status, 200);
    assert.match(page.text, /href="\.\/purpleprompt\.apk"/);

    const head = await httpRequest(gw.listenUrl, "HEAD", "/t3talk.apk", {
      headers: { "Sec-Fetch-Site": "same-origin" },
    });
    assert.equal(head.status, 200);
    assertSecurityHeaders(head.headers);
    assert.equal(head.headers["content-type"], "application/vnd.android.package-archive");
    assert.equal(head.headers["content-length"], String(apkBytes.length));
    assert.equal(head.headers["content-disposition"], 'attachment; filename="Purple-Prompt.apk"');
    assert.equal(head.body.length, 0);

    const get = await httpRequest(gw.listenUrl, "GET", "/purpleprompt.apk", {
      headers: { "Sec-Fetch-Site": "same-origin" },
    });
    assert.equal(get.status, 200);
    assert.deepEqual(get.body, apkBytes);
  });

  it("does not expose /t3talk.apk when unconfigured and hides filesystem paths when configured path is missing", async () => {
    const unconfigured = await startGateway();
    const unauth = await httpRequest(unconfigured.listenUrl, "GET", "/t3talk.apk");
    assert.equal(unauth.status, 401);
    const { token } = await unconfigured.pairAdmin();
    const auth = await httpRequest(unconfigured.listenUrl, "GET", "/t3talk.apk", {
      headers: { Authorization: `Bearer ${token}` },
    });
    assert.equal(auth.status, 404);

    const missingPath = path.join(await makeTempDir("t3talk-missing-apk-"), "secret-dir", "missing.apk");
    const broken = await startGateway({ env: { TALK_APK: missingPath } });
    const res = await httpRequest(broken.listenUrl, "GET", "/t3talk.apk");
    assert.equal(res.status, 500);
    assert.equal(res.json().error, "internal");
    assert.ok(!res.text.includes(missingPath));
    assert.ok(!res.text.includes("secret-dir"));
  });
});

describe("gateway API routes with fake T3 transport and fake live", () => {
  it("reports the installed release only to paired devices without contacting T3", async () => {
    const transport = new FakeT3Transport();
    const gw = await startGateway({ transport });
    const denied = await httpRequest(gw.listenUrl, "GET", "/v1/version");
    assert.equal(denied.status, 401);
    const { token } = await gw.pairAdmin();
    const res = await httpRequest(gw.listenUrl, "GET", "/v1/version", {
      headers: { Authorization: `Bearer ${token}` },
    });
    assert.equal(res.status, 200);
    assertSecurityHeaders(res.headers);
    const pkg = JSON.parse(await fs.readFile(new URL("../../package.json", import.meta.url), "utf8"));
    assert.deepEqual(res.json(), { version: pkg.version });
    assert.equal(transport.calls.length, 0);
  });

  it("GET /v1/bootstrap paginates projects, filters archived/deleted, exposes capabilities, and tolerates capability errors", async () => {
    const transport = new FakeT3Transport();
    transport.on("t3_project_list", (args) => {
      if (args.cursor === 0) {
        return {
          projects: [
            { id: "proj-1", title: "Alpha" },
            { id: "proj-arch", title: "Archived", archivedAt: "2026-01-01T00:00:00Z" },
          ],
          nextCursor: 1,
        };
      }
      return {
        projects: [{ id: "proj-2", title: "Personal Assistant" }],
        nextCursor: null,
      };
    });

    const gw = await startGateway({ transport, env: { TALK_VOICE: "api", T3_ACCESS: "full-access" } });
    const { token } = await gw.pairAdmin();

    const res = await httpRequest(gw.listenUrl, "GET", "/v1/bootstrap", {
      headers: { Authorization: `Bearer ${token}` },
    });
    assert.equal(res.status, 200);
    assertSecurityHeaders(res.headers);
    const data = res.json<{
      projects: Array<{ id: string; title: string }>;
      models: Array<{ provider: string; model: string; label: string }>;
      defaultProjectId: string;
      mode: string;
      voices: string[];
      access: string;
      version: number;
    }>();
    assert.deepEqual(data.projects, [
      { id: "proj-1", title: "Alpha" },
      { id: "proj-2", title: "Personal Assistant" },
    ]);
    assert.equal(data.defaultProjectId, "proj-2");
    assert.deepEqual(data.models, [
      { provider: "openai", model: "gpt-5.4", label: "GPT-5.4" },
      { provider: "openai", model: "gpt-5.4-mini", label: "gpt-5.4-mini" },
    ]);
    assert.equal(data.mode, "api");
    assert.deepEqual(data.voices, voices.api);
    assert.equal(data.access, "full-access");
    assert.equal(data.version, 1);

    // Tolerates orchestrator_capabilities failure with empty models list.
    const transportNoCaps = new FakeT3Transport();
    transportNoCaps.on("orchestrator_capabilities", () => {
      throw new McpError("unavailable", "down");
    });
    const gw2 = await startGateway({ transport: transportNoCaps, env: { TALK_VOICE: "chatgpt" } });
    const dev2 = await gw2.pairAdmin();
    const res2 = await httpRequest(gw2.listenUrl, "GET", "/v1/bootstrap", {
      headers: { Authorization: `Bearer ${dev2.token}` },
    });
    assert.equal(res2.status, 200);
    assert.deepEqual(res2.json().models, []);
    assert.equal(res2.json().mode, "chatgpt");
    assert.deepEqual(res2.json().voices, voices.chatgpt);
  });

  it("GET /v1/threads lists, deduplicates running threads, searches, paginates, and rejects bad cursors", async () => {
    const transport = new FakeT3Transport();
    transport.on("t3_thread_list", (args) => {
      if (args.statuses) {
        return {
          threads: [
            {
              threadId: "t-sub",
              projectId: "proj-talk",
              title: "Running Subagent",
              model: "gpt-5.4",
              status: "running",
              activeRunId: "r-sub",
              parentThreadId: "t-live",
              pendingBackgroundTasks: [{ description: "sub" }],
            },
            {
              threadId: "t-live",
              projectId: "proj-talk",
              title: "Running Task",
              model: "gpt-5.4",
              status: "running",
              activeRunId: "r-live",
              pendingBackgroundTasks: [{ description: "child" }],
            },
          ],
          nextCursor: null,
          total: 2,
        };
      }
      return {
        threads: [
          {
            threadId: "t-live",
            projectId: "proj-talk",
            title: "Running Task",
            model: "gpt-5.4",
            status: "running",
            activeRunId: "r-live",
            pendingBackgroundTasks: [{ description: "child" }],
          },
          {
            threadId: "t-done",
            projectId: "proj-default",
            title: "Done Task",
            model: "gpt-5.4",
            status: "completed",
            latestRunId: "r-done",
          },
        ],
        nextCursor: 40,
        total: 2,
      };
    });
    transport.on("t3_thread_search", (args) => {
      assert.equal(args.query, "migration");
      assert.equal(args.projectId, "proj-talk");
      return {
        matches: [
          {
            threadId: "t-match",
            projectId: "proj-talk",
            title: "DB migration",
            model: "gpt-5.4",
            status: "",
          },
        ],
      };
    });

    const gw = await startGateway({ transport });
    const { token } = await gw.pairAdmin();
    const headers = { Authorization: `Bearer ${token}` };

    const listRes = await httpRequest(gw.listenUrl, "GET", "/v1/threads", { headers });
    assert.equal(listRes.status, 200);
    const listBody = listRes.json<{
      threads: Array<{ id: string; project: string; children: number }>;
      nextCursor: number | null;
      activeCount: number;
      subagentCount: number;
      waitingCount: number;
    }>();
    assert.deepEqual(
      listBody.threads.map((t) => t.id),
      ["t-sub", "t-live", "t-done"],
    );
    assert.equal(listBody.threads[0].project, "Purple Prompt");
    assert.equal(listBody.threads[0].children, 1);
    assert.equal(listBody.threads[1].children, 1);
    assert.equal(listBody.activeCount, 1);
    assert.equal(listBody.subagentCount, 1);
    assert.equal(listBody.waitingCount, 0);
    assert.equal(listBody.nextCursor, 40);

    const searchRes = await httpRequest(gw.listenUrl, "GET", "/v1/threads?q=migration&project=proj-talk", { headers });
    assert.equal(searchRes.status, 200);
    const searchBody = searchRes.json<{ threads: Array<{ id: string; status: string }>; nextCursor: null }>();
    assert.equal(searchBody.threads.length, 1);
    assert.equal(searchBody.threads[0].id, "t-match");
    assert.equal(searchBody.threads[0].status, "found");
    assert.equal(searchBody.nextCursor, null);

    // Cursor > 0 does not run a second live-status query.
    const callsBefore = transport.calls.length;
    const page2 = await httpRequest(gw.listenUrl, "GET", "/v1/threads?cursor=40&project=proj-talk", { headers });
    assert.equal(page2.status, 200);
    const listCallsAfter = transport.calls.slice(callsBefore).filter((c) => c.name === "t3_thread_list");
    assert.equal(listCallsAfter.length, 1);
    assert.equal(listCallsAfter[0].args.cursor, 40);
    assert.equal(listCallsAfter[0].args.projectId, "proj-talk");
    assert.equal(listCallsAfter[0].args.allProjects, false);

    const previous = transport.calls.length;
    const archive = await httpRequest(gw.listenUrl, "GET", "/v1/threads?settled=1", { headers });
    assert.equal(archive.status, 200);
    const archiveCalls = transport.calls.slice(previous).filter(c => c.name === "t3_thread_list");
    assert.equal(archiveCalls.length, 1);
    assert.equal(archiveCalls[0].args.settled, true);
    assert.equal(archiveCalls[0].args.statuses, undefined);
    await httpRequest(gw.listenUrl, "GET", "/v1/threads?settled=0&cursor=40", { headers });
    assert.equal(transport.calls.at(-1)?.args.settled, false);
    for (const path of ["/v1/threads?settled=truthy", "/v1/thread?id=x&known=bogus"]) {
      assert.equal((await httpRequest(gw.listenUrl, "GET", path, { headers })).status, 400);
    }

    for (const badCursor of ["-1", "1.5", "abc", "99999999999999999999"]) {
      const bad = await httpRequest(gw.listenUrl, "GET", `/v1/threads?cursor=${badCursor}`, { headers });
      assert.equal(bad.status, 400);
      assert.equal(bad.json().error, "bad_input");
    }
  });

  it("GET /v1/thread returns detail, pending questions, and full markdown answers", async () => {
    const transport = new FakeT3Transport();
    transport.on("t3_thread_read", (args) => {
      if (args.view === "messages") {
        return {
          thread: {
            threadId: "t-1",
            projectId: "proj-talk",
            title: "Build Check",
            model: "gpt-5.4",
            status: "waiting",
            latestRunId: "r-1",
            pendingRequestCount: 1,
          },
          items: [
            {
              type: "assistant_message",
              text: "Siehe [Report](https://example.test/r) und ![img](x.png).",
              status: "completed",
              runId: "r-1",
              position: 2,
            },
          ],
          recentRuns: [{ runId: "r-1", model: "gpt-5.4", executedModel: "gpt-5.4-fast", status: "waiting" }],
        };
      }
      return {
        thread: {
          threadId: "t-1",
          projectId: "proj-talk",
          title: "Build Check",
          model: "gpt-5.4",
          status: "waiting",
          latestRunId: "r-1",
          pendingRequestCount: 1,
        },
        items: [
          { type: "command_execution", title: "npm test", status: "completed", runId: "r-1", position: 1 },
        ],
        recentRuns: [{ runId: "r-1", model: "gpt-5.4", executedModel: "gpt-5.4-fast", status: "waiting" }],
      };
    });
    transport.on("t3_pending_request", (args) => {
      if (args.action === "list") return { requestIds: ["req-q1"] };
      return {
        requestId: "req-q1",
        questions: [
          {
            id: "q1",
            question: "Tests starten?",
            options: [{ label: "Ja" }, { label: "Nein" }],
          },
        ],
      };
    });

    const gw = await startGateway({ transport });
    const { token } = await gw.pairAdmin();
    const headers = { Authorization: `Bearer ${token}` };

    const missingId = await httpRequest(gw.listenUrl, "GET", "/v1/thread", { headers });
    assert.equal(missingId.status, 400);
    assert.equal(missingId.json().error, "bad_input");

    const res = await httpRequest(gw.listenUrl, "GET", "/v1/thread?id=t-1&full=1", { headers });
    assert.equal(res.status, 200);
    const detail = res.json<{
      id: string;
      model: string;
      waiting: boolean;
      question: string;
      text: string;
      answer: string;
      activity: Array<{ kind: string; text: string }>;
    }>();
    assert.equal(detail.id, "t-1");
    assert.equal(detail.model, "gpt-5.4-fast");
    assert.equal(detail.waiting, true);
    assert.equal(detail.question, "Tests starten? Ja oder Nein?");
    assert.equal(detail.text, "Tests starten? Ja oder Nein?");
    assert.equal(detail.answer, "Siehe [Report](https://example.test/r) und ![img](x.png).");
    assert.equal(detail.activity.length, 1);
    assert.equal(detail.activity[0].kind, "command_execution");
  });

  it("keeps verified per-device main thread references, replaces without deletion and revokes them", async () => {
    const gw = await startGateway();
    const a = await gw.pairAdmin("Test A");
    const b = await gw.pairAdmin("Test B");
    const projectId = "proj-talk";
    const threadId = "existing";
    gw.transport.on("t3_thread_read", args => ({ thread: {
      threadId: args.threadId, projectId, title: "Test", status: "completed",
      archivedAt: args.threadId === "archive" ? "2026-03-16" : null,
      parentThreadId: args.threadId === "child" ? "parent" : null,
    }, items: [], recentRuns: [] }));
    const headers = { Authorization: "Bearer " + a.token };
    const bind = (json: Record<string, unknown>) => httpRequest(gw.listenUrl, "POST", "/v1/main-thread", { headers, json });
    const read = async (token: string) => (await httpRequest(gw.listenUrl, "GET", "/v1/bootstrap",
      {headers: { Authorization: "Bearer " + token }})).json().mainThreads;
    assert.equal((await httpRequest(gw.listenUrl, "POST", "/v1/main-thread", { json: {projectId,threadId} })).status, 401);
    assert.deepEqual(await read(a.token), []);
    assert.equal((await bind({projectId, threadId})).status, 200);
    assert.equal((await bind({projectId})).status, 400);
    assert.equal((await bind({projectId:"proj-default",threadId})).status, 409);
    assert.equal((await bind({projectId,threadId:"archive"})).status, 409);
    assert.equal((await bind({projectId,threadId:"child"})).status, 409);
    assert.deepEqual(await read(a.token), [{ projectId, threadId }]);
    assert.deepEqual(await read(b.token), []);
    const file = (await fs.readdir(gw.stateDir)).find(x => x.startsWith("mains-"))!;
    const bindingPath = path.join(gw.stateDir, file);
    assert.equal((await fs.stat(bindingPath)).mode & 0o777, 0o600);
    assert.deepEqual(JSON.parse(await fs.readFile(bindingPath, "utf8")), [{ projectId, threadId }]);
    assert.equal((await bind({projectId,threadId:null})).status, 200);
    assert.deepEqual(await read(a.token), []);
    assert.equal((await bind({projectId,threadId})).status, 200);
    assert.equal((await httpRequest(gw.listenUrl,"DELETE","/v1/device",{headers})).status,200);
    assert.ok(!(await fs.readdir(gw.stateDir)).includes(file));
    assert.ok(!gw.transport.calls.some(c => ["t3_thread_organize", "t3_thread_interrupt", "t3_thread_launch"].includes(c.name)));
  });

  it("POST /v1/dispatch launches, deduplicates retries, routes continuations/interrupts, and validates inputs", async () => {
    const transport = new FakeT3Transport();
    let launchCount = 0;
    transport.on("t3_thread_launch", (args) => {
      launchCount += 1;
      return { threadId: `thread-${launchCount}`, runId: `run-${launchCount}`, echoProject: args.projectId };
    });
    transport.on("t3_thread_read", () => ({
      thread: {
        threadId: "thread-1",
        projectId: "proj-talk",
        title: "Purple Prompt",
        model: "gpt-5.4",
        status: "running",
        activeRunId: "run-1",
        pendingRequestCount: 0,
      },
      items: [],
      recentRuns: [],
    }));

    const gw = await startGateway({ transport });
    const devA = await gw.pairAdmin("Device A");
    const devB = await gw.pairAdmin("Device B");
    const authA = { Authorization: `Bearer ${devA.token}` };
    const authB = { Authorization: `Bearer ${devB.token}` };

    // Launch with spoken project resolution (auto -> Purple Prompt) + explicit model/provider.
    const launchPayload = {
      sessionId: "sess-1",
      requestId: "req-1",
      projectId: "auto",
      message: "Prüfe bitte die Tests in Purple Prompt",
      model: "gpt-5.4",
      provider: "openai",
    };
    const r1 = await httpRequest(gw.listenUrl, "POST", "/v1/dispatch", { headers: authA, json: launchPayload });
    assert.equal(r1.status, 200);
    assert.equal(r1.json().threadId, "thread-1");
    assert.equal(r1.json().projectId, "proj-talk");
    assert.equal(r1.json().watching, true);
    assert.equal(launchCount, 1);

    // Retry with identical (device, requestId) returns deduplicated receipt without re-launching.
    const r1Retry = await httpRequest(gw.listenUrl, "POST", "/v1/dispatch", { headers: authA, json: launchPayload });
    assert.equal(r1Retry.status, 200);
    assert.deepEqual(r1Retry.json(), r1.json());
    assert.equal(launchCount, 1);

    // Different device with same requestId is NOT collapsed with Device A's receipt.
    const r1OtherDev = await httpRequest(gw.listenUrl, "POST", "/v1/dispatch", { headers: authB, json: launchPayload });
    assert.equal(r1OtherDev.status, 200);
    assert.equal(r1OtherDev.json().threadId, "thread-2");
    assert.equal(launchCount, 2);

    // Continuation message in the same session routes to t3_thread_send on the focused thread.
    const cont = await httpRequest(gw.listenUrl, "POST", "/v1/dispatch", {
      headers: authA,
      json: {
        sessionId: "sess-1",
        requestId: "req-2",
        projectId: "auto",
        message: "Und zeig danach die Zusammenfassung",
      },
    });
    assert.equal(cont.status, 200);
    assert.equal(cont.json().threadId, "thread-1");
    assert.equal(cont.json().runId, "run-2");
    assert.equal(transport.calls.filter((c) => c.name === "t3_thread_send").length, 1);

    // Project list query is answered directly without launching a thread.
    const listProjects = await httpRequest(gw.listenUrl, "POST", "/v1/dispatch", {
      headers: authA,
      json: {
        sessionId: "sess-1",
        requestId: "req-3",
        projectId: "auto",
        message: "Welche Projekte gibt es?",
      },
    });
    assert.equal(listProjects.status, 200);
    assert.equal(listProjects.json().watching, false);
    assert.match(String(listProjects.json().text), /Personal Assistant/);
    assert.match(String(listProjects.json().text), /Purple Prompt/);

    // Explicit POST /v1/interrupt forwards threadId, requestId, runId, stop: true.
    const stopRes = await httpRequest(gw.listenUrl, "POST", "/v1/interrupt", {
      headers: authA,
      json: { threadId: "thread-1", requestId: "stop-1", runId: "run-2" },
    });
    assert.equal(stopRes.status, 200);
    assert.deepEqual(stopRes.json(), { status: "interrupt_requested" });
    const interruptCall = transport.calls.find((c) => c.name === "t3_thread_interrupt");
    assert.deepEqual(interruptCall?.args, {
      threadId: "thread-1",
      runId: "run-2",
      clientRequestId: "stop-1",
      stop: true,
    });

    // Validation failures: model without provider, unavailable model, unknown projectId.
    const noProvider = await httpRequest(gw.listenUrl, "POST", "/v1/dispatch", {
      headers: authA,
      json: {
        sessionId: "sess-1",
        requestId: "req-bad-1",
        projectId: "auto",
        message: "Neuer Auftrag",
        model: "gpt-5.4",
      },
    });
    assert.equal(noProvider.status, 400);
    assert.equal(noProvider.json().error, "bad_input");

    const badModel = await httpRequest(gw.listenUrl, "POST", "/v1/dispatch", {
      headers: authA,
      json: {
        sessionId: "sess-1",
        requestId: "req-bad-2",
        projectId: "auto",
        message: "Neuer Auftrag",
        newThread: true,
        model: "nonexistent-model",
        provider: "openai",
      },
    });
    assert.equal(badModel.status, 400);
    assert.equal(badModel.json().error, "bad_input");

    const badProject = await httpRequest(gw.listenUrl, "POST", "/v1/dispatch", {
      headers: authA,
      json: {
        sessionId: "sess-1",
        requestId: "req-bad-3",
        projectId: "proj-does-not-exist",
        message: "Hallo",
      },
    });
    assert.equal(badProject.status, 400);
    assert.equal(badProject.json().error, "bad_input");

    // Failed dispatch does not poison idempotency receipt; retry succeeds once upstream recovers.
    let failOnce = true;
    transport.on("t3_thread_launch", () => {
      if (failOnce) {
        failOnce = false;
        throw new McpError("unavailable", "transient");
      }
      launchCount += 1;
      return { threadId: `thread-${launchCount}`, runId: `run-${launchCount}` };
    });
    const retryPayload = {
      sessionId: "sess-retry",
      requestId: "req-flaky-1",
      projectId: "proj-default",
      message: "Starte Analyse",
      newThread: true,
    };
    const failedDispatch = await httpRequest(gw.listenUrl, "POST", "/v1/dispatch", {
      headers: authA,
      json: retryPayload,
    });
    assert.equal(failedDispatch.status, 502);
    assert.equal(failedDispatch.json().error, "t3_unavailable");

    const recoveredDispatch = await httpRequest(gw.listenUrl, "POST", "/v1/dispatch", {
      headers: authA,
      json: retryPayload,
    });
    assert.equal(recoveredDispatch.status, 200);
    assert.equal(recoveredDispatch.json().threadId, "thread-3");

    // Direct answer to a waiting thread routes to t3_pending_request respond.
    let answeredPayload: Record<string, unknown> | undefined;
    transport.on("t3_thread_read", () => ({
      thread: {
        threadId: "thread-wait",
        projectId: "proj-talk",
        title: "Waiting Thread",
        model: "gpt-5.4",
        status: "waiting",
        activeRunId: "run-wait",
        pendingRequestCount: 1,
      },
      items: [],
      recentRuns: [],
    }));
    transport.on("t3_pending_request", (args) => {
      if (args.action === "list") return { requestIds: ["pr-1"] };
      if (args.action === "read") {
        return {
          requestId: "pr-1",
          questions: [{ id: "confirm", question: "Weiter?", options: [{ label: "Ja", value: "yes" }] }],
        };
      }
      answeredPayload = args;
      return { ok: true };
    });
    const answerRes = await httpRequest(gw.listenUrl, "POST", "/v1/dispatch", {
      headers: authA,
      json: {
        sessionId: "sess-wait",
        requestId: "req-answer-1",
        projectId: "proj-talk",
        threadId: "thread-wait",
        message: "ja",
      },
    });
    assert.equal(answerRes.status, 200);
    assert.equal(answerRes.json().watching, true);
    assert.deepEqual(answeredPayload, {
      threadId: "thread-wait",
      requestId: "pr-1",
      action: "respond",
      answers: { confirm: "yes" },
    });
  });

  it("POST /v1/session forwards offer SDP and voice and rejects invalid input", async () => {
    const gw = await startGateway();
    const { token } = await gw.pairAdmin();
    const headers = { Authorization: `Bearer ${token}` };

    const ok = await httpRequest(gw.listenUrl, "POST", "/v1/session", {
      headers,
      json: { sdp: SAMPLE_SDP_OFFER, voice: "cedar" },
    });
    assert.equal(ok.status, 201);
    assert.deepEqual(ok.json(), { sdp: SAMPLE_SDP_ANSWER, mode: "api" });
    assert.equal(gw.liveCalls.length, 1);
    assert.equal(gw.liveCalls[0].sdp, SAMPLE_SDP_OFFER);
    assert.equal(gw.liveCalls[0].voice, "cedar");

    const badSdp = await httpRequest(gw.listenUrl, "POST", "/v1/session", {
      headers,
      json: { sdp: 123, voice: "cedar" },
    });
    assert.equal(badSdp.status, 400);
    assert.equal(badSdp.json().error, "bad_input");

    const badVoice = await httpRequest(gw.listenUrl, "POST", "/v1/session", {
      headers,
      json: { sdp: SAMPLE_SDP_OFFER, voice: "   " },
    });
    assert.equal(badVoice.status, 400);
    assert.equal(badVoice.json().error, "bad_input");
  });
});

describe("body validation, error mapping, and no-secret-echo guarantees", () => {
  it("enforces JSON content-type, valid object bodies, and 100 KiB payload limit", async () => {
    const gw = await startGateway();
    const { token } = await gw.pairAdmin();
    const auth = { Authorization: `Bearer ${token}` };

    const wrongCt = await httpRequest(gw.listenUrl, "POST", "/v1/pair", {
      headers: { "Content-Type": "text/plain" },
      body: JSON.stringify({ code: "abc", name: "Phone" }),
    });
    assert.equal(wrongCt.status, 400);
    assert.equal(wrongCt.json().error, "bad_input");

    for (const raw of ["{bad json", "[]", "null", '"string"']) {
      const res = await httpRequest(gw.listenUrl, "POST", "/v1/pair", {
        headers: { "Content-Type": "application/json; charset=utf-8" },
        body: raw,
      });
      assert.equal(res.status, 400);
      assert.equal(res.json().error, "bad_input");
    }

    const oversized = JSON.stringify({
      sessionId: "s1",
      requestId: "r1",
      projectId: "auto",
      message: "a".repeat(101 * 1024),
    });
    const tooLarge = await httpRequest(gw.listenUrl, "POST", "/v1/dispatch", {
      headers: { ...auth, "Content-Type": "application/json" },
      body: oversized,
    });
    assert.equal(tooLarge.status, 413);
    assert.equal(tooLarge.json().error, "size");
  });

  it("maps every McpError code to 502 t3_<code> and unexpected errors to 500 internal without echoing secrets", async () => {
    const codes: McpErrorCode[] = [
      "auth",
      "forbidden",
      "not_found",
      "timeout",
      "aborted",
      "unavailable",
      "invalid_request",
      "tool_error",
    ];
    const logged: string[] = [];
    const origError = console.error;
    console.error = (...args: unknown[]) => {
      logged.push(args.map(String).join(" "));
    };

    try {
      for (const code of codes) {
        const transport = new FakeT3Transport();
        transport.on("t3_project_list", () => {
          throw new McpError(
            code,
            `Upstream failure ${SECRET_OPENAI_KEY} ${SECRET_MCP_TOKEN} /var/private/secret`,
          );
        });
        const gw = await startGateway({ transport });
        const { token } = await gw.pairAdmin();
        const res = await httpRequest(gw.listenUrl, "GET", "/v1/bootstrap", {
          headers: { Authorization: `Bearer ${token}` },
        });
        assert.equal(res.status, 502);
        assertSecurityHeaders(res.headers);
        assert.equal(res.json().error, `t3_${code}`);
        assert.ok(!res.text.includes(SECRET_OPENAI_KEY));
        assert.ok(!res.text.includes(SECRET_MCP_TOKEN));
        assert.ok(!res.text.includes(token));
        assert.ok(!res.text.includes("/var/private/secret"));
      }

      // Unexpected Error -> 500 internal, zero secret/stack echo in HTTP body or console.error.
      const boomTransport = new FakeT3Transport();
      boomTransport.on("t3_project_list", () => {
        throw new Error(`Boom! Bearer ${SECRET_OPENAI_KEY} ${SECRET_MCP_TOKEN}`);
      });
      const boomGw = await startGateway({ transport: boomTransport });
      const boomDev = await boomGw.pairAdmin();
      const boomRes = await httpRequest(boomGw.listenUrl, "GET", "/v1/bootstrap", {
        headers: { Authorization: `Bearer ${boomDev.token}` },
      });
      assert.equal(boomRes.status, 500);
      assert.equal(boomRes.json().error, "internal");
      assert.ok(!boomRes.text.includes(SECRET_OPENAI_KEY));
      assert.ok(!boomRes.text.includes(SECRET_MCP_TOKEN));
      assert.ok(!boomRes.text.includes(boomDev.token));
      assert.ok(!boomRes.text.includes("Boom!"));

      // Empty project list -> 503 no_projects.
      const emptyTransport = new FakeT3Transport();
      emptyTransport.on("t3_project_list", () => ({ projects: [], nextCursor: null }));
      const emptyGw = await startGateway({ transport: emptyTransport });
      const emptyDev = await emptyGw.pairAdmin();
      const emptyRes = await httpRequest(emptyGw.listenUrl, "GET", "/v1/bootstrap", {
        headers: { Authorization: `Bearer ${emptyDev.token}` },
      });
      assert.equal(emptyRes.status, 503);
      assert.equal(emptyRes.json().error, "no_projects");

      // Normal responses also never leak secrets.
      const normalGw = await startGateway();
      const normalDev = await normalGw.pairAdmin();
      for (const [method, urlPath, headers, json] of [
        ["GET", "/", {}, undefined],
        ["GET", "/healthz", {}, undefined],
        ["GET", "/v1/bootstrap", { Authorization: `Bearer ${normalDev.token}` }, undefined],
        [
          "POST",
          "/v1/session",
          { Authorization: `Bearer ${normalDev.token}` },
          { sdp: SAMPLE_SDP_OFFER, voice: "cedar" },
        ],
      ] as Array<[string, string, Record<string, string>, unknown]>) {
        const res = await httpRequest(normalGw.listenUrl, method, urlPath, { headers, json });
        const serializedHeaders = JSON.stringify(res.headers);
        for (const secret of [SECRET_OPENAI_KEY, SECRET_MCP_TOKEN, normalDev.token]) {
          assert.ok(!res.text.includes(secret), `${method} ${urlPath} body leaked secret`);
          assert.ok(!serializedHeaders.includes(secret), `${method} ${urlPath} headers leaked secret`);
        }
      }

      // Server error logs never contain secrets either.
      const allLogs = logged.join("\n");
      assert.ok(!allLogs.includes(SECRET_OPENAI_KEY));
      assert.ok(!allLogs.includes(SECRET_MCP_TOKEN));
    } finally {
      console.error = origError;
    }
  });
});

describe("Reading and observing a voice job", () => {
  it("keeps the original Markdown out of speech and delivers message pages plus continuations to a paired phone", async () => {
    const transport = new FakeT3Transport();
    const heading = "## Kalender\n\n**Zwei** Termine · [Agenda](https://example.test/a)\n\n";
    const text = heading + "```json\n" + "1".repeat(19930);
    const tail = "\n```\n\nErledigt.";
    const item = { type: "assistant_message", itemId: "a1", runId: "r1", text, position: 13,
      textTruncated: true, nextTextOffset: text.length };
    const tool = { type: "command_execution", itemId: "b2", position: 14, runId: "r1", text: "ignored tool payload" };
    const user = { type: "user_message", itemId: "u", position: 12, runId: "r1", text: "Zeig meinen Kalender" };
    transport.on("t3_thread_read", args => {
      assert.equal(args.threadId, "t");
      const lines = args.itemId ? [{ ...item, text: tail, textTruncated: false }] : [user, item, tool];
      return {
        thread: { threadId: "t", title: "Termine", status: "completed", latestRunId: "r1", projectId: "proj-talk" },
        recentRuns: [{ runId: "r1", model: "test", status: "completed" }],
        items: lines, earlierPosition: 12, hasMore: false,
      };
    });
    const gw = await startGateway({ transport });
    const {token} = await gw.pairAdmin();
    const headers = {Authorization: "Bearer " + token};
    const get = (s: string) => httpRequest(gw.listenUrl, "GET", "/v1/" + s, {headers});
    assert.equal((await httpRequest(gw.listenUrl, "GET", "/v1/messages?id=t")).status, 401);
    const detail = (await get("thread?id=t&full=1")).json();
    assert.equal(detail.history, true);
    assert.equal(detail.answer, text);
    assert.equal(detail.answerId, "a1");
    assert.equal(detail.answerNext, text.length);
    assert.equal((detail.activity as Array<{text: string}>)[0].text, text);
    assert.match(String(detail.text), /^Kalender Zwei Termine · Agenda/);
    const spoken = (await get("thread?id=t&waitMs=1200")).json();
    assert.equal(spoken.answer, undefined);
    assert.doesNotMatch(JSON.stringify(spoken), /ignored tool payload|example\.test\/a|\*\*|##|```/);
    const history = (await get("messages?id=t")).json();
    assert.equal(history.earlier, 12);
    assert.deepEqual(history.messages, [
      {id:"u", position:12, runId:"r1", user:true, text:user.text, next:null},
      {id:"a1", position:13, runId:"r1", user:false, text, next:text.length},
    ]);
    const next = await get("messages?id=t&item=a1&offset=" + text.length);
    assert.deepEqual(next.json().messages, [{id:"a1", position:13, runId:"r1", user:false, text:tail, next:null}]);
    assert.equal(next.json().earlier, null);
    assert.equal(transport.calls.at(-1)?.args.textOffset, text.length);
    await get("messages?id=t&before=12");
    assert.equal(transport.calls.at(-1)?.args.beforePosition, 12);
    for (const bad of ["messages", "messages?id=t&before=-1", "messages?id=t&item=a1", "messages?id=t&offset=0",
      "messages?id=t&item=a1&offset=1&before=4", "thread?id=t&waitMs=5001", "thread?id=t&waitMs=0.1",
      "thread?id=t&waitMs=no"]) assert.equal((await get(bad)).status, 400, bad);
  });

  it("refreshes the catalog on demand and refuses a cached access mode when the server has changed", async () => {
    const gw = await startGateway();
    const {token} = await gw.pairAdmin();
    const headers = {Authorization: "Bearer " + token};
    for (const path of ["/v1/bootstrap", "/v1/bootstrap", "/v1/bootstrap?fresh=1"]) {
      const result = await httpRequest(gw.listenUrl, "GET", path, {headers});
      assert.equal(result.status, 200);
    }
    assert.equal(gw.transport.calls.filter(c=>c.name === "t3_project_list").length, 2);
    const result = await httpRequest(gw.listenUrl, "POST", "/v1/session", {headers, json: {
      mode: "chatgpt", sdp: SAMPLE_SDP_OFFER, voice: "default",
    }});
    assert.equal(result.status, 409);
    assert.equal(result.json().error, "voice_mode");
    assert.equal(gw.liveCalls.length, 0);
  });

  it("exposes defaultEffort & project defaultModel on /v1/bootstrap and forwards defaultEffort on /v1/dispatch", async () => {
    const transport = new FakeT3Transport();
    transport.on("t3_project_list", () => ({
      projects: [{
        id: "proj-1",
        title: "Personal Assistant",
        defaultModelSelection: {
          instanceId: "antigravity",
          model: "gemini-4-neon",
          options: [{ id: "thought_level", value: "medium" }],
        },
      }],
      nextCursor: null,
    }));
    transport.on("orchestrator_capabilities", () => ({
      providers: [{
        providerInstanceId: "antigravity",
        canRunChildTask: true,
        models: [{
          id: "gemini-4-neon",
          label: "Gemini Neon",
          options: [{ id: "thought_level", values: ["low", "medium", "high", "xhigh"], default: "high" }],
        }],
      }],
    }));

    const gw = await startGateway({ transport, env: { T3_EFFORT: "lowest" } });
    const { token } = await gw.pairAdmin();
    const headers = { Authorization: `Bearer ${token}` };

    const boot = await httpRequest(gw.listenUrl, "GET", "/v1/bootstrap", { headers });
    assert.equal(boot.status, 200);
    const bootData = boot.json<{
      defaultEffort: boolean;
      serverEffort: string;
      projects: Array<{ id: string; defaultModel?: { provider: string; model: string; options?: Record<string, unknown> } }>;
    }>();
    assert.equal(bootData.defaultEffort, true);
    assert.equal(bootData.serverEffort, "lowest");
    assert.deepEqual(bootData.projects[0].defaultModel, {
      provider: "antigravity",
      model: "gemini-4-neon",
      options: { thought_level: "medium" },
    });

    const dispatched = await httpRequest(gw.listenUrl, "POST", "/v1/dispatch", {
      headers,
      json: {
        sessionId: "sess-effort",
        requestId: "req-effort-1",
        projectId: "proj-1",
        message: "Notiere bitte Milch auf der Einkaufsliste.",
        defaultEffort: "lowest",
        threadMode: "side",
      },
    });
    assert.equal(dispatched.status, 200);
    const launch = transport.calls.find(c => c.name === "t3_thread_launch")!;
    assert.deepEqual(launch.args.modelSelection, {
      instanceId: "antigravity",
      provider: "antigravity",
      model: "gemini-4-neon",
      options: { thought_level: "low" },
    });

    const bad = await httpRequest(gw.listenUrl, "POST", "/v1/dispatch", {
      headers,
      json: {
        sessionId: "sess-effort",
        requestId: "req-effort-bad",
        projectId: "proj-1",
        message: "Test",
        defaultEffort: 123,
      },
    });
    assert.equal(bad.status, 400);
    assert.equal(bad.json().error, "bad_input");
  });
});
