import { createServer, type IncomingMessage, type ServerResponse } from "node:http";
import { randomBytes } from "node:crypto";
import { createReadStream, readFileSync, statSync } from "node:fs";
import { pipeline } from "node:stream/promises";
import { type Config } from "./config.js";
import { Devices } from "./devices.js";
import { invalid, PublicError, value } from "./errors.js";
import { cameraFrame, describeFrame } from "./video.js";
import { createCall, prepareConnection, voiceList, voices } from "./live.js";
import { liveModels, speechOptions, spokenLanguage } from "./speech.js";
import { McpClient, McpError } from "./mcp.js";
import { setupPage } from "./setup.js";
import { installerPage, pairScriptHash } from "./pair-page.js";
import { T3, type Command } from "./t3.js";

// Both the installer and the portable kit place package.json next to dist/.
const serviceVersion: string = JSON.parse(readFileSync(new URL("../../package.json", import.meta.url), "utf8")).version;

function json(res: ServerResponse, body: unknown, status = 200) {
  res.writeHead(status, { "Content-Type": "application/json; charset=utf-8" });
  res.end(JSON.stringify(body));
}
async function body(req: IncomingMessage, maxBytes = 100 * 1024) {
  if (!/^application\/json\b/i.test(String(req.headers["content-type"]))) invalid();
  const data = [];
  let size = 0;
  for await (const chunk of req) {
    size += chunk.length;
    if (size > maxBytes) throw new PublicError(413, "size", "Die Anfrage ist zu lang.");
    data.push(chunk);
  }
  let obj;
  try { obj = JSON.parse(Buffer.concat(data).toString("utf8")); } catch { invalid(); }
  if (!obj || typeof obj !== "object" || Array.isArray(obj)) invalid();
  return obj as Record<string, unknown>;
}

class Throttle {
  private hits = new Map<string, number[]>();
  check(key: string, count: number) {
    const now = Date.now();
    const arr = (this.hits.get(key) || []).filter(t => t > now - 60000);
    if (arr.length >= count) throw new PublicError(429, "slow_down", "Bitte in einer Minute erneut versuchen.");
    this.hits.set(key, [...arr, now]);
  }
}
function endpointError(e: unknown) {
  if (e instanceof PublicError) return e;
  if (e instanceof McpError) {
    const messages = {
      auth: "T3-Anmeldung fehlgeschlagen. Den MCP-Zugang auf dem Server prüfen.",
      forbidden: "T3 erlaubt diese Aktion mit dem aktuellen Zugang nicht.",
      not_found: "T3 findet dieses Projekt oder diesen Thread nicht.",
      timeout: "T3 antwortet gerade nicht. Den Auftragsstatus prüfen.",
      aborted: "Anfrage abgebrochen.", unavailable: "T3 Code ist nicht erreichbar.",
      invalid_request: "T3 konnte die Anfrage nicht verarbeiten.", tool_error: "T3 konnte den Auftrag nicht ausführen.",
    };
    return new PublicError(502, "t3_" + e.code, messages[e.code]);
  }
  return new PublicError(500, "internal", "Auf dem Server ist ein Fehler aufgetreten.");
}

