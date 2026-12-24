import assert from "node:assert/strict";
import { describe, it } from "node:test";
import { loadConfig } from "../src/config.js";
import { metadataQuery } from "../src/metadata.js";
import { T3, type T3Transport } from "../src/t3.js";
import {
  DEFAULT_EFFORT_LOWEST, DEFAULT_EFFORT_PROJECT, lowestEffort, projectFromSpeech,
  resolveDefaultEffort, wantsStatus, type Thread,
} from "../src/routing.js";

const projects = [{id:"personal",title:"Personal Assistant"}, {id:"shop",title:"Webshop"}];
const thread = (id: string, status = "running", child = false): Thread => ({
  threadId:id, projectId:"shop", title:"Auftrag " + id, model:"Testmodell", status, latestRunId:"run-" + id,
  ...(child ? {parentThreadId:"a",relationshipToParent:"subagent" as const} : {}),
});
function setup() {
  const calls: {name: string; args: Record<string, unknown>}[] = [];
  let serial = 0;
  const transport: T3Transport = {
    async call<T>(name: string, args: Record<string, unknown>) {
      calls.push({name, args});
      switch (name) {
        case "t3_project_list": return {projects,nextCursor:null} as T;
        case "orchestrator_capabilities": return {providers:[{canRunChildTask:true,providerInstanceId:"test",
          models:[{id:"swift",label:"Swift",options:[{id:"thought_level",values:["high","normal"]}]}]}]} as T;
        case "t3_thread_list":
          if ((args.statuses as string[] | undefined)?.includes("completed")) {
            return {threads:[thread("j","completed")],total:182,nextCursor:100} as T;
          }
          return (args.cursor ? {threads:[thread("b","waiting"),thread("c","running",true),thread("d")],
            total:4,nextCursor:null} : {threads:[thread("a"),thread("b","waiting")],total:4,nextCursor:2}) as T;
        case "t3_thread_read": return {thread:thread(args.threadId as string),items:[],recentRuns:[]} as T;
        case "t3_thread_launch": return {threadId:"new-" + ++serial,runId:"started-" + serial} as T;
        case "t3_thread_send": return {runId:"followed"} as T;
        default: throw Error("Unexpected call: " + name);
      }
    },
  };
  return {calls, t3: new T3(transport,loadConfig({T3_PROJECT:"personal",T3_ACCESS:"full-access"}))};
}

