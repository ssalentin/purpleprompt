import { spawn } from "node:child_process";
import { tmpdir } from "node:os";
import { createInterface } from "node:readline";
import { PublicError } from "./errors.js";

const signIn = () => new PublicError(503, "chatgpt_login", "Bitte auf dem Server mit ChatGPT in Codex anmelden.");

export function limit() {
  return new PublicError(429, "live_limit", "Das Sprachlimit ist erreicht. Bitte später erneut versuchen.");
}

type Message = {
  id?: number; method?: string; result?: { thread?: { id?: string }; turn?: { id?: string }; account?: { type?: string };
    config?: { mcp_servers?: Record<string, unknown> } };
  error?: { message?: string }; params?: { message?: string; sdp?: string; threadId?: string; turnId?: string;
    item?: { type?: string; text?: string }; turn?: { id?: string; status?: string }; authMode?: string | null };
};
type Send = (message: unknown) => void;

/** An empty map merges with the user's entries. Disable each inherited server instead. */
export function isolatedThread(m: Message, cwd: string) {
  const names = Object.keys(m.result?.config?.mcp_servers ?? {});
  const mcp_servers = Object.fromEntries(names.map(name => [name, { enabled: false }]));
  return { cwd, ephemeral: true, sandbox: "read-only", approvalPolicy: "never", environments: [],
    config: { mcp_servers, web_search: "disabled" } };
}

/** Only the local app-server handles credentials. Drop all unrelated environment variables. */
export async function codexSession<T>(codex: string, signal: AbortSignal,
    step: (m: Message, send: Send, cwd: string) => T | undefined, image = false): Promise<T> {
  const cwd = tmpdir();
  signal.throwIfAborted();
  // Only for this short-lived process. No changes to the user's Codex or T3 config.
  const child = spawn(codex, ["app-server", "--stdio", "--disable", "apps", "--disable", "plugins",
    "--disable", "remote_plugin", "--disable", "shell_snapshot", "--disable", "hooks",
    "--disable", "code_mode_host", "--enable", "skip_host_skill_discovery",
    ...(image ? ["--disable", "shell_tool", "--disable", "multi_agent", "--disable", "image_generation",
      "--disable", "memories", "--disable", "code_mode"] : [])], {
    cwd, stdio: ["pipe", "pipe", "ignore"],
    env: { HOME: process.env.HOME, PATH: process.env.PATH, CODEX_HOME: process.env.CODEX_HOME,
      XDG_RUNTIME_DIR: process.env.XDG_RUNTIME_DIR, LANG: "C.UTF-8" },
  });
  let stopping = false;
  const stop = () => {
    if (stopping || child.exitCode != null || child.signalCode != null) return;
    stopping = true;
    child.stdin.end();
    child.kill();
    const kill = setTimeout(() => {
      if (child.exitCode == null && child.signalCode == null) child.kill("SIGKILL");
    }, 1400).unref();
    child.once("close", () => clearTimeout(kill));
  };
  child.on("error", stop);
  child.stdin.on("error", stop);
  signal.addEventListener("abort", stop, { once: true });
  const send = (payload: unknown) => child.stdin.write(JSON.stringify(payload) + "\n");
  try {
    signal.throwIfAborted();
    send({ id: 1, method: "initialize", params: {
      clientInfo: { name: "purpleprompt", version: "0.10.2" }, capabilities: { experimentalApi: true },
    } });
    for await (const line of createInterface({ input: child.stdout })) {
      const m = JSON.parse(line) as Message;
      if (signal.aborted) break;
      if (m.method === "account/updated" && m.params?.authMode === null) throw signIn();
      if (m.error || m.method === "thread/realtime/error") {
        const description = String(m.error?.message || m.params?.message);
        if (/401|not logged in|not authenticated|sign in/i.test(description)) throw signIn();
        if (/429|rate.limit|usage.limit/i.test(description)) throw limit();
        break;
      }
      if (m.id === 1 && m.result) {
        send({ method: "initialized" });
        send({ id: 2, method: "account/read", params: { refreshToken: false } });
      } else if (m.id === 2) {
        if (m.result?.account?.type !== "chatgpt") throw signIn();
      }
      if (m.id !== 1) {
        const result = step(m, send, cwd);
        if (result !== undefined) return result;
      }
    }
  } catch (e) {
    if (e instanceof PublicError) throw e;
  } finally {
    signal.removeEventListener("abort", stop);
    stop();
  }
  throw new PublicError(502, "live_codex", "Codex konnte GPT-Live nicht verbinden. Anmeldung und Codex-Version prüfen.");
}
