import assert from "node:assert/strict";
import { mkdtempSync, readFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterEach, describe, it } from "node:test";
import { loadConfig } from "../src/config.js";
import { AutoSettler } from "../src/settle.js";
import { T3, type T3Transport } from "../src/t3.js";
import { callHeading, taskTitle } from "../src/titles.js";

const PERSONAL = { id: "proj-personal", title: "personal-assistant" };
const T3TALK = { id: "proj-talk", title: "t3talk" };
const SHOP = { id: "proj-shop", title: "Webshop" };
const NO_PROJECT = { id: "proj-none", title: "No project" };

const tempDirs: string[] = [];
afterEach(() => {
  while (tempDirs.length) rmSync(tempDirs.pop()!, { recursive: true, force: true });
});

it("keeps the wording of a request on the call card and masks private values", () => {
  const data = readFileSync(new URL("../../test/fixtures/call-headings.json", import.meta.url), "utf8");
  for (const [speech, heading] of JSON.parse(data)) assert.equal(callHeading(speech), heading, speech);
});

describe("taskTitle", () => {
  it("uses the same spoken subjects as Android direct, including noisy questions and redactions", () => {
    const data = readFileSync(new URL("../../test/fixtures/task-titles.json", import.meta.url), "utf8");
    for (const [speech, title] of JSON.parse(data)) assert.equal(taskTitle(speech, PERSONAL), title, speech);
  });

  it("builds friendly German fallback titles without leading filler words", () => {
    assert.equal(taskTitle("Gut, was habe ich morgen für Termine?", PERSONAL), "Termine für morgen");
    assert.equal(taskTitle("Was steht heute im Kalender?", PERSONAL), "Termine für heute");
    assert.equal(taskTitle("Welche Termine habe ich übermorgen?", PERSONAL), "Termine für übermorgen");
    assert.equal(taskTitle("Was steht nächste Woche im Kalender?", PERSONAL), "Termine für nächste Woche");
    assert.equal(taskTitle("Schau mal in meinen Kalender", PERSONAL), "Termine im Kalender");
    assert.equal(taskTitle("Sag den Termin morgen bitte ab", PERSONAL), "Termin absagen");
    assert.equal(taskTitle("Was habe ich ab morgen für Termine?", PERSONAL), "Termine für morgen");
    assert.equal(taskTitle("Welche Termine stehen ab 14 Uhr an?", PERSONAL), "Termine im Kalender");
    assert.equal(taskTitle("Installiere Redis", SHOP), "Redis einrichten");
    assert.equal(taskTitle("Fix the checkout bug", SHOP), "Checkout bug korrigieren");
    assert.equal(taskTitle("Bitte meinen Termin auf Freitag verschieben", PERSONAL), "Termin verschieben");
    assert.equal(
      taskTitle("Trag bitte morgen um 10 Uhr Zahnarzt in den Kalender ein", PERSONAL),
      "Termin einplanen für morgen",
    );
    assert.equal(taskTitle("Ähm, wie wird das Wetter morgen?", PERSONAL), "Wettervorhersage für morgen");
    assert.equal(taskTitle("Welche ungelesenen E-Mails habe ich?", PERSONAL), "Neue Nachrichten im Posteingang");
    assert.equal(taskTitle("Wann fährt morgen der Zug?", PERSONAL), "Abfahrten und Verspätungen für morgen");
    assert.equal(taskTitle("Wie viele aktive Threads laufen gerade?", PERSONAL), "Aktive Threads in T3 Code");
  });

  it("builds friendly English and named-subject fallback titles", () => {
    assert.equal(taskTitle("Can you please check my calendar?", PERSONAL), "Calendar prüfen");
    assert.equal(taskTitle("Could you quickly look up my Flight details?", PERSONAL), "Flight");
    assert.equal(taskTitle("What is on my schedule tomorrow?", PERSONAL), "Schedule tomorrow");
    assert.equal(taskTitle("Please check my meetings tomorrow", PERSONAL), "Termine im Kalender");
    assert.equal(taskTitle("Could you fix the OAuth login?", SHOP), "OAuth korrigieren");
    assert.equal(taskTitle("Ähm, kannst du bitte mal Redis einrichten?", SHOP), "Redis einrichten");
    assert.equal(taskTitle("Können wir bitte kurz die Datenbank prüfen?", SHOP), "Datenbank prüfen");
  });

  it("redacts URLs, emails, long identifiers, and long numbers from fallback titles", () => {
    const secretUrl = "https://secret.example/private?token=abc";
    const wwwUrl = "www.internal.corp/secret";
    const secretEmail = "alice.secret@private.example";
    const longToken = "tok_123456789012345678901234567890";
    const uuid = "6f2c9a10-4b7e-4d3a-9c1e-8a7b6c5d4e3f";
    const pin = "987654321";

    const withAction = taskTitle(
      `Bitte prüfe ${secretUrl} ${wwwUrl} ${secretEmail} ${longToken} ${uuid} ${pin}`,
      PERSONAL,
    );
    assert.equal(withAction, "Personal Assistant prüfen");
    for (const secret of [secretUrl, wwwUrl, secretEmail, longToken, uuid, pin, "secret.example"]) {
      assert.equal(withAction.includes(secret), false, `Title must not leak ${secret}`);
    }

    const urlOnly = taskTitle(`${secretUrl} ${longToken}`, PERSONAL);
    assert.equal(urlOnly, "Sprachauftrag · Personal Assistant");

    assert.equal(taskTitle("   ", { id: "empty", title: "   " }), "Sprachauftrag");
    const longProject = { id: "long", title: "🚀".repeat(90) };
    const fallback = taskTitle("", longProject);
    assert.ok(Array.from(fallback).length <= 60);
    assert.ok(fallback.endsWith("🚀"));
    assert.equal(taskTitle("Die Datenbankkonfiguration vom Kundendienstmitarbeiter zusammenfassen", PERSONAL),
      "Datenbankkonfiguration zusammenfassen");
  });
});

