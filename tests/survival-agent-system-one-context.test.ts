import { expect, test } from "bun:test";
import {
  buildSystemOneQuestions, createSystemOneAdvisor, createSystemOneDecider,
  type SystemOneInputState,
} from "../src/strategist/system-one.ts";

function state(): SystemOneInputState {
  return {
    tick: 700, life: 3, goal: "nether_portal", dimension: "minecraft:overworld",
    health: 9, food: 16, x: 8, y: 55, z: 15, status: "exploring", inventory: { water_bucket: 1 },
    activeTask: { id: "t1", kind: "explore", target: "surface", count: 20, source: "model" },
    queuedTasks: [], recentReceipts: [],
    combat: {
      stance: "auto", action: "retreat", armed: true, hasShield: true, hasFood: false,
      trapped: false, inShelter: false, shelterSealed: false, incomingArrow: false,
      visibleThreatCount: 1, occludedThreatCount: 0,
      threats: [{ kind: "skeleton", dist: 9, occluded: false }],
    },
    descent: {
      nearbyDrop: true, dropDepth: 8, floorObserved: true, landingSurface: "stone",
      landingLava: false, landingHazard: false, landingHostiles: 0, hasCliffWall: true,
      hasSteppedShelf: false, recommendedMethod: "cliff_stair", activePhase: "idle",
    },
  };
}

const answer = () => Response.json({ answers: {
  combatStance: { choice: "flee", confidence: 0.81 },
  descentChoice: { choice: "cliff_stair", probabilities: { cliff_stair: 0.73 } },
  shouldInterrupt: { noul: 0.99 },
} });

function setup(response: () => Promise<Response> = async () => answer()) {
  const abort = new AbortController();
  const events: Record<string, unknown>[] = [];
  const decider = createSystemOneDecider({
    model: "fixture", apiKey: "fixture", apiUrl: "http://localhost/",
    fetchFn: response as unknown as typeof fetch,
  });
  const advisor = createSystemOneAdvisor(decider, abort.signal, async (event, fields) => {
    events.push({ event, ...fields });
  });
  return { abort, events, advisor, decider };
}

test("only a fresh assessment is attributed, once, to a matching request", async () => {
  const { advisor, events } = setup();
  advisor.observe(state(), true, 0);
  await advisor.drain();
  const next = { ...state(), tick: 720 };
  const hint = advisor.take(next, 1000);
  expect(hint?.decision?.combatStance?.choice).toBe("flee");
  expect(hint?.evidence).toMatchObject({ status: "included", ageTicks: 20, ageMs: 1000 });
  expect(events[0]).toMatchObject({ event: "system1_decision", decisionId: hint?.evidence.decisionId,
    tick: 700, life: 3, descentChoice: "cliff_stair", descentConf: 0.73 });
  expect(advisor.take(next, 1001)).toBeUndefined();
});

test("a respawn, changed threat, new task, or newly exposed hazard invalidates even a high interrupt score", async () => {
  for (const change of [
    { life: 4 }, { dimension: "minecraft:the_nether" }, { activeTask: null }, { health: 20 },
    { combat: { ...state().combat!, visibleThreatCount: 0, threats: [] } },
    { descent: { ...state().descent!, landingLava: true } },
    { inventory: {} }, { status: "surfacing for air" },
  ]) {
    const { advisor } = setup();
    advisor.observe(state(), true, 0);
    advisor.observe({ ...state(), ...change, tick: 710 }, false, 500);
    await advisor.drain();
    // Even returning to the same apparent context cannot revive the old advice.
    const hint = advisor.take({ ...state(), tick: 720 }, 1000);
    expect(hint?.evidence.status).toBe("context_changed");
    expect(hint?.decision).toBeUndefined();
  }
});

test("time in flight counts toward expiry, including a stalled or rewound game clock", async () => {
  for (const [tick, elapsed] of [[801, 1500], [699, 100], [700, 5001]] as const) {
    const { advisor } = setup();
    advisor.observe(state(), true, 0);
    await advisor.drain();
    const hint = advisor.take({ ...state(), tick }, elapsed);
    expect(hint?.evidence.status).toBe("expired");
    expect(hint?.decision).toBeUndefined();
  }
});

