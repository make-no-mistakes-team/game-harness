import { expect, test } from "bun:test";
import { z } from "zod";
import { bindAlternatives, parsePlan, planTool, type Plan } from "../src/strategist/outcomes.ts";
import { bindOpening, parseOpening } from "../src/strategist/opening.ts";
import { submission } from "./helpers/strategy-fixture.ts";

const at = { x: 4, y: -3, z: 2 };
const reach = { outcome: "reach", landmark: "ledge", at, radius: 3 };
const search = { outcome: "survey", purpose: "high shelf", bearing: at, terrain: "underground", blocks: 40 };
const order = (result: object) => ({ label: "Own supplies", path:["Expedition"], result, dependsOnPrevious:false });
const observations = { life:1, visit:1, tick:20, dimension:"minecraft:overworld", canStart:true,
  inventory:{}, queuedTasks:[], environment:{onSurface:true, logInReach:true} };
function parse(data: Record<string, unknown>, hasWork = false) {
  return parsePlan({ ...submission({}), ...data }, hasWork, false);
}
function ok(p: Plan | string) {
  if (typeof p === "string") throw new Error(p);
  return p;
}

test("rejected plans describe the failing leaf without copying arguments or unknown keys", () => {
  const canary = "SECRET-PLAN-TEST";
  const hunt = { outcome: "engage", hunt: "blaze", gain: 2, at: null };
  for (const [result, field, reason] of [
    [{ ...search, purpose: canary.repeat(5) }, "purpose", "maximum 68 characters"],
    [{ ...reach, landmark: canary.repeat(6) }, "landmark", "maximum 85 characters"],
    [{ ...hunt, gain: 0 }, "gain", "minimum 1"],
    [{ ...hunt, gain: canary }, "gain", "integer"],
    [{ ...hunt, hunt: canary }, "hunt", "lowercase"],
    [{ ...hunt, at: { ...at, x: canary } }, "at.x", "integer"],
    [{ ...hunt, at: { ...at, y: 30_000_001 } }, "at.y", "maximum 30000000"],
  ] as const) {
    const correction = parse({ rationale: canary, tasks: [order(reach), order(result)] });
    expect(typeof correction).toBe("string");
    expect(correction).toContain("Invalid tasks.1.result." + field);
    expect(correction).toContain(reason);
    expect(correction).not.toContain(canary);
  }
  for (const bad of [{ ...hunt, [canary]: true }, { outcome: canary }, { ...hunt, at: { [canary]: canary } }]) {
    const correction = parse({ tasks: [order(bad)] });
    expect(typeof correction).toBe("string");
    expect(correction).not.toContain(canary);
  }
  const watch = { id: "health", when: "health_below", subject: null, threshold: 21, ticks: 200, rearm: true };
  expect(parse({ tasks: [order(hunt)], observation: { watches: [watch] } }))
    .toBe("Invalid observation.watches.0.threshold (expected an integer from 1 to 20).");
  expect(parse({ tasks: [order(hunt)], encounter: { job: "$1", target: "enderman", radius: 5, arrows: 1,
    keepArrows: 0, ticks: 100 } })).toBe("Invalid encounter.arrows (expected 0).");
});