describe("T3 dispatch title generation and verbatim forwarding", () => {
  function setup() {
    const stateDir = mkdtempSync(join(tmpdir(), "t3talk-titles-"));
    tempDirs.push(stateDir);
    const calls: Array<{ name: string; args: Record<string, unknown> }> = [];
    const threads = new Map<string, { threadId: string; projectId: string; title: string }>();
    let seq = 0;

    const transport: T3Transport = {
      async call<T>(name: string, args: Record<string, unknown>) {
        calls.push({ name, args });
        if (name === "t3_project_list") {
          return { projects: [NO_PROJECT, PERSONAL, SHOP], nextCursor: null } as T;
        }
        if (name === "orchestrator_capabilities") {
          return {
            providers: [{ canRunChildTask: true, providerInstanceId: "openai", models: [{ id: "gpt-5.4" }] }],
          } as T;
        }
        if (name === "t3_thread_launch") {
          const n = ++seq;
          const threadId = `thread-${n}`;
          threads.set(threadId, { threadId, projectId: String(args.projectId), title: String(args.title) });
          return { threadId, runId: `run-${n}` } as T;
        }
        if (name === "t3_thread_read") {
          const t = threads.get(String(args.threadId));
          if (!t) throw new Error("Unknown thread: " + args.threadId);
          return {
            thread: { ...t, model: "gpt-5.4", status: "completed", latestRunId: "run-1" },
            recentRuns: [],
            items: [],
          } as T;
        }
        if (name === "t3_thread_send") {
          return { runId: `run-send-${++seq}`, delivery: "started" } as T;
        }
        throw new Error("Unexpected call: " + name);
      },
    };
    const config = loadConfig({ TALK_STATE: stateDir, T3_PROJECT: "personal-assistant", T3_ACCESS: "auto" });
    const settler = new AutoSettler(transport, {
      initialDelayMs: 60_000,
      setTimer: () => ({ unref() {} }),
      clearTimer: () => {},
    });
    return { calls, t3: new T3(transport, config, settler) };
  }

  it("keeps a separate subject for each voice request on the same main and lets T3 title every new thread", async () => {
    const { calls, t3 } = setup();
    const base = { sessionId: "call", projectId: PERSONAL.id, threadMode: "project" as const, direct: true };
    const message = "Wie lange dauert die Fahrt von Landau nach Berlin?";
    const first = await t3.dispatch("phone", { ...base, requestId: "one", message });
    const next = await t3.dispatch("phone", { ...base, requestId: "two", message: "Was steht heute im Kalender?" });
    assert.equal(first.subject, message);
    assert.equal(next.subject, "Was steht heute im Kalender?");
    assert.equal(next.threadId, first.threadId);
    assert.equal(first.title, "Fahrt von Landau");
    assert.equal(next.title, first.title);
    const side = await t3.dispatch("phone", { ...base, requestId: "side", threadMode: "side", message });
    assert.equal(side.subject, message);
    assert.equal(side.title, first.title);
    const launches = calls.filter(c => c.name === "t3_thread_launch").map(c => c.args);
    assert.deepEqual(launches.map(c => [c.generateTitle, c.title, c.message]), [
      [true, first.title, message], [true, first.title, message],
    ]);
  });

  it("uses a provisional subject only for display on main, selected and side requests", async () => {
    const { calls, t3 } = setup();
    const message = "Wurden schon die, ähm, der Bericht von Mond-Falten erstellt? Für den Export.";
    const base = { sessionId: "call", projectId: SHOP.id, threadMode: "project" as const, direct: true, message };
    const main = await t3.dispatch("phone", { ...base, requestId: "main" });
    const selected = await t3.dispatch("phone", { ...base, threadId: main.threadId, requestId: "selected" });
    const side = await t3.dispatch("phone", { ...base, requestId: "side", threadMode: "side" });
    assert.deepEqual([main.subject, selected.subject, side.subject], Array(3).fill("Bericht prüfen"));
    const writes = calls.filter(c => c.name === "t3_thread_launch" || c.name === "t3_thread_send");
    assert.deepEqual(writes.map(c => c.args.message), [message, message, message]);
    assert.deepEqual(writes.map(c => c.args.title), ["Bericht prüfen", undefined, "Bericht prüfen"]);
  });

  it("requests generated titles with content-based fallbacks, keeping messages verbatim", async () => {
    const { calls, t3 } = setup();
    const germanQuestion = "Gut, was habe ich morgen für Termine?";

    // 1. Main project thread: content-based title, generateTitle=true, message verbatim.
    const mainRes = await t3.dispatch("dev-1", {
      sessionId: "s1",
      requestId: "r-main-1",
      projectId: PERSONAL.id,
      threadMode: "project",
      message: germanQuestion,
      autoSettle: "lookups",
    });
    assert.equal(mainRes.main, true);
    assert.equal(mainRes.title, "Termine für morgen");
    assert.equal(mainRes.autoSettle, undefined);
    const mainLaunch = calls.find(c => c.name === "t3_thread_launch")!.args;
    assert.equal(mainLaunch.title, "Termine für morgen");
    assert.equal(mainLaunch.generateTitle, true);
    assert.equal(mainLaunch.message, germanQuestion);

    // Follow-up on the main thread preserves the stable title and forwards message verbatim.
    const followQuestion = "Und schau bitte nach meinem Flug morgen.";
    const mainFollow = await t3.dispatch("dev-1", {
      sessionId: "s2",
      requestId: "r-main-2",
      projectId: PERSONAL.id,
      threadMode: "project",
      message: followQuestion,
    });
    assert.equal(mainFollow.threadId, mainRes.threadId);
    assert.equal(mainFollow.main, true);
    assert.equal(mainFollow.title, "Termine für morgen");
    const sendCall = calls.find(c => c.name === "t3_thread_send")!.args;
    assert.equal(sendCall.message, followQuestion);

    // 2. Explicit side thread: generateTitle=true, friendly German fallback, message verbatim.
    const sideRes = await t3.dispatch("dev-1", {
      sessionId: "s2",
      requestId: "r-side-de",
      projectId: PERSONAL.id,
      threadMode: "side",
      message: germanQuestion,
      context: "User: Geheimes Passwort SecretContext123\nAssistant: Ok.\nUser: " + germanQuestion,
      autoSettle: "lookups",
    });
    assert.equal(sideRes.main, undefined);
    assert.equal(sideRes.title, "Termine für morgen");
    assert.equal(sideRes.subject, "Was habe ich morgen für Termine?");
    assert.equal(sideRes.autoSettle, true);
    const sideLaunchDe = calls.filter(c => c.name === "t3_thread_launch").at(-1)!.args;
    assert.equal(sideLaunchDe.title, "Termine für morgen");
    assert.equal(sideLaunchDe.generateTitle, true);
    assert.equal(sideLaunchDe.message, germanQuestion);
    assert.equal(String(sideLaunchDe.title).includes("SecretContext123"), false);

    // 3. Spoken parallel cue in project mode -> side thread with generateTitle=true, verbatim message.
    const parallelQuestion = "Nebenbei: Gut, was habe ich morgen für Termine?";
    const parallelRes = await t3.dispatch("dev-1", {
      sessionId: "s2",
      requestId: "r-side-parallel",
      projectId: PERSONAL.id,
      threadMode: "project",
      message: parallelQuestion,
      autoSettle: "lookups",
    });
    assert.equal(parallelRes.main, undefined);
    assert.equal(parallelRes.title, "Termine für morgen");
    assert.equal(parallelRes.autoSettle, true);
    const parallelLaunch = calls.filter(c => c.name === "t3_thread_launch").at(-1)!.args;
    assert.equal(parallelLaunch.generateTitle, true);
    assert.equal(parallelLaunch.title, "Termine für morgen");
    assert.equal(parallelLaunch.message, parallelQuestion);

    // 4. English side thread -> generateTitle=true, friendly English fallback, message verbatim.
    const englishQuestion = "Could you please check my calendar?";
    const sideResEn = await t3.dispatch("dev-1", {
      sessionId: "s3",
      requestId: "r-side-en",
      projectId: PERSONAL.id,
      threadMode: "side",
      message: englishQuestion,
      autoSettle: "lookups",
    });
    assert.equal(sideResEn.title, "Calendar prüfen");
    assert.equal(sideResEn.autoSettle, true);
    const sideLaunchEn = calls.filter(c => c.name === "t3_thread_launch").at(-1)!.args;
    assert.equal(sideLaunchEn.generateTitle, true);
    assert.equal(sideLaunchEn.title, "Calendar prüfen");
    assert.equal(sideLaunchEn.message, englishQuestion);

    // 5. No project -> generateTitle=true, friendly fallback, message verbatim.
    const noProjQuestion = "Ähm, wie wird das Wetter morgen?";
    const noProjRes = await t3.dispatch("dev-1", {
      sessionId: "s4",
      requestId: "r-no-proj",
      projectId: NO_PROJECT.id,
      threadMode: "project",
      message: noProjQuestion,
    });
    assert.equal(noProjRes.main, undefined);
    assert.equal(noProjRes.title, "Wettervorhersage für morgen");
    const noProjLaunch = calls.filter(c => c.name === "t3_thread_launch").at(-1)!.args;
    assert.equal(noProjLaunch.generateTitle, true);
    assert.equal(noProjLaunch.title, "Wettervorhersage für morgen");
    assert.equal(noProjLaunch.message, noProjQuestion);
  });
});
