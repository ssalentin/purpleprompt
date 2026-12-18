import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import * as fs from "node:fs/promises";
import * as http from "node:http";
import * as os from "node:os";
import * as path from "node:path";
import { afterEach, describe, it } from "node:test";

import { CORE_T3_TOOLS, McpClient, McpError, type McpTool } from "../src/mcp.js";

const originalFetch = globalThis.fetch;
const tempDirs: Array<string> = [];
const activeServers: Array<http.Server> = [];

afterEach(async () => {
  globalThis.fetch = originalFetch;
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

async function makeTempDir(prefix = "t3talk-mcp-test-"): Promise<string> {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), prefix));
  tempDirs.push(dir);
  return dir;
}

interface StubCliRecord {
  readonly argv: Array<string>;
}

async function createStubT3Cli(options: {
  readonly credential?: string;
  readonly credentialsQueue?: Array<string>;
  readonly exitCode?: number;
  readonly stdoutOverride?: string;
  readonly stderrText?: string;
  readonly scopesOverride?: Array<string>;
  readonly delayMs?: number;
}): Promise<{
  readonly t3Path: string;
  readonly readCalls: () => Promise<Array<StubCliRecord>>;
}> {
  const dir = await makeTempDir("t3talk-cli-");
  const logFile = path.join(dir, "calls.ndjson");
  const counterFile = path.join(dir, "counter.txt");
  const scriptPath = path.join(dir, "fake-t3.mjs");

  const config = {
    logFile,
    counterFile,
    credential: options.credential ?? "PAIR-TEST-CODE-1234",
    credentialsQueue: options.credentialsQueue ?? null,
    exitCode: options.exitCode ?? 0,
    stdoutOverride: options.stdoutOverride ?? null,
    stderrText: options.stderrText ?? "",
    scopesOverride: options.scopesOverride ?? null,
    delayMs: options.delayMs ?? 0,
  };

  const script = `#!/usr/bin/env node
import * as fs from "node:fs";
const cfg = ${JSON.stringify(config)};
const argv = process.argv.slice(2);
fs.appendFileSync(cfg.logFile, JSON.stringify({ argv }) + "\\n");
if (cfg.delayMs > 0) {
  await new Promise((r) => setTimeout(r, cfg.delayMs));
}
if (cfg.stderrText) {
  process.stderr.write(cfg.stderrText);
}
if (cfg.exitCode !== 0) {
  process.exit(cfg.exitCode);
}
if (cfg.stdoutOverride !== null) {
  process.stdout.write(cfg.stdoutOverride);
  process.exit(0);
}
let idx = 0;
try { idx = Number(fs.readFileSync(cfg.counterFile, "utf8")); } catch {}
fs.writeFileSync(cfg.counterFile, String(idx + 1));
const scopes = [];
for (let i = 0; i < argv.length; i += 1) {
  if (argv[i] === "--scope" && argv[i + 1]) scopes.push(argv[i + 1]);
}
const credential = cfg.credentialsQueue
  ? (cfg.credentialsQueue[idx] ?? cfg.credentialsQueue[cfg.credentialsQueue.length - 1])
  : cfg.credential + "-" + idx;
process.stdout.write(JSON.stringify({
  id: "pair-" + idx,
  credential,
  label: "Purple Prompt",
  scopes: cfg.scopesOverride ?? scopes,
  expiresAt: new Date(Date.now() + 120_000).toISOString(),
}) + "\\n");
`;

  await fs.writeFile(scriptPath, script, { mode: 0o700 });
  return {
    t3Path: scriptPath,
    readCalls: async () => {
      try {
        const raw = await fs.readFile(logFile, "utf8");
        return raw
          .trim()
          .split("\n")
          .filter((l) => l.length > 0)
          .map((l) => JSON.parse(l) as StubCliRecord);
      } catch {
        return [];
      }
    },
  };
}

interface StubHttpServer {
  readonly baseUrl: string;
  readonly installFetchProxyForOrigin: (interceptOrigin: string) => void;
}

async function startStubServer(
  handler: (req: http.IncomingMessage, res: http.ServerResponse, body: string) => Promise<void> | void,
): Promise<StubHttpServer> {
  const server = http.createServer((req, res) => {
    const chunks: Array<Buffer> = [];
    req.on("data", (chunk: Buffer) => chunks.push(chunk));
    req.on("end", () => {
      const body = Buffer.concat(chunks).toString("utf8");
      Promise.resolve(handler(req, res, body)).catch(() => {
        if (!res.headersSent) {
          res.writeHead(500, { "content-type": "application/json" });
        }
        res.end(JSON.stringify({ error: "stub_handler_error" }));
      });
    });
  });

  await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", () => resolve()));
  activeServers.push(server);
  const address = server.address();
  assert.ok(address && typeof address === "object");
  const baseUrl = `http://127.0.0.1:${address.port}`;

  return {
    baseUrl,
    installFetchProxyForOrigin(interceptOrigin: string) {
      globalThis.fetch = (input: string | URL | Request, init?: RequestInit) => {
        const raw =
          typeof input === "string" ? input : input instanceof URL ? input.href : input.url;
        const parsed = new URL(raw);
        if (parsed.origin === interceptOrigin) {
          const rewritten = `${baseUrl}${parsed.pathname}${parsed.search}`;
          return originalFetch(rewritten, init);
        }
        throw new Error(`Unexpected outbound fetch to ${raw}`);
      };
    },
  };
}

interface MockT3State {
  registerCount: number;
  decisionCount: number;
  tokenCount: number;
  initCount: number;
  notifyCount: number;
  toolsListCount: number;
  toolCallCount: number;
  lastDecisionBody: Record<string, unknown> | undefined;
  lastTokenForm: Record<string, string> | undefined;
  activeTokens: Map<string, { access: string; scopes: Array<string> }>;
  activeSessions: Map<string, string>;
  pendingCodes: Map<
    string,
    {
      clientId: string;
      redirectUri: string;
      codeChallenge: string;
      access: string;
      scopes: Array<string>;
    }
  >;
  toolsPages: Array<Array<McpTool>>;
  expiresInSeconds: number;
  onToolCall?: (
    req: { name: string; arguments: Record<string, unknown>; id: number; token: string },
    res: http.ServerResponse,
  ) => Promise<boolean> | boolean;
  onRegister?: (req: http.IncomingMessage, res: http.ServerResponse, body: string) => boolean;
  onDecision?: (req: http.IncomingMessage, res: http.ServerResponse, body: string) => boolean;
  onToken?: (req: http.IncomingMessage, res: http.ServerResponse, body: string) => boolean;
  onMcpRequest?: (
    req: http.IncomingMessage,
    res: http.ServerResponse,
    parsed: Record<string, unknown>,
  ) => Promise<boolean> | boolean;
}

