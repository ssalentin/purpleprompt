import { join, resolve } from "node:path";
import { homedir } from "node:os";
import { type LiveConfig } from "./live.js";

export type Access = "approval-required" | "auto" | "full-access";

/** Project nicknames, common speech-recognition spellings and user-chosen topics. */
function hints(raw?: string): Record<string, string[]> {
  if (!raw) return {};
  try {
    const obj = JSON.parse(raw);
    if (obj && typeof obj === "object" && !Array.isArray(obj) &&
      Object.entries(obj).every(([key, terms]) => key.trim() && Array.isArray(terms) &&
        terms.every(term => typeof term === "string" && term.trim().length > 1))) return obj;
  } catch { /* Do not echo configuration data. */ }
  throw Error("T3_PROJECT_HINTS must map project names to arrays of phrases");
}

export function loadConfig(env: NodeJS.ProcessEnv = process.env) {
  const port = Number(env.TALK_PORT || 9130);
  if (!Number.isInteger(port) || port < 1 || port > 65535) throw Error("Invalid TALK_PORT");
  const baseUrl = env.TALK_URL?.replace(/\/+$/, "") || "http://127.0.0.1:" + port;
  const url = new URL(baseUrl);
  if (url.username || url.password || url.search || url.hash ||
      (url.protocol !== "https:" && !(url.protocol === "http:" && ["localhost", "127.0.0.1", "[::1]"].includes(url.hostname)))) {
    throw Error("TALK_URL must be an HTTPS URL or local loopback");
  }
  const access = env.T3_ACCESS || "auto";
  if (!["full-access", "auto", "approval-required"].includes(access)) throw Error("Invalid T3_ACCESS");
  const mode = env.TALK_VOICE || "chatgpt";
  if (mode !== "chatgpt" && mode !== "api") throw Error("Invalid TALK_VOICE");
  const live: LiveConfig = { mode, codex: env.CODEX_BIN || "codex", apiKey: mode === "api" ? env.OPENAI_API_KEY : undefined };
  const stateDir = resolve(env.TALK_STATE || join(homedir(), ".local", "state", "t3talk"));
  const rawEffort = env.T3_EFFORT?.trim() || undefined;
  if (rawEffort && (rawEffort.length > 64 || /\s|[\x00-\x1f\x7f]/.test(rawEffort))) throw Error("Invalid T3_EFFORT");
  return {
    port, baseUrl, stateDir, live,
    mcp: { url: env.T3_MCP_URL || "http://127.0.0.1:3773/mcp", token: env.T3_MCP_TOKEN || undefined,
      t3Path: env.T3_BIN || "t3", stateDir, access: access as Access },
    defaultProject: env.T3_PROJECT || "personal-assistant",
    projectHints: hints(env.T3_PROJECT_HINTS),
    handsetClaim: env.TALK_HANDSET_CLAIM === "1",
    handsetProof: env.TALK_HANDSET_PROOF || "verified",
    apk: env.TALK_APK,
    model: env.T3_MODEL, provider: env.T3_PROVIDER,
    effort: rawEffort,
  };
}
export type Config = ReturnType<typeof loadConfig>;
