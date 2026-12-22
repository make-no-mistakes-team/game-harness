import { mock } from "bun:test";
import { strict as assert } from "node:assert";
import { mkdtemp, mkdir, writeFile, stat, rm } from "node:fs/promises";
import { join } from "node:path";
import { tmpdir } from "node:os";
import { submission } from "./strategy-fixture.ts";

// The actor has already left the opening. It loses its last task while
// the second macro request is still in flight. One local choice can run.
const custom = process.argv.includes("--custom");
const goal = custom ? "custom" : "nether_portal";
const model = { provider:"fixture",modelId:"handoff" };
const signal = new AbortController().signal;
const root = await mkdtemp(join(tmpdir(),"handoff-"));
await mkdir(join(root,"auth"),{mode:0o700});
await writeFile(join(root,"auth/gameharness.sqlite"),"");
const run = "fresh";
const dir = join(root,run);
const mailbox = join(dir,"strategist");
await mkdir(mailbox,{recursive:true});
const journal = {v:1,run,actor:"survival",life:1,visit:1,dimension:custom ? "minecraft:the_nether" : "minecraft:overworld",x:2,y:65,z:3,tick:1};
const first = JSON.stringify({...journal,seq:1,kind:"visit",source:"client",critical:true,data:{reason:"spawn"}})+"\n";
const put = (file:string, value:string) => writeFile(join(mailbox,file),value,{mode:0o600});
const commit = (closed=false) => put("facts.json",JSON.stringify({
  ...journal,segment:1,bytes:Buffer.byteLength(first),through:1,closed,
}));
await put("facts-1.jsonl",first);
await commit();
const state = {
  ...journal, v:2, tick:305, canStart:false, goal, health:19,food:12,status:"working",
  facts:{v:1,actor:journal.actor,through:1,lost:0,criticalLost:0,failed:false},
  inventory:{stick:2}, activeTask:null,queuedTasks:[],recentReceipts:[],
};
const publish = (next:object) => put("state.json",JSON.stringify({...state,...next}));
const initial = Promise.withResolvers<void>();
const thinking = Promise.withResolvers<void>();
const slow = Promise.withResolvers<void>();
const waiting = Promise.withResolvers<void>();
let macro = 0, calls = 0;
const task = {kind:"gather_wood",target:"logs",count:5};
mock.module("../../src/auth/manager.ts", () => ({
  AuthManager:{create:async()=>({
    snapshot:()=>({status:"ready",authenticated:true,provider:model.provider,models:[{id:model.modelId,provider:model.provider}]}),
    createInferenceSession:()=>({
      signal,model,getApiKey:()=>"",sessionId:"work",
      streamFn:()=>({
        async *[Symbol.asyncIterator]() {},
        result:async()=>{
          if (++macro === 1 && custom) { thinking.resolve(); await initial.promise; }
          if (macro === 2) { waiting.resolve(); await slow.promise; }
          return {role:"assistant",stopReason:"toolUse",content:[{type:"toolCall",id:"call-"+macro,
            name:"submit_survival_plan",arguments:submission({tasks:[macro === 1 ? task : {...task,count:7}]})}]};
        },
      }),
    }),
    close:async()=>{},
  })},
}));
globalThis.fetch = (async (_url:unknown, init:RequestInit) => {
  const request = JSON.parse(String(init.body));
  assert.deepEqual(Object.keys(request.questions),["immediateWork"]);
  if (custom && !calls) {
    assert.equal(request.state.tick,10);
    assert.equal(request.state.dimension,"minecraft:the_nether");
    assert.match(request.questions.immediateWork.criteria.work1,/Stay in place/);
  } else assert.equal(request.state.tick,350);
  assert.equal(request.state.inventory.stick,2);
  assert(!JSON.stringify(request).includes("private-order"));
  calls++;
  return Response.json({answers:{immediateWork:{type:"choice",choice:"work1",confidence:.92}}});
}) as unknown as typeof fetch;
const {composeMacroStrategist} = await import("../../src/strategist/strategist.ts");
let now = 100000;
Date.now = () => now;
let poll = Promise.withResolvers<() => void>();
const strategy = composeMacroStrategist({model,dir,goal,immediateWork:true,objective:custom ? "private-order" : "",signal,authDirectory:root,
  assertDisplay(){}}, () => new Promise<void>(resolve => poll.resolve(resolve)));
try {
  const path = join(mailbox,"fast-work.json");
  await publish(custom ? {tick:2} : {});
  await strategy.start();
  if (custom) {
    await thinking.promise;
    const check = {id:"fast-start",kind:"explore",target:"footing",pos:[2,65,3],count:1,maxTicks:24,
      reason:"Check east below the edge for a landing"};
    await publish({tick:10,fastOptions:[check]});
    for (let i=0;i<80 && !await Bun.file(path).exists();i++) await Bun.sleep(25);
    assert.deepEqual(await Bun.file(path).json(),{v:1,run,life:1,visit:1,dimension:state.dimension,basisTick:10,id:check.id});
    assert.equal(await Bun.file(join(mailbox,"plan.json")).exists(),false);
    await publish({tick:15,fastOptions:[],activeTask:{...check,source:"fast"}});
    await rm(path);
    initial.resolve();
  }
  const next = await poll.promise;
  poll = Promise.withResolvers<() => void>();
  const planPath = join(mailbox,"plan.json");
  const previous = await Bun.file(planPath).json();
  const appliedPlan = {planId:previous.planId,tick:312,accepted:true};
  await publish({tick:320,appliedPlan,activeTask:{...task,id:"private-order",source:"model"}});
  now += 30000;
  next();
  await waiting.promise;
  const item = {id:"fast-1",kind:"gather_wood",target:"logs",pos:[3,65,4],count:1,maxTicks:110,
    reason:"Grounded trunk for a recent shortfall"};
  const ended = {tick:350,appliedPlan,fastOptions:[item],recentReceipts:[
    {...task,id:"private-order",tick:348,outcome:"partial",detail:"no safe trail"},
  ]};
  await publish(ended);
  for (let i=0;i<80 && !await Bun.file(path).exists();i++) await Bun.sleep(25);
  assert.equal(calls,custom ? 2 : 1);
  assert.equal((await stat(path)).mode & 0o777,0o600);
  assert.deepEqual(await Bun.file(path).json(),{v:1,run,life:1,visit:1,dimension:state.dimension,basisTick:350,id:item.id});
  assert.equal((await Bun.file(planPath).json()).planId,previous.planId);
  await publish({...ended,tick:355,fastOptions:[],activeTask:{...task,id:item.id,count:1,source:"fast"}});
  slow.resolve();
  await poll.promise;
  assert.equal(macro,2);
  const second = await Bun.file(planPath).json();
  assert.notEqual(second.planId,previous.planId);
  assert.equal(second.tasks[0].count,7);
  await commit(true);
  const stop = strategy.stop();
  (await poll.promise)();
  await stop;
  assert.equal(strategy.outcome().providerErrors,0);
  assert.equal(strategy.outcome().systemOne.calls,custom ? 2 : 1);
  console.log("handoff delivered");
} finally {
  initial.resolve();
  slow.resolve();
  await rm(root,{recursive:true,force:true});
}