const DEFAULT_TOOLS: Array<McpTool> = [
  { name: "t3_project_list", description: "List projects", inputSchema: { type: "object" } },
  { name: "t3_thread_list", description: "List threads", inputSchema: { type: "object" } },
  { name: "t3_thread_read", description: "Read thread", inputSchema: { type: "object" } },
  { name: "t3_thread_launch", description: "Launch thread", inputSchema: { type: "object" } },
  { name: "t3_thread_send", description: "Send thread message", inputSchema: { type: "object" } },
  { name: "t3_project_create", description: "Create project", inputSchema: { type: "object" } },
  { name: "schedule_task", description: "Schedule task", inputSchema: { type: "object" } },
];

async function createMockT3Server(
  overrides?: Partial<MockT3State>,
): Promise<{ readonly server: StubHttpServer; readonly state: MockT3State }> {
  let tokenSeq = 0;
  let sessionSeq = 0;
  const state: MockT3State = {
    registerCount: 0,
    decisionCount: 0,
    tokenCount: 0,
    initCount: 0,
    notifyCount: 0,
    toolsListCount: 0,
    toolCallCount: 0,
    lastDecisionBody: undefined,
    lastTokenForm: undefined,
    activeTokens: new Map(),
    activeSessions: new Map(),
    pendingCodes: new Map(),
    toolsPages: [DEFAULT_TOOLS],
    expiresInSeconds: 30 * 24 * 3600,
    ...overrides,
  };

  const server = await startStubServer(async (req, res, body) => {
    const reqUrl = new URL(req.url ?? "/", "http://127.0.0.1:3773");

    // Verify no browser Origin header is ever sent by McpClient.
    assert.equal(req.headers.origin, undefined, "McpClient must never send an Origin header");

    if (req.method === "POST" && reqUrl.pathname === "/oauth/mcp/register") {
      state.registerCount += 1;
      if (state.onRegister?.(req, res, body)) return;
      const parsed = JSON.parse(body) as { client_name?: string; redirect_uris?: Array<string> };
      res.writeHead(201, { "content-type": "application/json" });
      res.end(
        JSON.stringify({
          client_id: `client-${state.registerCount}.sig`,
          client_name: parsed.client_name ?? "Purple Prompt",
          redirect_uris: parsed.redirect_uris ?? [],
          grant_types: ["authorization_code"],
          response_types: ["code"],
          token_endpoint_auth_method: "none",
        }),
      );
      return;
    }

    if (req.method === "POST" && reqUrl.pathname === "/oauth/mcp/decision") {
      state.decisionCount += 1;
      if (state.onDecision?.(req, res, body)) return;
      const parsed = JSON.parse(body) as {
        authorization: {
          client_id: string;
          redirect_uri: string;
          code_challenge: string;
          code_challenge_method: string;
          state: string;
          resource: string;
          response_type: string;
        };
        decision: { _tag: string; access: string; code: string };
      };
      state.lastDecisionBody = parsed as unknown as Record<string, unknown>;
      assert.equal(parsed.authorization.response_type, "code");
      assert.equal(parsed.authorization.code_challenge_method, "S256");
      assert.equal(parsed.authorization.resource, "http://127.0.0.1:3773/mcp");
      assert.equal(parsed.decision._tag, "pairing-code");

      const scopes =
        parsed.decision.access === "full-access"
          ? ["orchestration:read", "orchestration:operate", "settings:write", "source-control:write"]
          : ["orchestration:read", "orchestration:operate"];

      const authCode = `auth-code-${state.decisionCount}`;
      state.pendingCodes.set(authCode, {
        clientId: parsed.authorization.client_id,
        redirectUri: parsed.authorization.redirect_uri,
        codeChallenge: parsed.authorization.code_challenge,
        access: parsed.decision.access,
        scopes,
      });

      const redirect = new URL(parsed.authorization.redirect_uri);
      redirect.searchParams.set("code", authCode);
      redirect.searchParams.set("state", parsed.authorization.state);
      redirect.searchParams.set("iss", "http://127.0.0.1:3773");

      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({ redirectTo: redirect.toString() }));
      return;
    }

    if (req.method === "POST" && reqUrl.pathname === "/oauth/mcp/token") {
      state.tokenCount += 1;
      if (state.onToken?.(req, res, body)) return;
      assert.ok(
        (req.headers["content-type"] ?? "").startsWith("application/x-www-form-urlencoded"),
        "/oauth/mcp/token must be form-urlencoded",
      );
      const params = new URLSearchParams(body);
      state.lastTokenForm = Object.fromEntries(params.entries());
      const code = params.get("code") ?? "";
      const pending = state.pendingCodes.get(code);
      state.pendingCodes.delete(code);
      if (!pending) {
        res.writeHead(400, { "content-type": "application/json" });
        res.end(JSON.stringify({ error: "invalid_grant", error_description: "unknown code" }));
        return;
      }
      assert.equal(params.get("grant_type"), "authorization_code");
      assert.equal(params.get("client_id"), pending.clientId);
      assert.equal(params.get("redirect_uri"), pending.redirectUri);
      assert.equal(params.get("resource"), "http://127.0.0.1:3773/mcp");

      const verifier = params.get("code_verifier") ?? "";
      const computedChallenge = createHash("sha256").update(verifier).digest("base64url");
      assert.equal(computedChallenge, pending.codeChallenge, "PKCE S256 verifier must match");

      tokenSeq += 1;
      const accessToken = `mcp-token-${tokenSeq}.signature`;
      state.activeTokens.set(accessToken, { access: pending.access, scopes: pending.scopes });

      res.writeHead(200, { "content-type": "application/json" });
      res.end(
        JSON.stringify({
          access_token: accessToken,
          token_type: "Bearer",
          expires_in: state.expiresInSeconds,
          scope: pending.scopes.join(" "),
        }),
      );
      return;
    }

    if (req.method === "POST" && reqUrl.pathname === "/mcp") {
      const auth = req.headers.authorization;
      const token =
        typeof auth === "string" && auth.startsWith("Bearer ") ? auth.slice("Bearer ".length) : "";
      const parsed = JSON.parse(body) as Record<string, unknown>;

      if (state.onMcpRequest && (await state.onMcpRequest(req, res, parsed))) {
        return;
      }

      if (!state.activeTokens.has(token)) {
        res.writeHead(401, {
          "content-type": "application/json",
          "www-authenticate":
            'Bearer resource_metadata="http://127.0.0.1:3773/.well-known/oauth-protected-resource/mcp", error="invalid_token"',
        });
        res.end(JSON.stringify({ error: "invalid_mcp_credential", message: "SECRET_401_RAW" }));
        return;
      }

      if (parsed.method === "initialize") {
        state.initCount += 1;
        sessionSeq += 1;
        const sessionId = `sess-${sessionSeq}`;
        state.activeSessions.set(sessionId, token);
        res.writeHead(200, {
          "content-type": "application/json",
          "mcp-session-id": sessionId,
          "mcp-protocol-version": "2025-06-18",
        });
        res.end(
          JSON.stringify({
            jsonrpc: "2.0",
            id: parsed.id,
            result: {
              protocolVersion: "2025-06-18",
              capabilities: { tools: {} },
              serverInfo: { name: "T3 Code", version: "0.1.15" },
            },
          }),
        );
        return;
      }

      const sessionId = req.headers["mcp-session-id"];
      if (typeof sessionId !== "string" || state.activeSessions.get(sessionId) !== token) {
        res.writeHead(404, { "content-type": "application/json" });
        res.end(JSON.stringify({ error: "session_not_found" }));
        return;
      }

      assert.equal(req.headers["mcp-protocol-version"], "2025-06-18");

      if (parsed.method === "notifications/initialized") {
        state.notifyCount += 1;
        res.writeHead(202);
        res.end();
        return;
      }

      if (parsed.method === "tools/list") {
        state.toolsListCount += 1;
        const params = (parsed.params ?? {}) as { cursor?: string };
        const pageIndex = params.cursor ? Number(params.cursor) : 0;
        const page = state.toolsPages[pageIndex] ?? [];
        const nextCursor = pageIndex + 1 < state.toolsPages.length ? String(pageIndex + 1) : undefined;
        res.writeHead(200, { "content-type": "application/json" });
        res.end(
          JSON.stringify({
            jsonrpc: "2.0",
            id: parsed.id,
            result: {
              tools: page,
              ...(nextCursor !== undefined ? { nextCursor } : {}),
            },
          }),
        );
        return;
      }

      if (parsed.method === "tools/call") {
        state.toolCallCount += 1;
        const params = parsed.params as { name: string; arguments: Record<string, unknown> };
        if (
          state.onToolCall &&
          (await state.onToolCall(
            { name: params.name, arguments: params.arguments, id: parsed.id as number, token },
            res,
          ))
        ) {
          return;
        }
        res.writeHead(200, { "content-type": "application/json" });
        res.end(
          JSON.stringify({
            jsonrpc: "2.0",
            id: parsed.id,
            result: {
              isError: false,
              structuredContent: { ok: true, tool: params.name, echo: params.arguments },
              content: [
                {
                  type: "text",
                  text: JSON.stringify({ ok: true, tool: params.name, echo: params.arguments }),
                },
              ],
            },
          }),
        );
        return;
      }
    }

    res.writeHead(404);
    res.end();
  });

  return { server, state };
}