describe("Direct T3 metadata does not launch a worker", () => {
  for (const direct of [false,true]) it("answers count and listing questions via MCP, direct=" + direct, async () => {
    const {calls,t3} = setup();
    const ask = (message: string) => t3.dispatch("phone",{projectId:"personal",sessionId:"session",requestId:message,message,direct});
    for (const q of [
      "Wie viele Threads laufen jetzt gerade in T3?", "Sag mir mal, wie viele Threads sind gerade aktiv in T 3 Code?",
      "Guck mal bitte nach, wie viele Threads aktuell in T3 laufen.", "Wie viele T3 Threads laufen noch?",
      "Wie viele Triads laufen jetzt gerade in T3 Code?", "Wie viele Threads laufen in Tier drei?",
      "Wie viele Triathlons laufen jetzt gerade in T3-Code?",
      "Wie viele Triathslaufen jetzt grade in T3-Code?",
      "Ja, wie viele Threadslaufen gerade in T3?",
      "Schaue bitte kurz in den iCode nach, wie viele von meinen Threads sind im Moment aktiv",
      "Wie viele Threads laufen in Tee drei?", "Wie viele Aufträge laufen gerade?", "How many threads are running in T3?",
    ]) {
      const result = await ask(q);
      assert.equal(result.source, "mcp", q);
      assert.equal(result.watching, false);
      assert.ok(!result.threadId);
      assert.match(result.text,/2 Hauptthreads.*1 wartet.*1 Unteragent aktiv/);
      assert.doesNotMatch(result.text,/Auftrag a/);
    }
    assert.match((await ask("Liste alle laufenden Threads auf")).text,/Auftrag a.*Auftrag d/);
    assert.match((await ask("Wie viele Threads sind in T3 abgeschlossen?")).text,/182 Hauptthreads abgeschlossen/);
    assert.match((await ask("Wie viele Unteragenten arbeiten gerade in T3?")).text,/1 Unteragent/);
    assert.match((await ask("Welche Threads warten gerade in T3?")).text,/Auftrag b/);
    assert.match((await ask("Welche Projekte gibt es in T3?")).text,/Personal Assistant.*Webshop/);
    assert.match((await ask("Welche Modelle sind in T3 verfügbar?")).text,/Swift/);
    assert.match((await ask("Wie viele Threads laufen im Projekt Webshop?")).text,/In Webshop/);
    assert.equal(calls.at(-1)?.args.projectId, "shop");
    assert.ok(calls.every(c => ["t3_project_list","orchestrator_capabilities","t3_thread_list"].includes(c.name)));
  });

  it("preserves explicit work, selected-thread dictation, unrelated questions and follow-ups", async () => {
    for (const q of [
      "Wie viele Triathlons laufen gerade in Deutschland?", "Welche Triathlons laufen in T3 am Sonntag?",
      "Wie viele Triathslaufen jetzt grade in T3 und schreibe sie in die Readme.",
      "Wie viele Triathslaufen gerade in München?",
      "Wie viele Threads hat der Prozessor?", "Wie viele Threads laufen im Python-Prozess?",
      "Wie viele Threads laufen in T3 und schreibe sie in die Readme.",
      "Wie viele Threads laufen in T3? Starte danach einen Build.", "Erstelle drei neue Threads.",
      "Welche Projekte sind bei iCode angelegt?", "Wie viele Tage laufen noch bis zum Festival?",
      "Wie viele Triads laufen gerade in T3 und schreibe sie in die Readme.",
      "Welche Projekte nutzen React?", "Was läuft gerade im Kino?", "Wie viele Aufträge sind heute bei unserem Shop eingegangen?",
    ]) assert.equal(metadataQuery(q,projects),undefined,q);
    assert.equal(wantsStatus("Was läuft gerade im Kino?"),false);
    const {t3, calls} = setup();
    const base = {projectId:"auto",sessionId:"session",direct:false};
    const message = "Prüfe im Webshop den Versand.";
    const command = {...base, requestId:"start", message, provider:"test", model:"swift", effort:"high"};
    const [result,again] = await Promise.all([t3.dispatch("phone",command), t3.dispatch("phone",command)]);
    assert.deepEqual(result,again);
    assert.equal(calls.filter(c=>c.name === "t3_thread_launch").length,1);
    const launch = calls.find(c=>c.name === "t3_thread_launch")!.args;
    assert.equal(launch.projectId,"shop");
    assert.equal(launch.runtimeMode,"full-access");
    assert.equal(launch.message,message);
    assert.deepEqual((launch.modelSelection as {options: unknown}).options,{thought_level:"high"});
    await t3.dispatch("phone",{...base, requestId:"check", message:"Wie viele Threads laufen in T3?"});
    const follow = await t3.dispatch("phone",{...base, requestId:"follow", message:"Und jetzt die Lieferzeit."});
    assert.equal(follow.threadId,result.threadId);
    assert.equal(calls.at(-1)?.name,"t3_thread_send");
    await t3.dispatch("phone",{...base, requestId:"dictate", threadId:"existing", direct:true, message:"Wie viele Threads laufen in T3?"});
    assert.equal(calls.at(-1)?.name,"t3_thread_send");
    assert.equal(calls.at(-1)?.args.threadId,"existing");
    const fresh = await t3.dispatch("phone",{...base,sessionId:"other",requestId:"other",message:"Und jetzt die Lieferzeit."});
    assert.notEqual(fresh.threadId,result.threadId);
  });

  it("selects named projects and avoids accidental substrings", () => {
    assert.equal(projectFromSpeech("im Web Shop",projects)?.id,"shop");
    assert.equal(projectFromSpeech("im Verkaufswebshop",projects),undefined);
    assert.equal(projectFromSpeech("für den Vertrieb",projects,{Webshop:["Vertrieb"]})?.id,"shop");
  });
});

