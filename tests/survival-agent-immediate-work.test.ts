import { expect, test } from "bun:test";
import { mkdtemp, rm } from "node:fs/promises";
import { join } from "node:path";
import { tmpdir } from "node:os";
import { ImmediateWork } from "../src/strategist/immediate-work.ts";
import type { SystemOneDecider } from "../src/strategist/system-one.ts";

for (const mode of ["--ordinary", "--custom"]) test(`the live sampler publishes work during inference and admits the main plan (${mode})`, async () => {
  const script = new URL("./helpers/immediate-work.fixture.ts", import.meta.url).pathname;
  const child = Bun.spawn([process.execPath, script, mode], {
    env:{ ...process.env, TYPESAFE_API_URL:"http://localhost:1", TYPESAFE_API_KEY:"fixture" },
    stdout:"pipe", stderr:"pipe", timeout:8000,
  });
  const [code, stdout, stderr] = await Promise.all([
    child.exited, new Response(child.stdout).text(), new Response(child.stderr).text(),
  ]);
  expect({code,stderr}).toEqual({code:0,stderr:""});
  expect(stdout).toContain("handoff delivered");
}, 10000);

const rock = {id:"fast-1",kind:"mine_stone",target:"stone",count:1,pos:[-2,64,3],maxTicks:95,
  reason:"Exposed stone for a recent shortfall"};
const idle = {run:"game",tick:1392,life:1,visit:1,dimension:"minecraft:overworld",health:20,food:20,
  x:0,y:64,z:2,inventory:{},status:"awaiting route",activeTask:null,queuedTasks:[],recentReceipts:[],
  goal:"nether_portal",fastOptions:[rock]};
function system(chooseWork: NonNullable<SystemOneDecider["chooseWork"]>): SystemOneDecider {
  return {enabled:true,model:"fixture",chooseWork,async decide(){return null;},
    stats:()=>({enabled:true,model:"fixture",calls:0,errors:0})};
}

test("a fast answer cannot cross a handoff, visit, expired tick, replaced option or unsafe boundary", async () => {
  const dir = await mkdtemp(join(tmpdir(),"late-choice-"));
  try {
    for (const patch of [{life:2},{visit:2},{dimension:"minecraft:the_nether"},{run:"stale"},{tick:1428},
      {fastOptions:[]},{fastOptions:[{...rock,pos:[-1,64,3]}]},{queuedTasks:[{...rock,source:"model"}]},
      {activeTask:{...rock,source:"fast"}}, null]) {
      const chosen = Promise.withResolvers<string>();
      const work = new ImmediateWork(system(async()=>({id:await chosen.promise,confidence:1,latencyMs:400})),
        dir, new AbortController().signal, async()=>{});
      work.observe(idle,true);
      expect(work.busy()).toBeTrue();
      work.observe({...idle,...patch},patch!==null);
      chosen.resolve(rock.id);
      for (let i=0;i<50 && work.busy();i++) await Bun.sleep(5);
      await work.drain();
      expect(await Bun.file(join(dir,"fast-work.json")).exists()).toBeFalse();
    }
  } finally { await rm(dir,{recursive:true,force:true}); }
});

test("explicit wait is respected and no repeated choice spends the same opportunity", async () => {
  const dir = await mkdtemp(join(tmpdir(),"wait-choice-"));
  const events:string[] = [];
  const work = new ImmediateWork(system(async()=>({id:"wait",confidence:.91,latencyMs:270})),dir,
    new AbortController().signal,async(_,event)=>{events.push(String(event.status));});
  try {
    for (const s of [{...idle,goal:"custom"},{...idle,fastOptions:[rock,rock]},
      {...idle,fastOptions:[{...rock,reason:"https://invalid"}]},idle,{...idle,tick:1410}]) {
      work.observe(s,true,s.goal === "custom");
      while (work.busy()) await Bun.sleep(1);
    }
    expect(events).toEqual(["wait"]);
    expect(await Bun.file(join(dir,"fast-work.json")).exists()).toBeFalse();
  } finally {
    await work.drain();
    await rm(dir,{recursive:true,force:true});
  }
});

test("use a funded resource opportunity before offering another general look", async () => {
  const dir = await mkdtemp(join(tmpdir(),"resource-choice-"));
  const sent:string[][] = [];
  const work = new ImmediateWork(system(async(_st,choices)=>{
    sent.push(choices.map(o=>o.id));
    return {id:"wait",latencyMs:200,confidence:.6};
  }),dir,new AbortController().signal,async()=>{});
  try {
    const view = {...rock,id:"fast-2",kind:"explore",target:"viewpoint"};
    const berry = {...rock,id:"fast-3",kind:"gather_food",target:"sweet_berries"};
    work.observe({...idle,fastOptions:[view,rock,berry]},true);
    while (work.busy()) await Bun.sleep(1);
    expect(sent).toEqual([[rock.id,berry.id]]);
    work.observe({...idle,tick:1410,fastOptions:[view]},true);
    while (work.busy()) await Bun.sleep(1);
    expect(sent[1]).toEqual([view.id]);
  } finally { await work.drain(); await rm(dir,{recursive:true,force:true}); }
});

test("a slow choice that misses actor consumption can be retried after tick 35", async () => {
  const dir = await mkdtemp(join(tmpdir(),"missed-choice-"));
  const events:string[] = [];
  const work = new ImmediateWork(system(async()=>({id:rock.id,confidence:.92,latencyMs:880})),dir,
    new AbortController().signal,async(_,event)=>{events.push(String(event.status));});
  try {
    for (const delta of [0,15,30,35,36,37]) {
      work.observe({...idle,tick:idle.tick+delta},true);
      while (work.busy()) await Bun.sleep(1);
      expect(events.length).toBe(delta<=35?1:2);
    }
    expect(events).toEqual(["offered","offered"]);
    expect((await Bun.file(join(dir,"fast-work.json")).json()).basisTick).toBe(idle.tick+36);
    work.observe({...idle,tick:idle.tick+72,fastOptions:[]},true);
    expect(work.busy()).toBeFalse();
  } finally { await work.drain(); await rm(dir,{recursive:true,force:true}); }
});

test("a failed approach can offer a dry bypass, but a visible Eye comes first", async () => {
  const dir = await mkdtemp(join(tmpdir(),"route-choice-"));
  const sent:string[][] = [];
  const work = new ImmediateWork(system(async(_st,choices)=>{
    sent.push(choices.map(o=>o.description));
    return {id:choices[0]!.id,latencyMs:120,confidence:.9};
  }),dir,new AbortController().signal,async()=>{});
  try {
    const bypass = {...rock,kind:"explore",target:"dry_flank",maxTicks:60,
      reason:"Use a witnessed dry detour around the blocked approach"};
    const eye = {...rock,id:"fast-2",kind:"collect_drops",target:"ender_eye",maxTicks:60,
      reason:"Recover a visible supply from dry ground"};
    const state = {...idle,goal:"custom",fastOptions:[bypass,eye]};
    work.observe(state,true,true);
    expect(work.busy()).toBeFalse();
    work.observe(state,true);
    while (work.busy()) await Bun.sleep(1);
    expect(sent[0]).toHaveLength(1);
    expect(sent[0]?.[0]).toContain("visible ender eye");
    work.observe({...state,tick:state.tick+15,fastOptions:[bypass]},true);
    while (work.busy()) await Bun.sleep(1);
    expect(sent[1]?.[0]).toContain("dry bypass");
    expect((await Bun.file(join(dir,"fast-work.json")).json()).id).toBe(bypass.id);
  } finally { await work.drain(); await rm(dir,{recursive:true,force:true}); }
});