describe("McpClient constructor & URL/auth policy", () => {
  it("fails closed on insecure HTTP URLs other than exact http://127.0.0.1:3773/mcp", () => {
    const disallowed = [
      "http://example.com/mcp",
      "http://localhost:3773/mcp",
      "http://[::1]:3773/mcp",
      "http://127.0.0.1:3774/mcp",
      "http://127.0.0.1:3773/mcp/",
      "http://127.0.0.1:3773/mcp?x=1",
      "http://127.0.0.1:3773/mcp#frag",
      "http://user:pass@127.0.0.1:3773/mcp",
      "https://user:pass@t3.example.test/mcp",
      "https://t3.example.test/mcp#frag",
      "ws://127.0.0.1:3773/mcp",
      "file:///etc/passwd",
      "",
    ];

    for (const url of disallowed) {
      assert.throws(
        () => new McpClient({ url, token: "valid-token" }),
        (err: unknown) => err instanceof McpError && err.code === "invalid_request",
        `Expected ${url} to be rejected`,
      );
    }
  });

  it("requires explicit bearer token for HTTPS custom endpoints", () => {
    assert.throws(
      () => new McpClient({ url: "https://t3.example.test/mcp" }),
      (err: unknown) => err instanceof McpError && err.code === "auth",
    );
    assert.throws(
      () => new McpClient({ url: "https://t3.example.test/mcp", token: "   " }),
      (err: unknown) => err instanceof McpError && err.code === "auth",
    );
    assert.throws(
      () => new McpClient({ url: "https://t3.example.test/mcp", token: "bad\r\ntoken" }),
      (err: unknown) => err instanceof McpError && err.code === "auth",
    );
  });

  it("rejects unsupported access levels and invalid allowlists", () => {
    assert.throws(
      () =>
        new McpClient({
          url: "http://127.0.0.1:3773/mcp",
          access: "super-admin" as never,
        }),
      (err: unknown) => err instanceof McpError && err.code === "invalid_request",
    );
    assert.throws(
      () =>
        new McpClient({
          url: "http://127.0.0.1:3773/mcp",
          allowedTools: ["../bad tool"],
        }),
      (err: unknown) => err instanceof McpError && err.code === "invalid_request",
    );
  });
});