test("all six outcome families retain all original physical skills and distinguish counts, posture and effects", () => {
  const validators = z.fromJSONSchema(JSON.parse(JSON.stringify(planTool.parameters)));
  const cases: [string,number,object][] = [
    ["navigate",3,reach],
    ["dig_down",-54,{outcome:"reach",descent:"stairs",floorY:-54}],
    ["descend_drop",0,{outcome:"reach",descent:"cliff_stair",floorY:0}],
    ["explore",40,search],
    ["explore_cave",72,{outcome:"survey",cave:"iron",nearY:72}],
    ["explore_cave",0,{outcome:"survey",branch:"iron",nearY:0}],
    ["mine_ore",7,{outcome:"supply",by:"gather",item:"iron",stock:7,at}],
    ["mine_stone",4,{outcome:"supply",by:"gather",item:"stone",stock:4,at:null}],
    ["gather_wood",8,{outcome:"supply",by:"gather",item:"logs",stock:8,at:null}],
    ["gather_food",4,{outcome:"supply",by:"gather",item:"food",stock:4,at:null}],
    ["fill_water",1,{outcome:"supply",by:"gather",item:"water",stock:1,at}],
    ["gather_flint",1,{outcome:"supply",by:"gather",item:"flint",stock:1,at:null}],
    ["gather_block",8,{outcome:"supply",by:"gather",item:"obsidian",stock:8,at}],
    ["craft",3,{outcome:"supply",by:"craft",item:"ender_eye",stock:3,at:null}],
    ["smelt",5,{outcome:"supply",by:"smelt",item:"raw_iron",stock:5,at:null}],
    ["clear_inventory",3,{outcome:"supply",freeSlots:3}],
    ["recover_items",1,{outcome:"supply",recover:"last_death",at:null}],
    ["collect_drops",2,{outcome:"supply",pickup:"blaze_rod",gain:2,at}],
    ["hunt_entity",1,{outcome:"engage",hunt:"enderman",gain:1,at}],
    ["engage",1,{outcome:"engage",attack:"skeleton",at}],
    ["build_shelter",10,{outcome:"shape",shelterSeconds:10}],
    ["cast_portal",1,{outcome:"shape",portal:"frame"}],
    ["clear_block",1,{outcome:"shape",clear:"gravel",at}],
    ["place_block",1,{outcome:"shape",place:"cobblestone",at}],
    ["interact_block",1,{outcome:"use",block:"nether_portal",at}],
    ["use_item",1,{outcome:"use",item:"ender_pearl",at}],
    ["eye",1,{outcome:"use",eye:"insert",at}],
    ["sleep",1,{outcome:"use",sleep:"portable"}],
    ["camp",2,{outcome:"use",camp:"smelt",batch:2}],
    ["barter",7,{outcome:"use",barter:"piglin",maxIngots:7,at}],
    ["trade",48,{outcome:"supply",buy:"arrow",stock:48,maxEmeralds:3,maxSticks:96,at}],
  ];
  expect(new Set(cases.map(([kind])=>kind)).size).toBe(30);
  for (const [kind,count,result] of cases) {
    const sample = {...submission({}), tasks:[order(result)]};
    expect(validators.safeParse(sample).success).toBe(true);
    expect(ok(parse(sample)).tasks[0]).toMatchObject({kind,count});
  }
});

test("one Fletcher order preserves both limits and never becomes a standing purchase", () => {
  const result = {outcome:"supply",buy:"arrow",stock:32,maxEmeralds:2,maxSticks:0,at};
  const task = (patch:object) => parse({tasks:[order({...result,...patch})]});
  expect(ok(task({})).tasks[0]).toMatchObject({kind:"trade",target:"arrow:2:0",count:32,...at});
  expect(ok(task({maxSticks:64,at:null})).tasks[0]).toMatchObject({target:"arrow:2:64",x:null,y:null,z:null});
  for (const patch of [{buy:"bow"},{stock:0},{stock:129},{maxSticks:undefined},{maxSticks:-1},{maxSticks:257},
      {maxEmeralds:undefined},{maxEmeralds:0},{maxEmeralds:9},{maxEmeralds:1.5}]) {
    expect(typeof task(patch)).toBe("string");
  }
  expect(typeof parse({tasks:[],fieldWork:[{when:"nearby",result:{...result,at:null}}]},true)).toBe("string");
});

test("Eye search budgets are explicit and cannot become standing field work or change a single throw", () => {
  const validators = z.fromJSONSchema(JSON.parse(JSON.stringify(planTool.parameters)));
  const result = {outcome:"use",eye:"search",keepEyes:12,maxThrows:5};
  const sample = {...submission({}),tasks:[order(result)]};
  expect(validators.safeParse(sample).success).toBeTrue();
  expect(ok(parse(sample)).tasks[0]).toMatchObject({kind:"eye",target:"search:12",count:5,x:null,y:null,z:null});
  expect(ok(parse({tasks:[order({outcome:"use",eye:"locate",at:null})]})).tasks[0])
    .toMatchObject({kind:"eye",target:"locate",count:1});
  for (const patch of [{maxThrows:0},{maxThrows:9},{keepEyes:-1},{keepEyes:65},{keepEyes:undefined},{at},{eye:"locate"}]) {
    expect(typeof parse({tasks:[order({...result,...patch})]})).toBe("string");
  }
  expect(typeof parse({tasks:[],fieldWork:[{when:"idle",result}]},true)).toBe("string");
});

