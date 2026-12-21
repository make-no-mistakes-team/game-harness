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
let answer: () => Promise<Data | null>;
mock.module("../../src/auth/manager.ts", () => ({
  AuthManager: { create: async () => ({
    snapshot: () => ({ status: "ready", authenticated: true, provider: model.provider,
      models: [{ id: model.modelId, provider: model.provider }] }),
    createInferenceSession: () => ({
      signal, model, getApiKey: () => "", sessionId: "test",
      streamFn: () => ({
        async *[Symbol.asyncIterator]() {},
        result: async () => {
          const args = await answer();
          if (!args) return { stopReason: "error", errorStatus: 429, content: [] };
          return { stopReason: "toolUse", content: [{ type: "toolCall", name: "submit_survival_plan", arguments: {
            rationale: "Plan next work", excavationMode: "safe_staircase", replaceQueue: false, tasks: [], ...args,
          } }] };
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

async function scenario(name: string, initial: Data, reply: (save: (patch: Data) => Promise<void>) => Promise<Data | null>) {
  const dir = join(root, name);
  const mailbox = join(dir, "strategist");
  await mkdir(mailbox, { recursive: true });
  const state = { v: 2, run: name, life: 1, visit: 1, tick: 20, goal: "diamond", dimension: "minecraft:overworld",
    health: 20, food: 20, x: 0, y: 64, z: 0, status: "playing", inventory: {}, activeTask: cut,
    queuedTasks: [], recentReceipts: [], ...initial };
  const save = (patch: Data) => writeFile(join(mailbox, "state.json"), JSON.stringify(Object.assign(state, patch)));
  let poll = Promise.withResolvers<() => void>();
  const waitForPoll = () => new Promise<void>(resume => poll.resolve(resume));
  answer = () => reply(save);
  await save({});
  const strategist = composeMacroStrategist({ model, dir, goal: "diamond", objective: "",
    authDirectory: root, signal, assertDisplay() {} }, waitForPoll);
  await strategist.start();
  await poll.promise;
  const readPlan = () => Bun.file(join(mailbox, "plan.json")).json();
  return {
    result: strategist.outcome, readPlan,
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
  const fallback = { when: "if_partial", kind: "explore", target: "seek:underground:another passage", count: 48 };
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