describe("Local OAuth PKCE bootstrap & private stateDir cache", () => {
  it("bootstraps default auto access with minimal scopes and caches 0600 bound to url+access", async () => {
    const stateDir = path.join(await makeTempDir("t3talk-state-"), "nested-state");
    const cli = await createStubT3Cli({});
    const { server, state } = await createMockT3Server();
    server.installFetchProxyForOrigin("http://127.0.0.1:3773");

    const client1 = new McpClient({
      url: "http://127.0.0.1:3773/mcp",
      t3Path: cli.t3Path,
      stateDir,
    });

    const result1 = await client1.call<{ ok: boolean; tool: string }>("t3_project_list", {});
    assert.deepEqual(result1, { ok: true, tool: "t3_project_list", echo: {} });

    const cliCalls = await cli.readCalls();
    assert.equal(cliCalls.length, 1);
    assert.deepEqual(cliCalls[0]!.argv, [
      "auth",
      "pairing",
      "create",
      "--scope",
      "orchestration:read",
      "--scope",
      "orchestration:operate",
      "--label",
      "Purple Prompt",
      "--ttl",
      "2m",
      "--json",
    ]);
    assert.equal(
      (state.lastDecisionBody?.decision as { access: string }).access,
      "auto",
    );
    assert.equal(state.registerCount, 1);
    assert.equal(state.decisionCount, 1);
    assert.equal(state.tokenCount, 1);

    // Check private directory and 0600 file permissions.
    const dirStat = await fs.stat(stateDir);
    assert.equal(dirStat.mode & 0o777, 0o700);
    const files = await fs.readdir(stateDir);
    assert.equal(files.length, 1);
    const cacheStat = await fs.stat(path.join(stateDir, files[0]!));
    assert.equal(cacheStat.mode & 0o777, 0o600);

    // New client with same url + default access reuses cached token without calling CLI again.
    const client2 = new McpClient({
      url: "http://127.0.0.1:3773/mcp",
      t3Path: cli.t3Path,
      stateDir,
    });
    const result2 = await client2.call<{ ok: boolean }>("t3_project_list", {});
    assert.equal(result2.ok, true);
    assert.equal((await cli.readCalls()).length, 1);
    assert.equal(state.tokenCount, 1);

    // Client requesting full-access MUST NOT reuse auto cache; requests full-access scopes.
    const fullClient = new McpClient({
      url: "http://127.0.0.1:3773/mcp",
      access: "full-access",
      t3Path: cli.t3Path,
      stateDir,
    });
    const fullRes = await fullClient.call<{ ok: boolean; tool: string }>("t3_project_create", {
      title: "Demo",
    });
    assert.equal(fullRes.ok, true);
    assert.equal(fullRes.tool, "t3_project_create");

    const allCliCalls = await cli.readCalls();
    assert.equal(allCliCalls.length, 2);
    assert.deepEqual(allCliCalls[1]!.argv, [
      "auth",
      "pairing",
      "create",
      "--scope",
      "orchestration:read",
      "--scope",
      "orchestration:operate",
      "--scope",
      "settings:write",
      "--scope",
      "source-control:write",
      "--label",
      "Purple Prompt",
      "--ttl",
      "2m",
      "--json",
    ]);
    assert.equal(
      (state.lastDecisionBody?.decision as { access: string }).access,
      "full-access",
    );
    assert.equal((await fs.readdir(stateDir)).length, 2);

    // Client requesting approval-required uses minimal scopes and gets its own cache binding.
    const approvalClient = new McpClient({
      url: "http://127.0.0.1:3773/mcp",
      access: "approval-required",
      t3Path: cli.t3Path,
      stateDir,
    });
    await approvalClient.call("t3_project_list", {});
    const finalCliCalls = await cli.readCalls();
    assert.equal(finalCliCalls.length, 3);
    assert.deepEqual(finalCliCalls[2]!.argv, [
      "auth",
      "pairing",
      "create",
      "--scope",
      "orchestration:read",
      "--scope",
      "orchestration:operate",
      "--label",
      "Purple Prompt",
      "--ttl",
      "2m",
      "--json",
    ]);
    assert.equal(
      (state.lastDecisionBody?.decision as { access: string }).access,
      "approval-required",
    );
    assert.equal((await fs.readdir(stateDir)).length, 3);
  });

  it("refuses symlink stateDir and replaces symlink cache entries without writing to targets", async () => {
    const parent = await makeTempDir("t3talk-symlink-");
    const realDir = path.join(parent, "real");
    const linkDir = path.join(parent, "link");
    await fs.mkdir(realDir, { mode: 0o700 });
    await fs.symlink(realDir, linkDir);

    const cli = await createStubT3Cli({});
    const { server } = await createMockT3Server();
    server.installFetchProxyForOrigin("http://127.0.0.1:3773");

    const symDirClient = new McpClient({
      url: "http://127.0.0.1:3773/mcp",
      t3Path: cli.t3Path,
      stateDir: linkDir,
    });
    await assert.rejects(
      () => symDirClient.call("t3_project_list", {}),
      (err: unknown) => err instanceof McpError && err.code === "auth",
    );
    assert.equal((await fs.readdir(realDir)).length, 0);

    // Symlink at cache file path must not be read or followed on write.
    const victimFile = path.join(parent, "victim.txt");
    await fs.writeFile(victimFile, "UNCHANGED", { mode: 0o600 });
    const digest = createHash("sha256")
      .update("http://127.0.0.1:3773/mcp\0auto")
      .digest("hex")
      .slice(0, 24);
    const cacheFile = path.join(realDir, `mcp-token-${digest}.json`);
    await fs.symlink(victimFile, cacheFile);

    const safeClient = new McpClient({
      url: "http://127.0.0.1:3773/mcp",
      t3Path: cli.t3Path,
      stateDir: realDir,
    });
    await safeClient.call("t3_project_list", {});

    assert.equal(await fs.readFile(victimFile, "utf8"), "UNCHANGED");
    const replacedStat = await fs.lstat(cacheFile);
    assert.equal(replacedStat.isSymbolicLink(), false);
    assert.equal(replacedStat.mode & 0o777, 0o600);
  });

  it("fails unavailable without invoking CLI if local T3 server is unreachable during bootstrap", async () => {
    const cli = await createStubT3Cli({});
    globalThis.fetch = () => Promise.reject(new TypeError("fetch failed: ECONNREFUSED"));

    const client = new McpClient({ url: "http://127.0.0.1:3773/mcp", t3Path: cli.t3Path });
    await assert.rejects(
      () => client.call("t3_project_list", {}),
      (err: unknown) => err instanceof McpError && err.code === "unavailable",
    );
    assert.equal((await cli.readCalls()).length, 0);
  });

  it("ignores world-readable (0644) or expired cache files and renews on demand via CLI", async () => {
    const stateDir = await makeTempDir("t3talk-perms-");
    const cli = await createStubT3Cli({});
    const { server, state } = await createMockT3Server();
    server.installFetchProxyForOrigin("http://127.0.0.1:3773");

    const client1 = new McpClient({
      url: "http://127.0.0.1:3773/mcp",
      t3Path: cli.t3Path,
      stateDir,
    });
    await client1.call("t3_project_list", {});
    assert.equal(state.tokenCount, 1);

    const [cacheName] = await fs.readdir(stateDir);
    const cachePath = path.join(stateDir, cacheName!);

    // Case 1: weaken permissions to 0644 -> must be ignored and replaced with 0600.
    await fs.chmod(cachePath, 0o644);
    const client2 = new McpClient({
      url: "http://127.0.0.1:3773/mcp",
      t3Path: cli.t3Path,
      stateDir,
    });
    await client2.call("t3_project_list", {});
    assert.equal(state.tokenCount, 2);
    assert.equal((await fs.stat(cachePath)).mode & 0o777, 0o600);

    // Case 2: backdate expiresAt (simulate 30-day expiry) -> renews on demand.
    const raw = JSON.parse(await fs.readFile(cachePath, "utf8")) as Record<string, unknown>;
    raw.issuedAt = Date.now() - 31 * 24 * 3600 * 1000;
    raw.expiresAt = Date.now() - 1000;
    await fs.writeFile(cachePath, JSON.stringify(raw), { mode: 0o600 });

    const client3 = new McpClient({
      url: "http://127.0.0.1:3773/mcp",
      t3Path: cli.t3Path,
      stateDir,
    });
    await client3.call("t3_project_list", {});
    assert.equal(state.tokenCount, 3);
  });

  it("fails closed on OAuth state mismatch, issuer mismatch, denied redirect, or missing scopes", async () => {
    const cli = await createStubT3Cli({});

    // 1. State mismatch
    {
      const { server } = await createMockT3Server({
        onDecision: (_req, res) => {
          res.writeHead(200, { "content-type": "application/json" });
          res.end(
            JSON.stringify({
              redirectTo: "http://127.0.0.1/callback?code=abc&state=wrong-state&iss=http://127.0.0.1:3773",
            }),
          );
          return true;
        },
      });
      server.installFetchProxyForOrigin("http://127.0.0.1:3773");
      const client = new McpClient({ url: "http://127.0.0.1:3773/mcp", t3Path: cli.t3Path });
      await assert.rejects(
        () => client.call("t3_project_list", {}),
        (err: unknown) => err instanceof McpError && err.code === "auth",
      );
    }

    // 2. Issuer mismatch
    {
      const { server } = await createMockT3Server({
        onDecision: (_req, res, body) => {
          const parsed = JSON.parse(body) as { authorization: { state: string } };
          res.writeHead(200, { "content-type": "application/json" });
          res.end(
            JSON.stringify({
              redirectTo: `http://127.0.0.1/callback?code=abc&state=${parsed.authorization.state}&iss=https://evil.example`,
            }),
          );
          return true;
        },
      });
      server.installFetchProxyForOrigin("http://127.0.0.1:3773");
      const client = new McpClient({ url: "http://127.0.0.1:3773/mcp", t3Path: cli.t3Path });
      await assert.rejects(
        () => client.call("t3_project_list", {}),
        (err: unknown) => err instanceof McpError && err.code === "auth",
      );
    }

    // 3. Token missing required full-access scopes
    {
      const { server } = await createMockT3Server({
        onToken: (_req, res) => {
          res.writeHead(200, { "content-type": "application/json" });
          res.end(
            JSON.stringify({
              access_token: "downgraded.tok",
              token_type: "Bearer",
              expires_in: 3600,
              scope: "orchestration:read orchestration:operate",
            }),
          );
          return true;
        },
      });
      server.installFetchProxyForOrigin("http://127.0.0.1:3773");
      const client = new McpClient({
        url: "http://127.0.0.1:3773/mcp",
        access: "full-access",
        t3Path: cli.t3Path,
      });
      await assert.rejects(
        () => client.call("t3_project_list", {}),
        (err: unknown) => err instanceof McpError && err.code === "auth",
      );
    }
  });

  it("does not leak CLI stderr secrets when pairing creation fails", async () => {
    const cli = await createStubT3Cli({
      exitCode: 1,
      stderrText: "fatal: SUPER_SECRET_PAIRING_999 leaked",
    });
    const { server } = await createMockT3Server();
    server.installFetchProxyForOrigin("http://127.0.0.1:3773");

    const client = new McpClient({ url: "http://127.0.0.1:3773/mcp", t3Path: cli.t3Path });
    await assert.rejects(
      () => client.call("t3_project_list", {}),
      (err: unknown) => {
        assert.ok(err instanceof McpError);
        assert.equal(err.code, "auth");
        assert.ok(!err.message.includes("SUPER_SECRET_PAIRING_999"));
        return true;
      },
    );
  });
});

