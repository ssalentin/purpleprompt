import { test } from "node:test";
import assert from "node:assert/strict";
import { copyFileSync, cpSync, existsSync, lstatSync, mkdtempSync, mkdirSync, readFileSync, readdirSync,
  readlinkSync, rmSync, writeFileSync, symlinkSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { tmpdir } from "node:os";
import { parseEnv } from "node:util";
import { setup, readOptions, portInUse, endpoint } from "./setup.mjs";

const url = "https://talk.example.net/subdir";
const tail = "desk.example.ts.net:8443";
const local = "http://127.0.0.1:9130";
const mcpAddress = "http://127.0.0.1:3773/mcp";
const response = (stdout = "", status = 0) => ({ status, stdout, stderr: "" });

function host(t) {
  const home = mkdtempSync(join(tmpdir(), "install-talk-"));
  t.after(() => rmSync(home, { recursive:true, force:true }));
  const conf = join(home, ".config/t3talk/env");
  const unit = join(home, ".config/systemd/user/t3talk.service");
  const base = join(home, ".local/share/t3talk");
  const current = join(base, "current");
  const state = join(home, ".local/state/t3talk");
  const sourceApk = join(home, "portable.apk");
  writeFileSync(sourceApk,Buffer.from("PK\u0003\u0004fixture"));
  const lines = [], system = [], routes = [];
  const s = { home, conf, unit, current, base, state, sourceApk, lines, system, routes,
    active: false, enabled: false, available: true, found: true, occupied: false, hasLogin: true,
    allowed: true, blocked: false, taken: false, failCheck: false, brokenLink: false,
    hasMcp: true, enabledBefore: false, numAuth: 0 };
  const io = { home, sourceApk, print: line => lines.push(line), prompt: async () => "yes",
    find: name => "/usr/local/bin/" + name, checkPort: async () => !s.taken, pause:async()=>{},
    testMcp: async (folder, env) => {
      s.numAuth++;
      assert.equal(env.TALK_STATE, state);
      assert.ok(existsSync(join(folder,"dist/src/config.js")));
      if (s.failCheck) throw new Error("DO_NOT_PRINT_UPSTREAM");
    },
    stage: async (releases, apk, previous, installedName) => {
      mkdirSync(releases, {recursive:true, mode:0o700});
      const dir = mkdtempSync(join(releases, "test-"));
      const src = resolve(import.meta.dirname, "../server");
      cpSync(join(src, "dist/src"), join(dir, "dist/src"), { recursive: true });
      copyFileSync(join(src, "package.json"), join(dir, "package.json"));
      symlinkSync(join(src, "node_modules"), join(dir, "node_modules"));
      if (apk) copyFileSync(apk, join(dir, installedName));
      else if (previous) copyFileSync(join(previous, installedName), join(dir, installedName));
      return dir;
    },
    probe: async (address, opts) => {
      if (address.endsWith("/.well-known/oauth-protected-resource/mcp"))
        return s.hasMcp ? {data:{ resource:mcpAddress }} : null;
      if (address.endsWith("/purpleprompt.apk")) {
        assert.equal(opts.method, "HEAD");
        return {size: lstatSync(sourceApk).size, type:"application/vnd.android.package-archive"};
      }
      assert.ok(address.endsWith("/healthz"));
      if (!s.active) return null;
      return {data:{ok:true},instance: s.brokenLink && !address.startsWith(local) ? "different" : "one"};
    },
    run: (cmd, args) => {
      const match = args.join(" ");
      if (cmd === "systemctl") {
        assert.equal(args[0], "--user");
        const op = args[1];
        if (op === "show") return response("255");
        if (op === "is-active") return response("", s.active ? 0 : 1);
        if (op === "is-enabled") return response("", s.enabled ? 0 : 1);
        system.push(op);
        if (op === "restart" || op === "start") s.active = true;
        if (op === "stop") s.active = false;
        if (op === "enable") s.enabled = true;
        if (op === "disable") s.enabled = false;
        return response();
      }
      if (cmd.endsWith("/codex") && match === "login status")
        return response(s.hasLogin ? "Logged in using ChatGPT" : "API key");
      if (cmd.endsWith("/codex") && match === "login --device-auth") {
        s.hasLogin = true; return response();
      }
      if (cmd === "loginctl") return response("yes");
      if (cmd === "tailscale") {
        if (match === "status --json") return response(JSON.stringify({
          BackendState: s.available ? "Running" : "Stopped", Self:{DNSName:"desk.example.ts.net."}
        }));
        if (match === "serve status --json") return response(JSON.stringify(s.occupied ?
          {TCP:{8443:{HTTPS:true}}} : s.served ?
          { Web: { [tail]: { Handlers:{"/":{Proxy:local}} } } } : { TCP: {443:{HTTPS:true}} }));
        routes.push(match);
        if (s.blocked) return response("cannot set private route",1);
        s.served = match.endsWith(local);
        return response();
      }
      if (cmd.endsWith("/t3")) {
        if (match === "auth pairing list --json") return response("PRIVATE_TEST_DATA",s.allowed ? 0 : 1);
        if (match === "--version") return response("0.1.15");
      }
      throw Error("Unexpected command");
    } };
  s.io = io;
  s.install = (...args) => setup(args, io);
  s.link = () => lines.findLast(line => line.includes("/#pair="));
  return s;
}

test("fresh install chooses private Tailscale, produces an offline QR, preserves port 443 and stores a hash", async t => {
  const h = host(t);
  await h.install();
  assert.equal(h.active && h.enabled, true);
  assert.deepEqual(h.routes, ["serve --bg --https=8443 " + local]);
  assert.ok(h.link().startsWith("https://" + tail + "/#pair="));
  assert.ok(h.lines.filter(line=>line.includes("[30;47m")).length > 15);
  assert.ok(!h.lines.join("").includes("PRIVATE_TEST_DATA"));
  assert.equal(lstatSync(h.conf).mode & 0o777, 0o600);
  const c = parseEnv(readFileSync(h.conf, "utf8"));
  assert.equal(c.TALK_VOICE,"chatgpt");
  assert.equal(c.T3_ACCESS,"full-access");
  assert.equal(c.TALK_APK,join(h.current, "Purple-Prompt.apk"));
  const files = readdirSync(h.state);
  assert.equal(files.length, 1);
  assert.match(files[0], /^pair-[a-f0-9]{64}\.json$/);
  assert.ok(!readFileSync(join(h.state,files[0]),"utf8").includes(h.link().split("=")[1]));
  assert.match(readFileSync(h.unit,"utf8"),/ExecStart="[^"]+node" dist\/src\/index.js/);
});

test("checking is read-only before and after install, pairing again does not restart T3 or Talk", async t => {
  const h = host(t);
  await h.install("--check");
  assert.equal(h.numAuth, 0);
  assert.ok(!existsSync(h.base) && !existsSync(h.conf));
  assert.deepEqual(h.system, []);
  await h.install("--url", url, "--yes", "--access", "auto", "--no-qr");
  assert.equal(h.routes.length, 0);
  assert.equal(parseEnv(readFileSync(h.conf,"utf8")).T3_ACCESS,"auto");
  assert.ok(h.link().startsWith(url + "/#pair="));
  const first = h.link(), actions = h.system.length;
  await h.install("--check");
  assert.equal(h.numAuth, 1);
  assert.equal(readdirSync(h.state).length,1);
  await h.install("--pair","--no-qr");
  assert.notEqual(h.link(), first);
  assert.equal(h.system.length, actions);
  assert.equal(readdirSync(h.state).length,2);
  assert.ok(!h.lines.some(line => line.includes("[30;47m")));
});

test("a successful update keeps the user's configuration, existing phone and state", async t => {
  const h = host(t);
  await h.install("--url",url,"--yes");
  writeFileSync(join(h.state,"devices-test.json"), "unchanged");
  const original = readFileSync(h.conf,"utf8") + '\nT3_PROJECT="Custom"\n';
  writeFileSync(h.conf, original);
  const old = readlinkSync(h.current);
  await h.install("--yes");
  assert.notEqual(readlinkSync(h.current), old);
  assert.equal(readFileSync(h.conf,"utf8"), original);
  assert.equal(readFileSync(join(h.state,"devices-test.json"),"utf8"), "unchanged");
  assert.equal(h.lines.filter(line=>line.includes("/#pair=")).length,1);
  assert.equal(h.routes.length, 0);
  await assert.rejects(h.install("--url", "https://different.example.net"), /existing setup/);
});

test("wrong reverse proxy and unreachable HTTPS roll back only changes from this installation", async t => {
  const h = host(t);
  h.brokenLink = true;
  await assert.rejects(h.install("--tailscale","--yes"), /HTTPS did not reach/);
  assert.deepEqual(h.routes, ["serve --bg --https=8443 " + local,"serve --https=8443 off"]);
  for (const p of [h.unit,h.current,h.conf,h.state]) assert.equal(existsSync(p),false);
  assert.equal(h.active || h.enabled, false);
  assert.equal(h.link(), undefined);
  h.brokenLink = false;
  await h.install("--url",url,"--yes");
  const old = readlinkSync(h.current);
  h.brokenLink = true;
  await assert.rejects(h.install("--yes"), /HTTPS did not reach/);
  assert.equal(readlinkSync(h.current), old);
  assert.ok(h.enabled && h.active);
  assert.equal(readdirSync(h.state).length,1);
  assert.equal(h.routes.length, 2);
});

test("missing dependencies and occupied ports explain the remedy without changing a service", async t => {
  const h = host(t);
  h.hasLogin = false;
  h.hasMcp = false;
  h.taken = true;
  await assert.rejects(h.install("--check"), /marked/);
  const out = h.lines.join("\n");
  assert.match(out,/codex login --device-auth/);
  assert.match(out,/Sharing & access/);
  assert.match(out,/occupied/);
  assert.equal(h.hasLogin,false);
  h.hasMcp = true; h.taken = false; h.hasLogin = true;
  h.allowed = false;
  await assert.rejects(h.install("--url",url), /marked/);
  assert.match(h.lines.join("\n"), /policy path/);
  h.allowed = true; h.occupied = true;
  await assert.rejects(h.install("--tailscale","--yes"), /8443 is occupied/);
  assert.deepEqual(h.routes, []);
  assert.deepEqual(h.system, []);
  assert.equal(h.numAuth,0);
  assert.equal(existsSync(h.conf),false);
});

test("failed MCP authorization and unavailable Serve never print a QR or service secrets", async t => {
  const h = host(t);
  h.failCheck = true;
  await assert.rejects(h.install("--yes"), /T3 could not authorize/);
  assert.equal(h.system.length,0);
  h.failCheck = false;
  h.blocked = true;
  await assert.rejects(h.install("--yes"), /Serve permission/);
  assert.equal(h.link(),undefined);
  assert.ok(!existsSync(h.unit) && !existsSync(h.conf) && !h.active);
  assert.ok(!h.lines.join("\n").includes("DO_NOT_PRINT_UPSTREAM"));
});

test("declining confirmation and unsafe config links stop before writing", async t => {
  const h = host(t);
  h.io.prompt = async () => "no";
  await h.install("--url",url);
  assert.equal(h.numAuth,0);
  assert.equal(h.system.length,0);
  mkdirSync(dirname(h.conf),{recursive:true,mode:0o700});
  symlinkSync(h.sourceApk,h.conf);
  await assert.rejects(h.install("--check"),/permissions/);
});

test("validate setup flags, public endpoint and existing Serve routes", () => {
  for (const p of ["", "http://user:pass@bad.example", "https://trusted.example/mcp", "https://a.example/../b",
    "https://a.example/#pair=x", "https://a.example/?query=x", "https://a.example/a//b","https://127.0.0.1:9130",
    "https://localhost", "https://a.example/%2E", "https://a.example/.private", "https://a.example/healthz"])
    assert.throws(()=>endpoint(p),/HTTPS/);
  assert.equal(endpoint("https://TALK.example.org:443/t3talk/"),"https://talk.example.org/t3talk");
  assert.throws(()=>readOptions(["--check","--pair"]),/either/);
  assert.throws(()=>readOptions(["--access","invalid"]),/Choose/);
  assert.throws(()=>readOptions(["--url",url,"--tailscale"]),/either/);
  assert.throws(()=>readOptions(["--wrong"]),/--help/);
  assert.equal(portInUse(null,8443), true);
  assert.equal(portInUse({Foreground:{tcp:{TCP:{8443:{}}}}},8443), true);
  assert.equal(portInUse({AllowFunnel:{"other:8443":true}},8443), true);
  assert.equal(portInUse({Web:{"desk.ts.net:443":{}}},8443), false);
});