test("activation authorizes one witnessed ring separately from use of a single Eye", () => {
  const validators = z.fromJSONSchema(JSON.parse(JSON.stringify(planTool.parameters)));
  const result = {outcome:"use", eye:"activate", at, maxEyes:12};
  for (const maxEyes of [1,9,12]) {
    const sample = {...submission({}), tasks:[order({...result,maxEyes})]};
    expect(validators.safeParse(sample).success).toBeTrue();
    expect(ok(parse(sample)).tasks[0]).toMatchObject({kind:"eye",target:"activate",count:maxEyes,...at});
  }
  for (const extras of [{at:null},{at:undefined},{maxEyes:undefined},{maxEyes:0},{maxEyes:13},{maxEyes:1.5},
      {eye:"insert"},{keepEyes:0},{enter:true}])
    expect(typeof parse({tasks:[order({...result,...extras})]})).toBe("string");
  expect(typeof parse({tasks:[],fieldWork:[{when:"idle",result}]},true)).toBe("string");
  for (const extra of [result,{outcome:"use",eye:"insert",at}])
    expect(typeof parse({tasks:[order(result),order(extra)]})).toBe("string");
});

test("only direct stronghold descents carry the chosen search floor", () => {
  const validators = z.fromJSONSchema(JSON.parse(JSON.stringify(planTool.parameters)));
  const result = {outcome:"reach",descent:"stronghold",floorY:0};
  const rooms = {...order({outcome:"survey",stronghold:"portal_room",clearEntrance:true}),dependsOnPrevious:true};
  for (const floorY of [-64,-28,0,45]) {
    const sample = {...submission({}),tasks:[order({...result,floorY}),rooms]};
    expect(validators.safeParse(sample).success).toBeTrue();
    expect(ok(parse(sample)).tasks).toMatchObject([
      {kind:"dig_down",target:"stronghold",count:floorY,x:null,y:null,z:null},
      {kind:"search_rooms",target:"portal_room:entrance",dependsOnPrevious:true},
    ]);
  }
  expect(ok(parse({tasks:[order({...result,descent:"stairs"})]})).tasks[0]).toMatchObject({kind:"dig_down",target:"staircase"});
  for (const patch of [{at},{floorY:-65},{floorY:undefined},{floorY:1.5}])
    expect(typeof parse({tasks:[order({...result,...patch})]})).toBe("string");
  expect(typeof parse({tasks:[],fieldWork:[{when:"idle",result}]},true)).toBe("string");
});

test("a room survey needs a direct order and a specific entrance choice", () => {
  const validators = z.fromJSONSchema(JSON.parse(JSON.stringify(planTool.parameters)));
  const result = {outcome:"survey", stronghold:"portal_room"};
  for (const clearEntrance of [false, true, "roof", "probe"]) {
    const sample = {...submission({}), tasks:[order({...result,clearEntrance})]};
    expect(validators.safeParse(sample).success).toBeTrue();
    expect(ok(parse(sample)).tasks[0]).toMatchObject({kind:"search_rooms", count:1, x:null,y:null,z:null,
      target:typeof clearEntrance === "string" ? "portal_room:" + clearEntrance : clearEntrance ? "portal_room:entrance" : "portal_room"});
  }
  for (const extras of [{},{clearEntrance:1},{clearEntrance:true,at},{clearEntrance:false,keepEyes:0}])
    expect(typeof parse({tasks:[order({...result,...extras})]})).toBe("string");
  expect(typeof parse({tasks:[],fieldWork:[{when:"idle",result:{...result,clearEntrance:true}}]},true)).toBe("string");
});