describe("HTTPS custom endpoint & explicit bearer token", () => {
  it("uses explicit bearer token directly and never bootstraps or retries on 401", async () => {
    const stateDir = await makeTempDir("t3talk-https-");
    const cli = await createStubT3Cli({});
    const { server, state } = await createMockT3Server();
    state.activeTokens.set("custom-https-token", {
      access: "auto",
      scopes: ["orchestration:read", "orchestration:operate"],
    });
    server.installFetchProxyForOrigin("https://custom.t3.example");

    const client = new McpClient({
      url: "https://custom.t3.example/mcp",
      token: "custom-https-token",
      t3Path: cli.t3Path,
      stateDir,
    });

    const res = await client.call<{ ok: boolean }>("t3_project_list", {});
    assert.equal(res.ok, true);
    assert.equal((await cli.readCalls()).length, 0);
    assert.equal(state.registerCount, 0);
    assert.equal((await fs.readdir(stateDir)).length, 0);

    // Revoke token -> immediate auth error, no OAuth retry.
    state.activeTokens.delete("custom-https-token");
    await assert.rejects(
      () => client.call("t3_project_list", {}),
      (err: unknown) => {
        assert.ok(err instanceof McpError);
        assert.equal(err.code, "auth");
        assert.ok(!err.message.includes("SECRET_401_RAW"));
        return true;
      },
    );
    assert.equal((await cli.readCalls()).length, 0);
  });
});

describe("tools() pagination, discovery allowlist & structuredContent fallback", () => {
  it("paginates tools/list cursors, exposes all installed tools, and blocks unlisted tools", async () => {
    const { server, state } = await createMockT3Server({
      toolsPages: [
        [
          { name: "t3_project_list", description: "Projects", inputSchema: { type: "object" } },
          { name: "schedule_task", description: "Schedules" },
        ],
        [
          { name: "pull_request_create", description: "Create PR", inputSchema: { type: "object" } },
        ],
      ],
    });
    state.activeTokens.set("tok", { access: "full-access", scopes: [] });
    server.installFetchProxyForOrigin("http://127.0.0.1:3773");

    const client = new McpClient({ url: "http://127.0.0.1:3773/mcp", token: "tok" });
    const tools = await client.tools();
    assert.deepEqual(
      tools.map((t) => t.name),
      ["t3_project_list", "schedule_task", "pull_request_create"],
    );
    assert.equal(state.toolsListCount, 2);

    // Calling a tool discovered on page 2 works without re-listing tools.
    const pr = await client.call<{ ok: boolean; tool: string }>("pull_request_create", {
      title: "Fix",
    });
    assert.equal(pr.tool, "pull_request_create");
    assert.equal(state.toolsListCount, 2);

    // Calling an unlisted tool fails closed BEFORE sending tools/call.
    const prevCalls = state.toolCallCount;
    await assert.rejects(
      () => client.call("t3_secret_unlisted", {}),
      (err: unknown) => err instanceof McpError && err.code === "forbidden",
    );
    assert.equal(state.toolCallCount, prevCalls);
  });

  it("supports optional local allowedTools narrowing (e.g. CORE_T3_TOOLS)", async () => {
    const { server, state } = await createMockT3Server();
    state.activeTokens.set("tok", { access: "auto", scopes: [] });
    server.installFetchProxyForOrigin("http://127.0.0.1:3773");

    const client = new McpClient({
      url: "http://127.0.0.1:3773/mcp",
      token: "tok",
      allowedTools: CORE_T3_TOOLS,
    });

    const tools = await client.tools();
    assert.ok(tools.some((t) => t.name === "t3_project_list"));
    assert.ok(!tools.some((t) => t.name === "t3_project_create"));

    await assert.rejects(
      () => client.call("t3_project_create", {}),
      (err: unknown) => err instanceof McpError && err.code === "forbidden",
    );
    assert.equal(state.toolCallCount, 0);
  });

  it("fails closed on tools/list pagination cursor loops", async () => {
    const { server, state } = await createMockT3Server({
      onMcpRequest: (_req, res, parsed) => {
        if (parsed.method === "tools/list") {
          res.writeHead(200, { "content-type": "application/json" });
          res.end(
            JSON.stringify({
              jsonrpc: "2.0",
              id: parsed.id,
              result: {
                tools: [{ name: "t3_project_list" }],
                nextCursor: "stuck-cursor",
              },
            }),
          );
          return true;
        }
        return false;
      },
    });
    state.activeTokens.set("tok", { access: "auto", scopes: [] });
    server.installFetchProxyForOrigin("http://127.0.0.1:3773");

    const client = new McpClient({ url: "http://127.0.0.1:3773/mcp", token: "tok" });
    await assert.rejects(
      () => client.tools(),
      (err: unknown) => err instanceof McpError && err.code === "unavailable",
    );
  });

  it("falls back to content[].text JSON when structuredContent is absent, and rejects non-JSON text", async () => {
    let mode: "json" | "non-json" = "json";
    const { server, state } = await createMockT3Server({
      onToolCall: ({ id }, res) => {
        res.writeHead(200, { "content-type": "application/json" });
        res.end(
          JSON.stringify({
            jsonrpc: "2.0",
            id,
            result: {
              content: [{ type: "text", text: mode === "json" ? '{"items":[1,2]}' : "not json!" }],
            },
          }),
        );
        return true;
      },
    });
    state.activeTokens.set("tok", { access: "auto", scopes: [] });
    server.installFetchProxyForOrigin("http://127.0.0.1:3773");

    const client = new McpClient({ url: "http://127.0.0.1:3773/mcp", token: "tok" });
    const data = await client.call<{ items: Array<number> }>("t3_project_list", {});
    assert.deepEqual(data, { items: [1, 2] });

    mode = "non-json";
    await assert.rejects(
      () => client.call("t3_project_list", {}),
      (err: unknown) => err instanceof McpError && err.code === "tool_error",
    );
  });
});