describe("Default model thinking effort", () => {
  it("resolves lowest, project default, exact and closest thinking levels across model conventions", () => {
    assert.equal(lowestEffort(["low", "medium", "high", "xhigh"]), "low");
    assert.equal(lowestEffort(["high", "normal"]), "normal");
    assert.equal(lowestEffort(["auto", "low", "medium", "high"]), "low");
    assert.equal(lowestEffort(["t3:default", "none", "low", "high", "max"]), "none");
    assert.equal(lowestEffort(["minimal", "low", "medium"]), "minimal");
    assert.equal(lowestEffort(["auto", "t3:default"]), undefined);

    assert.equal(resolveDefaultEffort(DEFAULT_EFFORT_PROJECT, ["low", "medium", "high"]), undefined);
    assert.equal(resolveDefaultEffort(undefined, ["low", "medium", "high"]), undefined);
    assert.equal(resolveDefaultEffort(DEFAULT_EFFORT_LOWEST, ["low", "medium", "high", "xhigh"]), "low");
    assert.equal(resolveDefaultEffort("high", ["low", "medium", "high"]), "high");
    assert.equal(resolveDefaultEffort("xhigh", ["low", "medium", "high"]), "high");
    assert.equal(resolveDefaultEffort("medium", ["t3:default", "none", "low", "high", "max"]), "low");
    assert.equal(resolveDefaultEffort("unknown-level", ["low", "medium", "high"]), undefined);
  });

  it("applies defaultEffort to project defaultModelSelection, omitted models, variants, and T3_EFFORT without breaking level-less models", async () => {
    const calls: { name: string; args: Record<string, unknown> }[] = [];
    let serial = 0;
    const transport: T3Transport = {
      async call<T>(name: string, args: Record<string, unknown>) {
        calls.push({ name, args });
        switch (name) {
          case "t3_project_list":
            return {
              projects: [
                {
                  id: "p-neon",
                  title: "Neon Project",
                  defaultModelSelection: {
                    instanceId: "antigravity",
                    model: "gemini-4-neon",
                    options: [
                      { id: "thought_level", value: "medium" },
                      { id: "customFlag", value: true },
                    ],
                  },
                },
                {
                  id: "p-orch",
                  title: "Orchestrator Project",
                  defaultModelSelection: {
                    instanceId: "antigravity",
                    model: "gemini-pro-orchestrator-neon",
                  },
                },
                {
                  id: "p-omitted",
                  title: "Omitted Codex Project",
                  defaultModelSelection: {
                    instanceId: "codex",
                    model: "gpt-6.2-astra",
                    options: [{ id: "reasoningEffort", value: "high" }, { id: "serviceTier", value: "priority" }],
                  },
                },
                {
                  id: "p-deepseek",
                  title: "DeepSeek Project",
                  defaultModelSelection: {
                    instanceId: "opencode",
                    model: "deepseek/deepseek-v4-pro",
                    options: [{ id: "variant", value: "high" }],
                  },
                },
                { id: "p-none", title: "Unset Default" },
              ],
              nextCursor: null,
            } as T;
          case "orchestrator_capabilities":
            if (args.search === "gpt-6.2-astra") {
              return {
                providers: [{
                  canRunChildTask: true,
                  providerInstanceId: "codex",
                  models: [{
                    id: "gpt-6.2-astra",
                    options: [{ id: "reasoningEffort", values: ["low", "medium", "high", "xhigh"], default: "low" }],
                  }],
                }],
              } as T;
            }
            return {
              providers: [
                {
                  canRunChildTask: true,
                  providerInstanceId: "antigravity",
                  models: [
                    { id: "gemini-4-neon", label: "Gemini Neon", options: [{ id: "thought_level", values: ["low", "medium", "high", "xhigh"], default: "high" }] },
                    { id: "gemini-pro-orchestrator-neon", label: "Orchestrator (Neon)" },
                  ],
                },
                {
                  canRunChildTask: true,
                  providerInstanceId: "opencode",
                  models: [
                    { id: "deepseek/deepseek-v4-pro", label: "DeepSeek V4 Pro", options: [{ id: "variant", values: ["t3:default", "none", "low", "high", "max"], default: "t3:default" }] },
                  ],
                },
              ],
            } as T;
          case "t3_thread_launch":
            return { threadId: "t-" + ++serial, runId: "r-" + serial } as T;
          default:
            throw Error("Unexpected call: " + name);
        }
      },
    };

    const t3 = new T3(transport, loadConfig({ T3_PROJECT: "p-neon", T3_ACCESS: "full-access", T3_EFFORT: "lowest" }));

    // 1. Project with defaultModelSelection + lowest overrides only effort and preserves extra options.
    await t3.dispatch("phone", {
      projectId: "p-neon", sessionId: "s1", requestId: "req-1", message: "Kurze Notiz speichern",
      defaultEffort: "lowest", threadMode: "side",
    });
    const launch1 = calls.at(-1)!.args.modelSelection as { instanceId: string; model: string; options: Record<string, unknown> };
    assert.equal(launch1.instanceId, "antigravity");
    assert.equal(launch1.model, "gemini-4-neon");
    assert.deepEqual(launch1.options, { customFlag: true, thought_level: "low" });

    // 2. Project default model without thinking levels omits modelSelection cleanly without error.
    await t3.dispatch("phone", {
      projectId: "p-orch", sessionId: "s1", requestId: "req-2", message: "Status prüfen",
      defaultEffort: "lowest", threadMode: "side",
    });
    assert.equal(calls.at(-1)!.args.modelSelection, undefined);

    // 3. Omitted model resolves via cached search lookup and preserves serviceTier.
    await t3.dispatch("phone", {
      projectId: "p-omitted", sessionId: "s1", requestId: "req-3", message: "Kurz nachschauen",
      defaultEffort: "lowest", threadMode: "side",
    });
    const launch3 = calls.at(-1)!.args.modelSelection as { instanceId: string; model: string; options: Record<string, unknown> };
    assert.equal(launch3.instanceId, "codex");
    assert.equal(launch3.model, "gpt-6.2-astra");
    assert.deepEqual(launch3.options, { serviceTier: "priority", reasoningEffort: "low" });
    const searchCallsBefore = calls.filter(c => c.name === "orchestrator_capabilities" && c.args.search === "gpt-6.2-astra").length;
    await t3.dispatch("phone", {
      projectId: "p-omitted", sessionId: "s1", requestId: "req-3b", message: "Zweiter Auftrag",
      defaultEffort: "lowest", threadMode: "side",
    });
    assert.equal(calls.filter(c => c.name === "orchestrator_capabilities" && c.args.search === "gpt-6.2-astra").length, searchCallsBefore);

    // 4. OpenCode variant option resolves lowest -> "none".
    await t3.dispatch("phone", {
      projectId: "p-deepseek", sessionId: "s1", requestId: "req-4", message: "Eintrag anlegen",
      defaultEffort: "lowest", threadMode: "side",
    });
    const launch4 = calls.at(-1)!.args.modelSelection as { options: Record<string, unknown> };
    assert.deepEqual(launch4.options, { variant: "none" });

    // 5. Explicit defaultEffort="default" keeps project default even when server sets T3_EFFORT=lowest.
    await t3.dispatch("phone", {
      projectId: "p-neon", sessionId: "s1", requestId: "req-5", message: "Projektvorgabe nutzen",
      defaultEffort: "default", threadMode: "side",
    });
    assert.equal(calls.at(-1)!.args.modelSelection, undefined);

    // 6. Older client omitting defaultEffort inherits server T3_EFFORT=lowest.
    await t3.dispatch("phone", {
      projectId: "p-neon", sessionId: "s1", requestId: "req-6", message: "Ältere App",
      threadMode: "side",
    });
    assert.deepEqual((calls.at(-1)!.args.modelSelection as { options: Record<string, unknown> }).options, {
      customFlag: true, thought_level: "low",
    });

    // 7. Project without defaultModelSelection stays untouched without error.
    await t3.dispatch("phone", {
      projectId: "p-none", sessionId: "s1", requestId: "req-7", message: "Ohne Projektmodell",
      defaultEffort: "lowest", threadMode: "side",
    });
    assert.equal(calls.at(-1)!.args.modelSelection, undefined);

    // 8. Explicit model override ignores defaultEffort.
    await t3.dispatch("phone", {
      projectId: "p-neon", sessionId: "s1", requestId: "req-8", message: "Explizites Modell",
      provider: "antigravity", model: "gemini-4-neon", effort: "xhigh", defaultEffort: "lowest", threadMode: "side",
    });
    assert.deepEqual((calls.at(-1)!.args.modelSelection as { options: Record<string, unknown> }).options, {
      thought_level: "xhigh",
    });
  });

  it("applies defaultEffort to server-configured T3_MODEL and T3_PROVIDER", async () => {
    const calls: { name: string; args: Record<string, unknown> }[] = [];
    const transport: T3Transport = {
      async call<T>(name: string, args: Record<string, unknown>) {
        calls.push({ name, args });
        if (name === "t3_project_list") return { projects: [{ id: "p1", title: "Personal Assistant" }], nextCursor: null } as T;
        if (name === "orchestrator_capabilities") {
          return {
            providers: [{
              canRunChildTask: true,
              providerInstanceId: "codex",
              models: [{ id: "gpt-6.3-astra", options: [{ id: "reasoningEffort", values: ["low", "medium", "high"], default: "medium" }] }],
            }],
          } as T;
        }
        if (name === "t3_thread_launch") return { threadId: "t-cfg", runId: "r-cfg" } as T;
        throw Error("Unexpected call: " + name);
      },
    };
    const t3 = new T3(transport, loadConfig({
      T3_PROJECT: "p1", T3_ACCESS: "full-access", T3_PROVIDER: "codex", T3_MODEL: "gpt-6.3-astra",
    }));
    await t3.dispatch("phone", {
      projectId: "p1", sessionId: "s1", requestId: "req-cfg-1", message: "Mit Servermodell",
      defaultEffort: "lowest", threadMode: "side",
    });
    assert.deepEqual(calls.at(-1)!.args.modelSelection, {
      instanceId: "codex", provider: "codex", model: "gpt-6.3-astra", options: { reasoningEffort: "low" },
    });

    await t3.dispatch("phone", {
      projectId: "p1", sessionId: "s1", requestId: "req-cfg-2", message: "Ohne Überschreibung",
      defaultEffort: "default", threadMode: "side",
    });
    assert.deepEqual(calls.at(-1)!.args.modelSelection, {
      instanceId: "codex", provider: "codex", model: "gpt-6.3-astra",
    });
  });
});