test("an alternative references a real physical job or this revision's exact ordinal", () => {
  const plan = ok(parse({ tasks:[order(search)], onEnd:[{job:"$1",when:"blind",next:reach}],
    encounter:{job:"$1",target:"blaze",radius:10,ticks:200,arrows:2,keepArrows:3} }));
  expect(bindAlternatives(plan,"new",[])).toMatchObject({
    onEnd:[{job:"new-1",when:"blind",next:{kind:"navigate",x:4,y:-3,z:2,id:"new-end-1",dependsOnPrevious:false}}],
    encounter:{job:"new-1",arrows:2,keepArrows:3},
  });
  const forField = ok(parse({ onEnd:[{job:"detour",when:"partial",next:search}] },true));
  expect(typeof bindAlternatives(forField,"new",["other"])).toBe("string");
  expect(bindAlternatives(forField,"new",["detour"])).toMatchObject({onEnd:[{job:"detour"}]});
});

test("a second departure binds only to an earlier first-level option in this decision", () => {
  const first = {job:"$1",when:"stopped",next:reach};
  const second = {job:"$end1",when:"success",next:search};
  const grant = (onEnd: object[]) => bindAlternatives(ok(parse({ tasks:[order(search)], onEnd })), "new", []);
  expect(grant([first,second])).toMatchObject({ onEnd:[
    {job:"new-1",next:{id:"new-end-1"}},{job:"new-end-1",next:{id:"new-end-2"}},
  ] });
  for (const invalid of [[second], [second,first], [first,{...second,job:"$end2"}],
    [first,second,{...first,job:"$end2"}], [first,{...second,job:"old-end-1"}]])
    expect(typeof grant(invalid)).toBe("string");
  const physical = { id:"camp", kind:"navigate", target:"camp" };
  const bind = (job: string) => bindAlternatives(ok(parse({ onEnd:[
    {...first, job:"camp", when:"blind"}, {...first, job:"camp", when:"partial"}, {...second,job},
  ] },true)),"rev",["camp"],[physical]);
  expect(bind("$end2")).toMatchObject({ onEnd:[
    {job:"camp",next:{id:"rev-end-1"}},{job:"rev-end-1",next:{id:"rev-end-2"}},
  ] });
  expect(typeof bind("$end1")).toBe("string");
});

test("reject implicit spend, nested branches, wrong units, stale legacy commands and speculative post-transfer steps", () => {
  for (const arg of [
    {tasks:[order({...reach,radius:0})]},
    {tasks:[order({...reach,at:null})]},
    {tasks:[order({...search,purpose:"surface:alias"})]},
    {tasks:[order({outcome:"supply",by:"gather",item:"water",stock:2,at})]},
    {tasks:[order({outcome:"supply",pickup:"coal",stock:2,at})]},
    {tasks:[order({outcome:"shape",portal:"frame"}),order(reach)]},
    {tasks:[order({kind:"navigate",target:"ledge",count:2,...at})]},
    {onEnd:[{job:"a",when:"success",next:{outcome:"shape",portal:"shore"}}]},
    {onEnd:[{job:"a",when:"blind",next:{...search,blocks:0}}]},
    {onEnd:[{job:"a",when:"blind",next:{...search,onEnd:[]}}]},
    {encounter:{job:"a",target:"enderman",radius:8,ticks:300,arrows:1,keepArrows:0}},
    {fieldWork:[{when:"nearby",result:{outcome:"engage",hunt:"enderman",gain:1,at:null}}]},
  ]) expect(typeof parse(arg,true)).toBe("string");
});

test("only direct orders can request a test tunnel, including at zero", () => {
  const ordinary = {outcome:"survey",cave:"iron",nearY:0};
  const dig = {outcome:"survey",branch:"iron",nearY:0};
  expect(ok(parse({tasks:[order(ordinary)]})).tasks[0]).toMatchObject({kind:"explore_cave",target:"iron",count:0});
  expect(ok(parse({tasks:[order(dig)]})).tasks[0]).toMatchObject({kind:"explore_cave",target:"branch:iron",count:0});
  for (const when of ["nearby","idle","if_partial"]) {
    expect(typeof parse({tasks:[],fieldWork:[{when,result:dig}]},true)).toBe("string");
  }
  expect(typeof parse({tasks:[order({...dig,cave:"iron"})]})).toBe("string");
});

