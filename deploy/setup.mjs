/** Guided installer for the packaged app and source checkout. Run under the T3 user's account. */
import { spawnSync } from "node:child_process";
import { randomUUID } from "node:crypto";
import { accessSync, constants, copyFileSync, cpSync, existsSync, lstatSync, mkdirSync,
  mkdtempSync, readFileSync, readlinkSync, renameSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { createServer } from "node:net";
import { createRequire } from "node:module";
import { dirname, isAbsolute, join, resolve } from "node:path";
import { createInterface } from "node:readline/promises";
import { setTimeout as delay } from "node:timers/promises";
import { fileURLToPath, pathToFileURL } from "node:url";
import { parseArgs, parseEnv } from "node:util";

const script = fileURLToPath(import.meta.url);
const root = dirname(dirname(script));
const service = "t3talk.service";
const localMcp = "http://127.0.0.1:3773/mcp";
const built = "dist/src/index.js";
const apkName = "Purple-Prompt.apk";
const accessModes = ["full-access", "auto", "approval-required"];
const servePort = 8443;
const source = join(root, "server");
const kit = existsSync(join(root, "RELEASE-SHA256SUMS"));
const qrDir = "node_modules/qrcode-terminal";
const file = path => readFileSync(path, "utf8");
const command = (cmd, args, interactive = false) => spawnSync(cmd, args, {
  encoding: "utf8", stdio: interactive ? "inherit" : ["ignore", "pipe", "pipe"],
  timeout: interactive ? 600_000 : 25_000, maxBuffer: 8 * 1024 * 1024,
});
const output = result => result.status === 0 ? (result.stdout || "").trim() : "";
const json = result => { try { return JSON.parse(output(result)); } catch { return null; } };
const optional = path => { try { return lstatSync(path); } catch (e) { if (e.code !== "ENOENT") throw e; } };
const requirePrivate = (path, dir = false) => {
  const stat = optional(path);
  if (stat && (stat.uid !== process.getuid() || !(dir ? stat.isDirectory() : stat.isFile()) || (stat.mode & (dir ? 0o022 : 0o077))))
    fail("Check ownership and permissions of " + path + ". Use " + (dir ? "a private directory." : "a regular file with mode 600."));
};
const link = (path, dest) => {
  const temp = path + "." + randomUUID();
  symlinkSync(dest, temp);
  renameSync(temp, path);
};
const local = port => "http://127.0.0.1:" + port;
const code = v => { if (/[\x00-\x1f\x7f"\\%$`]/.test(v)) fail("Use a simple filesystem path without shell or systemd escapes."); return v; };
const envLine = (key, value) => key + '="' + code(value) + '"\n';
class SetupError extends Error {}
function fail(message) { throw new SetupError(message); }

function executable(name) {
  const candidates = isAbsolute(name) ? [name] : process.env.PATH.split(":")
    .filter(isAbsolute).map(folder => join(folder, name));
  return candidates.find(path => {
    try { accessSync(path, constants.X_OK); return true; } catch { return false; }
  });
}

export function endpoint(raw) {
  const url = raw?.trim().replace(/\/+$/, "");
  let parsed;
  try { parsed = new URL(url); } catch { fail("Enter a private HTTPS address, for example https://talk.example.net."); }
  if (!/^https:\/\/[a-zA-Z0-9.:[\]-]+(?:\/[A-Za-z0-9_~-][A-Za-z0-9_.~-]*)*$/.test(url) ||
      parsed.hostname === "localhost" || parsed.hostname.startsWith("127.") || parsed.hostname === "[::1]" ||
      /\/(?:mcp|setup|healthz|purpleprompt\.apk|t3talk\.apk)$/i.test(parsed.pathname))
    fail("Use the private HTTPS address of the voice service, without /mcp, query parameters or credentials.");
  return parsed.href.replace(/\/+$/, "");
}

export function readOptions(args) {
  let options;
  try {
    options = parseArgs({ args, options: {
      "check": { type: "boolean" }, "pair": { type: "boolean" }, "tailscale": { type: "boolean" },
      "url": { type: "string" }, "yes": { type: "boolean" }, "access": { type: "string" },
      "no-qr": { type: "boolean" }, "apk": { type: "string" },
    }}).values;
  } catch { fail("Unknown or incomplete option. Run ./install.sh --help."); }
  if (options.check && options.pair || options.tailscale && options.url !== undefined ||
      (options.pair || options.check) && (options.apk || options.access || options.url || options.tailscale))
    fail("Use either --check, --pair, or installation options. Run ./install.sh --help.");
  if (options.access !== undefined && !accessModes.includes(options.access)) fail("Choose --access " + accessModes.join(", ") + ".");
  if (options.url !== undefined) options.url = endpoint(options.url);
  return options;
}

async function ask(question) {
  if (!process.stdin.isTTY) fail("Run ./install.sh in a terminal, or select --tailscale or --url and pass --yes.");
  const rl = createInterface({ input: process.stdin, output: process.stdout });
  try { return (await rl.question(question + " ")).trim(); }
  finally { rl.close(); }
}

function tailscale(run) {
  const status = json(run("tailscale", ["status", "--json"]));
  const host = status?.Self?.DNSName?.replace(/\.$/, "");
  if (status?.BackendState !== "Running" || !host || !/^[a-z0-9.-]+\.ts\.net$/i.test(host)) return;
  return "https://" + host + ":" + servePort;
}

export function portInUse(config, port) {
  if (!config || typeof config !== "object" || Array.isArray(config)) return true;
  if (config.TCP?.[port] || Object.keys(config.Web || {}).some(host => host.endsWith(":" + port)) ||
      Object.entries(config.AllowFunnel || {}).some(([host, on]) => on && host.endsWith(":" + port))) return true;
  return Object.values(config.Foreground || {}).some(entry => portInUse(entry, port));
}

async function freePort(port) {
  return new Promise(resolve => {
    const s = createServer();
    s.on("error", () => resolve(false));
    s.listen(port, "127.0.0.1", () => s.close(() => resolve(true)));
  });
}

async function fetchProbe(url, { method = "GET", timeout = 5500 } = {}) {
  try {
    const r = await fetch(url, { method, redirect: "error", signal: AbortSignal.timeout(timeout) });
    if (!r.ok) { await r.body?.cancel(); return; }
    if (method === "HEAD") return { size: Number(r.headers.get("content-length")), type: r.headers.get("content-type") };
    if (Number(r.headers.get("content-length")) > 65_536) { await r.body?.cancel(); return; }
    const reader = r.body.getReader();
    const parts = [];
    let length = 0;
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      if ((length += value.length) > 65_536) { await reader.cancel(); return; }
      parts.push(value);
    }
    return { data: JSON.parse(Buffer.concat(parts).toString()), instance: r.headers.get("x-t3-talk-instance") };
  } catch { return; }
}

async function mcpTest(release, env) {
  const module = name => import(pathToFileURL(join(release, "dist/src", name + ".js")).href);
  const { loadConfig } = await module("config");
  const { McpClient } = await module("mcp");
  const c = loadConfig(env);
  const mcp = new McpClient(c.mcp);
  const tools = await mcp.tools(AbortSignal.timeout(35_000));
  const required = ["t3_project_list", "t3_thread_read", "t3_thread_launch", "t3_thread_send"];
  if (!required.every(name => tools.some(t => t.name === name))) fail("T3 did not grant the required project and thread tools. Check MCP access.");
  const projects = await mcp.call("t3_project_list", { limit: 1 }, AbortSignal.timeout(25_000));
  if (!projects.projects?.length) fail("Add a project to T3 Code, then rerun ./install.sh.");
}

async function prepareRelease(releases, apk, previous, installedName) {
  mkdirSync(releases, { recursive: true, mode: 0o700 });
  const dir = mkdtempSync(join(releases, "talk-"));
  try {
    const work = join(dir, "build");
    let from = source;
    if (!kit) {
      // Work on a private copy. Leave the user's checkout, dependencies and build outputs alone.
      mkdirSync(work);
      for (const name of ["package.json", "package-lock.json", "tsconfig.json", "src", "test"])
        cpSync(join(source, name), join(work, name), { recursive: true });
      for (const step of [["ci", "--include=dev", "--no-audit", "--no-fund", "--ignore-scripts"], ["run", "build"]]) {
        const c = spawnSync("npm", step, { cwd: work, stdio: "inherit", timeout: 180_000 });
        if (c.status !== 0) fail("Could not build the source. Check npm or use the prebuilt Linux kit.");
      }
      from = work;
    }
    if (!existsSync(join(from, built))) fail("The release is incomplete. Extract a fresh kit.");
    for (const name of ["package.json", "dist/src", qrDir]) {
      mkdirSync(dirname(join(dir, name)), { recursive: true });
      cpSync(join(from, name), join(dir, name), { recursive: true });
    }
    if (apk) copyFileSync(apk, join(dir, installedName), constants.COPYFILE_EXCL);
    else if (previous && existsSync(join(previous, installedName))) copyFileSync(join(previous, installedName), join(dir, installedName));
    rmSync(work, { recursive: true, force: true });
    return dir;
  } catch (e) { rmSync(dir, { recursive: true, force: true }); throw e; }
}

export function printPairing(url, dir, qr, print, apk = true) {
  if (qr) {
    try {
      const qrcode = createRequire(join(dir, "package.json"))("qrcode-terminal");
      qrcode.generate(url, { small: true }, ascii => {
        // Preserve a quiet zone and black modules on both light and dark terminals.
        const lines = ascii.trimEnd().split("\n");
        const width = Math.max(...lines.map(line => line.length));
        if (process.stdout.columns && process.stdout.columns < width + 9) return;
        const pad = "█".repeat(4);
        const solid = "█".repeat(width + 8);
        for (const line of [solid, solid, ...lines.map(line => pad + line.padEnd(width,"█") + pad), solid, solid])
          print("\x1b[30;47m" + line.replace(/[█ ▀▄]/g, c => ({ "█":" ", " ":"█", "▀":"▄", "▄":"▀" })[c]) + "\x1b[0m");
      });
    } catch { /* The same private link is always available below. */ }
  }
  print(url);
  print("Private link · valid once for 10 minutes · do not share or post screenshots.");
  print(apk ? "Open on Android, install the APK, return to that page and tap Open Purple Prompt."
    : "Install the APK separately, then open the link on Android and tap Open Purple Prompt.");
}


export async function setup(args, io = {}) {
  const options = readOptions(args);
  const { home = process.env.HOME, run = command, print = console.log, prompt = ask,
    probe = fetchProbe, find = executable, checkPort = freePort, testMcp = mcpTest,
    pause = delay, stage = prepareRelease, sourceApk = join(root, apkName) } = io;
  if (!home || !isAbsolute(home)) fail("Set HOME to the directory of the Linux user running T3 Code.");
  const base = join(home, ".local/share/t3talk");
  const releases = join(base, "releases");
  const current = join(base, "current");
  const conf = join(home, ".config/t3talk/env");
  const unit = join(home, ".config/systemd/user", service);
  const system = (...args) => run("systemctl", ["--user", ...args]);
  const ok = text => print("  ✓ " + text);
  const warn = text => print("  · " + text);
  const confirm = async (q, yes = true) => {
    if (options.yes) return yes;
    const choice = (await prompt(q + (yes ? " [Y/n]" : " [y/N]"))).toLowerCase();
    return choice === "" ? yes : ["j","y","yes","ja"].includes(choice);
  };
  print("\nPurple Prompt   /   Unofficial Android voice client built specifically for T3 Code\n");
  requirePrivate(dirname(conf), true);
  requirePrivate(conf);
  requirePrivate(base, true);
  requirePrivate(releases, true);
  const installed = optional(current);
  if (installed && (!installed.isSymbolicLink() || dirname(resolve(base, readlinkSync(current))) !== releases))
    fail("The current installation is not a Purple Prompt release link. Check " + current + ".");
  const previous = installed ? resolve(base, readlinkSync(current)) : null;
  if (previous) requirePrivate(previous, true);
  const existing = existsSync(conf);
  if (previous && !existing) fail("Restore the missing private settings file at " + conf + " before updating.");
  if (existing && (options.url || options.tailscale || options.access))
    fail("An existing setup was found. Rerun ./install.sh without options to preserve it. For changes, edit " + conf + ".");
  let contents = existing ? file(conf) : "";
  let env = parseEnv(contents);
  if (options.pair && !previous) fail("Run ./install.sh once before pairing a phone.");
  const port = Number(env.TALK_PORT || 9130);
  if (!Number.isInteger(port) || port < 1 || port > 65535) fail("Check TALK_PORT in " + conf + ".");
  const voice = env.TALK_VOICE || "chatgpt";
  const access = env.T3_ACCESS || options.access || (existing ? "auto" : "full-access");
  if (!accessModes.includes(access) || !["chatgpt","api"].includes(voice)) fail("Check T3_ACCESS and TALK_VOICE in " + conf + ".");
  let address = existing ? endpoint(env.TALK_URL) : options.url;
  const localUrl = local(port);
  const liveHealth = async (retries, verifyApk) => {
    let localResult;
    for (let i = 0; i <= retries; i++) {
      localResult = await probe(localUrl + "/healthz");
      if (localResult?.data?.ok === true) break;
      if (i < retries) await pause(250);
    }
    if (localResult?.data?.ok !== true) fail("The voice service is not responding. Run systemctl --user status t3talk.service.");
    ok("Local voice service");
    const id = localResult.instance;
    if (!id && !options.check) fail("Update the local voice service with ./install.sh before pairing.");
    let remote;
    for (let i=0; i <= Math.min(retries, 5); i++) {
      remote = await probe(address + "/healthz", { timeout: 8000 });
      if (remote?.data?.ok === true && remote.instance === id) break;
      if (i < Math.min(retries, 5)) await pause(1100);
    }
    if (remote?.data?.ok !== true || remote.instance !== id)
      fail("HTTPS did not reach this voice service. Check the private DNS name, TLS and proxy to " + localUrl + ". Then retry.");
    ok("Private HTTPS reaches this service");
    if (verifyApk) {
      const apk = await probe(address + "/purpleprompt.apk", { method:"HEAD" });
      const stored = optional(env.TALK_APK);
      if (!stored?.isFile() || !apk?.size || stored.size !== apk.size || apk.type !== "application/vnd.android.package-archive")
        fail("Android download check failed. Check TALK_APK and the proxy for /purpleprompt.apk.");
      ok("Android APK available");
    }
  };

  const pair = async () => {
    const load = name => import(pathToFileURL(join(current, "dist/src", name + ".js")).href);
    const { Devices } = await load("devices");
    const { loadConfig } = await load("config");
    const config = loadConfig({ ...env, TALK_STATE: env.TALK_STATE || join(home, ".local/state/t3talk") });
    const store = new Devices(config.stateDir);
    print("\nScan with the phone camera or open this link on the same private network.\n");
    printPairing(address + "/#pair=" + store.issue(), current, !options["no-qr"], print, !!env.TALK_APK);
  };
  if (options.pair) {
    await liveHealth(0, !!env.TALK_APK);
    await pair();
    return;
  }
  const failures = [];
  const check = (condition, label, recovery) => {
    if (condition) ok(label);
    else { print("  × " + label + " — " + recovery); failures.push(label); }
  };
  ok("Node.js " + process.versions.node);
  const manager = system("show", "--property=Version", "--value");
  check(manager.status === 0, "systemd user session", "Sign in as the T3 user on this Linux host. Run systemctl --user status.");
  const wasActive = system("is-active", "--quiet", service).status === 0;
  const wasEnabled = system("is-enabled", "--quiet", service).status === 0;
  if (!previous && (wasActive || wasEnabled)) fail("A different t3talk.service is already configured. Check its location before installing.");
  const t3 = find(env.T3_BIN || "t3");
  const codex = find(env.CODEX_BIN || "codex");
  const mcp = env.T3_MCP_URL || localMcp;
  if (mcp === localMcp) {
    check(t3 && run(t3, ["--version"]).status === 0, "T3 Code CLI", "Run under the T3 Code account and check t3 --version.");
    const meta = await probe("http://127.0.0.1:3773/.well-known/oauth-protected-resource/mcp");
    check(meta?.data?.resource === localMcp, "Built-in T3 MCP", "Start T3 Code. Enable MCP in Settings → Sharing & access.");
    if (t3 && meta?.data?.resource === localMcp) {
      check(run(t3, ["auth","pairing","list","--json"]).status === 0, "T3 sign-in available",
        "Run t3 auth pairing list --json >/dev/null as this user. Check the T3 policy path and file permissions.");
    }
  } else check(mcp.startsWith("https://") && !!env.T3_MCP_TOKEN, "Remote T3 MCP configuration", "Set an HTTPS T3_MCP_URL and T3_MCP_TOKEN.");
  if (voice === "chatgpt") {
    const loggedIn = () => {
      if (!codex) return false;
      const result = run(codex, ["login","status"]);
      return result.status === 0 && /chatgpt/i.test(String(result.stdout) + String(result.stderr));
    };
    let ready = loggedIn();
    if (codex && !ready && !options.check && !options.yes &&
        await confirm("Sign in to ChatGPT now using Codex device login?")) {
      run(codex, ["login","--device-auth"], true);
      ready = loggedIn();
    }
    check(ready, "Codex · ChatGPT", codex ? "Run codex login --device-auth and retry." : "Install Codex CLI, then run codex login.");
  } else check(!!env.OPENAI_API_KEY, "GPT-Live API configuration", "Set OPENAI_API_KEY in the private settings file.");

  if (!wasActive) check(await checkPort(port), "Local voice port " + port, "This port is occupied. Check which service is using it.");
  const linger = output(run("loginctl", ["show-user", String(process.getuid()), "--property=Linger", "--value"]));
  if (linger === "no") warn("For calls after logout, run loginctl enable-linger \"$(id -un)\" once.");
  const candidate = !address && tailscale(run);
  if (!address && options.check) {
    if (candidate) {
      ok("Tailscale connected");
      if (portInUse(json(run("tailscale", ["serve","status","--json"])), servePort))
        warn("Port 8443 is occupied or not readable. Use --url with a private reverse proxy.");
    }
    else warn("Join the same tailnet as your phone, or prepare a private HTTPS reverse proxy.");
    if (!kit) check(!!find("npm"), "npm for the source build", "Use the Linux kit or install npm.");
  }
  if (options.check && previous) {
    check(wasActive, "Purple Prompt running", "Run systemctl --user start t3talk.service.");
    if (wasActive) await liveHealth(0, !!env.TALK_APK);
  }
  if (failures.length) fail("Fix the items marked ×, then rerun ./install.sh --check.");
  if (options.check) {
    print(previous ? "\nChecks passed. No changes were made." : "\nLocal checks passed. Run ./install.sh to finish setup.");
    return;
  }

  let serve = false;
  const status = () => json(run("tailscale", ["serve","status","--json"]));
  if (!address) {
    if (options.tailscale && !candidate)
      fail("Sign in to Tailscale on this computer and phone, then retry. Or use ./install.sh --url https://HOST.");
    if (candidate && (options.tailscale || await confirm("Use private Tailscale Serve on port 8443 (recommended)?"))) {
      if (portInUse(status(), servePort)) fail("Tailscale port 8443 is occupied or not readable. Choose an existing proxy with --url https://HOST.");
      address = endpoint(candidate);
      serve = true;
    } else {
      if (options.yes) fail("Use --tailscale or provide your own private HTTPS address with --url.");
      warn("Tailscale is recommended. For a private reverse proxy, forward its HTTPS address to " + localUrl + ".");
      address = endpoint(await prompt("Private HTTPS address:"));
    }
  }
  const apk = options.apk ? resolve(options.apk) : existsSync(sourceApk) ? sourceApk : null;
  if (apk && (!optional(apk)?.isFile() || !readFileSync(apk).subarray(0,4).equals(Buffer.from([80,75,3,4]))))
    fail("Missing or invalid Android APK. Extract a fresh kit or use --apk PATH.");
  if (!apk && !env.TALK_APK) warn("Source install. Install the signed APK separately or pass --apk PATH.");
  if (existing && options.apk) fail("An installed service already has an APK setting. Check TALK_APK in " + conf + ".");
  if (!existing) {
    contents = envLine("TALK_URL",address) + envLine("TALK_PORT",String(port)) + envLine("TALK_VOICE", voice)
      + envLine("T3_ACCESS",access) + envLine("T3_BIN",t3) + envLine("CODEX_BIN",codex);
    if (apk) contents += envLine("TALK_APK",join(current,apkName));
    for (const name of ["CODEX_HOME","T3CODE_HOME"]) if (process.env[name]) contents += envLine(name, process.env[name]);
    env = parseEnv(contents);
  }
  print("\n" + (previous ? "Update" : "Install") + " Purple Prompt · " + address);
  print("T3 access · " + access + ". A paired phone can run tasks with these permissions.");
  if (previous) warn("Keeping your settings, pairings and project history. The voice service will restart.");
  if (!await confirm("Continue?")) { print("Cancelled. No changes made."); return; }

  mkdirSync(base, { recursive:true, mode:0o700 });
  const lock = join(base, ".setup-lock");
  try { mkdirSync(lock); } catch { fail("Another installer may be running. Check " + lock + " before retrying."); }
  let release;
  let unitCreated = false, configCreated = false, switched = false, serveCreated = false;
  const mustSystem = (...args) => {
    if (system(...args).status !== 0) fail("Run systemctl --user status t3talk.service and check your user session.");
  };
  try {
    if (!previous && optional(unit)) fail("An existing systemd unit is present. Check " + unit + " before installing.");
    // An upgrade must keep the original TALK_APK path without rewriting private settings.
    const legacy = "T3-Talk.apk";
    const installedName = env.TALK_APK === join(current, legacy) ? legacy : apkName;
    release = await stage(releases, apk, previous, installedName);
    ok("Prepared voice service");
    try { await testMcp(release, { ...env, TALK_STATE: env.TALK_STATE || join(home, ".local/state/t3talk") }); }
    catch (e) {
      if (e instanceof SetupError) throw e;
      fail("T3 could not authorize this service. Check T3 Code → Sharing & access and the T3 user, then retry.");
    }
    ok("T3 OAuth and project access");
    if (!existing) {
      mkdirSync(dirname(conf), {recursive:true, mode:0o700});
      writeFileSync(conf, contents, { flag:"wx", mode:0o600 });
      configCreated = true;
    }
    if (!optional(unit)) {
      mkdirSync(dirname(unit), {recursive:true, mode:0o700});
      const template = file(join(root, "deploy/t3talk.service"));
      const path = [...new Set([dirname(process.execPath), ...[t3,codex].filter(Boolean).map(p=>dirname(p)),
        "/usr/local/bin","/usr/bin","/bin"])].join(":");
      const content = template.replace(/^Environment=PATH=.*$/m, 'Environment="PATH=' + code(path) + '"')
        .replace("ExecStart=/usr/bin/node ", 'ExecStart="' + code(process.execPath) + '" ');
      writeFileSync(unit, content, { flag:"wx", mode:0o600 });
      unitCreated = true;
    }
    link(current, release);
    switched = true;
    mustSystem("daemon-reload");
    if (!wasEnabled) mustSystem("enable", service);
    mustSystem("restart", service);
    if (serve) {
      if (portInUse(status(), servePort)) fail("Tailscale port 8443 changed during setup. Resolve the conflict and retry.");
      const rs = run("tailscale", ["serve", "--bg", "--https=8443", localUrl]);
      if (rs.status !== 0) {
        const enable = String(rs.stdout || "") + String(rs.stderr || "");
        const url = enable.match(/https:\/\/login\.tailscale\.com\/[a-zA-Z0-9?%/=_.&-]+/)?.[0];
        fail("Tailscale could not start private Serve. " + (url ? "Enable HTTPS at " + url :
          "Check access with tailscale serve status. Ask your tailnet admin for Serve permission, or use --url.") + " Then rerun ./install.sh.");
      }
      serveCreated = true;
      ok("Tailscale Serve · private tailnet only");
    }
    await liveHealth(14, !!env.TALK_APK);
    mustSystem("is-active", "--quiet", service);
    if (!previous) await pair();
    else print("\nUpdated. Open the APK over the installed app to keep pairing." +
      (env.TALK_APK ? "\n" + address + "/purpleprompt.apk" : "") + "\nFor another phone run ./install.sh --pair.");
  } catch (error) {
    if (serveCreated) {
      const routes = status();
      const host = new URL(address).host;
      const handlers = routes?.Web?.[host]?.Handlers;
      if (handlers && Object.keys(handlers).length === 1 && handlers["/"]?.Proxy?.replace(/\/$/,"") === localUrl &&
          run("tailscale", ["serve", "--https=8443", "off"]).status === 0) warn("Removed this installation’s Tailscale route.");
      else warn("Check tailscale serve status. A route may need manual removal.");
    }
    if (switched) {
      system("stop", service);
      if (!wasEnabled) system("disable", service);
      if (previous) link(current, previous);
      else rmSync(current, {force:true});
    }
    if (unitCreated) rmSync(unit, {force:true});
    if (configCreated) rmSync(conf, {force:true});
    if (switched) {
      system("daemon-reload");
      if (wasActive && system("start", service).status !== 0) warn("Check the previous service with systemctl --user status t3talk.service.");
    }
    if (release) rmSync(release, {recursive:true, force:true});
    throw error;
  } finally { rmSync(lock, {recursive:true, force:true}); }
}

if (process.argv[1] && resolve(process.argv[1]) === script) {
  process.umask(0o077);
  setup(process.argv.slice(2)).catch(e => {
    console.error("\n" + (e instanceof SetupError ? e.message :
      "Setup failed (" + (e.code || "unexpected error") + "). Check file permissions and run ./install.sh --check."));
    process.exitCode = 1;
  });
}
