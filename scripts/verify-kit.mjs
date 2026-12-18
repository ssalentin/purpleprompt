#!/usr/bin/env node
/** Smoke-test an extracted kit on loopback. No real T3 account, systemd, Tailscale or keys. */
import assert from "node:assert/strict";
import { once } from "node:events";
import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { mkdtempSync, readFileSync, readlinkSync, renameSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { pathToFileURL } from "node:url";
import { parseEnv } from "node:util";

if (process.argv.length !== 3) throw Error("Run node scripts/verify-kit.mjs PATH_TO_EXTRACTED_Purple-Prompt");
const root = resolve(process.argv[2]);
execFileSync("sha256sum", ["--quiet", "-c", "RELEASE-SHA256SUMS"], { cwd: root });
const { setup } = await import(pathToFileURL(join(root, "deploy/setup.mjs")));
const home = mkdtempSync(join(tmpdir(), "talk-kit-"));
const current = join(home, ".local/share/t3talk/current");
const url = "https://talk.example.net/private";
const mcp = "http://127.0.0.1:3773/mcp";
const configFile = join(home, ".config/t3talk/env");
const deviceState = join(home, ".local/state/t3talk");
const digest = data => createHash("sha256").update(data).digest("hex");
const out = [];
const response = (ok = true, stdout = "") => ({status: ok ? 0 : 1, stdout, stderr: ""});
let active = false, enabled = false, server, origin;

const io = {
  home, print: line => out.push(line), prompt: async () => "yes",
  checkPort: async () => true, find: name => "/usr/local/bin/" + name,
  run(command, args) {
    if (command === "systemctl") {
      const verb = args[1];
      if (verb === "is-active") return response(active);
      if (verb === "is-enabled") return response(enabled);
      if (verb === "enable") enabled = true;
      if (verb === "disable") enabled = false;
      if (["restart","start"].includes(verb)) active = true;
      if (verb === "stop") active = false;
      return response();
    }
    if (command.endsWith("/codex")) return response(true, "Logged in using ChatGPT");
    if (command.endsWith("/t3")) return response();
    if (command === "loginctl") return response(true, "yes");
    throw Error("Unexpected host command");
  },
  async testMcp(dir, env) {
    assert.equal(env.TALK_STATE, deviceState);
    const load = name => import(pathToFileURL(join(dir, "dist/src/" + name + ".js")));
    const { gateway } = await load("server");
    const { loadConfig } = await load("config");
    const project = { id: "p", title: "Test" };
    const catalog = async () => ({ projects: [project], models: [], defaultProject: project });
    if (server) { server.close(); await once(server, "close"); }
    server = gateway(loadConfig(env), { catalog, mainThreads: () => [] });
    server.listen(0, "127.0.0.1");
    await once(server, "listening");
    origin = "http://127.0.0.1:" + server.address().port;
  },
  async probe(endpoint, {method = "GET"} = {}) {
    if (endpoint.endsWith("/.well-known/oauth-protected-resource/mcp")) return {data:{resource:mcp}};
    assert.ok(active);
    assert.ok(endpoint.startsWith(url + "/") || endpoint.startsWith("http://127.0.0.1:9130/"));
    const path = endpoint.slice(endpoint.lastIndexOf("/"));
    const res = await fetch(origin + path, { method, redirect: "error" });
    assert.equal(res.status, 200);
    return method === "GET" ? { data:await res.json(), instance:res.headers.get("x-t3-talk-instance") } :
      {size:Number(res.headers.get("content-length")), type:res.headers.get("content-type")};
  },
};

try {
  await setup(["--url", url], io);
  assert.ok(active && enabled);
  const old = readlinkSync(current);
  const before = parseEnv(readFileSync(configFile, "utf8"));
  assert.equal(before.TALK_VOICE, "chatgpt");
  assert.equal(before.T3_ACCESS, "full-access");
  assert.equal(before.TALK_URL, url);
  assert.ok(out.some(line => line.includes("\x1b[30;47m")), "Terminal pairing QR missing");
  const link = out.find(line => line.startsWith(url + "/#pair="));
  assert.ok(link);
  const code = new URL(link).hash.slice(6);
  const page = await (await fetch(origin + "/")).text();
  assert.ok(page.includes("Download Android APK") && page.includes("Open Purple Prompt") && !page.includes(code));
  const apk = await fetch(origin + "/purpleprompt.apk");
  assert.equal(digest(new Uint8Array(await apk.arrayBuffer())), digest(readFileSync(join(root, "Purple-Prompt.apk"))));
  const pair = () => fetch(origin + "/v1/pair", {
    method:"POST", headers:{"Content-Type":"application/json"}, body:JSON.stringify({name:"simulated phone", code}),
  });
  const result = await pair();
  assert.equal(result.status, 201);
  const {token} = await result.json();
  assert.equal((await pair()).status, 401);
  const auth = {headers:{Authorization:"Bearer " + token}};
  const version = await fetch(origin + "/v1/version", auth);
  assert.equal(version.status, 200);
  assert.deepEqual(await version.json(), {version: readFileSync(join(root, "VERSION"), "utf8").trim()});
  const bootstrap = () => fetch(origin + "/v1/bootstrap", auth);
  assert.equal((await (await bootstrap()).json()).defaultProjectId, "p");
  await setup(["--check"], io);
  assert.equal(readlinkSync(current), old);
  await setup(["--yes"], io);
  assert.notEqual(readlinkSync(current), old);
  assert.deepEqual(parseEnv(readFileSync(configFile, "utf8")), before);
  assert.equal((await bootstrap()).status, 200);
  // Recreate the path persisted by the pre-rename installer and exercise a real upgrade.
  const legacy = join(current, "T3-Talk.apk");
  renameSync(before.TALK_APK, legacy);
  const settings = readFileSync(configFile, "utf8").replace(before.TALK_APK, legacy);
  writeFileSync(configFile, settings);
  await setup(["--yes"], io);
  assert.equal(readFileSync(configFile, "utf8"), settings);
  assert.equal((await bootstrap()).status, 200);
  const oldDownload = await fetch(origin + "/t3talk.apk");
  assert.equal(digest(new Uint8Array(await oldDownload.arrayBuffer())), digest(readFileSync(join(root, "Purple-Prompt.apk"))));
  assert.equal((await fetch(origin + "/v1/device", {...auth, method:"DELETE"})).status, 200);
  assert.equal((await bootstrap()).status, 401);
  assert.ok(!out.some(line => line.includes(token)));
  console.log("Kit passed · install, QR, APK, one-time pairing, health checks, upgrade, retained access and revocation");
} finally {
  if (server?.listening) { server.close(); await once(server, "close"); }
  rmSync(home, { recursive:true, force:true });
}