describe("Strict fail-closed protocol, SSE, size limits & timeouts", () => {
  it("fails closed when initialize returns unsupported protocolVersion", async () => {
    const { server, state } = await createMockT3Server({
      onMcpRequest: (_req, res, parsed) => {
        if (parsed.method === "initialize") {
          res.writeHead(200, {
            "content-type": "application/json",
            "mcp-session-id": "sess-bad-ver",
          });
          res.end(
            JSON.stringify({
              jsonrpc: "2.0",
              id: parsed.id,
              result: { protocolVersion: "2024-11-05", capabilities: {} },
            }),
          );
          return true;
        }
        return false;
      },
    });
    state.activeTokens.set("tok", { access: "auto", scopes: [] });
    server.installFetchProxyForOrigin("http://127.0.0.1:3773");

    const client = new McpClient({ url: "http://127.0.0.1:3773/mcp", token: "tok" });
    await assert.rejects(
      () => client.call("t3_project_list", {}),
      (err: unknown) => err instanceof McpError && err.code === "unavailable",
    );
  });

  it("fails closed when notifications/initialized returns non-202/204 or non-empty body", async () => {
    let notifyStatus = 200;
    let notifyBody = "";
    const { server, state } = await createMockT3Server({
      onMcpRequest: (_req, res, parsed) => {
        if (parsed.method === "notifications/initialized") {
          res.writeHead(notifyStatus, { "content-type": "application/json" });
          res.end(notifyBody);
          return true;
        }
        return false;
      },
    });
    state.activeTokens.set("tok", { access: "auto", scopes: [] });
    server.installFetchProxyForOrigin("http://127.0.0.1:3773");

    const client1 = new McpClient({ url: "http://127.0.0.1:3773/mcp", token: "tok" });
    await assert.rejects(
      () => client1.call("t3_project_list", {}),
      (err: unknown) => err instanceof McpError && err.code === "unavailable",
    );

    notifyStatus = 202;
    notifyBody = '{"unexpected":true}';
    const client2 = new McpClient({ url: "http://127.0.0.1:3773/mcp", token: "tok" });
    await assert.rejects(
      () => client2.call("t3_project_list", {}),
      (err: unknown) => err instanceof McpError && err.code === "unavailable",
    );
  });

  it("parses chunked SSE with notifications before response, and rejects malformed/duplicate/empty SSE", async () => {
    let sseMode: "valid" | "empty" | "mismatch" | "duplicate" | "server-request" | "wrong-ctype" =
      "valid";
    const { server, state } = await createMockT3Server({
      onToolCall: async ({ id }, res) => {
        if (sseMode === "wrong-ctype") {
          res.writeHead(200, { "content-type": "text/html" });
          res.end("<html>proxy error</html>");
          return true;
        }
        res.writeHead(200, { "content-type": "text/event-stream" });
        if (sseMode === "valid") {
          res.write(": keepalive\r\n\r\n");
          res.write('event: message\r\ndata: {"jsonrpc":"2.0","method":"notifications/progress","params":{"progress":1}}\r\n\r\n');
          await new Promise((r) => setTimeout(r, 5));
          const json = JSON.stringify({
            jsonrpc: "2.0",
            id,
            result: { structuredContent: { streamed: true } },
          });
          // Split across chunks including \r / \n boundary.
          res.write(`data: ${json.slice(0, 15)}`);
          res.write(`${json.slice(15)}\r`);
          res.write("\n\r\n");
          res.end();
        } else if (sseMode === "empty") {
          res.write(': only comment\n\ndata: {"jsonrpc":"2.0","method":"notifications/tools/list_changed"}\n\n');
          res.end();
        } else if (sseMode === "mismatch") {
          res.write(`data: ${JSON.stringify({ jsonrpc: "2.0", id: id + 999, result: {} })}\n\n`);
          res.end();
        } else if (sseMode === "duplicate") {
          const frame = `data: ${JSON.stringify({ jsonrpc: "2.0", id, result: { structuredContent: { a: 1 } } })}\n\n`;
          res.write(frame);
          res.write(frame);
          res.end();
        } else if (sseMode === "server-request") {
          res.write(
            `data: ${JSON.stringify({ jsonrpc: "2.0", id: 77, method: "roots/list", params: {} })}\n\n`,
          );
          res.end();
        }
        return true;
      },
    });
    state.activeTokens.set("tok", { access: "auto", scopes: [] });
    server.installFetchProxyForOrigin("http://127.0.0.1:3773");

    const client = new McpClient({ url: "http://127.0.0.1:3773/mcp", token: "tok" });
    assert.deepEqual(await client.call("t3_project_list", {}), { streamed: true });

    for (const badMode of [
      "empty",
      "mismatch",
      "duplicate",
      "server-request",
      "wrong-ctype",
    ] as const) {
      sseMode = badMode;
      await assert.rejects(
        () => client.call("t3_project_list", {}),
        (err: unknown) => err instanceof McpError && err.code === "unavailable",
        `Expected SSE mode ${badMode} to fail closed`,
      );
    }
  });

  it("fails closed on oversized response bodies and unexpected HTTP redirects", async () => {
    let mode: "oversize" | "redirect" = "oversize";
    const { server, state } = await createMockT3Server({
      onToolCall: (_req, res) => {
        if (mode === "redirect") {
          res.writeHead(302, { location: "https://evil.example/steal" });
          res.end();
          return true;
        }
        res.writeHead(200, { "content-type": "application/json" });
        // Stream > 4 MiB without Content-Length.
        const chunk = "a".repeat(256 * 1024);
        for (let i = 0; i < 20; i += 1) {
          res.write(chunk);
        }
        res.end();
        return true;
      },
    });
    state.activeTokens.set("tok", { access: "auto", scopes: [] });
    server.installFetchProxyForOrigin("http://127.0.0.1:3773");

    const client = new McpClient({ url: "http://127.0.0.1:3773/mcp", token: "tok" });
    await assert.rejects(
      () => client.call("t3_project_list", {}),
      (err: unknown) => err instanceof McpError && err.code === "unavailable",
    );

    mode = "redirect";
    await assert.rejects(
      () => client.call("t3_project_list", {}),
      (err: unknown) => err instanceof McpError && err.code === "unavailable",
    );
  });

  it("fails closed on mismatched mcp-protocol-version response header and invalid call arguments", async () => {
    const { server, state } = await createMockT3Server({
      onToolCall: ({ id }, res) => {
        res.writeHead(200, {
          "content-type": "application/json",
          "mcp-protocol-version": "2024-11-05",
        });
        res.end(
          JSON.stringify({
            jsonrpc: "2.0",
            id,
            result: { structuredContent: { ok: true } },
          }),
        );
        return true;
      },
    });
    state.activeTokens.set("tok", { access: "auto", scopes: [] });
    server.installFetchProxyForOrigin("http://127.0.0.1:3773");

    const client = new McpClient({ url: "http://127.0.0.1:3773/mcp", token: "tok" });

    await assert.rejects(
      () => client.call("t3_project_list", null as never),
      (err: unknown) => err instanceof McpError && err.code === "invalid_request",
    );
    await assert.rejects(
      () => client.call("t3_project_list", [] as never),
      (err: unknown) => err instanceof McpError && err.code === "invalid_request",
    );

    const circular: Record<string, unknown> = {};
    circular.self = circular;
    await assert.rejects(
      () => client.call("t3_project_list", circular),
      (err: unknown) => err instanceof McpError && err.code === "invalid_request",
    );

    await assert.rejects(
      () => client.call("t3_project_list", {}),
      (err: unknown) => err instanceof McpError && err.code === "unavailable",
    );
  });

  it("refreshes token on 401 and rebuilds session on 404 during tools() discovery", async () => {
    const stateDir = await makeTempDir("t3talk-tools-retry-");
    const cli = await createStubT3Cli({});
    const { server, state } = await createMockT3Server();
    server.installFetchProxyForOrigin("http://127.0.0.1:3773");

    const client = new McpClient({
      url: "http://127.0.0.1:3773/mcp",
      t3Path: cli.t3Path,
      stateDir,
    });
    const list1 = await client.tools();
    assert.ok(list1.length > 0);
    assert.equal(state.tokenCount, 1);
    assert.equal(state.initCount, 1);

    // Clear sessions -> 404 rebuild on tools()
    state.activeSessions.clear();
    const list2 = await client.tools();
    assert.equal(list2.length, list1.length);
    assert.equal(state.initCount, 2);

    // Clear tokens -> 401 refresh on tools()
    state.activeTokens.clear();
    const list3 = await client.tools();
    assert.equal(list3.length, list1.length);
    assert.equal(state.tokenCount, 2);
  });

  it("distinguishes timeout and caller abort via AbortSignal", async () => {
    const { server, state } = await createMockT3Server({
      onToolCall: async ({ id }, res) => {
        await new Promise((r) => setTimeout(r, 300));
        if (!res.destroyed) {
          res.writeHead(200, { "content-type": "application/json" });
          res.end(JSON.stringify({ jsonrpc: "2.0", id, result: { structuredContent: {} } }));
        }
        return true;
      },
    });
    state.activeTokens.set("tok", { access: "auto", scopes: [] });
    server.installFetchProxyForOrigin("http://127.0.0.1:3773");

    const client = new McpClient({ url: "http://127.0.0.1:3773/mcp", token: "tok" });
    await client.tools(); // complete handshake before timing out call

    await assert.rejects(
      () => client.call("t3_project_list", {}, AbortSignal.timeout(40)),
      (err: unknown) => err instanceof McpError && err.code === "timeout",
    );

    const ac = new AbortController();
    setTimeout(() => ac.abort(), 40);
    await assert.rejects(
      () => client.call("t3_project_list", {}, ac.signal),
      (err: unknown) => err instanceof McpError && err.code === "aborted",
    );
  });
});

