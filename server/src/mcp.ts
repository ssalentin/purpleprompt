import { listen, type Wake } from "./events.js";
import { execFile } from "node:child_process";
import { createHash, randomBytes } from "node:crypto";
import { constants as fsConstants } from "node:fs";
import * as fs from "node:fs/promises";
import * as path from "node:path";

export type McpAccessLevel = "auto" | "approval-required" | "full-access";

export type McpErrorCode =
  | "auth"
  | "forbidden"
  | "not_found"
  | "timeout"
  | "aborted"
  | "unavailable"
  | "invalid_request"
  | "tool_error";

export interface McpTool {
  name: string;
  description?: string;
  inputSchema?: unknown;
}

export interface McpClientOptions {
  url: string;
  token?: string;
  access?: McpAccessLevel;
  t3Path?: string;
  stateDir?: string;
  allowedTools?: ReadonlyArray<string>;
}

export const CORE_T3_TOOLS = [
  "t3_project_list",
  "t3_thread_list",
  "t3_thread_read",
  "t3_thread_wait",
  "t3_thread_update",
  "t3_thread_search",
  "t3_pending_request",
  "t3_thread_launch",
  "t3_thread_send",
  "t3_thread_interrupt",
  "t3_thread_organize",
] as const;

export type CoreT3ToolName = (typeof CORE_T3_TOOLS)[number];

export class McpError extends Error {
  public readonly code: McpErrorCode;

  constructor(code: McpErrorCode, message: string) {
    super(message);
    this.name = "McpError";
    this.code = code;
  }
}

const LOCAL_MCP_ORIGIN = "http://127.0.0.1:3773";
const LOCAL_MCP_URL = `${LOCAL_MCP_ORIGIN}/mcp`;
const OAUTH_REDIRECT_URI = "http://127.0.0.1/callback";
const OAUTH_CLIENT_NAME = "Purple Prompt";
const MCP_PROTOCOL_VERSION = "2025-06-18";
const MCP_CLIENT_INFO = { name: "purpleprompt", version: "0.10.0" } as const;

const ACCESS_LEVELS = new Set<McpAccessLevel>(["auto", "approval-required", "full-access"]);

const ACCESS_SCOPES: Readonly<Record<McpAccessLevel, ReadonlyArray<string>>> = {
  auto: ["orchestration:read", "orchestration:operate"],
  "approval-required": ["orchestration:read", "orchestration:operate"],
  "full-access": [
    "orchestration:read",
    "orchestration:operate",
    "settings:write",
    "source-control:write",
  ],
};

const TOOL_NAME_PATTERN = /^[A-Za-z0-9_.:-]{1,128}$/;
const SESSION_ID_PATTERN = /^[\x21-\x7E]{1,512}$/;

const HANDSHAKE_TIMEOUT_MS = 10_000;
const OAUTH_STEP_TIMEOUT_MS = 15_000;
const CLI_TIMEOUT_MS = 15_000;
const TOOLS_LIST_TIMEOUT_MS = 15_000;
const TOOL_CALL_TIMEOUT_MS = 60_000;

const MAX_OAUTH_RESPONSE_BYTES = 64 * 1024;
const MAX_CLI_STDOUT_BYTES = 64 * 1024;
const MAX_NOTIFICATION_RESPONSE_BYTES = 4 * 1024;
const MAX_MCP_RESPONSE_BYTES = 4 * 1024 * 1024;
const MAX_CACHE_FILE_BYTES = 16 * 1024;
const MAX_SSE_EVENTS = 1_000;
const MAX_TOOL_LIST_PAGES = 50;
const MAX_DISCOVERED_TOOLS = 2_000;
const TOKEN_EXPIRY_BUFFER_MS = 60_000;

interface CachedToken {
  readonly token: string;
  readonly issuedAt: number;
  readonly expiresAt: number;
}

interface DiskTokenCache {
  readonly version: 1;
  readonly url: string;
  readonly access: McpAccessLevel;
  readonly scopes: ReadonlyArray<string>;
  readonly token: string;
  readonly issuedAt: number;
  readonly expiresAt: number;
}

interface McpSession {
  readonly id: symbol;
  readonly token: string;
  readonly sessionId: string | undefined;
  readonly protocolVersion: string;
  discoveredTools: ReadonlySet<string> | undefined;
  toolsLoadPromise: Promise<ReadonlySet<string>> | undefined;
}

interface InFlightSession {
  readonly token: string;
  readonly promise: Promise<McpSession>;
}

interface JsonRpcErrorObject {
  readonly code: number;
  readonly message: string;
  readonly data?: unknown;
}

interface JsonRpcResponse {
  readonly jsonrpc: "2.0";
  readonly id: number;
  readonly result?: unknown;
  readonly error?: JsonRpcErrorObject;
}

class SessionExpiredError extends Error {
  constructor() {
    super("MCP session expired");
    this.name = "SessionExpiredError";
  }
}

class UnauthorizedHttpError extends Error {
  constructor() {
    super("MCP HTTP 401");
    this.name = "UnauthorizedHttpError";
  }
}

function isTokenFresh(entry: CachedToken, now: number): boolean {
  const ttlMs = Math.max(0, entry.expiresAt - entry.issuedAt);
  const bufferMs = Math.min(TOKEN_EXPIRY_BUFFER_MS, Math.floor(ttlMs / 4));
  return entry.expiresAt > now + bufferMs;
}