export function gateway(config: Config, t3 = new T3(new McpClient(config.mcp), config), live = createCall,
    describe = describeFrame, prepare = prepareConnection) {
  const devices = new Devices(config.stateDir);
  // Public, per-process identifier. The installer uses it to detect a misrouted HTTPS proxy.
  const instance = randomBytes(16).toString("hex");
  const throttle = new Throttle();
  const starting = new Set<string>();
  const preparing = new Set<string>();
  const instantConnect = config.prewarm && config.live.mode === "api" && !!config.live.apiKey;
  const inspecting = new Set<string>();
  const origin = new URL(config.baseUrl).origin;
  const setupForms = new Map<string, number>();
  function formCode() {
    const now = Date.now();
    for (const [key, expires] of setupForms) if (expires < now) setupForms.delete(key);
    if (setupForms.size > 64) setupForms.clear();
    const key = randomBytes(24).toString("base64url");
    setupForms.set(key, now + 30 * 60_000);
    return key;
  }
  async function sameSite(req: IncomingMessage) {
    if (req.headers.origin === origin) return true;
    if (req.headers.origin && req.headers.origin !== "null") return false;
    // A privacy-oriented browser may redact Origin on a form submission.
    if (req.headers["sec-fetch-site"] === "same-origin") return true;
    if (req.headers["sec-fetch-site"] === "cross-site" ||
        !req.headers["content-type"]?.startsWith("application/x-www-form-urlencoded")) return false;
    let body = "";
    for await (const chunk of req) {
      body += chunk;
      if (body.length > 512) return false;
    }
    const key = new URLSearchParams(body).get("form") || "";
    const expires = setupForms.get(key);
    setupForms.delete(key);
    return expires != null && expires > Date.now();
  }
  async function handle(req: IncomingMessage, res: ServerResponse) {
    res.setHeader("Cache-Control", "no-store");
    res.setHeader("Referrer-Policy", "no-referrer");
    res.setHeader("X-Content-Type-Options", "nosniff");
    res.setHeader("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'; form-action 'self'; base-uri 'none'");
    const url = new URL(req.url || "/", "http://localhost");
    const route = req.method + " " + url.pathname;
    const handset = config.handsetClaim && req.headers["x-talk-handset"] === config.handsetProof;
    if (route === "GET /healthz") {
      res.setHeader("X-T3-Talk-Instance", instance);
      return json(res, { ok: true });
    }
    if (!handset && (route === "GET /" || route === "GET /setup")) {
      res.setHeader("Content-Security-Policy", res.getHeader("Content-Security-Policy") +
        "; script-src '" + pairScriptHash + "'; object-src 'none'");
      res.writeHead(200, { "Content-Type": "text/html; charset=utf-8", Vary: "Accept-Language" });
      return res.end(installerPage(config.baseUrl, !!config.apk, /^de\b/i.test(req.headers["accept-language"] ?? "")));
    }
    if (route === "GET /" || route === "GET /setup" || route === "POST /setup") {
      let code: string | undefined;
      if (handset && req.method === "GET") res.setHeader("Referrer-Policy", "same-origin");
      if (req.method === "POST") {
        if (!handset || !await sameSite(req)) throw new PublicError(403, "origin", "Bitte die Einrichtungsseite auf dem freigegebenen Handy mit Tailscale neu öffnen.");
        throttle.check("setup", 10);
        if (!devices.claimed) code = devices.issue("handset");
      }
      const page = setupPage(config.baseUrl, !!config.apk, handset, handset && devices.claimed, code,
        handset && !code && !devices.claimed ? formCode() : "");
      res.writeHead(200, { "Content-Type": "text/html; charset=utf-8" });
      return res.end(page);
    }
    if (config.apk && ["GET /purpleprompt.apk", "HEAD /purpleprompt.apk", "GET /t3talk.apk", "HEAD /t3talk.apk"].includes(route)) {
      const file = statSync(config.apk);
      res.writeHead(200, { "Content-Type": "application/vnd.android.package-archive", "Content-Length": file.size,
        "Content-Disposition": 'attachment; filename="Purple-Prompt.apk"' });
      if (req.method === "HEAD") return res.end();
      return pipeline(createReadStream(config.apk), res);
    }
    if (req.headers.origin || req.headers["sec-fetch-site"]) throw new PublicError(403, "origin", "Nur für die App.");
    if (route === "POST /v1/pair") {
      throttle.check("pair", 20);
      const data = await body(req);
      return json(res, devices.exchange(value(data.code, 128), value(data.name, 80), handset), 201);
    }
    const device = devices.authenticate(req.headers.authorization);
    if (route === "GET /v1/version") return json(res, { version: serviceVersion });
    if (route === "DELETE /v1/device") return json(res, { ok: devices.revoke(device.id) });
    const abort = new AbortController();
    res.on("close", () => { if (!res.writableEnded) abort.abort(); });
    if (route === "GET /v1/bootstrap") {
      const { projects, models, defaultProject } = await t3.catalog(url.searchParams.get("fresh") === "1");
      return json(res, { projects, models, defaultProjectId: defaultProject.id,
        mainThreads: t3.mainThreads(device.id).filter(m => projects.some(p => p.id === m.projectId)),
        mode: config.live.mode, liveModels: liveModels[config.live.mode], liveVideo: "h264", frameCheck: config.live.mode === "chatgpt",
        instantConnect, voices: voices[config.live.mode], access: config.mcp.access, version: 1 });
    }
    if (route === "GET /v1/voices") {
      throttle.check("voices:" + device.id, 30);
      const language = spokenLanguage(url.searchParams.get("language") ?? undefined);
      return json(res, await voiceList(config.live, language, abort.signal));
    }
    if (route === "POST /v1/voice") {
      throttle.check("select:" + device.id, 12);
      const data = await body(req);
      if (data.scope !== "chatgpt-account" || config.live.mode !== "chatgpt") invalid("Keine Kontoauswahl.");
      return json(res, await voiceList(config.live, spokenLanguage(data.language), abort.signal, value(data.voice, 64)));
    }
    if (route === "POST /v1/camera/describe") {
      if (config.live.mode !== "chatgpt") invalid("Für diesen Zugang ist keine Einzelbildprüfung verfügbar.");
      throttle.check("frame:" + device.id, 6);
      if (inspecting.has(device.id)) throw new PublicError(409, "inspecting", "Ein Bild wird bereits geprüft.");
      inspecting.add(device.id);
      try {
        const image = cameraFrame(await body(req, 700 * 1024));
        const description = await describe(config.live.codex, image, abort.signal);
        res.setHeader("Cache-Control", "no-store");
        return json(res, { description });
      } finally { inspecting.delete(device.id); }
    }
    if (route === "POST /v1/session" || route === "POST /v1/connection") {
      const ticket = route === "POST /v1/connection";
      if (ticket && !instantConnect)
        throw new PublicError(409, "unavailable", "Die Vorbereitung ist für diesen Zugang nicht verfügbar.");
      // Speculative work must never occupy a call slot or use up the real call budget.
      const busy = ticket ? preparing : starting;
      throttle.check((ticket ? "prepare:" : "call:") + device.id, 12);
      const data = await body(req);
      if (typeof data.sdp !== "string") invalid();
      if ((ticket || data.mode !== undefined) && data.mode !== config.live.mode)
        throw new PublicError(409, "voice_mode", "Der Sprachzugang wurde geändert. Bitte die Verbindung aktualisieren.");
      if (busy.has(device.id)) throw new PublicError(409, "connecting", "Anruf wird bereits verbunden.");
      busy.add(device.id);
      try {
        const voice = { ...config.live, speech: speechOptions(data.speech, config.live.mode),
          ...(data.direct === true ? { direct: true } : {}) };
        if (ticket) res.setHeader("Cache-Control", "private, no-store");
        const connect = ticket ? prepare : live;
        return json(res, await connect(voice, data.sdp, value(data.voice, 64), abort.signal), 201);
      } finally { busy.delete(device.id); }
    }
    if (route === "GET /v1/threads") {
      const q = url.searchParams, cursor = Number(q.get("cursor") || 0);
      if (!Number.isSafeInteger(cursor) || cursor < 0) invalid();
      const settled = q.get("settled");
      if (settled != null && !["0", "1"].includes(settled)) invalid();
      return json(res, await t3.threads((q.get("q") || "").slice(0, 256), q.get("project") || "", cursor, abort.signal,
        settled === null ? undefined : settled === "1"));
    }
    if (route === "GET /v1/messages") {
      const q = url.searchParams;
      const before = q.has("before") ? Number(q.get("before")) : undefined;
      const item = q.has("item") ? value(q.get("item"), 1024) : undefined;
      const offset = q.has("offset") ? Number(q.get("offset")) : undefined;
      if ((before !== undefined && (!Number.isSafeInteger(before) || before < 0 || item)) ||
          (offset !== undefined && (!Number.isSafeInteger(offset) || offset < 0)) ||
          (!!item !== (offset !== undefined))) invalid();
      return json(res, await t3.history(value(q.get("id"), 512), before, item, offset, abort.signal));
    }
    if (route === "GET /v1/thread") {
      const q = url.searchParams;
      const id = value(q.get("id"), 512), run = q.get("run") || undefined, full = q.get("full") === "1";
      const waitMs = Number(q.get("waitMs") || 0);
      if (!Number.isSafeInteger(waitMs) || waitMs < 0 || waitMs > 5000) invalid();
      const known = q.get("known") ?? undefined;
      if (known != null && !/^[a-f0-9]{16}$/.test(known)) invalid();
      return json(res, !full && waitMs ? await t3.watch(id, run, waitMs, abort.signal, known)
        : await t3.detail(id, run, full, abort.signal));
    }
    if (route === "POST /v1/main-thread") {
      const data = await body(req);
      const projectId = value(data.projectId, 512);
      const threadId = data.threadId === null ? undefined : value(data.threadId, 512);
      return json(res, await t3.setMain(device.id, projectId, threadId));
    }
    if (route === "POST /v1/dispatch") {
      const data = await body(req);
      const cmd: Command = { sessionId: value(data.sessionId, 128), requestId: value(data.requestId, 128),
        message: value(data.message, 24000), projectId: value(data.projectId, 512),
        newThread: data.newThread === true, direct: data.direct === true };
      if (data.threadMode !== undefined) {
        if (data.threadMode !== "project" && data.threadMode !== "side") invalid();
        cmd.threadMode = data.threadMode;
      }
      if (data.autoSettle !== undefined) {
        if (data.autoSettle !== "off" && data.autoSettle !== "lookups" && data.autoSettle !== "all") invalid();
        cmd.autoSettle = data.autoSettle;
      }
      // Earlier phones sent a speech request without the threadMode field. Give those
      // callers the same one-main-per-project behaviour, respecting explicit destinations.
      cmd.threadMode ??= "project";
      cmd.autoSettle ??= "lookups";
      if (data.threadId) cmd.threadId = value(data.threadId, 512);
      if (data.fallbackProjectId) cmd.fallbackProjectId = value(data.fallbackProjectId, 512);
      if (data.model) { cmd.model = value(data.model); cmd.provider = value(data.provider); }
      if (data.effort) cmd.effort = value(data.effort, 64);
      if (data.context) cmd.context = value(data.context, 2400);
      return json(res, await t3.dispatch(device.id, cmd));
    }
    if (route === "POST /v1/interrupt") {
      const data = await body(req);
      return json(res, await t3.interrupt(value(data.threadId, 512), value(data.requestId, 128),
        data.runId ? value(data.runId, 512) : undefined));
    }
    throw new PublicError(404, "not_found", "Unbekannte Adresse.");
  }
  const server = createServer((req, res) => {
    handle(req, res).catch(e => {
      if (res.destroyed || res.writableEnded) return;
      if (res.headersSent) { res.destroy(); return; }
      const error = endpointError(e);
      if (error.status >= 500) console.error("Purple Prompt", error.code);
      json(res, { error: error.code, message: error.message }, error.status);
    });
  });
  server.requestTimeout = 15000;
  server.headersTimeout = 10000;
  server.keepAliveTimeout = 15000;
  return server;
}