describe("401 refresh, 404 session rebuild, concurrency & no double mutations", () => {
  it("refreshes revoked local token on 401 once, and fails closed if still 401", async () => {
    const stateDir = await makeTempDir("t3talk-401-");
    const cli = await createStubT3Cli({});
    const { server, state } = await createMockT3Server();
    server.installFetchProxyForOrigin("http://127.0.0.1:3773");

    const client = new McpClient({
      url: "http://127.0.0.1:3773/mcp",
      t3Path: cli.t3Path,
      stateDir,
    });
    await client.call("t3_project_list", {});
    assert.equal(state.tokenCount, 1);

    // Revoke current token server-side -> next call gets 401, refreshes once, succeeds.
    state.activeTokens.clear();
    const res = await client.call<{ ok: boolean }>("t3_thread_send", {
      threadId: "t-1",
      message: "hi",
    });
    assert.equal(res.ok, true);
    assert.equal(state.tokenCount, 2);
    assert.equal(state.toolCallCount, 2); // 1 from t3_project_list + 1 from t3_thread_send

    // Always return 401 -> refreshes at most once and fails closed with auth.
    state.onMcpRequest = (_req, resObj) => {
      resObj.writeHead(401, { "content-type": "application/json" });
      resObj.end(JSON.stringify({ error: "invalid_mcp_credential" }));
      return true;
    };
    const tokenCountBefore = state.tokenCount;
    await assert.rejects(
      () => client.call("t3_project_list", {}),
      (err: unknown) => err instanceof McpError && err.code === "auth",
    );
    assert.equal(state.tokenCount, tokenCountBefore + 1);
  });

  it("rebuilds expired MCP session on 404 once without double mutation, and never retries 5xx", async () => {
    const { server, state } = await createMockT3Server();
    state.activeTokens.set("tok", { access: "auto", scopes: [] });
    server.installFetchProxyForOrigin("http://127.0.0.1:3773");

    const client = new McpClient({ url: "http://127.0.0.1:3773/mcp", token: "tok" });
    await client.call("t3_project_list", {});
    assert.equal(state.initCount, 1);

    // Simulate T3 restart clearing in-memory sessions -> 404 before execution -> rebuild once.
    state.activeSessions.clear();
    const launchRes = await client.call<{ ok: boolean }>("t3_thread_launch", { projectId: "p-1" });
    assert.equal(launchRes.ok, true);
    assert.equal(state.initCount, 2);
    assert.equal(state.toolCallCount, 2); // 1 project_list + 1 thread_launch

    // Simulate 503 AFTER tools/call was sent -> MUST NOT retry (avoid double mutation!).
    let postMutationAttempts = 0;
    state.onToolCall = (_req, res) => {
      postMutationAttempts += 1;
      res.writeHead(503, { "content-type": "application/json" });
      res.end(JSON.stringify({ error: "gateway_timeout" }));
      return true;
    };
    await assert.rejects(
      () => client.call("t3_thread_send", { threadId: "t-1", message: "once only" }),
      (err: unknown) => err instanceof McpError && err.code === "unavailable",
    );
    assert.equal(postMutationAttempts, 1, "Mutating tools/call must never be retried on 5xx");
  });

  it("deduplicates concurrent bootstrap, handshake, tools/list, and concurrent 401 refreshes", async () => {
    const stateDir = await makeTempDir("t3talk-concurrent-");
    const cli = await createStubT3Cli({ delayMs: 25 });
    const { server, state } = await createMockT3Server();
    server.installFetchProxyForOrigin("http://127.0.0.1:3773");

    const client = new McpClient({
      url: "http://127.0.0.1:3773/mcp",
      t3Path: cli.t3Path,
      stateDir,
    });

    const results = await Promise.all(
      Array.from({ length: 8 }, (_, idx) =>
        client.call<{ ok: boolean; echo: { n: number } }>("t3_project_list", { n: idx }),
      ),
    );
    assert.equal(results.length, 8);
    for (let i = 0; i < 8; i += 1) {
      assert.equal(results[i]!.echo.n, i);
    }
    assert.equal((await cli.readCalls()).length, 1);
    assert.equal(state.registerCount, 1);
    assert.equal(state.tokenCount, 1);
    assert.equal(state.initCount, 1);
    assert.equal(state.toolsListCount, 1);

    // Trigger 5 concurrent 401s simultaneously -> only ONE re-bootstrap!
    state.activeTokens.clear();
    const after401 = await Promise.all(
      Array.from({ length: 5 }, (_, idx) =>
        client.call<{ ok: boolean; echo: { r: number } }>("t3_project_list", { r: idx }),
      ),
    );
    assert.equal(after401.length, 5);
    assert.equal((await cli.readCalls()).length, 2);
    assert.equal(state.tokenCount, 2);
  });

  it("isolates one caller's abort from sibling callers waiting on shared bootstrap", async () => {
    const cli = await createStubT3Cli({ delayMs: 80 });
    const { server, state } = await createMockT3Server();
    server.installFetchProxyForOrigin("http://127.0.0.1:3773");

    const client = new McpClient({ url: "http://127.0.0.1:3773/mcp", t3Path: cli.t3Path });
    const ac = new AbortController();
    setTimeout(() => ac.abort(), 15);

    const [abortedOutcome, siblingOutcome] = await Promise.allSettled([
      client.call("t3_project_list", {}, ac.signal),
      client.call<{ ok: boolean }>("t3_project_list", {}),
    ]);

    assert.equal(abortedOutcome.status, "rejected");
    assert.ok(abortedOutcome.reason instanceof McpError);
    assert.equal(abortedOutcome.reason.code, "aborted");

    assert.equal(siblingOutcome.status, "fulfilled");
    assert.equal(siblingOutcome.value.ok, true);
    assert.equal(state.tokenCount, 1);
  });
});