test("a slow tactical call never holds the planner, queues a second call or leaks into a later request", async () => {
  const slow = Promise.withResolvers<Response>();
  const { advisor, decider } = setup(() => slow.promise);
  advisor.observe(state(), true, 0);
  advisor.observe({ ...state(), health: 7 }, true, 3500);
  expect(decider.stats().calls).toBe(1);
  expect(advisor.take({ ...state(), health: 7 }, 3510)?.decision).toBeUndefined();
  slow.resolve(answer());
  await advisor.drain();
  expect(advisor.take(state(), 3520)).toBeUndefined();
});

test("cancelled tactical transport is joined without a spurious provider error or a late hint", async () => {
  const slow = Promise.withResolvers<Response>();
  const { advisor, decider, abort, events } = setup(() => slow.promise);
  advisor.observe(state(), true, 0);
  abort.abort();
  slow.resolve(answer());
  await advisor.drain();
  expect(decider.stats()).toMatchObject({ calls: 1, errors: 0 });
  expect(events.map(e => e.event)).toEqual(["system1_cancelled"]);
  expect(advisor.take(state(), 50)).toBeUndefined();
});

test("resolved failures and expired drops cannot elicit new pivot or recovery advice", async () => {
  const st = state();
  st.lastDeath = { life: 2, dist: 8, despawnRemainingSec: 0, cause: "mob", itemsBurnedLikely: false,
    worthScore: 90, surfaceAccessible: true, recovered: false, needsPickaxeForUnderground: false, notableItems: [] };
  st.recentReceipts = [
    { id: "old", kind: "craft", target: "stick", outcome: "failed", tick: 600, detail: "missing materials" },
    { id: "new", kind: "craft", target: "stick", outcome: "completed", tick: 650, detail: "crafted" },
  ];
  expect(buildSystemOneQuestions(st).progressVerdict).toBeUndefined();
  expect(buildSystemOneQuestions(st).corpseRun).toBeUndefined();
  const { decider, abort } = setup(async () => Response.json({ answers: {
    progressVerdict: { choice: "stuck_pivot_now", confidence: 1 },
    corpseRun: { choice: "recover_now", confidence: 1 },
    combatStance: { choice: "not_a_stance", confidence: 1 },
    descentChoice: { choice: "water_clutch", confidence: 1.5 },
    shouldInterrupt: { noul: -1 },
  } }));
  expect(await decider.decide(st, abort.signal)).toBeNull();
  expect(decider.stats()).toMatchObject({ calls: 1, errors: 1 });
});

test("strategist links actual prompt exposure, separates provider failures from corrections and drops pre-respawn plans", async () => {
  const child = Bun.spawn([process.execPath, new URL("./helpers/strategist-tactical.fixture.ts", import.meta.url).pathname], {
    env: { ...process.env, GAMEHARNESS_GUI_TELEMETRY: "", TYPESAFE_API_KEY: "fixture", TYPESAFE_API_URL: "http://localhost/" },
    stdout: "pipe", stderr: "pipe", timeout: 4000,
  });
  const [code, stdout, stderr] = await Promise.all([
    child.exited, new Response(child.stdout).text(), new Response(child.stderr).text(),
  ]);
  expect({ code, stderr }).toEqual({ code: 0, stderr: "" });
  expect(stdout).toContain("macro receipts reconciled");
});

test("an immediate choice preempts speculative advice and drops its late hint", async () => {
  const slow = Promise.withResolvers<Response>();
  const { advisor, decider, events } = setup(() => slow.promise);
  advisor.observe(state(), true, 0);
  const old = advisor.yieldToWork();
  expect(advisor.busy()).toBeTrue();
  expect(advisor.take(state(), 500)).toBeUndefined();
  slow.resolve(answer());
  await old;
  expect(advisor.busy()).toBeFalse();
  expect(advisor.take(state(), 550)).toBeUndefined();
  expect(decider.stats()).toMatchObject({ calls:1, errors:0 });
  expect(events.map(e => e.event)).toEqual(["system1_cancelled"]);
});
