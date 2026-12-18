/**
 * Local opt-in wrapper around Android's LiveIntegrationTest. Run as the gateway owner with
 * its env file. One temporary pairing per invocation, never an existing phone's credentials.
 * Only real voice tests need this helper. The default tests and CI remain offline.
 */
import { spawn } from "node:child_process";
import { mkdtempSync, rmSync, statSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { loadConfig } from "../server/dist/src/config.js";
import { Devices } from "../server/dist/src/devices.js";

process.umask(0o077);
const [mode, project, wav, expected, ...extra] = process.argv.slice(2);
if (!["farewell", "metadata", "main", "lookup"].includes(mode) || !project || !wav ||
    mode !== "farewell" && !expected || extra.length || mode === "farewell" && expected) {
  console.error("Usage: node scripts/test-live.mjs farewell|metadata|main|lookup PROJECT FILE.wav [EXPECTED_FRAGMENT]");
  console.error("Real voice usage. Modes main and lookup run a real T3 agent. See docs/testing.md.");
  process.exit(2);
}
if (!process.env.TALK_PYTHON || !statSync(process.env.TALK_PYTHON).isFile() || !statSync(wav).isFile())
  throw Error("Set TALK_PYTHON to the Python interpreter and supply a mono 16-bit WAV.");
const config = loadConfig();
const store = new Devices(config.stateDir);
const dir = mkdtempSync(join(tmpdir(), "t3talk-live-"));
const token = join(dir, "device");
const android = fileURLToPath(new URL("../android/", import.meta.url));
// Never pass the server env file, OAuth settings, proxy proof or provider key into Gradle.
const env = { TALK_LIVE_TEST: "1", TALK_TOKEN_FILE: token, TALK_URL: config.baseUrl,
  TALK_TEST_PROJECT: project, TALK_PYTHON: resolve(process.env.TALK_PYTHON), TALK_WAV: resolve(wav) };
for (const name of ["HOME", "PATH", "LANG", "JAVA_HOME", "ANDROID_HOME", "ANDROID_SDK_ROOT",
                    "GRADLE_USER_HOME", "GRADLE_OPTS", "TALK_TEST_MODEL", "TALK_TEST_EFFORT", "TALK_TEST_EARLY_MS", "TALK_TEST_SHOW_FIXTURE"]) {
  if (process.env[name]) env[name] = process.env[name];
}
if (expected) env.TALK_EXPECT = expected;
if (mode === "lookup") env.TALK_TEST_SETTLE = "lookups";
else env["TALK_TEST_" + mode.toUpperCase()] = "1";

let device;
try {
  const credential = store.exchange(store.issue(), "Purple Prompt · LiveIntegrationTest", false);
  device = credential.device.id;
  writeFileSync(token, credential.token, { mode: 0o600, flag: "wx" });
  const test = spawn("./gradlew", ["--no-daemon", "--console=plain", ":app:testDebugUnitTest",
      "--tests", "dev.t3talk.LiveIntegrationTest"], { cwd: android, env, stdio: "inherit" });
  const stop = signal => { if (!test.killed) test.kill(signal); };
  for (const signal of ["SIGINT", "SIGTERM", "SIGHUP"]) process.on(signal, stop);
  try {
    process.exitCode = await new Promise((ok, fail) => {
      test.once("error", fail);
      test.once("close", code => ok(code ?? 1));
    });
  } finally {
    for (const signal of ["SIGINT", "SIGTERM", "SIGHUP"]) process.off(signal, stop);
  }
} finally {
  try {
    if (device) store.revoke(device);
  } finally {
    rmSync(dir, {recursive: true, force: true});
  }
}