describe("McpError classification & no raw error / secret leakage", () => {
  it("classifies HTTP 403 and tool/JSON-RPC errors without leaking upstream messages", async () => {
    const SENTINEL = "RAW_SENSITIVE_DETAIL_8841";
    let scenario = "";
    const { server, state } = await createMockT3Server({
      onToolCall: ({ id }, res) => {
        if (scenario === "http_403") {
          res.writeHead(403, { "content-type": "application/json" });
          res.end(JSON.stringify({ error: "linked_environments_off", message: SENTINEL }));
          return true;
        }
        if (scenario === "thread_not_found") {
          res.writeHead(200, { "content-type": "application/json" });
          res.end(
            JSON.stringify({
              jsonrpc: "2.0",
              id,
              result: {
                isError: true,
                content: [
                  {
                    type: "text",
                    text: JSON.stringify({ code: "thread_not_found", message: SENTINEL }),
                  },
                ],
              },
            }),
          );
          return true;
        }
        if (scenario === "plain_not_found") {
          res.writeHead(200, { "content-type": "application/json" });
          res.end(
            JSON.stringify({
              jsonrpc: "2.0",
              id,
              result: {
                isError: true,
                content: [{ type: "text", text: `Project ${SENTINEL} not found` }],
              },
            }),
          );
          return true;
        }
        if (scenario === "capability_denied") {
          res.writeHead(200, { "content-type": "application/json" });
          res.end(
            JSON.stringify({
              jsonrpc: "2.0",
              id,
              result: {
                isError: true,
                structuredContent: { code: "capability_denied", message: SENTINEL },
                content: [{ type: "text", text: SENTINEL }],
              },
            }),
          );
          return true;
        }
        if (scenario === "provider_unavailable") {
          res.writeHead(200, { "content-type": "application/json" });
          res.end(
            JSON.stringify({
              jsonrpc: "2.0",
              id,
              result: {
                isError: true,
                content: [
                  {
                    type: "text",
                    text: JSON.stringify({ code: "provider_unavailable", message: SENTINEL }),
                  },
                ],
              },
            }),
          );
          return true;
        }
        if (scenario === "generic_tool_error") {
          res.writeHead(200, { "content-type": "application/json" });
          res.end(
            JSON.stringify({
              jsonrpc: "2.0",
              id,
              result: {
                isError: true,
                content: [{ type: "text", text: `unexpected failure: ${SENTINEL}` }],
              },
            }),
          );
          return true;
        }
        if (scenario === "jsonrpc_not_found") {
          res.writeHead(200, { "content-type": "application/json" });
          res.end(
            JSON.stringify({
              jsonrpc: "2.0",
              id,
              error: { code: -32002, message: `Missing ${SENTINEL}` },
            }),
          );
          return true;
        }
        if (scenario === "jsonrpc_invalid_params") {
          res.writeHead(200, { "content-type": "application/json" });
          res.end(
            JSON.stringify({
              jsonrpc: "2.0",
              id,
              error: { code: -32602, message: `Unknown argument ${SENTINEL}` },
            }),
          );
          return true;
        }
        if (scenario === "jsonrpc_tool_missing") {
          res.writeHead(200, { "content-type": "application/json" });
          res.end(
            JSON.stringify({
              jsonrpc: "2.0",
              id,
              error: { code: -32602, message: `Tool '${SENTINEL}' not found` },
            }),
          );
          return true;
        }
        return false;
      },
    });
    state.activeTokens.set("tok", { access: "auto", scopes: [] });
    server.installFetchProxyForOrigin("http://127.0.0.1:3773");

    const client = new McpClient({ url: "http://127.0.0.1:3773/mcp", token: "tok" });

    const cases: Array<[string, string]> = [
      ["http_403", "forbidden"],
      ["thread_not_found", "not_found"],
      ["plain_not_found", "not_found"],
      ["capability_denied", "forbidden"],
      ["provider_unavailable", "unavailable"],
      ["generic_tool_error", "tool_error"],
      ["jsonrpc_not_found", "not_found"],
      ["jsonrpc_invalid_params", "invalid_request"],
      ["jsonrpc_tool_missing", "not_found"],
    ];

    for (const [name, expectedCode] of cases) {
      scenario = name;
      await assert.rejects(
        () => client.call("t3_thread_read", { threadId: "t-1" }),
        (err: unknown) => {
          assert.ok(err instanceof McpError, `Expected McpError for ${name}`);
          assert.equal(err.code, expectedCode, `Unexpected code for ${name}`);
          assert.ok(!err.message.includes(SENTINEL), `Raw error leaked for ${name}`);
          return true;
        },
      );
    }
  });
});
