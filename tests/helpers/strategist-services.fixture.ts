import { mock } from "bun:test";
import { strict as assert } from "node:assert";
import { mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { submission } from "./strategy-fixture.ts";

const root = await mkdtemp(join(tmpdir(),"services-"));
const model = { provider:"fixture", modelId:"services" };
const signal = new AbortController().signal;
let now = 100_000;
Date.now = () => now;
let responses: number[] = [];
let requests: string[] = [];
let wiki = false;
let visits: string[] = [];
let article = Promise.withResolvers<Response>();
let prospect = false;
// Each child has its own global fetch. Never open a socket.
globalThis.fetch = (async (url: URL) => {
  visits.push(url.href);
  return article.promise;
}) as unknown as typeof fetch;
mock.module("../../src/auth/manager.ts", () => ({
  AuthManager: { create: async () => ({
    snapshot: () => ({ status:"ready", authenticated:true, provider:model.provider,
      models:[{id:model.modelId,provider:model.provider}] }),
    createInferenceSession: () => ({
      signal, model, accountScope:"active", getApiKey: () => "", sessionId:"test",
      streamFn: (_: unknown, context: {tools:{name:string}[]}) => ({
        async *[Symbol.asyncIterator]() {},
        result: async () => {
          requests.push(JSON.stringify(context));
          const status = responses.shift();
          if (status !== 200) return {stopReason:"error",errorStatus:status,content:[],
            errorMessage:status === 429 ? "usage_limit_reached" : "private transport error"};
          const connect = context.tools[0]?.name === "confirm_connection";
          return {role:"assistant", stopReason:"toolUse", content:[{ type:"toolCall", id:"c-"+requests.length,
            name:connect ? "confirm_connection" : "submit_survival_plan",
            arguments:connect ? {ready:true} : submission({
              ...(wiki ? {reference: prospect ? null : {topic:"blaze",focus:"fighting"}} : {}),
              tasks:prospect ? [{kind:"mine_ore",target:"iron",count:3}] : [{kind:"gather_wood",target:"logs",count:5}],
            })}]};
        },
      }),
    }),
    close:async () => {},
  }) },
}));

const { composeMacroStrategist } = await import("../../src/strategist/strategist.ts");
async function setup(name:string, answers:number[], reconnect?:boolean) {
  const dir = join(root,name);
  const mailbox = join(dir,"strategist");
  await mkdir(mailbox,{recursive:true});
  const state = {v:2, run:name, life:1, visit:1, tick:20, goal:"custom", dimension:"minecraft:overworld",
    health:20, food:20, x:0, y:64, z:0, status:"playing", inventory:{}, activeTask:null, queuedTasks:[], recentReceipts:[]};
  const save = () => writeFile(join(mailbox,"state.json"),JSON.stringify(state));
  const failures:string[] = [];
  requests = [];
  responses = answers;
  let poll = Promise.withResolvers<() => void>();
  const run = composeMacroStrategist({ model,dir,goal:"custom",objective:"private objective",authDirectory:root,
    signal,assertDisplay(){},wiki,reconnect:reconnect !== undefined, reconnectScope:scope=>scope === "active" && !!reconnect,
    onFailure:(_,kind)=>failures.push(kind),
  }, () => new Promise<void>(resume=>poll.resolve(resume)));
  return {run, failures, async start() { await save(); await run.start(); await poll.promise; },
    async advance(ms:number, accepted?: boolean) {
      if (accepted !== undefined) {
        const {planId} = await Bun.file(join(mailbox,"plan.json")).json();
        Object.assign(state,{appliedPlan:{planId,accepted,tick:state.tick}});
      }
      const resume = await poll.promise;
      poll = Promise.withResolvers<() => void>();
      now += ms;
      state.tick += Math.round(ms/50);
      await save();
      resume();
      await poll.promise;
    },
    async finish() {
      const closed = run.stop();
      (await poll.promise)();
      await closed;
      const events = await Bun.file(join(mailbox,"events.jsonl")).text();
      assert(!events.includes("private transport error"));
      return run.outcome();
    },
  };
}

try {
  await mkdir(join(root,"auth"));
  await writeFile(join(root,"auth","gameharness.sqlite"),"");
  for (const [status,reason] of [[400,"provider"],[413,"provider"],[401,"authorization"],[429,"quota"]] as const) {
    const s = await setup(String(status),[status,200]);
    await s.start();
    assert.deepEqual(s.failures,[reason]);
    assert.equal(requests.length,1);
    assert.equal((await s.finish()).plansPublished,0);
  }
  for (const reconnect of [true,undefined]) {
    const s = await setup(reconnect ? "save-rejected" : "launcher-rejected",[200,200],reconnect);
    await s.run.prepare();
    assert.equal(s.run.accountScope(),"active");
    // A changed copy or invalid Launcher profile never reaches activation.
    await s.run.stop();
    assert.equal(requests.length,0);
    assert.deepEqual(s.failures,[]);
  }
  for (const result of [503,200]) {
    const s = await setup("network-"+result,[503,result]);
    await s.start();
    assert.deepEqual(s.failures,[]);
    await s.advance(3_200);
    assert.equal(requests.length,1);
    await s.advance(500);
    assert.equal(requests.length,2);
    assert.deepEqual(s.failures,result===503 ? ["network"] : []);
    const outcome = await s.finish();
    assert.equal(outcome.plansPublished,result===200?1:0);
    assert.equal(outcome.usage.dispatched,2);
  }
  {
    const s = await setup("mismatch",[200],false);
    await assert.rejects(s.run.start(),/Cannot reconnect/);
    await s.run.stop();
    assert.equal(requests.length,0);
  }
  {
    const s = await setup("reconnect",[200,200],true);
    await s.run.prepare();
    assert.equal(requests.length,0);
    await s.start();
    assert.equal(requests.length,2);
    assert(!requests[0]?.includes("private objective"));
    assert(requests[0]?.includes("confirm_connection"));
    assert(requests[1]?.includes("private objective"));
    assert.equal((await s.finish()).plansPublished,1);
  }
  assert.equal(visits.length,0);
  {
    wiki = true;
    const s = await setup("guide",[200,200,200,200]);
    await s.start();
    assert.equal(visits.length,0);
    await s.advance(10000,false);
    assert.equal(requests.length,2);
    assert.equal(visits.length,0,"refused revision leaked a topic");
    await s.advance(10000,true);
    assert.equal(visits.length,1);
    assert.equal(new URL(visits[0]!).searchParams.get("titles"),"Blaze");
    assert(!visits[0]?.includes("private"));
    assert.equal(requests.length,3,"a reference fetch held the foreground lane");
    assert(requests[2]?.includes("pending"));
    article.resolve(Response.json({query:{pages:[{pageid:1,title:"Blaze",ns:0,
      extract:"Blazes can attack players with a series of three fireballs at a time."}]}}));
    for (let i=0;i<50 && !s.run.outcome().wiki?.completed;i++) await Bun.sleep(2);
    assert.equal(s.run.outcome().wiki?.completed,1);
    await s.advance(10000,true);
    assert(requests[3]?.includes("three fireballs"));
    assert.equal(visits.length,1);
    assert.equal((await s.finish()).wiki?.requests,1);
  }
  {
    article = Promise.withResolvers<Response>();
    prospect = true;
    visits.length = 0;
    wiki = false;
    const off = await setup("offline-guide",[200,200]);
    await off.start();
    await off.advance(10000,true);
    assert.equal(visits.length,0);
    await off.finish();

    wiki = true;
    const s = await setup("work-guide",[200,200,200,200]);
    await s.start();
    await s.advance(10000,false);
    assert.equal(visits.length,0);
    await s.advance(10000,true);
    assert.equal(visits.length,1);
    assert.equal(new URL(visits[0]!).searchParams.get("titles"),"Tutorial:Mining");
    article.resolve(Response.json({query:{pages:[{pageid:1,title:"Tutorial:Mining",ns:10010,
      extract:"Exposed ore on a shallow cave wall can be easy to reach."}]}}));
    for (let i=0;i<50 && !s.run.outcome().wiki?.completed;i++) await Bun.sleep(2);
    await s.advance(10000,true);
    assert(requests[3]?.includes("shallow cave wall"));
    assert.equal((await s.finish()).wiki?.requests,1);
  }
  console.log("service admission, reconnect and gated references passed");
} finally {
  await rm(root,{recursive:true,force:true});
}
