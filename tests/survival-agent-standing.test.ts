import { expect, test } from "bun:test";
import { compileIntents, type Standby } from "../src/strategist/standing.ts";
import { parsePlan, type Plan } from "../src/strategist/outcomes.ts";
import { continuityPrompt, PlanningWindow } from "../src/strategist/work-buffer.ts";
import { submission } from "./helpers/strategy-fixture.ts";

const go = { kind:"navigate", target:"landing", count:2, x:9, y:65, z:7 };
const logs = { kind:"gather_wood", target:"logs", count:5 };
const bounds = { radius:8, ticks:640, cuts:0, placements:0 } as const;
const activeTask = { ...go, id:"physical", source:"model", pos:[9,65,7] };

function parse(tasks: object[], standing?: unknown) {
  const input: Record<string, unknown> = submission({tasks,standing});
  if (standing === undefined) delete input.standing;
  const parsed = parsePlan(input,true,false);
  if (typeof parsed === "string") throw new Error(parsed);
  return parsed;
}

test("ordinary work delegates the original ordinal without a new quantity, action or coordinates", () => {
  const plan = parse([go,{kind:"craft",target:"boat",count:1}, logs]);
  const defaults = {radius:16,ticks:900,cuts:0,placements:0} as const;
  expect(compileIntents(plan,"p",[],true)).toEqual({intents:[{job:"p-1", ...defaults},{job:"p-3", ...defaults}]});
  expect(compileIntents(plan,"p",[activeTask],true)).toEqual({intents:[{job:"p-3", ...defaults}]});
  expect(compileIntents(parse([go,logs],bounds),"p",[],true)).toEqual({intents:[{job:"p-1",...bounds},{job:"p-2",...bounds}]});
  expect(compileIntents(parse([go],"off"),"p",[],true)).toEqual({intents:[]});
  expect(compileIntents(parse([],null),"p",[],true)).toEqual({});
  expect(compileIntents(plan,"p",[],false)).toEqual({});
});

test("renaming a waypoint cannot reset limits, while distinct destinations retain independent budgets", () => {
  const other = { ...go, x: 8 };
  const aliases = parse([{ ...go, target:"renamed" },other,other]);
  expect(compileIntents(aliases,"a",[activeTask],true).intents?.map(i=>i.job)).toEqual(["a-2"]);
  const returns = parse([go,other,go]);
  expect(compileIntents(returns,"b",[activeTask],true).intents?.map(i=>i.job)).toEqual(["b-2","b-3"]);
  expect(compileIntents(returns,"b",[],true).intents?.map(i=>i.job)).toEqual(["b-1","b-2","b-3"]);
  const template = parse([go]).tasks[0]!;
  const kinds = ["explore","explore_cave","navigate","gather_wood","mine_stone","mine_ore",
    "gather_flint","search_rooms","hunt_entity","collect_drops"];
  for (const kind of [...kinds,"use_item","trade","camp","cast_portal","place_block","dig_down","craft","engage"]) {
    const plan: Pick<Plan, "tasks"> = { tasks:[{ ...template, kind }] };
    expect(compileIntents(plan,"a",[],true).intents?.length, kind).toBe(Number(kinds.includes(kind)));
  }
});

test("new evidence wakes a recovering goal without counting attempts as coverage or refreshing a keep", () => {
  const window = new PlanningWindow();
  window.recordOrders(12_000);
  const state = { activeTask, queuedTasks:[], inventory:{}, x:0,y:65,z:7 };
  const standby: Standby = { job:activeTask.id, radius:16, ticksLeft:900,
    reason:"obstruction", phase:"evaluating", attempts:0 };
  for (const update of [{}, {attempts:2}, {attempts:3,ticksLeft:295}, {attempts:4,ticksLeft:0}]) {
    const snapshot = { ...state, standby:{ ...standby, ...update } };
    const buffer = window.inspect(snapshot);
    expect(buffer.state).toBe("uncovered");
    expect(buffer.recovery?.job).toBe(activeTask.id);
    expect(continuityPrompt(buffer)).toContain("no successor");
    expect(window.schedule(buffer).replenish).toBeTrue();
    expect(window.canInspect(buffer,snapshot)).toBeFalse();
    window.requested(buffer);
    expect(window.inspect(snapshot).recovery).toBeUndefined();
  }
  window.reset();
  expect(window.inspect({...state,standby:{...standby,job:"expired"}}).recovery).toBeUndefined();
  expect(window.inspect({...state,standby}).recovery?.why).toBe("started");
  expect(window.inspect({...state,standby,queuedTasks:[{ ...logs,id:"next",source:"model" }]}).recovery).toBeUndefined();
});

test("the production planner retains authority across two local refusals and a 45s retry sequence", async () => {
  const script = new URL("./helpers/standing-recovery.fixture.ts", import.meta.url).pathname;
  const child = Bun.spawn([process.execPath, script], { stdout:"pipe", stderr:"pipe", timeout:8000 });
  const [code, stdout, stderr] = await Promise.all([child.exited, new Response(child.stdout).text(),
    new Response(child.stderr).text()]);
  expect({code, stderr}).toEqual({code:0,stderr:""});
  expect(stdout).toContain('"elapsed":45010');
},10_000);

test("exhausted work interrupts an obsolete revision and receives a fresh plan within the simulated budget", async () => {
  const script = new URL("./helpers/standing-recovery.fixture.ts", import.meta.url).pathname;
  const child = Bun.spawn([process.execPath, script, "--exhausted"], { stdout:"pipe", stderr:"pipe", timeout:8000 });
  const [code, stdout, stderr] = await Promise.all([child.exited, new Response(child.stdout).text(),
    new Response(child.stderr).text()]);
  expect({code, stderr}).toEqual({code:0,stderr:""});
  const metrics = JSON.parse(stdout);
  expect(metrics.calls).toBe(3);
  expect(metrics.elapsed - 2000).toBeLessThan(3000);
},10_000);

test("a successor already streaming when a job closes reaches fresh admission checks", async () => {
  const script = new URL("./helpers/standing-recovery.fixture.ts", import.meta.url).pathname;
  const child = Bun.spawn([process.execPath, script, "--streaming"], { stdout:"pipe", stderr:"pipe", timeout:8000 });
  const [code, stdout, stderr] = await Promise.all([child.exited, new Response(child.stdout).text(),
    new Response(child.stderr).text()]);
  expect({code, stderr}).toEqual({code:0,stderr:""});
  expect(stdout).toContain("streamed successor");
},10_000);
