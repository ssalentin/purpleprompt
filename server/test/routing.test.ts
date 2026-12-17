import assert from "node:assert/strict";
import { describe, it } from "node:test";
import { loadConfig } from "../src/config.js";
import { metadataQuery } from "../src/metadata.js";
import { T3, type T3Transport } from "../src/t3.js";
import { projectFromSpeech, wantsStatus, type Thread } from "../src/routing.js";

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