function isPlainObject(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function isTimeoutReason(reason: unknown): boolean {
  if (reason instanceof McpError) {
    return reason.code === "timeout";
  }
  if (typeof reason === "object" && reason !== null && "name" in reason) {
    const name = (reason as { name?: unknown }).name;
    return name === "TimeoutError";
  }
  return false;
}

function errorFromAbortSignal(signal: AbortSignal): McpError {
  if (isTimeoutReason(signal.reason)) {
    return new McpError("timeout", "MCP request timed out");
  }
  return new McpError("aborted", "MCP request was aborted");
}

function createOperationSignal(
  timeoutMs: number,
  callerSignal?: AbortSignal,
): {
  readonly signal: AbortSignal;
  readonly isTimedOut: () => boolean;
  readonly isCallerAborted: () => boolean;
  readonly cleanup: () => void;
} {
  const controller = new AbortController();
  let timedOut = false;
  let callerAborted = false;

  const onCallerAbort = (): void => {
    callerAborted = true;
    controller.abort(callerSignal?.reason);
  };

  if (callerSignal?.aborted) {
    callerAborted = true;
    controller.abort(callerSignal.reason);
  } else if (callerSignal) {
    callerSignal.addEventListener("abort", onCallerAbort, { once: true });
  }

  const timer = setTimeout(() => {
    timedOut = true;
    controller.abort(new McpError("timeout", "MCP request timed out"));
  }, timeoutMs);
  timer.unref?.();

  const cleanup = (): void => {
    clearTimeout(timer);
    if (callerSignal) {
      callerSignal.removeEventListener("abort", onCallerAbort);
    }
  };

  return {
    signal: controller.signal,
    isTimedOut: () => timedOut,
    isCallerAborted: () => callerAborted,
    cleanup,
  };
}

function awaitWithCallerSignal<T>(promise: Promise<T>, signal?: AbortSignal): Promise<T> {
  if (!signal) {
    return promise;
  }
  if (signal.aborted) {
    return Promise.reject(errorFromAbortSignal(signal));
  }
  return new Promise<T>((resolve, reject) => {
    const onAbort = (): void => {
      reject(errorFromAbortSignal(signal));
    };
    signal.addEventListener("abort", onAbort, { once: true });
    promise.then(
      (value) => {
        signal.removeEventListener("abort", onAbort);
        resolve(value);
      },
      (error) => {
        signal.removeEventListener("abort", onAbort);
        reject(error);
      },
    );
  });
}

function parseMediaType(contentType: string | null): string {
  if (!contentType) return "";
  return contentType.split(";", 1)[0]?.trim().toLowerCase() ?? "";
}

function validateUrlAndMode(
  rawUrl: string,
  rawToken: string | undefined,
): {
  readonly url: string;
  readonly isLocalBootstrapEndpoint: boolean;
  readonly explicitToken: string | undefined;
} {
  if (typeof rawUrl !== "string" || rawUrl.trim().length === 0 || rawUrl !== rawUrl.trim()) {
    throw new McpError("invalid_request", "Invalid MCP endpoint URL");
  }
  if (rawUrl.includes("#")) {
    throw new McpError("invalid_request", "MCP endpoint URL must not include a fragment");
  }

  let parsed: URL;
  try {
    parsed = new URL(rawUrl);
  } catch {
    throw new McpError("invalid_request", "Invalid MCP endpoint URL");
  }

  if (parsed.username !== "" || parsed.password !== "") {
    throw new McpError("invalid_request", "MCP endpoint URL must not contain credentials");
  }

  let explicitToken: string | undefined;
  if (rawToken !== undefined) {
    if (typeof rawToken !== "string") {
      throw new McpError("auth", "Invalid MCP bearer token");
    }
    const trimmed = rawToken.trim();
    if (trimmed.length === 0 || /[\r\n\0]/.test(trimmed)) {
      throw new McpError("auth", "Invalid MCP bearer token");
    }
    explicitToken = trimmed;
  }

  if (parsed.protocol === "http:") {
    const isExactLocal =
      parsed.origin === LOCAL_MCP_ORIGIN &&
      parsed.pathname === "/mcp" &&
      parsed.search === "" &&
      !rawUrl.includes("?") &&
      parsed.href === LOCAL_MCP_URL;
    if (!isExactLocal) {
      throw new McpError(
        "invalid_request",
        "Insecure HTTP is only permitted for the local T3 MCP endpoint",
      );
    }
    return {
      url: LOCAL_MCP_URL,
      isLocalBootstrapEndpoint: true,
      explicitToken,
    };
  }

  if (parsed.protocol === "https:") {
    if (explicitToken === undefined) {
      throw new McpError("auth", "Explicit MCP bearer token is required for HTTPS endpoints");
    }
    return {
      url: parsed.href,
      isLocalBootstrapEndpoint: false,
      explicitToken,
    };
  }

  throw new McpError("invalid_request", "Unsupported MCP endpoint URL scheme");
}

function validateAccessLevel(access: McpAccessLevel | undefined): McpAccessLevel {
  if (access === undefined) {
    return "auto";
  }
  if (typeof access !== "string" || !ACCESS_LEVELS.has(access)) {
    throw new McpError("invalid_request", "Unsupported MCP access level");
  }
  return access;
}

function validateT3Path(t3Path: string | undefined): string {
  if (t3Path === undefined) {
    return "t3";
  }
  if (typeof t3Path !== "string" || t3Path.trim().length === 0 || t3Path.includes("\0")) {
    throw new McpError("invalid_request", "Invalid T3 CLI executable path");
  }
  return t3Path.trim();
}

function validateStateDir(stateDir: string | undefined): string | undefined {
  if (stateDir === undefined) {
    return undefined;
  }
  if (typeof stateDir !== "string" || stateDir.trim().length === 0 || stateDir.includes("\0")) {
    throw new McpError("invalid_request", "Invalid state directory path");
  }
  return path.resolve(stateDir.trim());
}

function validateAllowedTools(
  allowedTools: ReadonlyArray<string> | undefined,
): ReadonlySet<string> | undefined {
  if (allowedTools === undefined) {
    return undefined;
  }
  if (!Array.isArray(allowedTools)) {
    throw new McpError("invalid_request", "Invalid MCP tool allowlist");
  }
  const set = new Set<string>();
  for (const name of allowedTools) {
    if (typeof name !== "string" || !TOOL_NAME_PATTERN.test(name)) {
      throw new McpError("invalid_request", "Invalid tool name in MCP allowlist");
    }
    set.add(name);
  }
  return set;
}

function hasExactScopes(
  granted: ReadonlyArray<string>,
  required: ReadonlyArray<string>,
): boolean {
  const grantedSet = new Set(granted);
  if (grantedSet.size !== required.length) {
    return false;
  }
  return required.every((scope) => grantedSet.has(scope));
}

function hasRequiredScopes(
  granted: ReadonlyArray<string>,
  required: ReadonlyArray<string>,
): boolean {
  const grantedSet = new Set(granted);
  return required.every((scope) => grantedSet.has(scope));
}

async function readBoundedText(
  response: Response,
  maxBytes: number,
  op: ReturnType<typeof createOperationSignal>,
): Promise<string> {
  const contentLengthHeader = response.headers.get("content-length");
  if (contentLengthHeader !== null) {
    const declared = Number(contentLengthHeader.trim());
    if (Number.isFinite(declared) && declared > maxBytes) {
      await response.body?.cancel().catch(() => undefined);
      throw new McpError("unavailable", "MCP response exceeded maximum allowed size");
    }
  }

  if (response.body === null) {
    return "";
  }

  const reader = response.body.getReader();
  const decoder = new TextDecoder("utf-8", { fatal: false });
  let totalBytes = 0;
  let text = "";

  try {
    while (true) {
      if (op.signal.aborted) {
        throw op.isTimedOut()
          ? new McpError("timeout", "MCP request timed out")
          : errorFromAbortSignal(op.signal);
      }
      const { done, value } = await reader.read();
      if (done) {
        break;
      }
      totalBytes += value.byteLength;
      if (totalBytes > maxBytes) {
        await reader.cancel().catch(() => undefined);
        throw new McpError("unavailable", "MCP response exceeded maximum allowed size");
      }
      text += decoder.decode(value, { stream: true });
    }
    text += decoder.decode();
    return text;
  } catch (error) {
    await reader.cancel().catch(() => undefined);
    if (error instanceof McpError) {
      throw error;
    }
    if (op.isTimedOut()) {
      throw new McpError("timeout", "MCP request timed out");
    }
    if (op.isCallerAborted() || op.signal.aborted) {
      throw errorFromAbortSignal(op.signal);
    }
    throw new McpError("unavailable", "Failed to read MCP response stream");
  } finally {
    reader.releaseLock();
  }
}

function validateJsonRpcResponseObject(
  value: unknown,
  expectedId: number,
): JsonRpcResponse {
  if (!isPlainObject(value)) {
    throw new McpError("unavailable", "Malformed MCP JSON-RPC response");
  }
  if (value.jsonrpc !== "2.0") {
    throw new McpError("unavailable", "Invalid MCP JSON-RPC version");
  }
  if ("method" in value && value.method !== undefined) {
    throw new McpError("unavailable", "Unexpected MCP JSON-RPC method in response");
  }
  if (value.id !== expectedId) {
    throw new McpError("unavailable", "Mismatched MCP JSON-RPC response id");
  }

  const hasResult = Object.prototype.hasOwnProperty.call(value, "result") && value.result !== undefined;
  const hasError = Object.prototype.hasOwnProperty.call(value, "error") && value.error !== undefined;
  if (hasResult === hasError) {
    throw new McpError("unavailable", "Invalid MCP JSON-RPC response envelope");
  }

  if (hasError) {
    const errObj = value.error;
    if (
      !isPlainObject(errObj) ||
      typeof errObj.code !== "number" ||
      !Number.isFinite(errObj.code) ||
      typeof errObj.message !== "string"
    ) {
      throw new McpError("unavailable", "Malformed MCP JSON-RPC error object");
    }
    return {
      jsonrpc: "2.0",
      id: expectedId,
      error: {
        code: errObj.code,
        message: errObj.message,
        ...(Object.prototype.hasOwnProperty.call(errObj, "data") ? { data: errObj.data } : {}),
      },
    };
  }

  return {
    jsonrpc: "2.0",
    id: expectedId,
    result: value.result,
  };
}

async function readBoundedSseJsonRpc(
  response: Response,
  expectedId: number,
  maxBytes: number,
  op: ReturnType<typeof createOperationSignal>,
): Promise<JsonRpcResponse> {
  const contentLengthHeader = response.headers.get("content-length");
  if (contentLengthHeader !== null) {
    const declared = Number(contentLengthHeader.trim());
    if (Number.isFinite(declared) && declared > maxBytes) {
      await response.body?.cancel().catch(() => undefined);
      throw new McpError("unavailable", "MCP SSE response exceeded maximum allowed size");
    }
  }

  if (response.body === null) {
    throw new McpError("unavailable", "Empty MCP SSE response");
  }

  const reader = response.body.getReader();
  const decoder = new TextDecoder("utf-8", { fatal: false });
  let totalBytes = 0;
  let lineBuffer = "";
  let pendingCR = false;
  let eventType = "";
  let dataLines: Array<string> = [];
  let eventCount = 0;
  let matchedResponse: JsonRpcResponse | undefined;

  const dispatchEvent = (): void => {
    const currentType = eventType;
    const currentData = dataLines;
    eventType = "";
    dataLines = [];

    if (currentData.length === 0) {
      return;
    }

    if (currentType !== "" && currentType !== "message") {
      throw new McpError("unavailable", "Unsupported MCP SSE event type");
    }

    eventCount += 1;
    if (eventCount > MAX_SSE_EVENTS) {
      throw new McpError("unavailable", "MCP SSE stream exceeded maximum event limit");
    }

    const payloadText = currentData.join("\n");
    let parsed: unknown;
    try {
      parsed = JSON.parse(payloadText);
    } catch {
      throw new McpError("unavailable", "Malformed JSON in MCP SSE stream");
    }

    if (!isPlainObject(parsed) || parsed.jsonrpc !== "2.0") {
      throw new McpError("unavailable", "Invalid JSON-RPC message in MCP SSE stream");
    }

    const hasMethod = typeof parsed.method === "string";
    const hasId = Object.prototype.hasOwnProperty.call(parsed, "id") && parsed.id !== undefined;

    if (hasMethod && !hasId) {
      // Valid server notification: ignore while waiting for matching JSON-RPC response.
      return;
    }
    if (hasMethod && hasId) {
      // Server-initiated request: unsupported; fail closed.
      throw new McpError("unavailable", "Unsupported server request in MCP SSE stream");
    }

    if (matchedResponse !== undefined) {
      throw new McpError("unavailable", "Duplicate JSON-RPC response in MCP SSE stream");
    }
    matchedResponse = validateJsonRpcResponseObject(parsed, expectedId);
  };

  const processLine = (line: string): void => {
    if (line === "") {
      dispatchEvent();
      return;
    }
    if (line.startsWith(":")) {
      return;
    }
    const colonIdx = line.indexOf(":");
    let field: string;
    let value: string;
    if (colonIdx === -1) {
      field = line;
      value = "";
    } else {
      field = line.slice(0, colonIdx);
      value = line.slice(colonIdx + 1);
      if (value.startsWith(" ")) {
        value = value.slice(1);
      }
    }
    if (field === "data") {
      dataLines.push(value);
    } else if (field === "event") {
      eventType = value;
    }
  };

  const consumeChunkText = (chunkText: string): void => {
    let text = chunkText;
    if (pendingCR) {
      pendingCR = false;
      if (text.startsWith("\n")) {
        text = text.slice(1);
      }
    }
    let start = 0;
    for (let i = 0; i < text.length; i += 1) {
      const ch = text.charCodeAt(i);
      if (ch === 10 /* \n */ || ch === 13 /* \r */) {
        const line = lineBuffer + text.slice(start, i);
        lineBuffer = "";
        processLine(line);
        if (ch === 13) {
          if (i + 1 < text.length) {
            if (text.charCodeAt(i + 1) === 10) {
              i += 1;
            }
          } else {
            pendingCR = true;
          }
        }
        start = i + 1;
      }
    }
    if (start < text.length) {
      lineBuffer += text.slice(start);
    }
  };

  try {
    while (true) {
      if (op.signal.aborted) {
        throw op.isTimedOut()
          ? new McpError("timeout", "MCP request timed out")
          : errorFromAbortSignal(op.signal);
      }
      const { done, value } = await reader.read();
      if (done) {
        break;
      }
      totalBytes += value.byteLength;
      if (totalBytes > maxBytes) {
        await reader.cancel().catch(() => undefined);
        throw new McpError("unavailable", "MCP SSE response exceeded maximum allowed size");
      }
      consumeChunkText(decoder.decode(value, { stream: true }));
    }
    const tail = decoder.decode();
    if (tail.length > 0) {
      consumeChunkText(tail);
    }
    if (lineBuffer.length > 0) {
      processLine(lineBuffer);
      lineBuffer = "";
    }
    if (dataLines.length > 0) {
      dispatchEvent();
    }
  } catch (error) {
    await reader.cancel().catch(() => undefined);
    if (error instanceof McpError) {
      throw error;
    }
    if (op.isTimedOut()) {
      throw new McpError("timeout", "MCP request timed out");
    }
    if (op.isCallerAborted() || op.signal.aborted) {
      throw errorFromAbortSignal(op.signal);
    }
    throw new McpError("unavailable", "Failed to read MCP SSE response stream");
  } finally {
    reader.releaseLock();
  }

  if (matchedResponse === undefined) {
    throw new McpError("unavailable", "MCP SSE stream ended without a matching response");
  }
  return matchedResponse;
}

function classifyFailureCodeString(rawCode: string): McpErrorCode | undefined {
  const code = rawCode.trim().toLowerCase();
  if (code.length === 0) return undefined;
  if (code === "not_found" || code.endsWith("_not_found") || code.endsWith("notfound") || code.endsWith("notfounderror")) {
    return "not_found";
  }
  if (
    code === "capability_denied" ||
    code === "runtime_mode_escalation_denied" ||
    code === "interaction_mode_escalation_denied" ||
    code === "forbidden" ||
    code === "forbiddenerror" ||
    code === "permission_denied" ||
    code === "insufficient_scope" ||
    code === "linked_environments_off"
  ) {
    return "forbidden";
  }
  if (
    code === "thread_credential_required" ||
    code === "unauthorized" ||
    code === "unauthenticated" ||
    code === "auth_invalid" ||
    code === "invalid_mcp_credential"
  ) {
    return "auth";
  }
  if (
    code === "provider_unavailable" ||
    code === "model_unavailable" ||
    code === "unavailable" ||
    code === "service_unavailable"
  ) {
    return "unavailable";
  }
  if (code === "timeout" || code === "timed_out") {
    return "timeout";
  }
  if (code === "invalid_request" || code === "invalid_params" || code === "target_required") {
    return "invalid_request";
  }
  return undefined;
}

function classifyFailureMessageText(rawText: string): McpErrorCode | undefined {
  if (/\bnot found\b|\bdoes not exist\b|\bno such\b/i.test(rawText)) {
    return "not_found";
  }
  if (
    /\bforbidden\b|\bpermission denied\b|\baccess denied\b|\bread-only access\b|\bfull-access\b|\bnot allowed\b|\bnot permitted\b|\bescalation\b|linked environments is off/i.test(
      rawText,
    )
  ) {
    return "forbidden";
  }
  if (/\bunauthorized\b|\bunauthenticated\b|\bcredential required\b|\binvalid token\b/i.test(rawText)) {
    return "auth";
  }
  if (/\btimed out\b|\btimeout\b/i.test(rawText)) {
    return "timeout";
  }
  if (/\bunavailable\b|\bcannot reach\b|\boffline\b/i.test(rawText)) {
    return "unavailable";
  }
  return undefined;
}

function safeMessageForErrorCode(code: McpErrorCode): string {
  switch (code) {
    case "auth":
      return "MCP authentication failed";
    case "forbidden":
      return "MCP operation was denied";
    case "not_found":
      return "Requested MCP resource was not found";
    case "timeout":
      return "MCP request timed out";
    case "aborted":
      return "MCP request was aborted";
    case "unavailable":
      return "MCP service is unavailable";
    case "invalid_request":
      return "Invalid MCP request parameters";
    case "tool_error":
      return "MCP tool execution failed";
  }
}

function extractCodesAndTextFromObject(obj: Record<string, unknown>): {
  codes: Array<string>;
  texts: Array<string>;
} {
  const codes: Array<string> = [];
  const texts: Array<string> = [];
  if (typeof obj.code === "string") codes.push(obj.code);
  if (typeof obj._tag === "string") codes.push(obj._tag);
  if (typeof obj.message === "string") texts.push(obj.message);
  if (isPlainObject(obj.error)) {
    if (typeof obj.error.code === "string") codes.push(obj.error.code);
    if (typeof obj.error._tag === "string") codes.push(obj.error._tag);
    if (typeof obj.error.message === "string") texts.push(obj.error.message);
  }
  return { codes, texts };
}

function classifyJsonRpcError(error: JsonRpcErrorObject): McpError {
  const candidateCodes: Array<string> = [];
  const candidateTexts: Array<string> = [error.message];

  if (isPlainObject(error.data)) {
    const extracted = extractCodesAndTextFromObject(error.data);
    candidateCodes.push(...extracted.codes);
    candidateTexts.push(...extracted.texts);
  }

  for (const candidate of candidateCodes) {
    const mapped = classifyFailureCodeString(candidate);
    if (mapped !== undefined) {
      return new McpError(mapped, safeMessageForErrorCode(mapped));
    }
  }

  if (error.code === -32002) {
    return new McpError("not_found", safeMessageForErrorCode("not_found"));
  }
  if (error.code === -32003) {
    return new McpError("forbidden", safeMessageForErrorCode("forbidden"));
  }

  for (const text of candidateTexts) {
    const mapped = classifyFailureMessageText(text);
    if (mapped !== undefined) {
      return new McpError(mapped, safeMessageForErrorCode(mapped));
    }
  }

  if (error.code === -32602) {
    return new McpError("invalid_request", safeMessageForErrorCode("invalid_request"));
  }
  if (error.code === -32601) {
    return new McpError("not_found", safeMessageForErrorCode("not_found"));
  }

  return new McpError("tool_error", safeMessageForErrorCode("tool_error"));
}

function extractTextBlocks(content: unknown): Array<string> | undefined {
  if (!Array.isArray(content)) {
    return undefined;
  }
  const texts: Array<string> = [];
  for (const item of content) {
    if (isPlainObject(item) && item.type === "text" && typeof item.text === "string") {
      texts.push(item.text);
    }
  }
  return texts;
}

function classifyToolResultError(result: Record<string, unknown>): McpError {
  const candidateCodes: Array<string> = [];
  const candidateTexts: Array<string> = [];

  if (isPlainObject(result.structuredContent)) {
    const extracted = extractCodesAndTextFromObject(result.structuredContent);
    candidateCodes.push(...extracted.codes);
    candidateTexts.push(...extracted.texts);
  }

  const textBlocks = extractTextBlocks(result.content);
  if (textBlocks !== undefined && textBlocks.length > 0) {
    const combined = textBlocks.join("\n").trim();
    if (combined.length > 0) {
      if (combined.startsWith("{")) {
        try {
          const parsed = JSON.parse(combined);
          if (isPlainObject(parsed)) {
            const extracted = extractCodesAndTextFromObject(parsed);
            candidateCodes.push(...extracted.codes);
            candidateTexts.push(...extracted.texts);
          }
        } catch {
          // Treat as plain text for classification only.
        }
      }
      candidateTexts.push(combined);
    }
  }

  for (const candidate of candidateCodes) {
    const mapped = classifyFailureCodeString(candidate);
    if (mapped !== undefined) {
      return new McpError(mapped, safeMessageForErrorCode(mapped));
    }
  }

  for (const text of candidateTexts) {
    const mapped = classifyFailureMessageText(text);
    if (mapped !== undefined) {
      return new McpError(mapped, safeMessageForErrorCode(mapped));
    }
  }

  return new McpError("tool_error", safeMessageForErrorCode("tool_error"));
}

function parseToolsListPage(result: unknown): {
  readonly tools: Array<McpTool>;
  readonly nextCursor: string | undefined;
} {
  if (!isPlainObject(result) || !Array.isArray(result.tools)) {
    throw new McpError("unavailable", "Malformed MCP tools/list response");
  }

  const tools: Array<McpTool> = [];
  for (const entry of result.tools) {
    if (!isPlainObject(entry) || typeof entry.name !== "string" || !TOOL_NAME_PATTERN.test(entry.name)) {
      throw new McpError("unavailable", "Malformed tool entry in MCP tools/list response");
    }
    if (entry.description !== undefined && typeof entry.description !== "string") {
      throw new McpError("unavailable", "Malformed tool description in MCP tools/list response");
    }
    const tool: McpTool = {
      name: entry.name,
      ...(entry.description !== undefined ? { description: entry.description } : {}),
      ...(Object.prototype.hasOwnProperty.call(entry, "inputSchema") && entry.inputSchema !== undefined
        ? { inputSchema: entry.inputSchema }
        : {}),
    };
    tools.push(tool);
  }

  let nextCursor: string | undefined;
  if (result.nextCursor !== undefined && result.nextCursor !== null) {
    if (typeof result.nextCursor !== "string") {
      throw new McpError("unavailable", "Malformed pagination cursor in MCP tools/list response");
    }
    if (result.nextCursor.length > 0) {
      nextCursor = result.nextCursor;
    }
  }

  return { tools, nextCursor };
}

function extractCallToolResult<T>(result: unknown): T {
  if (!isPlainObject(result)) {
    throw new McpError("unavailable", "Malformed MCP tools/call result");
  }

  if (result.isError !== undefined && typeof result.isError !== "boolean") {
    throw new McpError("unavailable", "Malformed MCP tools/call error flag");
  }

  if (result.isError === true) {
    throw classifyToolResultError(result);
  }

  if (
    Object.prototype.hasOwnProperty.call(result, "structuredContent") &&
    result.structuredContent !== undefined &&
    result.structuredContent !== null
  ) {
    return result.structuredContent as T;
  }

  const textBlocks = extractTextBlocks(result.content);
  if (textBlocks === undefined || textBlocks.length === 0) {
    throw new McpError("tool_error", "MCP tool returned no structured or text JSON content");
  }

  const joined = textBlocks.join("");
  try {
    return JSON.parse(joined) as T;
  } catch {
    throw new McpError("tool_error", "MCP tool returned invalid JSON content");
  }
}

export class McpClient {
  private readonly url: string;
  private readonly isLocalBootstrapEndpoint: boolean;
  private readonly explicitToken: string | undefined;
  private readonly access: McpAccessLevel;
  private readonly requiredScopes: ReadonlyArray<string>;
  private readonly t3Path: string;
  private readonly stateDir: string | undefined;
  private readonly allowedTools: ReadonlySet<string> | undefined;

  private cachedToken: CachedToken | undefined;
  private tokenPromise: Promise<string> | undefined;
  private session: McpSession | undefined;
  private sessionInFlight: InFlightSession | undefined;
  private nextRequestId = 1;

  constructor(options: McpClientOptions) {
    if (!isPlainObject(options)) {
      throw new McpError("invalid_request", "MCP client options are required");
    }
    const { url, isLocalBootstrapEndpoint, explicitToken } = validateUrlAndMode(
      options.url,
      options.token,
    );
    this.url = url;
    this.isLocalBootstrapEndpoint = isLocalBootstrapEndpoint;
    this.explicitToken = explicitToken;
    this.access = validateAccessLevel(options.access);
    this.requiredScopes = ACCESS_SCOPES[this.access];
    this.t3Path = validateT3Path(options.t3Path);
    this.stateDir = validateStateDir(options.stateDir);
    this.allowedTools = validateAllowedTools(options.allowedTools);
  }

  private nextStreamAttempt = 0;

  /** Stateless T3 event streams use the same OAuth scopes, never the tools session ID.
   * Subscribe only while an authenticated handset is watching one particular voice job. */
  public async changes(threadId: string, runId: string | undefined, signal: AbortSignal,
      ready: () => void): Promise<Wake> {
    if (this.nextStreamAttempt > Date.now() ||
        this.allowedTools && !this.allowedTools.has("t3_thread_read")) return "unsupported";
    const token = await this.getToken(signal);
    const stop = new AbortController();
    const linked = AbortSignal.any([signal, stop.signal]);
    let open = 0;
    const active = () => { if (++open === 2) ready(); };
    try {
      const wake = await Promise.race([
        listen(this.url, token, "thread.run_settled", threadId, runId, linked, active),
        listen(this.url, token, "thread.needs_input", threadId, runId, linked, active),
      ]);
      if (wake === "unsupported") this.nextStreamAttempt = Date.now() + 60_000;
      return wake;
    } finally {
      stop.abort();
    }
  }

  public async tools(signal?: AbortSignal): Promise<Array<McpTool>> {
    if (signal?.aborted) {
      throw errorFromAbortSignal(signal);
    }

    let authRefreshes = 0;
    let sessionRebuilds = 0;
    let token = await this.getToken(signal);

    while (true) {
      let session: McpSession | undefined;

      try {
        session = await this.ensureSession(token, signal);
        const listed = await this.fetchAllTools(session, signal);
        const discoveredSet = new Set(listed.map((tool) => tool.name));
        if (this.session?.id === session.id) {
          session.discoveredTools = discoveredSet;
        }
        return this.allowedTools === undefined
          ? listed
          : listed.filter((tool) => this.allowedTools!.has(tool.name));
      } catch (error) {
        if (error instanceof UnauthorizedHttpError) {
          if (this.canLocalBootstrap() && authRefreshes < 1) {
            authRefreshes += 1;
            if (session !== undefined) {
              this.invalidateSession(session);
            }
            token = await this.refreshTokenAfterUnauthorized(token, signal);
            continue;
          }
          throw new McpError("auth", "MCP authentication failed");
        }
        if (error instanceof SessionExpiredError) {
          if (sessionRebuilds < 1 && (session === undefined || session.sessionId !== undefined)) {
            sessionRebuilds += 1;
            if (session !== undefined) {
              this.invalidateSession(session);
            }
            continue;
          }
          throw new McpError("unavailable", "MCP session could not be established");
        }
        throw error;
      }
    }
  }

  public async call<T>(
    name: string,
    args: Record<string, unknown>,
    signal?: AbortSignal,
  ): Promise<T> {
    if (signal?.aborted) {
      throw errorFromAbortSignal(signal);
    }
    if (typeof name !== "string" || !TOOL_NAME_PATTERN.test(name)) {
      throw new McpError("forbidden", "MCP tool name is not permitted");
    }
    if (!isPlainObject(args)) {
      throw new McpError("invalid_request", "MCP tool arguments must be a plain object");
    }
    if (this.allowedTools !== undefined && !this.allowedTools.has(name)) {
      throw new McpError("forbidden", "MCP tool is not permitted by allowlist");
    }

    let authRefreshes = 0;
    let sessionRebuilds = 0;
    let token = await this.getToken(signal);

    while (true) {
      let session: McpSession | undefined;

      try {
        session = await this.ensureSession(token, signal);
        const discoveredTools = await this.ensureDiscoveredTools(session, signal);
        if (!discoveredTools.has(name)) {
          throw new McpError("forbidden", "MCP tool is not available on this server");
        }

        const response = await this.sendJsonRpc(
          session,
          "tools/call",
          { name, arguments: args },
          TOOL_CALL_TIMEOUT_MS,
          signal,
        );

        if (response.error !== undefined) {
          throw classifyJsonRpcError(response.error);
        }
        return extractCallToolResult<T>(response.result);
      } catch (error) {
        // Retry ONLY on unambiguous pre-execution 401/404 responses; never retry after
        // potential execution (5xx, timeout, network drop, malformed reply, tool error).
        if (error instanceof UnauthorizedHttpError) {
          if (this.canLocalBootstrap() && authRefreshes < 1) {
            authRefreshes += 1;
            if (session !== undefined) {
              this.invalidateSession(session);
            }
            token = await this.refreshTokenAfterUnauthorized(token, signal);
            continue;
          }
          throw new McpError("auth", "MCP authentication failed");
        }
        if (error instanceof SessionExpiredError) {
          if (sessionRebuilds < 1 && (session === undefined || session.sessionId !== undefined)) {
            sessionRebuilds += 1;
            if (session !== undefined) {
              this.invalidateSession(session);
            }
            continue;
          }
          throw new McpError("unavailable", "MCP session could not be established");
        }
        throw error;
      }
    }
  }

  private canLocalBootstrap(): boolean {
    return this.isLocalBootstrapEndpoint && this.explicitToken === undefined;
  }

  private nextId(): number {
    const id = this.nextRequestId;
    this.nextRequestId += 1;
    return id;
  }

  private cacheFilePath(): string | undefined {
    if (this.stateDir === undefined) {
      return undefined;
    }
    const digest = createHash("sha256")
      .update(`${this.url}\0${this.access}`)
      .digest("hex")
      .slice(0, 24);
    return path.join(this.stateDir, `mcp-token-${digest}.json`);
  }

  private async getToken(callerSignal?: AbortSignal): Promise<string> {
    if (this.explicitToken !== undefined) {
      return this.explicitToken;
    }
    if (!this.canLocalBootstrap()) {
      throw new McpError("auth", "MCP credentials are not configured");
    }

    const now = Date.now();
    if (this.cachedToken !== undefined && isTokenFresh(this.cachedToken, now)) {
      return this.cachedToken.token;
    }

    if (this.tokenPromise === undefined) {
      const promise = this.resolveOrBootstrapLocalToken().finally(() => {
        if (this.tokenPromise === promise) {
          this.tokenPromise = undefined;
        }
      });
      promise.catch(() => undefined);
      this.tokenPromise = promise;
    }

    return awaitWithCallerSignal(this.tokenPromise, callerSignal);
  }

  private async refreshTokenAfterUnauthorized(
    failedToken: string,
    callerSignal?: AbortSignal,
  ): Promise<string> {
    if (!this.canLocalBootstrap()) {
      throw new McpError("auth", "MCP authentication failed");
    }

    if (
      this.cachedToken !== undefined &&
      this.cachedToken.token !== failedToken &&
      isTokenFresh(this.cachedToken, Date.now())
    ) {
      return this.cachedToken.token;
    }

    if (this.tokenPromise === undefined) {
      const promise = this.forceBootstrapLocalToken(failedToken).finally(() => {
        if (this.tokenPromise === promise) {
          this.tokenPromise = undefined;
        }
      });
      promise.catch(() => undefined);
      this.tokenPromise = promise;
    }

    return awaitWithCallerSignal(this.tokenPromise, callerSignal);
  }

  private async resolveOrBootstrapLocalToken(): Promise<string> {
    const now = Date.now();
    if (this.cachedToken !== undefined && isTokenFresh(this.cachedToken, now)) {
      return this.cachedToken.token;
    }

    const fromDisk = await this.readDiskCache();
    if (fromDisk !== undefined && isTokenFresh(fromDisk, Date.now())) {
      this.cachedToken = fromDisk;
      return fromDisk.token;
    }

    const freshlyMinted = await this.bootstrapLocalOAuthToken();
    this.cachedToken = freshlyMinted;
    await this.writeDiskCache(freshlyMinted);
    return freshlyMinted.token;
  }

  private async forceBootstrapLocalToken(failedToken: string): Promise<string> {
    if (this.cachedToken?.token === failedToken) {
      this.cachedToken = undefined;
    }
    if (this.session?.token === failedToken) {
      this.session = undefined;
    }
    await this.deleteDiskCacheIfMatches(failedToken);

    const freshlyMinted = await this.bootstrapLocalOAuthToken();
    this.cachedToken = freshlyMinted;
    await this.writeDiskCache(freshlyMinted);
    return freshlyMinted.token;
  }

  private async readDiskCache(): Promise<CachedToken | undefined> {
    const cachePath = this.cacheFilePath();
    if (cachePath === undefined || this.stateDir === undefined) {
      return undefined;
    }

    try {
      const dirStat = await fs.lstat(this.stateDir);
      if (dirStat.isSymbolicLink() || !dirStat.isDirectory()) {
        return undefined;
      }
      if (process.getuid !== undefined && dirStat.uid !== process.getuid()) {
        return undefined;
      }

      const fileHandle = await fs.open(
        cachePath,
        fsConstants.O_RDONLY | fsConstants.O_NOFOLLOW,
      );
      let raw: string;
      try {
        const stat = await fileHandle.stat();
        if (!stat.isFile()) {
          return undefined;
        }
        if (process.getuid !== undefined && stat.uid !== process.getuid()) {
          return undefined;
        }
        if ((stat.mode & 0o077) !== 0) {
          return undefined;
        }
        if (stat.size <= 0 || stat.size > MAX_CACHE_FILE_BYTES) {
          return undefined;
        }
        raw = await fileHandle.readFile({ encoding: "utf8" });
      } finally {
        await fileHandle.close();
      }

      const parsed: unknown = JSON.parse(raw);
      if (!isPlainObject(parsed)) {
        return undefined;
      }
      if (
        parsed.version !== 1 ||
        parsed.url !== this.url ||
        parsed.access !== this.access ||
        typeof parsed.token !== "string" ||
        parsed.token.length === 0 ||
        /[\r\n\0]/.test(parsed.token) ||
        typeof parsed.issuedAt !== "number" ||
        !Number.isFinite(parsed.issuedAt) ||
        typeof parsed.expiresAt !== "number" ||
        !Number.isFinite(parsed.expiresAt) ||
        parsed.expiresAt < parsed.issuedAt ||
        !Array.isArray(parsed.scopes) ||
        !parsed.scopes.every((s): s is string => typeof s === "string") ||
        !hasExactScopes(parsed.scopes, this.requiredScopes)
      ) {
        return undefined;
      }
      return { token: parsed.token, issuedAt: parsed.issuedAt, expiresAt: parsed.expiresAt };
    } catch {
      return undefined;
    }
  }

  private async writeDiskCache(entry: CachedToken): Promise<void> {
    const cachePath = this.cacheFilePath();
    if (cachePath === undefined || this.stateDir === undefined) {
      return;
    }

    try {
      await fs.mkdir(this.stateDir, { recursive: true, mode: 0o700 });
      const dirStat = await fs.lstat(this.stateDir);
      if (dirStat.isSymbolicLink() || !dirStat.isDirectory()) {
        throw new McpError("auth", "Private state directory is not a valid directory");
      }
      if (process.getuid !== undefined && dirStat.uid !== process.getuid()) {
        throw new McpError("auth", "Private state directory is not owned by the current user");
      }
      if ((dirStat.mode & 0o077) !== 0) {
        await fs.chmod(this.stateDir, 0o700);
      }

      const payload: DiskTokenCache = {
        version: 1,
        url: this.url,
        access: this.access,
        scopes: [...this.requiredScopes],
        token: entry.token,
        issuedAt: entry.issuedAt,
        expiresAt: entry.expiresAt,
      };
      const serialized = JSON.stringify(payload);
      const tmpName = `.mcp-token-${process.pid}-${randomBytes(8).toString("hex")}.tmp`;
      const tmpPath = path.join(this.stateDir, tmpName);

      const flags =
        fsConstants.O_WRONLY |
        fsConstants.O_CREAT |
        fsConstants.O_EXCL |
        fsConstants.O_NOFOLLOW;

      let fileHandle: fs.FileHandle | undefined;
      try {
        fileHandle = await fs.open(tmpPath, flags, 0o600);
        await fileHandle.chmod(0o600);
        await fileHandle.writeFile(serialized, { encoding: "utf8" });
        await fileHandle.sync();
        await fileHandle.close();
        fileHandle = undefined;
        await fs.rename(tmpPath, cachePath);
      } catch (error) {
        if (fileHandle !== undefined) {
          await fileHandle.close().catch(() => undefined);
        }
        await fs.unlink(tmpPath).catch(() => undefined);
        throw error;
      }
    } catch (error) {
      if (error instanceof McpError) {
        throw error;
      }
      throw new McpError("auth", "Failed to store local MCP credentials securely");
    }
  }

  private async deleteDiskCacheIfMatches(failedToken: string): Promise<void> {
    const cachePath = this.cacheFilePath();
    if (cachePath === undefined) {
      return;
    }
    const diskEntry = await this.readDiskCache();
    if (diskEntry?.token === failedToken) {
      await fs.unlink(cachePath).catch(() => undefined);
    }
  }

  private async runPairingCreateCli(): Promise<string> {
    const args = [
      "auth",
      "pairing",
      "create",
      ...this.requiredScopes.flatMap((scope) => ["--scope", scope]),
      "--label",
      OAUTH_CLIENT_NAME,
      "--ttl",
      "2m",
      "--json",
    ];

    const stdout = await new Promise<string>((resolve, reject) => {
      execFile(
        this.t3Path,
        args,
        {
          timeout: CLI_TIMEOUT_MS,
          maxBuffer: MAX_CLI_STDOUT_BYTES,
          windowsHide: true,
        },
        (error, out) => {
          if (error) {
            const errObj = error as NodeJS.ErrnoException & { killed?: boolean; signal?: string | null };
            if (errObj.killed || errObj.code === "ETIMEDOUT") {
              reject(new McpError("timeout", "Local T3 credential provisioning timed out"));
              return;
            }
            reject(new McpError("auth", "Local T3 credential provisioning failed"));
            return;
          }
          resolve(out);
        },
      );
    });

    let parsed: unknown;
    try {
      parsed = JSON.parse(stdout);
    } catch {
      throw new McpError("auth", "Local T3 credential provisioning returned invalid output");
    }

    if (
      !isPlainObject(parsed) ||
      typeof parsed.credential !== "string" ||
      parsed.credential.trim().length === 0
    ) {
      throw new McpError("auth", "Local T3 credential provisioning returned no pairing code");
    }

    if (parsed.scopes !== undefined) {
      if (
        !Array.isArray(parsed.scopes) ||
        !parsed.scopes.every((scope): scope is string => typeof scope === "string") ||
        !hasRequiredScopes(parsed.scopes, this.requiredScopes)
      ) {
        throw new McpError("auth", "Local T3 pairing credential did not grant required scopes");
      }
    }

    return parsed.credential.trim();
  }

  private async oauthFetchJson(
    endpointPath: string,
    init: { readonly contentType: string; readonly body: string },
    acceptedStatuses: ReadonlyArray<number>,
  ): Promise<Record<string, unknown>> {
    const op = createOperationSignal(OAUTH_STEP_TIMEOUT_MS);
    try {
      let response: Response;
      try {
        response = await fetch(`${LOCAL_MCP_ORIGIN}${endpointPath}`, {
          method: "POST",
          headers: {
            accept: "application/json",
            "content-type": init.contentType,
          },
          body: init.body,
          redirect: "manual",
          signal: op.signal,
        });
      } catch {
        if (op.isTimedOut()) {
          throw new McpError("timeout", "Local MCP OAuth request timed out");
        }
        throw new McpError("unavailable", "Local T3 server is unavailable for MCP authentication");
      }

      if (response.status >= 300 && response.status < 400) {
        await response.body?.cancel().catch(() => undefined);
        throw new McpError("unavailable", "Unexpected redirect during local MCP OAuth");
      }

      if (response.status >= 500) {
        await response.body?.cancel().catch(() => undefined);
        throw new McpError("unavailable", "Local T3 server failed during MCP authentication");
      }

      if (!acceptedStatuses.includes(response.status)) {
        await response.body?.cancel().catch(() => undefined);
        throw new McpError("auth", "Local MCP OAuth step was rejected");
      }

      if (parseMediaType(response.headers.get("content-type")) !== "application/json") {
        await response.body?.cancel().catch(() => undefined);
        throw new McpError("unavailable", "Unexpected content type from local MCP OAuth endpoint");
      }

      const rawText = await readBoundedText(response, MAX_OAUTH_RESPONSE_BYTES, op);
      let parsed: unknown;
      try {
        parsed = JSON.parse(rawText);
      } catch {
        throw new McpError("unavailable", "Malformed JSON from local MCP OAuth endpoint");
      }
      if (!isPlainObject(parsed)) {
        throw new McpError("unavailable", "Unexpected JSON shape from local MCP OAuth endpoint");
      }
      return parsed;
    } finally {
      op.cleanup();
    }
  }

  private async bootstrapLocalOAuthToken(): Promise<CachedToken> {
    if (!this.canLocalBootstrap()) {
      throw new McpError("auth", "Local MCP OAuth bootstrap is not permitted for this endpoint");
    }

    // 1. Register public PKCE client first (stateless on T3; avoids minting a pairing token if server is down).
    const registered = await this.oauthFetchJson(
      "/oauth/mcp/register",
      {
        contentType: "application/json",
        body: JSON.stringify({
          client_name: OAUTH_CLIENT_NAME,
          redirect_uris: [OAUTH_REDIRECT_URI],
          token_endpoint_auth_method: "none",
        }),
      },
      [200, 201],
    );

    if (typeof registered.client_id !== "string" || registered.client_id.trim().length === 0) {
      throw new McpError("auth", "Local MCP OAuth registration returned no client id");
    }
    const clientId = registered.client_id;

    // 2. Generate PKCE S256 verifier/challenge and CSRF state.
    const codeVerifier = randomBytes(32).toString("base64url");
    const codeChallenge = createHash("sha256").update(codeVerifier).digest("base64url");
    const state = randomBytes(16).toString("base64url");

    // 3. Issue short-lived one-time pairing token with exact scopes for the selected access level.
    const pairingCredential = await this.runPairingCreateCli();

    // 4. Approve authorization request via pairing-code decision.
    const decisionResult = await this.oauthFetchJson(
      "/oauth/mcp/decision",
      {
        contentType: "application/json",
        body: JSON.stringify({
          authorization: {
            response_type: "code",
            client_id: clientId,
            redirect_uri: OAUTH_REDIRECT_URI,
            code_challenge: codeChallenge,
            code_challenge_method: "S256",
            state,
            resource: LOCAL_MCP_URL,
          },
          decision: {
            _tag: "pairing-code",
            access: this.access,
            code: pairingCredential,
          },
        }),
      },
      [200],
    );

    if (typeof decisionResult.redirectTo !== "string") {
      throw new McpError("auth", "Local MCP OAuth approval returned no redirect");
    }

    let redirectUrl: URL;
    try {
      redirectUrl = new URL(decisionResult.redirectTo);
    } catch {
      throw new McpError("auth", "Local MCP OAuth approval returned an invalid redirect");
    }

    const expectedRedirect = new URL(OAUTH_REDIRECT_URI);
    if (
      redirectUrl.origin !== expectedRedirect.origin ||
      redirectUrl.pathname !== expectedRedirect.pathname
    ) {
      throw new McpError("auth", "Local MCP OAuth redirect did not match registered callback");
    }
    if (redirectUrl.searchParams.get("error") !== null) {
      throw new McpError("auth", "Local MCP OAuth authorization was denied");
    }
    if (redirectUrl.searchParams.get("state") !== state) {
      throw new McpError("auth", "Local MCP OAuth state verification failed");
    }
    const iss = redirectUrl.searchParams.get("iss");
    if (iss !== null && iss !== LOCAL_MCP_ORIGIN) {
      throw new McpError("auth", "Local MCP OAuth issuer verification failed");
    }
    const authCode = redirectUrl.searchParams.get("code");
    if (authCode === null || authCode.trim().length === 0) {
      throw new McpError("auth", "Local MCP OAuth approval returned no authorization code");
    }

    // 5. Exchange authorization code + PKCE verifier for 30-day MCP bearer token (form-urlencoded per RFC 6749).
    const tokenForm = new URLSearchParams({
      grant_type: "authorization_code",
      code: authCode,
      redirect_uri: OAUTH_REDIRECT_URI,
      client_id: clientId,
      code_verifier: codeVerifier,
      resource: LOCAL_MCP_URL,
    });

    const tokenIssuedAt = Date.now();
    const tokenResult = await this.oauthFetchJson(
      "/oauth/mcp/token",
      {
        contentType: "application/x-www-form-urlencoded",
        body: tokenForm.toString(),
      },
      [200],
    );

    if (
      typeof tokenResult.access_token !== "string" ||
      tokenResult.access_token.trim().length === 0 ||
      /[\r\n\0]/.test(tokenResult.access_token) ||
      typeof tokenResult.token_type !== "string" ||
      tokenResult.token_type.toLowerCase() !== "bearer" ||
      typeof tokenResult.expires_in !== "number" ||
      !Number.isFinite(tokenResult.expires_in) ||
      tokenResult.expires_in <= 0
    ) {
      throw new McpError("auth", "Local MCP OAuth token response was invalid");
    }

    if (typeof tokenResult.scope !== "string") {
      throw new McpError("auth", "Local MCP OAuth token response omitted granted scopes");
    }
    const grantedScopes = tokenResult.scope
      .trim()
      .split(/\s+/)
      .filter((s) => s.length > 0);
    if (!hasRequiredScopes(grantedScopes, this.requiredScopes)) {
      throw new McpError("auth", "Local MCP OAuth token did not grant required scopes");
    }

    return {
      token: tokenResult.access_token,
      issuedAt: tokenIssuedAt,
      expiresAt: tokenIssuedAt + Math.floor(tokenResult.expires_in * 1000),
    };
  }

  private invalidateSession(failedSession: McpSession): void {
    if (this.session?.id === failedSession.id) {
      this.session = undefined;
    }
  }

  private async ensureSession(token: string, callerSignal?: AbortSignal): Promise<McpSession> {
    if (this.session !== undefined && this.session.token === token) {
      return this.session;
    }

    if (this.sessionInFlight === undefined || this.sessionInFlight.token !== token) {
      const promise = this.openSession(token).finally(() => {
        if (this.sessionInFlight?.promise === promise) {
          this.sessionInFlight = undefined;
        }
      });
      promise.catch(() => undefined);
      this.sessionInFlight = { token, promise };
    }

    return awaitWithCallerSignal(this.sessionInFlight.promise, callerSignal);
  }

  private async openSession(token: string): Promise<McpSession> {
    const initId = this.nextId();
    const initOp = createOperationSignal(HANDSHAKE_TIMEOUT_MS);

    let sessionId: string | undefined;
    let initResponse: JsonRpcResponse;
    try {
      const httpResponse = await this.postMcp(
        token,
        {
          jsonrpc: "2.0",
          id: initId,
          method: "initialize",
          params: {
            protocolVersion: MCP_PROTOCOL_VERSION,
            capabilities: {},
            clientInfo: MCP_CLIENT_INFO,
          },
        },
        {},
        initOp,
      );

      await this.checkResponseProtocolHeader(httpResponse);
      const rawSessionId = httpResponse.headers.get("mcp-session-id");
      if (rawSessionId !== null) {
        if (!SESSION_ID_PATTERN.test(rawSessionId)) {
          await httpResponse.body?.cancel().catch(() => undefined);
          throw new McpError("unavailable", "Invalid MCP session identifier");
        }
        sessionId = rawSessionId;
      }

      initResponse = await this.decodeMcpJsonRpcResponse(
        httpResponse,
        initId,
        MAX_MCP_RESPONSE_BYTES,
        initOp,
      );
    } finally {
      initOp.cleanup();
    }

    if (initResponse.error !== undefined) {
      throw classifyJsonRpcError(initResponse.error);
    }
    if (
      !isPlainObject(initResponse.result) ||
      initResponse.result.protocolVersion !== MCP_PROTOCOL_VERSION
    ) {
      throw new McpError("unavailable", "Unsupported MCP protocol version");
    }

    // Strictly fail closed on notifications/initialized: must receive 202 or 204 with empty body.
    const notifyOp = createOperationSignal(HANDSHAKE_TIMEOUT_MS);
    try {
      const notifyHeaders: Record<string, string> = {
        "mcp-protocol-version": MCP_PROTOCOL_VERSION,
        ...(sessionId !== undefined ? { "mcp-session-id": sessionId } : {}),
      };
      const notifyResponse = await this.postMcp(
        token,
        { jsonrpc: "2.0", method: "notifications/initialized" },
        notifyHeaders,
        notifyOp,
        { allowNotificationStatuses: true },
      );

      await this.checkResponseProtocolHeader(notifyResponse);
      const notifyBody = await readBoundedText(
        notifyResponse,
        MAX_NOTIFICATION_RESPONSE_BYTES,
        notifyOp,
      );
      if (notifyBody.trim().length > 0) {
        throw new McpError("unavailable", "Unexpected response body for MCP initialized notification");
      }
    } finally {
      notifyOp.cleanup();
    }

    const session: McpSession = {
      id: Symbol("mcp-session"),
      token,
      sessionId,
      protocolVersion: MCP_PROTOCOL_VERSION,
      discoveredTools: undefined,
      toolsLoadPromise: undefined,
    };

    if (this.explicitToken === token || this.cachedToken?.token === token) {
      this.session = session;
    }
    return session;
  }

  private async ensureDiscoveredTools(
    session: McpSession,
    callerSignal?: AbortSignal,
  ): Promise<ReadonlySet<string>> {
    if (session.discoveredTools !== undefined) {
      return session.discoveredTools;
    }

    if (session.toolsLoadPromise === undefined) {
      const promise = this.fetchAllTools(session)
        .then((tools) => {
          const names = new Set(tools.map((tool) => tool.name));
          session.discoveredTools = names;
          return names;
        })
        .finally(() => {
          if (session.toolsLoadPromise === promise) {
            session.toolsLoadPromise = undefined;
          }
        });
      promise.catch(() => undefined);
      session.toolsLoadPromise = promise;
    }

    return awaitWithCallerSignal(session.toolsLoadPromise, callerSignal);
  }

  private async fetchAllTools(
    session: McpSession,
    callerSignal?: AbortSignal,
  ): Promise<Array<McpTool>> {
    const collected: Array<McpTool> = [];
    const seenNames = new Set<string>();
    const seenCursors = new Set<string>();
    let cursor: string | undefined;

    for (let page = 0; page < MAX_TOOL_LIST_PAGES; page += 1) {
      const params: Record<string, unknown> = cursor === undefined ? {} : { cursor };
      const response = await this.sendJsonRpc(
        session,
        "tools/list",
        params,
        TOOLS_LIST_TIMEOUT_MS,
        callerSignal,
      );
      if (response.error !== undefined) {
        throw classifyJsonRpcError(response.error);
      }
      const parsed = parseToolsListPage(response.result);
      for (const tool of parsed.tools) {
        if (!seenNames.has(tool.name)) {
          seenNames.add(tool.name);
          collected.push(tool);
          if (collected.length > MAX_DISCOVERED_TOOLS) {
            throw new McpError("unavailable", "MCP tools/list exceeded maximum tool count");
          }
        }
      }
      if (parsed.nextCursor === undefined) {
        return collected;
      }
      if (seenCursors.has(parsed.nextCursor)) {
        throw new McpError("unavailable", "MCP tools/list pagination loop detected");
      }
      seenCursors.add(parsed.nextCursor);
      cursor = parsed.nextCursor;
    }

    throw new McpError("unavailable", "MCP tools/list exceeded maximum pagination depth");
  }

  private async sendJsonRpc(
    session: McpSession,
    method: string,
    params: Record<string, unknown>,
    timeoutMs: number,
    callerSignal?: AbortSignal,
  ): Promise<JsonRpcResponse> {
    const id = this.nextId();
    const op = createOperationSignal(timeoutMs, callerSignal);
    try {
      const headers: Record<string, string> = {
        "mcp-protocol-version": session.protocolVersion,
        ...(session.sessionId !== undefined ? { "mcp-session-id": session.sessionId } : {}),
      };
      const response = await this.postMcp(
        session.token,
        { jsonrpc: "2.0", id, method, params },
        headers,
        op,
      );
      await this.checkResponseProtocolHeader(response);
      return await this.decodeMcpJsonRpcResponse(response, id, MAX_MCP_RESPONSE_BYTES, op);
    } finally {
      op.cleanup();
    }
  }

  private async checkResponseProtocolHeader(response: Response): Promise<void> {
    const header = response.headers.get("mcp-protocol-version");
    if (header !== null && header.trim() !== MCP_PROTOCOL_VERSION) {
      await response.body?.cancel().catch(() => undefined);
      throw new McpError("unavailable", "MCP server returned unexpected protocol version header");
    }
  }

  private async postMcp(
    token: string,
    body: unknown,
    extraHeaders: Record<string, string>,
    op: ReturnType<typeof createOperationSignal>,
    options?: { readonly allowNotificationStatuses?: boolean },
  ): Promise<Response> {
    let serializedBody: string;
    try {
      serializedBody = JSON.stringify(body);
    } catch {
      throw new McpError("invalid_request", "MCP request payload is not JSON-serializable");
    }

    let response: Response;
    try {
      response = await fetch(this.url, {
        method: "POST",
        headers: {
          accept: "application/json, text/event-stream",
          "content-type": "application/json",
          authorization: `Bearer ${token}`,
          ...extraHeaders,
        },
        body: serializedBody,
        redirect: "manual",
        signal: op.signal,
      });
    } catch {
      if (op.isTimedOut()) {
        throw new McpError("timeout", "MCP request timed out");
      }
      if (op.isCallerAborted() || op.signal.aborted) {
        throw errorFromAbortSignal(op.signal);
      }
      throw new McpError("unavailable", "Unable to reach MCP server");
    }

    if (response.status === 401) {
      await response.body?.cancel().catch(() => undefined);
      throw new UnauthorizedHttpError();
    }
    if (response.status === 403) {
      await response.body?.cancel().catch(() => undefined);
      throw new McpError("forbidden", "MCP server denied access");
    }
    if (response.status === 404) {
      await response.body?.cancel().catch(() => undefined);
      if (extraHeaders["mcp-session-id"] !== undefined) {
        throw new SessionExpiredError();
      }
      throw new McpError("unavailable", "MCP endpoint was not found");
    }
    if (response.status >= 300 && response.status < 400) {
      await response.body?.cancel().catch(() => undefined);
      throw new McpError("unavailable", "Unexpected HTTP redirect from MCP server");
    }
    if (response.status >= 500 || response.status === 429) {
      await response.body?.cancel().catch(() => undefined);
      throw new McpError("unavailable", "MCP server is temporarily unavailable");
    }

    if (options?.allowNotificationStatuses === true) {
      if (response.status !== 202 && response.status !== 204) {
        await response.body?.cancel().catch(() => undefined);
        throw new McpError("unavailable", "MCP server rejected initialized notification");
      }
      return response;
    }

    if (response.status !== 200) {
      await response.body?.cancel().catch(() => undefined);
      throw new McpError("unavailable", "MCP server returned an unexpected HTTP status");
    }

    return response;
  }

  private async decodeMcpJsonRpcResponse(
    response: Response,
    expectedId: number,
    maxBytes: number,
    op: ReturnType<typeof createOperationSignal>,
  ): Promise<JsonRpcResponse> {
    const mediaType = parseMediaType(response.headers.get("content-type"));
    if (mediaType === "application/json") {
      const text = await readBoundedText(response, maxBytes, op);
      let parsed: unknown;
      try {
        parsed = JSON.parse(text);
      } catch {
        throw new McpError("unavailable", "MCP server returned malformed JSON");
      }
      return validateJsonRpcResponseObject(parsed, expectedId);
    }

    if (mediaType === "text/event-stream") {
      return readBoundedSseJsonRpc(response, expectedId, maxBytes, op);
    }

    await response.body?.cancel().catch(() => undefined);
    throw new McpError("unavailable", "MCP server returned an unsupported content type");
  }
}