test("opening conditions have no authority over a later, unsafe or incompatible spawn", () => {
  const offer = parseOpening({logs:5,scoutBlocks:0})!;
  expect(bindOpening(offer,observations)?.tasks[0]).toMatchObject({kind:"gather_wood",count:5});
  const plain = {...observations,environment:{onSurface:true}};
  expect(bindOpening(offer,plain)?.tasks).toMatchObject([{kind:"gather_wood",target:"logs",count:5}]);
  expect(bindOpening({...offer,logs:0,scoutBlocks:12},plain)?.tasks).toMatchObject([{kind:"explore",count:12}]);
  expect(bindOpening({...offer,logs:0},plain)).toBeUndefined();
  expect(bindOpening(offer,{...plain,inventory:{oak_log:1}})).toBeUndefined();
  for (const patch of [{canStart:false},{tick:121},{visit:2},{life:2},{dimension:"minecraft:the_nether"},
    {activeTask:{source:"field"}},{queuedTasks:[{}]},{inventory:{oak_log:1}},{environment:{}}])
    expect(bindOpening(offer,{...observations,...patch})).toBeUndefined();
  expect(parseOpening({...offer,settle:true})).toBeUndefined();
});

test("a food order can ask for more observations than fit on one page", () => {
  const request = {...submission({tasks:[{kind:"gather_food",target:"food",count:5}]}),
    observation: {read:["places","passages","encounters"].map(view=>({
      view,subject:null,near:null,radius:null,since:null,until:null,dimension:null,
      outcome:null,sort:null,limit:16,cursor:null,
    })),watches:null,remove:null},
  };
  expect(z.fromJSONSchema(JSON.parse(JSON.stringify(planTool.parameters))).safeParse(request).success).toBeTrue();
  const plan = ok(parse(request));
  expect(plan.tasks[0]).toMatchObject({kind:"gather_food",count:5});
  expect(plan.observation?.read?.[2]?.limit).toBe(16);
  expect(typeof parse({...request,tasks:[order({...reach,radius:2048})]})).toBe("string");
});

test("a funded single recipe can wait for the last ingredient without interrupting collection", () => {
  const grant = {when:"idle", result:{outcome:"supply",by:"craft",item:"flint_and_steel",stock:1,at:null}};
  const tasks = [order({...grant.result,by:"gather",item:"flint"})];
  expect(ok(parse({tasks,fieldWork:[grant]})).fieldWork)
    .toEqual([{when:"idle",kind:"craft",target:"flint_and_steel",count:1}]);
  for (const other of [{...grant,when:"nearby"}, {...grant,result:{...grant.result,stock:2}},
    {...grant,result:{...grant.result,item:"tnt"}}, {...grant,result:{...grant.result,at}}])
    expect(typeof parse({tasks,fieldWork:[other]})).toBe("string");
});

test("a redundant blind condition cannot erase a genuine late partial cave option", () => {
  const parent = {id:"c",kind:"explore_cave",target:"iron"};
  const partial = {job:"c",when:"partial",next:search};
  const blind = {...partial,when:"blind"};
  const rules = (p:typeof parent, entries: object[]) => bindAlternatives(ok(parse({onEnd: entries},true)),"rev",["c"],[p]);
  expect(rules(parent,[partial,blind])).toMatchObject({onEnd:[{job:"c",when:"partial",next:{id:"rev-end-1"}}]});
  expect(rules({...parent,kind:"explore",target:"seek:ridge"},[partial,blind]))
    .toMatchObject({onEnd:[{when:"partial"},{when:"blind"}]});
  expect(rules(parent,[blind])).toMatchObject({onEnd:[{when:"blind"}]});
  expect(rules(parent,[partial,{...blind,next:reach}])).toMatchObject({onEnd:[{when:"partial"},{when:"blind"}]});
});
