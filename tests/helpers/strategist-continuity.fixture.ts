import { submission } from "./strategy-fixture.ts";
import { mock } from "bun:test";
import { strict as assert } from "node:assert";
import { mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";

// Use the production strategy loop, including polling, parsing, stale checks,
// publication and admission. Only the provider and the two clocks are synthetic.
let now = 100_000;
Date.now = () => now;
Object.defineProperty(performance, "now", { value: () => now });
const root = await mkdtemp(join(tmpdir(), "strategist-continuity-"));
const model = { provider: "fixture", modelId: "continuity" };
const signal = new AbortController().signal;
type Data = Record<string, unknown>;
let answer: (signal: AbortSignal) => Promise<Data | null>;
let prompt = "";
mock.module("../../src/auth/manager.ts", () => ({
  AuthManager: { create: async () => ({
    snapshot: () => ({ status: "ready", authenticated: true, provider: model.provider,
      models: [{ id: model.modelId, provider: model.provider }] }),
    createInferenceSession: () => ({
      signal, model, getApiKey: () => "", sessionId: "test",
      streamFn: (_model: unknown, context: { messages: { content: string }[] }, options: {signal: AbortSignal}) => ({
        async *[Symbol.asyncIterator]() {},
        result: async () => {
          prompt = context.messages.at(-1)!.content;
          const args = await answer(options.signal);
          if (!args) return { stopReason: "error", errorStatus: 503, content: [] };
          return { stopReason: "toolUse", content: [{ type: "toolCall", name: "submit_survival_plan", arguments: args.opening ?? submission({
            rationale: "Plan next work", excavationMode: "safe_staircase", replaceQueue: false, tasks: [], ...args,
          }) }] };
        },
      }),
    }),
    close: async () => {},
  }) },
}));

const { composeMacroStrategist } = await import("../../src/strategist/strategist.ts");
const cut = { id: "cut", kind: "gather_block", target: "stone", count: 8, source: "model" };
const route = { ...cut, id: "trip", kind: "explore_cave", target: "iron", count: 16 };
const inspect = { ...route, id: "local-1", source: "local", kind: "explore", target: "inspect" };
const idle = { when: "idle", kind: "gather_wood", target: "logs", count: 5 };
const nearby = { ...idle, id: "reserve-1", when: "nearby" };
const field = { ...nearby, source: "field" };
const append = { tasks: [{ kind: "craft", target: "furnace", count: 1, x: null, y: null, z: null }] };

async function scenario(name: string, initial: Data,
    reply: (save: (patch: Data) => Promise<void>, signal: AbortSignal) => Promise<Data | null>, resume = false,
    ordinary = resume) {
  const dir = join(root, name);
  const mailbox = join(dir, "strategist");
  await mkdir(mailbox, { recursive: true });
  const state = { v: 2, run: name, life: 1, visit: 1, tick: 20, goal: "diamond", dimension: "minecraft:overworld",
    health: 20, food: 20, x: 0, y: 64, z: 0, status: "playing", inventory: {}, activeTask: cut,
    queuedTasks: [], recentReceipts: [], ...initial };
  const save = (patch: Data) => writeFile(join(mailbox, "state.json"), JSON.stringify(Object.assign(state, patch)));
  let poll = Promise.withResolvers<() => void>();
  const waitForPoll = () => new Promise<void>(resume => poll.resolve(resume));
  answer = signal => reply(save, signal);
  await save({});
  const strategist = composeMacroStrategist({ model, dir, goal: resume ? "custom" : "diamond",
    objective: resume ? "Find a fortress" : "", prepareOpening: resume ? "continuation" : false, immediateWork: ordinary,
    authDirectory: root, signal, assertDisplay() {} }, waitForPoll);
  await strategist.start();
  await poll.promise;
  const readPlan = () => Bun.file(join(mailbox, "plan.json")).json();
  return {
    result: strategist.outcome, readPlan,
    async discard() {
      const log = await Bun.file(join(mailbox, "events.jsonl")).text();
      return log.trim().split("\n").map(line => JSON.parse(line)).find(e => e.event === "plan_discarded");
    },
    async advance(ms: number, patch: Data = {}) {
      const resume = await poll.promise;
      poll = Promise.withResolvers<() => void>();
      now += ms;
      await save({ tick: state.tick + Math.round(ms / 50), ...patch });
      resume();
      await poll.promise;
    },
    async ack() {
      const plan = await readPlan();
      await save({ appliedPlan: { planId: plan.planId, tick: state.tick, accepted: true } });
    },
    async stop() {
      const closing = strategist.stop();
      (await poll.promise)();
      await closing;
    },
  };
}

try {
  await mkdir(join(root, "auth"));
  await writeFile(join(root, "auth/gameharness.sqlite"), "");
  for (const transfer of [true, false]) {
    const run = await scenario("transfer-" + transfer, { goal: "custom", dimension: "minecraft:the_nether",
      activeTask: null, canStart: true, combat: { armor: 0, foodCount: 6 }, environment: { portalStep: true } },
      async () => prompt === "Objective: Find a fortress" ? { opening: {
        leaveNether: "if_short", enterPrepared: true, armor: 8, meals: 8, logs: 0,
        sleep: true, surface: 16, underground: 0, onMasonry: "none", nether: 16, netherFooting: 0 } } : append, true);
    const gate = await run.readPlan();
    assert.equal(gate.tasks[0].target, "nether_portal");
    assert.deepEqual(gate.openingStock, { armor: 0, meals: 6 });
    await run.ack();
    const id = gate.planId + "-1";
    await run.advance(500, { activeTask: { ...gate.tasks[0], id, source: "model" },
      openingContact: true, canStart: false });
    assert.equal(run.result().requests, 1, "do not replan from inside the portal");
    await run.advance(4500, { activeTask: null, status: "waiting", visit: 2, dimension: "minecraft:overworld",
      canStart: false, recentReceipts: [{ id, tick: 120, outcome: transfer ? "completed" : "replaced" }] });
    await run.advance(500, { canStart: true, environment: { portableRest: true, canSleepNow: true } });
    if (transfer) {
      const sleep = await run.readPlan();
      assert.equal(sleep.tasks[0].kind, "sleep");
      assert.equal(sleep.basisVisit, 2);
      assert.equal(sleep.basisTick, 130);
      assert.equal(run.result().requests, 1, "reuse only the authorized arrival branch");
      await run.ack();
      await run.advance(500, { activeTask: { ...sleep.tasks[0], id: sleep.planId + "-1", source: "model" } });
      assert.equal(run.result().plansApplied, 2);
    }
    assert.equal(run.result().requests, 2, "resume ordinary live planning from the destination");
    await run.stop();
  }
  const tools = { stable: true, pickaxes: 1, pickUses: 90, woodPlanks: 10 };
  for (const mode of ["diagnostic","revealed","keep","alias","mixed","scoped"]) {
    const activeTask = { ...route, kind:"explore", target:"seek:passage", count:24 };
    const other = { ...activeTask, target:"seek:next" };
    const run = await scenario("standing-" + mode, { activeTask,tools,diagnosticOreReveal:mode==="revealed" },
      async () => ({ tasks:mode==="keep" ? [] : mode==="alias" ? [activeTask] : mode==="mixed" ? [activeTask,other] : [other],
        standing:mode==="scoped" ? {radius:9,ticks:300,cuts:0,placements:0} : null }),false,mode!=="diagnostic");
    const plan = await run.readPlan();
    if (mode==="alias") assert.deepEqual(plan.intents,[]);
    else if (mode==="mixed") assert.deepEqual(plan.intents,[{job:plan.planId+"-2",radius:16,ticks:900,cuts:0,placements:0}]);
    else if (mode==="scoped") assert.deepEqual(plan.intents,[{job:plan.planId+"-1",radius:9,ticks:300,cuts:0,placements:0}]);
    else assert.equal(plan.intents,undefined);
    await run.stop();
  }
  {
    let turns = 0;
    const activeTask = { ...route, id:"recovering" };
    const run = await scenario("recovery-exhausted", { activeTask, tools,
      standby: { job:activeTask.id, radius:12, ticksLeft:8, attempts:2, phase:"observing", reason:"checking approach" },
      effort:{owner:"idle",workTicks:0} }, async () => ++turns === 1 ? {} : append);
    assert(prompt.includes("expire before your reply"));
    await run.ack();
    const ended = { activeTask:null, standby:undefined, recentReceipts:[
      { ...activeTask, outcome:"partial",tick:28,detail:"no safe continuation" }] };
    await run.advance(450,ended);
    assert.equal(turns,2,"a keep must not impose another cooldown on exhausted recovery");
    const plan = await run.readPlan();
    assert.equal(plan.basisTick,29);
    await run.ack();
    await run.advance(200,ended);
    assert.equal(turns,2,"the same receipt cannot renew credit");
    await run.stop();
  }
  {
    let turns = 0;
    const run = await scenario("passage", { goal: "custom", activeTask: null,
      canStart: true, combat: { armor: 8, foodCount: 10 }, environment: { onSurface: false, passageStep: true } },
      async save => {
        if (++turns === 1) return { opening: {
          leaveNether: "never", enterPrepared: false, armor: 0, meals: 0, logs: 0,
          sleep: false, surface: 0, underground: 16, onMasonry: "portal_room", nether: 0, netherFooting: 0 } };
        now += 15_000;
        await save({ tick: 325 });
        return append;
      }, true);
    const start = await run.readPlan();
    assert.equal(start.tasks[0].target, "seek:Nearby exits");
    assert.equal(start.tasks[1].target, "portal_room");
    assert.equal(start.tasks[1].dependsOnPrevious, true);
    assert.deepEqual(start.intents,[1,2].map(n=>({job:start.planId+"-"+n,radius:16,ticks:900,cuts:0,placements:0})));
    await run.ack();
    const jobs = start.tasks.map((t: Data, i: number) => ({...t,id:start.planId + "-" + (i + 1),source:"model"}));
    await run.advance(250, {activeTask:jobs[0],queuedTasks:[{...jobs[1],prerequisite:jobs[0].id}],canStart:false});
    assert.equal(turns, 2);
    assert.deepEqual((await run.readPlan()).basisWorkIds, jobs.map((t: Data) => t.id));
    await run.stop();
  }
  for (const danger of [false, true]) {
    let turns = 0;
    const combat = { armor: 0, foodCount: 5, incomingArrow: false, visibleThreatCount: 2, occludedThreatCount: 0,
      threats: [{ kind:"blaze",dist:53.5,occluded:false,drawing:danger },{ kind:"skeleton",dist:53.6,occluded:false }] };
    const run = await scenario("foothold-" + danger, { goal:"custom",dimension:"minecraft:the_nether",
      tick:1,activeTask:null,combat,tools:{stable:false},canStart:false,environment:{} },async () => {
      if (++turns > 1) return append;
      return { opening:{ leaveNether:"never",enterPrepared:false,armor:8,meals:8,logs:0,
        sleep:false,surface:0,underground:0,onMasonry:"none",nether:0,netherFooting:8 } };
    },true);
    if (danger) assert.equal(turns,2,"a firing threat triggers live planning immediately");
    else {
      assert.equal(turns,1);
      await run.advance(1000,{tick:21,tools,environment:{netherFooting:true}});
      const step=await run.readPlan();
      assert.equal(step.basisTick,21);
      assert.equal(step.tasks[0].target,"seek:Check footing");
      assert.deepEqual(step.openingStock,{armor:0,meals:5});
      assert.equal(turns,1);
    }
    await run.stop();
  }
  {
    let turns = 0;
    const job = { ...cut, id: "hunt", kind: "hunt_entity", target: "blaze" };
    const branch = { job: job.id, when: "stopped", eligible: true, ready: false, reason: "",
      next: { ...cut, id: "west", source: "field", kind: "explore", target: "seek:west", count: 24 } };
    const run = await scenario("lost-exit", { activeTask: job, tools, onEnd: [branch] }, async save => {
      if (++turns === 1) return {};
      assert(prompt.includes("pursuers") && prompt.includes("stopped"));
      // The hunt ends while a replacement for the refused exit is in flight.
      now += 12_500;
      await save({ tick: 350, activeTask: null, onEnd: [], recentReceipts: [
        { ...job, tick: 155, outcome: "partial", detail: "lost sight of target" },
      ], lastBranch: { job: job.id, result: "declined", tick: 156 } });
      return { onEnd: [{ job: job.id, when: "stopped", next: { outcome: "survey", purpose: "east",
        terrain: "here", bearing: { x: 25, y: 60, z: 0 }, blocks: 24 } }] };
    });
    await run.ack();
    await run.advance(3_500, { onEnd: [{ ...branch, eligible: false, reason: "finishing another action" }] });
    assert.equal(turns, 1, "midair alone is not a lost exit");
    await run.advance(500, { onEnd: [{ ...branch, eligible: false, reason: "route leads back toward pursuers" }] });
    assert.equal(turns, 2, "reconsider a lost exit even with the same tail");
    const delivery = await run.readPlan();
    assert.equal(delivery.basisTick, 100);
    assert.deepEqual(delivery.basisWorkIds, ["hunt"]);
    assert.equal(delivery.onEnd[0].next.x, 25);
    await run.stop();
  }
  const work = { owner: "work", workTicks: 70, workStallTicks: 4 };
  const batch = { id: "batch", kind: "smelt", target: "raw_iron", count: 1, source: "field" };
  const craft = { id: "recipe", kind: "craft", target: "bucket", count: 1, source: "field" };
  const grant = { ...craft, when: "idle", eligible: false, ready: false };
  const watches = (subject: string) => ({ read: null, remove: null,
    watches: [{ id: "materials", when: "stock_changed", subject, ticks: 1100, rearm: true }] });
  {
    let turns = 0;
    const ore = { ...cut, kind: "mine_ore", target: "iron", count: 4 };
    const smelt = { ...batch, when: "idle", eligible: true, ready: false };
    const run = await scenario("funded-batch", { activeTask: ore, tools, effort: work }, async save => {
      if (!turns++) return { fieldWork: [smelt], observation: watches("raw_iron") };
      now += 11_000;
      await save({ tick: 630, activeFurnace: { remainingSec: 2 }, tools, inventory: { raw_iron: 3 } });
      return { fieldWork: [{ ...grant, target: "flint_and_steel" }, { ...smelt, count: 3 }] };
    });
    await run.ack();
    await run.advance(10_000, { inventory: { raw_iron: 1 }, fieldWork: [smelt] });
    assert.equal(run.result().requests, 1, "the watched pickup funds the existing furnace permission");
    await run.advance(6000, { inventory: { raw_iron: 3 } });
    await run.advance(3000, { activeTask: null, inventory: { raw_iron: 4 }, fieldWork: [{ ...smelt, ready: true }] });
    assert.equal(run.result().requests, 1, "don't launch a call just before a funded departure");
    await run.advance(500, { activeTask: batch, tools: { ...tools, stable: false }, fieldDepartureTick: 402,
      fieldWork: [], effects: { furnace: { phase: "checking" } } });
    assert.equal(run.result().requests, 2, "plan beyond a short load as soon as the player takes it");
    assert(prompt.includes("raw_iron") && prompt.includes('"when":"stock_changed"'), "the stock watch survives the transfer");
    assert(prompt.includes("short recipe"));
    const plan = await run.readPlan();
    assert.equal(plan.basisTick, 410);
    assert.deepEqual(plan.fieldWork.map((r: Data) => r.target), ["flint_and_steel", "raw_iron"]);
    assert.equal(plan.replaceQueue, false);
    await run.stop();
  }
  for (const add of [true, false]) {
    let turns = 0;
    const extra = { ...idle, kind: "explore", target: "seek:nearby supplies", count: 32 };
    const cooking = { ...batch, count: 3 };
    const run = await scenario("finish-paid-" + add, { activeTask: cooking, tools, fieldWork: [grant],
      activeFurnace: { remainingSec: 29 }, effects: { furnace: { phase: "cooking" } },
    }, async () => {
      if (++turns === 1) return add ? {} : { observation: watches("iron_ingot") };
      if (turns === 2) return add ? { fieldWork: [extra] } : {};
      return append;
    });
    await run.ack();
    await run.advance(12_000, { activeFurnace: { remainingSec: 17 } });
    assert.equal(run.result().requests, 1, "a long funded batch still provides cover");
    await run.advance(1000, { activeFurnace: { remainingSec: 16 } });
    assert.equal(run.result().requests, 2);
    assert(prompt.includes("bucket") && prompt.includes("after the short recipe"));
    const delivery = await run.readPlan();
    if (add) {
      assert.equal(delivery.appendIdle, true, "add after the funding check without deleting the pending craft");
      assert.deepEqual(delivery.fieldWork, [extra]);
      assert.deepEqual(delivery.tasks, []);
      assert.equal(delivery.combatStance, undefined);
    }
    await run.ack();
    const other = add ? [{ ...extra, id: "next", eligible: true, ready: false }] : [];
    await run.advance(15_500, { activeFurnace: undefined, effects: { furnace: { phase: "collecting" } },
      tools: { ...tools, stable: false }, fieldWork: [grant, ...other] });
    await run.advance(900, { activeTask: null, tools, effects: { furnace: { phase: "idle" } },
      recentReceipts: [{ ...cooking, tick: 605, outcome: "completed", detail: "collected 3" }],
      inventory: { iron_ingot: 3 }, fieldWork: [{ ...grant, ready: true, eligible: true }, ...other] });
    assert.equal(run.result().requests, 2, "a ready recipe starts after workstation retrieval");
    await run.advance(2050, { activeTask: craft, tools: { ...tools, stable: false }, fieldWork: other,
      fieldDepartureTick: 645, effort: work });
    assert.equal(run.result().requests, add ? 2 : 3, "only an exposed short craft needs a decision");
    if (!add) {
      assert((await run.readPlan()).basisWorkIds.includes(craft.id));
      assert(prompt.includes("iron_ingot") && prompt.includes('"when":"stock_changed"'));
    }
    await run.stop();
  }
  for (const mode of ["unavailable", "missed", "threat", "other-stock", "failed"]) {
    let turns = 0;
    const run = await scenario("transfer-" + mode, { tools, effort: work }, async () => ++turns === 1
      ? { fieldWork: [grant], observation: watches("diamond") } : append);
    await run.ack();
    const available = { ...grant, ready: true, eligible: mode !== "unavailable" };
    await run.advance(9000, { activeTask: null, fieldWork: [available],
      inventory: mode === "other-stock" ? { diamond: 1 } : {},
      combat: mode === "threat" ? { visibleThreatCount: 1, armed: true } : undefined,
      recentReceipts: mode === "failed" ? [{ ...cut, tick: 185, outcome: "failed", detail: "blocked" }] : [] });
    if (mode === "missed") {
      assert.equal(run.result().requests, 1, "allow the actor to start the brief funded job");
      await run.advance(2500);
    }
    assert.equal(run.result().requests, 2, mode);
    assert.equal((await run.readPlan()).tasks[0].target, "furnace");
    await run.stop();
  }
  {
    const run = await scenario("late-supplement", {
      tools, activeTask: batch, activeFurnace: { remainingSec: 8 }, fieldWork: [grant],
    }, async save => {
      now += 10_000;
      await save({ tick: 220, activeTask: craft, fieldDepartureTick: 215, fieldWork: [] });
      return { fieldWork: [idle] };
    });
    assert.equal(run.result().plansPublished, 0, "an additive option cannot cross an actual field departure");
    assert.equal((await run.discard()).reason, "field_departure");
    await run.stop();
  }
  for (const phase of ["sampling", "publish", "admission"]) {
    const food = { ...idle, id: "food", kind: "gather_food", target: "food", count: 6 };
    const ended = {tick: 25, fieldWork: [], fieldDepartureTick: 24,
      recentReceipts: [{...food, tick: 25, outcome: "partial", detail: "left the search"}]};
    let turns = 0, cancelled = false;
    const run = await scenario("brief-fallback-" + phase, {
      activeTask: null, fieldWork: [food], combat: {shelterWarranted: false, visibleThreatCount: 1},
    }, async (save, request) => {
      if (turns++) return { tasks: [{ kind: "explore", target: "surface", count: 32 }] };
      if (phase !== "admission") await save(ended);
      if (phase === "sampling") {
        await new Promise<void>(resolve => {
          const timeout = setTimeout(resolve, 1200);
          request.addEventListener("abort", () => { clearTimeout(timeout); cancelled = true; resolve(); }, {once: true});
        });
      }
      return append;
    });
    const published = phase === "admission";
    assert(prompt.includes("Emergency shelter is unavailable"), "show why a cover order cannot start");
    assert.equal(run.result().plansPublished, Number(published), phase);
    if (!published) assert.equal((await run.discard()).reason, "field_departure");
    if (phase === "sampling") assert(cancelled, "cancel a provably stale call while it is still running");
    const refused = published ? {appliedPlan: {planId: (await run.readPlan()).planId, tick: 26, accepted: false}} : {};
    await run.advance(300, {...ended, ...refused, tick: 26});
    assert.equal(run.result().requests, 2, "one fresh decision after the branch has ended");
    assert.equal(run.result().providerErrors, 0);
    const fresh = await run.readPlan();
    assert.equal(fresh.basisTick, 26);
    assert.equal(fresh.tasks[0].kind, "explore");
    assert(prompt.includes("left the search"));
    await run.ack();
    await run.advance(250);
    assert.equal(run.result().requests, 2, "the same departure cannot waive a second cooldown");
    await run.stop();
  }
  for (const covered of [false, true]) {
    let turns = 0;
    const first = { ...route, kind: "search_rooms", target: "portal_room" };
    const trip = { ...route, source: "field", kind: "navigate", target: "last landing", id: "flank",
      count: 2, pos: [9, 64, 0] };
    const reserve = covered ? [
      { job: trip.id, when: "stopped", eligible: true }, { job: trip.id, when: "success", eligible: true },
    ] : [];
    const run = await scenario("started-fallback-" + covered, {activeTask: first, tools}, async save => {
      if (++turns > 1) return append;
      now += 550;
      await save({ tick: 31, activeTask: trip, fieldDepartureTick: 30, onEnd: reserve });
      return {};
    });
    assert.equal(run.result().plansPublished, 0);
    await run.advance(200, { tick: 35, effort: { owner: "work", workTicks: 5 } });
    assert.equal(turns, covered ? 1 : 2, "use the trip itself to cover the reply when its exits are exposed");
    if (!covered) {
      assert.equal((await run.readPlan()).basisTick, 35);
      await run.ack();
      await run.advance(200);
      assert.equal(turns, 2, "the same departure cannot waive a second cooldown");
    }
    await run.stop();
  }
  for (const mode of ["collected", "still visible", "uncertain", "unpaid", "other stack", "independent"]) {
    let turns = 0;
    const rod = { x: 8, y: 62, z: 1, item: "blaze_rod", count: 1 };
    const pickup = { ...rod, kind: "collect_drops", target: rod.item, x: mode === "other stack" ? 11 : rod.x };
    const trip = { ...route, kind: "explore", target: "seek:flank", count: 36 };
    const run = await scenario("pickup-" + mode, { activeTask: trip, tools,
      environment: { visibleDrops: 1, nearbyDrops: [rod] } }, async save => {
      if (turns++) return append;
      now += 11_339;
      await save({ tick: 247, inventory: mode === "unpaid" ? {} : { blaze_rod: 1 },
        environment: { visibleDrops: mode === "uncertain" || mode === "still visible" ? 1 : 0,
          nearbyDrops: mode === "still visible" ? [rod] : [] } });
      return { tasks: mode === "independent" ? [pickup, ...append.tasks] : [pickup], replaceQueue: true };
    });
    if (mode === "collected") {
      assert.equal((await run.discard()).reason, "pickup_overtaken");
      assert.equal(run.result().plansPublished, 0, "do not replace the live route to collect the same item");
      await run.advance(200, { tick: 251 });
      assert.equal(turns, 2);
      assert(prompt.includes("Stock rose") && prompt.includes("seek:flank"));
      assert.equal((await run.readPlan()).tasks[0].target, "furnace");
    } else assert.equal((await run.readPlan()).tasks[0].target, "blaze_rod", mode);
    await run.stop();
  }
  // A transiently unreadable mailbox should not waste an entire model turn.
  // Read the replacement and repeat the visit check before any publication.
  for (const changed of [false,true]) {
    const run = await scenario("state-race-" + changed, {}, async save => {
      await save({v:0});
      setTimeout(() => void save({v:2, tick:25, visit:changed ? 2 : 1}), 32);
      return append;
    });
    assert.equal(run.result().requests,1);
    assert.equal(run.result().plansPublished,changed?0:1);
    if (changed) assert.equal((await run.discard()).category,"context_changed");
    else assert.equal((await run.readPlan()).tasks[0].target,"furnace");
    await run.stop();
  }
  const fallback = { when: "if_partial", kind: "explore", target: "seek:underground:another passage", count: 48 };
  {
    const seek = { ...route, kind: "explore", target: "seek:open gallery", count: 24 };
    const backup = { ...fallback, target: "seek:other ledge", count: 32 };
    const trip = (netBlocks: number, targetBlocks: number) => ({
      phase: "searching", terrain: "underground", netBlocks, targetBlocks, cutsWithoutView: 0, biomeChanges: 0,
    });
    let turns = 0;
    const run = await scenario("short-reserve", {
      activeTask: seek, resourceExpedition: trip(3, 24),
    }, async save => {
      if (++turns === 1) {
        now += 6818;
        await save({ tick: 157, activeTask: inspect, recentReceipts: [
          { ...seek, tick: 57, outcome: "partial", detail: "blocked passage" },
        ] });
        return { fieldWork: [backup] };
      }
      if (turns === 2) return {};
      return append;
    });
    const branch = await run.readPlan();
    assert.equal(branch.fieldWork[0].after, seek.id);
    await run.ack();
    const reserve = { ...backup, id: branch.planId + "-field-1", source: "field" };
    await run.advance(1100, { activeTask: reserve, resourceExpedition: trip(4, 32) });
    assert.equal(run.result().requests, 2, "consider the normal arrival while the newly activated route can cover it");
    assert(prompt.includes("normal arrival"), "the first decision must see the short route's handoff");
    await run.ack();
    await run.advance(6750, { resourceExpedition: trip(24, 32) });
    await run.advance(2800, { resourceExpedition: trip(31, 32) });
    assert.equal(run.result().requests, 2, "an intentional wait leaves no reason to repeat the arrival request");
    await run.advance(500, { activeTask: inspect, recentReceipts: [
      { ...reserve, outcome: "completed", tick: 378, detail: "arrived" },
    ] });
    assert.equal(run.result().requests, 3, "the keep did not supply the next order");
    assert((await run.readPlan()).tasks.length > 0);
    await run.stop();
  }
  {
    const target = { kind: "navigate", target: "ledge", count: 3, x: 6, y: 64, z: 0 };
    let opening = true;
    const run = await scenario("near-waypoint", { activeTask: inspect }, async () => {
      if (!opening) return append;
      opening = false;
      now += 10_000;
      return { tasks: [target] };
    });
    assert(prompt.includes("nearby waypoint"));
    await run.ack();
    await run.advance(3500, { activeTask: { ...target, id: "nav", source: "model", pos: [6, 64, 0] } });
    assert.equal(run.result().requests, 1, "wait for the nearby destination instead of a speculative last-stride reply");
    await run.advance(500, { activeTask: inspect, x: 4 });
    assert.equal(run.result().requests, 2, "the arrival can request real orders immediately");
    await run.stop();
  }
  {
    const seek = { ...route, source: "field", kind: "explore", target: "seek:open gallery", count: 128 };
    const trip = (netBlocks: number, bestNetBlocks: number, biomeChanges: number) => ({
      phase: biomeChanges ? "detour" : "searching", terrain: "underground", netBlocks, bestNetBlocks,
      biomeChanges, startBiome: "nether_wastes", targetBlocks: 128, cutsWithoutView: 0,
    });
    const terrain = (biome: string, proximity = "medium") => ({ biome, audioCues: [{ kind: "lava", proximity }] });
    const alternative = { ...idle, kind: "explore", target: "seek:other flank", count: 48 };
    const run = await scenario("turning-back", {
      activeTask: seek, dimension: "minecraft:the_nether", resourceExpedition: trip(1, 1, 0),
      tools: { stable: true, pickaxes: 2, pickUses: 150, woodPlanks: 5 }, nearbyFluids: { stillLavaCount: 6 },
      environment: terrain("nether_wastes"),
    }, async save => {
      if (!prompt.includes("lost ground")) return {};
      now += 8000;
      await save({ tick: 825 });
      return { fieldWork: [alternative] };
    });
    await run.ack();
    await run.advance(8250, { resourceExpedition: trip(24, 24, 1), environment: terrain("crimson_forest") });
    assert.equal(run.result().requests, 2, "a newly reached biome merits review");
    await run.ack();
    await run.advance(8250, { resourceExpedition: trip(29, 29, 1), environment: terrain("crimson_forest", "close") });
    assert.equal(run.result().requests, 2, "hearing the known lava nearby is not a discovery on an unrelated journey");
    await run.advance(7500, { resourceExpedition: trip(33, 33, 1), combat: { visibleThreatCount: 1, armed: true } });
    assert.equal(run.result().requests, 3, "a new threat still matters");
    await run.ack();
    await run.advance(750, { resourceExpedition: trip(32, 33, 2), combat: undefined, environment: terrain("nether_wastes") });
    await run.advance(7250, { resourceExpedition: trip(32, 33, 3), environment: terrain("crimson_forest", "close") });
    assert.equal(run.result().requests, 3, "recrossing the same biome boundary is not a new destination");
    await run.advance(250, { resourceExpedition: trip(26, 33, 4), environment: terrain("nether_wastes") });
    assert.equal(run.result().requests, 4, "a failed approach losing ground can end early");
    const plan = await run.readPlan();
    assert.deepEqual(plan.fieldWork, [alternative]);
    assert.equal(plan.replaceQueue, false);
    await run.ack();
    await run.advance(1000, { fieldWork: [{ ...alternative, id: "spare" }] });
    assert.equal(run.result().requests, 4, "the permission is in place before the field trip ends");
    await run.advance(3300, { activeTask: { ...alternative, source: "field", id: "spare" }, fieldWork: [],
      resourceExpedition: { ...trip(0, 0, 0), targetBlocks: alternative.count },
      recentReceipts: [{ ...seek, tick: 910, outcome: "partial", detail: "no safe passage" }] });
    assert.equal(run.result().requests, 5, "a partial result still merits review while authorized work continues");
    assert((await run.readPlan()).basisWorkIds.includes("spare"));
    await run.stop();
  }
  for (const mode of ["lava", "fire", "cave", "food"]) {
    const activeTask = mode === "cave" ? route : mode === "food" ? { ...cut, kind: "gather_food", target: "food" }
      : { ...route, kind: "explore", target: mode === "lava" ? "seek:lava pools" : "seek:open ground" };
    const run = await scenario("alert-" + mode, {
      activeTask, dimension: "minecraft:the_nether", nearbyFluids: { stillLavaCount: 6 },
      tools: { stable: true, pickaxes: 2, pickUses: 150, woodPlanks: 5 },
    }, async () => ({}));
    await run.ack();
    await run.advance(9000, { environment: { audioCues: [{ kind: "lava", proximity: "close" }] },
      spatial: { onFire: mode === "fire" } });
    assert.equal(run.result().requests, 2, mode);
    await run.stop();
  }
  for (const [target, count, allowed] of [["piglin", 1, true], ["piglin", 64, true],
    ["piglin", 0, false], ["piglin", 65, false], ["piglin_brute", 1, false]] as const) {
    const offer = { kind: "barter", target, count, x: 1, y: 58, z: 3 };
    const run = await scenario("gold-" + target + count, { dimension: "minecraft:the_nether", activeTask: null,
      inventory: { gold_ingot: 4 }, environment: { nearbyPiglins: [{ x: 1, y: 58, z: 3, distance: 4 }] } },
      async () => ({ tasks: [offer] }));
    assert.equal(run.result().plansPublished, Number(allowed));
    if (allowed) {
      const task = (await run.readPlan()).tasks[0];
      assert.equal(task.kind, "barter");
      assert.equal(task.count, count);
    }
    await run.stop();
  }
  for (const stage of ["inflight", "paused", "declined", "complete", "detour", "idle", "idle-inflight", "full"]) {
    const seek = { ...route, kind: "explore", target: "seek:underground:open gallery", count: 256 };
    const backup = { ...fallback, id: "reserve-2", after: seek.id, count: 512 };
    const extra = { ...nearby, id: "reserve-3", kind: "mine_ore", target: "coal", count: 4 };
    const supply = { ...idle, kind: "gather_food", target: "food" };
    const leg = { id: backup.id, kind: backup.kind, target: backup.target, count: backup.count, source: "field" };
    const hunt = { kind: "hunt_entity", target: "enderman", count: 1, x: null, y: null, z: null };
    const changed = {
      tick: 140, fieldWork: [], activeTask: stage === "paused" ? field : leg,
      queuedTasks: stage === "paused" ? [leg] : [],
      recentReceipts: [{ ...seek, tick: 90, outcome: "partial", detail: "route ended" }],
    };
    let turns = 0;
    const run = await scenario("arrival-" + stage, {
      activeTask: seek, fieldWork: stage === "full" ? [nearby, extra, backup] : [nearby, backup],
      resourceExpedition: { phase: "searching", terrain: "underground", netBlocks: 251, targetBlocks: 256 },
    }, async save => {
      if (turns++) {
        assert(prompt.includes(leg.target), "fresh decision sees the active alternative");
        return { replaceQueue: true, tasks: [hunt] };
      }
      assert(prompt.includes("if_partial alternative"));
      if (stage === "full") {
        assert(!prompt.includes("one new idle"), "do not offer an unavailable fourth slot");
        return { fieldWork: null };
      }
      assert(prompt.includes("one new idle"));
      now += 6000;
      if (stage === "complete") await save({ tick: 140, activeTask: inspect, fieldWork: [],
        recentReceipts: [{ ...seek, tick: 90, outcome: "completed", detail: "arrived" }] });
      else if (stage === "detour") await save({ tick: 140, activeTask: field, queuedTasks: [seek], fieldWork: [backup] });
      else if (stage !== "declined" && stage !== "idle") await save(changed);
      if (stage.startsWith("idle")) return { fieldWork: [supply] };
      return { tasks: [hunt] };
    });
    if (stage === "full") {
      const plan = await run.readPlan();
      assert.equal(plan.appendIdle, false);
      assert.equal(plan.fieldWork, null);
    } else if (stage === "idle") {
      const plan = await run.readPlan();
      assert.equal(plan.appendIdle, true, "add after the branch without clearing it or copying nearby permissions");
      assert.deepEqual(plan.fieldWork, [supply]);
      assert.equal(plan.combatStance, undefined);
      assert.equal(plan.replaceQueue, false);
    } else if (stage === "complete" || stage === "detour") {
      assert.equal(run.result().plansPublished, 1, stage);
      assert.equal((await run.readPlan()).replaceQueue, false);
    } else {
      const declined = stage === "declined";
      assert.equal(run.result().plansPublished, declined ? 1 : 0, "avoid appending behind a new 512-block alternative");
      if (!declined) {
        const event = await run.discard();
        assert.equal(event.reason, "unseen_work");
        assert.equal(event.taskCount, stage === "idle-inflight" ? 0 : 1);
        assert.deepEqual(event.fieldModes, stage === "idle-inflight" ? ["idle"] : null);
      }
      const decision = declined ? { appliedPlan: { planId: (await run.readPlan()).planId, tick: 141, accepted: false } } : {};
      await run.advance(350, { ...changed, ...decision, tick: 147 });
      assert.equal(run.result().requests, 2, "reconsider the alternative on the next poll");
      const fresh = await run.readPlan();
      assert.equal(fresh.basisTick, 147);
      assert(fresh.basisWorkIds.includes(leg.id));
      assert.equal(fresh.replaceQueue, true, "only the fresh model decision may redirect");
      await run.ack();
      await run.advance(3500);
      assert.equal(run.result().requests, 2);
    }
    await run.stop();
  }
  {
    const activeTask = { ...route, kind: "explore", target: "seek:underground:passage", count: 256 };
    const trip = (netBlocks: number) => ({ phase: "searching", terrain: "underground", biomeChanges: 0,
      netBlocks, targetBlocks: 256 });
    const tools = { stable: true, pickaxes: 2, pickUses: 145, woodPlanks: 5 };
    const run = await scenario("expedition", {
      activeTask, resourceExpedition: trip(0), tools, environment: { onSurface: false },
    }, async () => ({}));
    await run.ack();
    for (let x = 15; x <= 165; x += 15) await run.advance(20_000, { x, resourceExpedition: trip(x) });
    assert.equal(run.result().requests, 1, "long uncovered travel does not need repeated orders");
    const fortress = (dist: number, x: number) => ({ nearest: [{ kind: "nether_fortress_clue", x, y: 64, z: 0, dist }] });
    await run.advance(1000, { travelLeads: fortress(96, 261) });
    assert.equal(run.result().requests, 1, "a distant remembered landmark is not a new local opportunity");
    await run.advance(1000, { travelLeads: fortress(42, 207) });
    assert.equal(run.result().requests, 2, "reconsider when a local clue appears");
    await run.ack();
    await run.advance(60_000, { travelLeads: fortress(40, 205) });
    assert.equal(run.result().requests, 2, "the next brick is not another fortress");
    const sound = (dir: string) => ({ onSurface: false, audioCues: [{ kind: "blaze", proximity: "medium", dir }] });
    await run.advance(1000, { environment: sound("W") });
    assert.equal(run.result().requests, 3, "new sound from nearby terrain");
    await run.ack();
    await run.advance(5000, { environment: {} });
    await run.advance(5000, { environment: sound("SW") });
    assert.equal(run.result().requests, 3, "a change of bearing after a pause is the same encounter");
    await run.advance(1000, { targets: [{ target: "blaze", distance: 23 }] });
    assert.equal(run.result().requests, 4, "a sighting is stronger evidence than a sound");
    await run.ack();
    await run.advance(6000, { targets: [] });
    await run.advance(6000, { targets: [{ target: "blaze", distance: 18 }] });
    assert.equal(run.result().requests, 4, "briefly losing sight does not justify another plan");
    await run.advance(1000, { targets: [{ target: "enderman", distance: 38 }] });
    assert.equal(run.result().requests, 5);
    await run.ack();
    await run.advance(8000, { targets: [{ target: "enderman", distance: 10 }] });
    assert.equal(run.result().requests, 6, "a target entering pursuit range matters during a long journey");
    await run.ack();
    await run.advance(9000, { tools: { ...tools, pickaxes: 1, pickUses: 25, stable: false } });
    assert.equal(run.result().requests, 6, "a tool on the cursor is not a loss");
    await run.advance(1000, { tools: { ...tools, pickaxes: 1, pickUses: 25 } });
    assert.equal(run.result().requests, 7, "loss of the better pick during travel merits review");
    await run.ack();
    await run.advance(20_000, { resourceExpedition: trip(216) });
    assert.equal(run.result().requests, 7, "forty blocks of tunneling is not a short walk");
    await run.advance(35_000, { resourceExpedition: trip(242) });
    assert.equal(run.result().requests, 8, "seek follow-up work before the final stretch");
    await run.ack();
    await run.advance(60_000, { resourceExpedition: trip(248) });
    assert.equal(run.result().requests, 8);
    await run.stop();
  }
  {
    const dig = { ...cut, kind: "dig_down", target: "staircase", count: 32 };
    const run = await scenario("staircase", {
      activeTask: dig, queuedTasks: [{ ...route, count: dig.count, prerequisite: dig.id }],
    }, async () => ({}));
    await run.ack();
    for (const y of [59, 52, 48, 41, 38]) await run.advance(25_000, { y });
    assert.equal(run.result().requests, 1, "an advancing staircase needs no repeated confirmation");
    await run.advance(10_000, { y: 34 });
    assert.equal(run.result().requests, 2, "the only follow-on is a search that can settle on arrival");
    await run.ack();
    await run.advance(40_000, { y: 33 });
    assert.equal(run.result().requests, 2, "the last steps are one handoff");
    await run.advance(1000, { environment: { oreDeposits: { iron: { sites: [{ access: "here" }] } } } });
    assert.equal(run.result().requests, 3, "new discovery is independent of the arrival review");
    await run.stop();
  }
  {
    const wood = { ...cut, kind: "gather_wood", target: "logs" };
    const stone = { ...cut, id: "pick", kind: "craft", target: "stone_pickaxe", count: 1, prerequisite: wood.id };
    let turns = 0;
    const run = await scenario("partial-risk", { activeTask: wood, queuedTasks: [stone, { ...route, prerequisite: stone.id }],
      environment: { onSurface: false }, y: 46 }, async save => {
      if (++turns === 1) return {};
      if (turns === 2) return null;
      now += 7000;
      await save({ tick: 2000, y: 51 });
      return { tasks: [{ kind: "explore", target: "seek:surface:timber", count: 64, x: null, y: null, z: null }] };
    });
    await run.ack();
    for (let second = 1; second <= 89; second++)
      await run.advance(1000, { y: 46 + Math.floor(second / 21) });
    assert.equal(run.result().requests, 1);
    await run.advance(1000, { activeTask: { ...wood, endingSoon: true } });
    assert.equal(run.result().providerErrors, 1, "a partial result could invalidate the chain despite the climb");
    await run.advance(3500);
    assert.equal(run.result().plansPublished, 2, "a failed response cannot consume the handoff");
    assert(!prompt.includes("endingSoon"), "actor scheduling information is private to the host");
    const plan = await run.readPlan();
    assert.equal(plan.replaceQueue, false);
    assert.equal(plan.tasks[0].target, "seek:surface:timber");
    await run.ack();
    await run.advance(5000);
    assert.equal(run.result().requests, 3, "do not ask twice about the same approaching end");
    await run.stop();
  }
  {
    const mine = { ...route, id: "collect", kind: "mine_ore", count: 3 };
    const tools = { stable: true, pickUses: 42, pickaxes: 1, woodPlanks: 12 };
    let turns = 0;
    const run = await scenario("last-pickups", { activeTask: mine, tools }, async save => {
      if (!turns++) return {};
      now += 7000;
      await save({ tick: 400, inventory: { raw_iron: 5 } });
      return append;
    });
    await run.ack();
    await run.advance(9000, { inventory: { raw_iron: 1 } });
    assert.equal(run.result().requests, 1, "an early pickup alone does not reopen the plan");
    await run.advance(1000, { inventory: { raw_iron: 2 }, tools: { ...tools, stable: false } });
    assert.equal(run.result().requests, 1, "wait for stable inventory");
    await run.advance(1000, { tools });
    assert.equal(run.result().plansPublished, 2, "order replies can overlap collection of the last drops");
    assert.equal((await run.readPlan()).basisTick, 240);
    await run.ack();
    await run.advance(5000, { inventory: { raw_iron: 6 } });
    assert.equal(run.result().requests, 2, "extra pickups do not reopen the same handoff");
    await run.stop();
  }
  {
    const run = await scenario("signals", {
      activeTask: { ...route, kind: "explore", target: "seek:woods", count: 200 },
      tools: { stable: true, pickUses: 42, pickaxes: 1, woodPlanks: 12 },
      environment: { audioCues: [{ kind: "lava", proximity: "close" }] },
      resourceExpedition: { phase: "searching", biomeChanges: 0 },
      portal: { lavaLead: { available: true } },
    }, async () => ({}));
    await run.ack();
    await run.advance(10_000, { environment: {} });
    assert.equal(run.result().requests, 1, "a sound fading does not create a new bank");
    await run.advance(90_000);
    assert.equal(run.result().requests, 1, "unchanged travel alone cannot reopen the queue");
    await run.advance(500, { portal: { casting: { ready: true } } });
    assert.equal(run.result().requests, 2, "a funded site merits a fresh decision");
    await run.ack();
    await run.advance(10_000, { environment: { audioCues: [{ kind: "lava", proximity: "close" }] } });
    assert.equal(run.result().requests, 3, "a new sound after real silence still matters");
    await run.stop();
  }
  for (const reason of ["stall", "portal", "ore", "ended", "reversal", "threat"]) {
    const wood = { ...cut, kind: "gather_wood", target: "logs" };
    const stone = { ...cut, id: "pick", kind: "craft", target: "stone_pickaxe", count: 1, prerequisite: "cut" };
    const environment = { onSurface: false, skyLight: 0 };
    const run = await scenario("ascent-" + reason, {
      activeTask: wood, y: 45, tools: { stable: true, pickUses: 0, pickaxes: 0, woodPlanks: 0 },
      queuedTasks: [stone, { ...route, prerequisite: "pick" }], environment,
    }, async () => ({}));
    await run.ack();
    for (let second = 1; second <= 92; second++)
      await run.advance(1000, { y: 45 + Math.floor(second / 21) });
    assert.equal(run.result().requests, 1, "an unchanged queue is still gaining ground");
    if (reason === "portal") await run.advance(1000, { portal: { casting: { ready: true } } });
    if (reason === "ore") await run.advance(1000, { environment: { ...environment,
      oreDeposits: { iron: { sites: [{ access: "walk" }] } } } });
    if (reason === "ended") await run.advance(1000, { activeTask: inspect, queuedTasks: [] });
    if (reason === "reversal") await run.advance(1000, { y: 46 });
    if (reason === "threat") await run.advance(1000, { combat: { visibleThreatCount: 1, armed: true } });
    if (reason === "stall") {
      for (let i = 0; i < 50 && run.result().requests === 1; i++)
        await run.advance(1000, { y: 49 + i % 2 });
    }
    assert.equal(run.result().requests, 2, reason);
    await run.stop();
  }
  {
    const stone = { ...cut, id: "pick", kind: "craft", target: "stone_pickaxe", count: 1, prerequisite: "cut" };
    const tools = { stable: true, pickUses: 42, pickaxes: 1, woodPlanks: 12 };
    const terrain = { onSurface: false, skyLight: 13 };
    const lead = (access: string) => ({ ...terrain, oreDeposits: { iron: { pickUses: 0, sites: [{ access }] } } });
    const run = await scenario("early-deposit", {
      tools, environment: { onSurface: true, skyLight: 15 },
      queuedTasks: [stone, { ...route, prerequisite: stone.id }],
      fieldWork: [{ id: "food", when: "idle", kind: "gather_food", target: "food", count: 4 }],
    }, async () => ({}));
    await run.ack();
    await run.advance(9_000, { environment: terrain });
    assert.equal(run.result().requests, 1, "daylight under leaves is not a dark mine");
    await run.advance(2_000, { environment: lead("unknown") });
    assert.equal(run.result().requests, 1, "an uncertain route is not an immediate discovery");
    await run.advance(1_000, { environment: lead("walk") });
    assert.equal(run.result().requests, 2, "plan for the deposit while the stone pick is still pending");
    await run.ack();
    await run.advance(10_000, { environment: lead("here") });
    assert.equal(run.result().requests, 2, "changes in the sighted face do not create a second search");
    await run.advance(1_000, { environment: { ...terrain, skyLight: 1 } });
    assert.equal(run.result().requests, 3, "a genuinely unlit passage still merits review");
    await run.stop();
  }
  for (const result of ["live", "partial", "completed", "interrupted", "stale", "other", "life", "visit",
      "replaced", "detour", "superseded"]) {
    const run = await scenario("conditional-" + result, { activeTask: route, fieldWork: [nearby] }, async save => {
      now += 9336;
      await save({ tick: 207, activeTask: result === "live" ? route : result === "detour" ? field : inspect,
        queuedTasks: result === "detour" ? [route] : [],
        appliedPlan: result === "superseded" ? { planId: "clear", tick: 185, accepted: true } : undefined,
        life: result === "life" ? 2 : 1, visit: result === "visit" ? 2 : 1,
        recentReceipts: result === "live" ? [] : [{ id: result === "other" ? "another" : route.id,
          kind: route.kind, target: route.target, tick: result === "stale" ? 10 : 130,
          outcome: result === "detour" ? "interrupted" : ["other", "life", "visit", "stale", "superseded"].includes(result)
            ? "partial" : result, detail: "search update" }] });
      return { tasks: [], fieldWork: [{ ...fallback, after: "invented" }] };
    });
    const accepted = result === "partial" || result === "live" || result === "detour";
    assert.equal(run.result().plansPublished, accepted ? 1 : 0, result);
    if (accepted) {
      const plan = await run.readPlan();
      assert.deepEqual(plan.fieldWork, [{ ...fallback, after: route.id }], "host binds physical id");
      assert.deepEqual(plan.tasks, []);
      assert.equal(plan.combatStance, undefined);
      assert.equal(plan.replaceQueue, false);
      assert.equal(plan.appendIdle, false);
    }
    await run.stop();
  }

  // A pre-discovery keep did not cover the successful deposit. The vein can
  // settle the paused search immediately, before the next periodic review.
  for (const mode of ["success", "failure", "unrelated"]) {
    let turns = 0;
    const deposit = { id: "ore", source: "field", kind: "mine_ore", target: mode === "unrelated" ? "coal" : "iron", count: 8 };
    const run = await scenario("deposit-" + mode, { activeTask: route }, async () => {
      turns++;
      if (turns === 1) return {};
      if (turns === 2 && mode === "failure") return null;
      return append;
    });
    await run.ack();
    await run.advance(15_750, { activeTask: deposit, queuedTasks: [route], inventory: { raw_iron: 1 } });
    if (mode === "unrelated") assert.equal(run.result().requests, 1);
    else {
      assert.equal(run.result().requests, 2);
      if (mode === "failure") {
        assert.equal(run.result().providerErrors, 1);
        assert.equal(run.result().plansPublished, 1);
        await run.advance(1000);
        assert.equal(run.result().requests, 2);
        await run.advance(9000);
        assert.equal(run.result().requests, 3, "provider failure cannot consume the deposit observation");
      }
      assert.equal(run.result().plansPublished, 2);
      const plan = await run.readPlan();
      assert.equal(plan.replaceQueue, false);
      assert.equal(plan.tasks[0].target, "furnace");
      await run.ack();
      await run.advance(10_000, { inventory: { raw_iron: 4 } });
      assert.equal(run.result().plansPublished, 2, "each pickup is not a new discovery");
    }
    await run.stop();
  }
  for (const grant of [true, false]) {
    let opening = true;
    const run = await scenario(grant ? "grant" : "stale-keep", { activeTask: inspect }, async save => {
      if (opening) {
        opening = false;
        return { tasks: [{ kind: cut.kind, target: cut.target, count: cut.count, x: null, y: null, z: null }] };
      }
      now += 9336;
      await save({ tick: 507, activeTask: inspect, modelOrders: [], recentReceipts: [
        { id: cut.id, kind: cut.kind, tick: 450, outcome: "completed", detail: "collected" },
      ] });
      return grant ? { fieldWork: [idle] } : {};
    });
    await run.ack();
    await run.advance(15_000, { activeTask: cut, modelOrders: [{ id: cut.id, workId: cut.id }] });
    assert.equal(run.result().requests, 2);
    assert.equal(run.result().plansPublished, grant ? 2 : 1);
    if (grant) {
      const plan = await run.readPlan();
      assert.equal(plan.basisTick, 320);
      assert.deepEqual(plan.fieldWork, [idle]);
      assert.deepEqual(plan.tasks, []);
      await run.advance(30_000);
      assert.equal(run.result().requests, 2, "pending admission still owns the mailbox");
    } else {
      const event = await run.discard();
      assert.equal(event.reason, "retained_work_ended");
      assert.equal(event.taskCount, 0);
      assert.equal(event.currentTick, 507);
      assert.equal(event.latencyMs, 9336);
      assert.equal(event.rationale, undefined);
    }
    await run.stop();
  }

  for (const mode of ["append", "replace", "rewrite", "unknown", "changedVisit", "changedDecision"]) {
    const run = await scenario(mode, { activeTask: route, fieldWork: [nearby] }, async save => {
      await save({ tick: 30, visit: mode === "changedVisit" ? 3 : 1,
        appliedPlan: mode === "changedDecision" ? { planId: "other", tick: 24 } : undefined,
        activeTask: mode === "unknown" ? { ...field, id: "other" } : field, queuedTasks: [route], fieldWork: [] });
      return { ...append, replaceQueue: mode === "replace", fieldWork: mode === "rewrite" ? [] : null };
    });
    assert.equal(run.result().plansPublished, mode === "append" ? 1 : 0, mode);
    if (mode === "append") assert.deepEqual((await run.readPlan()).basisWorkIds, [route.id]);
    await run.stop();
  }

  for (const mode of ["authorized", "unknown", "life", "visit", "rewrite", "ordinary"]) {
    const descent = { activePhase: "stair_carve" };
    const landing = { when: "idle", kind: "gather_food", target: "food", count: 5 };
    const remaining = { ...nearby, id: "reserve-2", kind: "mine_ore", target: "iron" };
    const run = await scenario("reserve-" + mode, { activeTask: route, fieldWork: [nearby, remaining],
      descent: mode === "ordinary" ? undefined : descent }, async save => {
      now += 9336;
      await save({ tick: 207, visit: mode === "visit" ? 3 : 1, life: mode === "life" ? 2 : 1,
        activeTask: mode === "unknown" ? { ...field, id: "other" } : field,
        queuedTasks: [route], fieldWork: [remaining], descent: { activePhase: "idle" } });
      return { tasks: [], fieldWork: mode === "rewrite" ? [nearby] : [landing] };
    });
    assert.equal(run.result().plansPublished, mode === "authorized" ? 1 : 0, mode);
    if (mode === "authorized") {
      const plan = await run.readPlan();
      assert.equal(plan.appendIdle, true);
      assert.deepEqual(plan.fieldWork, [landing], "send only new permissions, never a copy of the old list");
      assert.deepEqual(plan.tasks, []);
      assert.equal(plan.combatStance, undefined);
      assert.equal(plan.descentMethod, undefined);
      assert.equal(plan.excavationMode, undefined);
    }
    await run.stop();
  }

  for (const gate of ["ack", "cooldown"]) for (const sustained of [false, true]) {
    // A buffered non-travel order has no independent reason to call again.
    const combat = { visibleThreatCount: 1, armed: true, shelterSealed: false, threats: [] };
    const run = await scenario("onset-" + gate + "-" + sustained,
      { queuedTasks: [{ ...route, kind: "craft", target: "stick" }] }, async () => ({}));
    if (gate === "cooldown") await run.ack();
    await run.advance(gate === "ack" ? 5000 : 1000, { combat });
    assert.equal(run.result().requests, 1, "the current gate still applies");
    if (gate === "ack") await run.ack();
    await run.advance(gate === "ack" ? 350 : 2500, { combat: sustained ? combat : undefined });
    assert.equal(run.result().requests, sustained ? 2 : 1, "only a still-visible encounter needs review");
    if (sustained) {
      await run.ack();
      await run.advance(20_000);
      assert.equal(run.result().requests, 2, "one sighting must not poll repeatedly");
      await run.advance(500, { combat: undefined });
      await run.advance(500, { combat });
      assert.equal(run.result().requests, 2, "a second encounter must respect the hostile cooldown");
      await run.advance(4000);
      assert.equal(run.result().requests, 3, "a new encounter can have the same trigger key");
    }
    await run.stop();
  }

  for (const [mode, patch] of Object.entries({
    guard: { safetyProgress: { reconsider:true, stalledTicks:40 } },
    contact: { motionProgress: { status:"PINNED", reflex:false } },
    loop: { motionProgress: { status:"CIRCLING", reflex:false } },
  })) {
    const run = await scenario("blocked-" + mode, { queuedTasks:[{ ...route,kind:"craft",target:"stick" }] }, async () => ({}));
    await run.ack();
    await run.advance(4000, patch);
    assert.equal(run.result().requests,2,mode);
    assert(prompt.includes("reconsidering a stalled method"));
    await run.ack();
    await run.advance(4000, patch);
    assert.equal(run.result().requests,2,"a sustained obstruction only wakes the planner once");
    await run.stop();
  }

  let first = true;
  const stalled = await scenario("stalled", { queuedTasks: [{ ...route, kind: "craft", target: "stick" }],
    stallAlert: { active: true, seq: 1, diagnosis: "no progress" } }, async () => {
    if (first) { first = false; return null; }
    return {};
  });
  assert.equal(stalled.result().providerErrors, 1);
  await stalled.advance(3499);
  assert.equal(stalled.result().requests, 1);
  await stalled.advance(1);
  assert.equal(stalled.result().requests, 2, "a failed response cannot consume the stall");
  await stalled.ack();
  await stalled.advance(31_999);
  assert.equal(stalled.result().requests, 2);
  await stalled.advance(1);
  assert.equal(stalled.result().requests, 3, "an unchanged buffered stall still gets reviewed");
  for (const kind of ["gather_wood", "gather_food", "explore_cave"]) {
    await stalled.ack();
    const before = stalled.result().requests;
    await stalled.advance(8000, { stallAlert: undefined, recentReceipts: [
      { id: kind, kind, tick: 700, outcome: "partial", detail: "short" },
      { id: "later", kind: "craft", tick: 701, outcome: "completed", detail: "done" },
    ] });
    assert.equal(stalled.result().requests, before + 1, kind);
  }
  await stalled.stop();

  for (const mode of ["landing", "append", "lateVisit", "steal", "retry"]) {
    let turns = 0;
    const descent = { activePhase: "stair_carve" };
    const run = await scenario("descent-" + mode, { activeTask: route, descent }, async save => {
      if (mode === "retry" && !turns++) return null;
      now += 20_000;
      await save({ tick: 460, visit: mode === "lateVisit" ? 2 : 1,
        activeTask: mode === "landing" ? null : route,
        descent: mode === "landing" ? { activePhase: "idle" } : descent });
      if (mode === "steal") return { ...append, replaceQueue: true };
      return mode === "append" ? append : { fieldWork: [idle] };
    });
    if (mode === "retry") {
      assert.equal(run.result().providerErrors, 1);
      await run.advance(16_000);
      assert.equal(run.result().requests, 2);
    }
    if (mode === "lateVisit" || mode === "steal") {
      assert.equal(run.result().plansPublished, 0);
    } else {
      assert.equal(run.result().plansPublished, 1);
      const pending = await run.readPlan();
      assert.equal(pending.replaceQueue, false);
      assert.equal(pending.appendIdle, mode !== "append");
      assert.equal(pending.combatStance, undefined);
      assert.equal(pending.descentMethod, undefined);
      if (mode === "append") assert.equal(pending.tasks.length, 1);
      else assert.deepEqual(pending.fieldWork, [idle]);
    }
    await run.stop();
  }

  const cooking = await scenario("cooking", {}, async () => append);
  await cooking.ack();
  await cooking.advance(25_000, { activeTask: { ...cut, kind: "smelt", source: "local", id: "local-1" },
    activeFurnace: { remainingSec: 60 } });
  assert.equal(cooking.result().requests, 1, "paid local cooking is not empty");
  await cooking.advance(56_000, { activeFurnace: { remainingSec: 4 } });
  assert.equal(cooking.result().requests, 2, "seek next work before the batch ends");
  await cooking.stop();
  console.log("continuity loop checked");
} finally {
  await rm(root, { recursive: true, force: true });
}
