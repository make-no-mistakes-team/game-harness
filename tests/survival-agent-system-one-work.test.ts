import { expect, test } from "bun:test";
import { createSystemOneDecider, type SystemOneInputState } from "../src/strategist/system-one.ts";

const signal = new AbortController().signal;
const st: SystemOneInputState = {
  tick: 840, life: 3, goal: "beat_game", x: 16.4, y: 62.7, z: -13.1,
  dimension: "minecraft:the_nether", health: 16, food: 12, status: "PRIVATE_STATUS",
  inventory: { iron_pickaxe: 1, bread: 2, wheat_seeds: 3 },
  activeTask: { id: "PRIVATE_ID", kind: "explore", target: "seek:PRIVATE_TEXT", count: 48, source: "model" },
  queuedTasks: [], recentReceipts: [{ id: "PRIVATE_ID", kind: "navigate", target: "PRIVATE_LABEL",
    detail: "PRIVATE_DETAIL", outcome: "partial", tick: 788 }],
};
const choices = [
  { id: "local-job-A", description: "Collect the sighted gold at 17, 63, -13." },
  { id: "local-job-B", description: "Return to the observed bank." },
];
const config = { apiKey: "test-bearer", model: "fixture", apiUrl: "https://example.invalid/jev", proxy: "http://localhost:9000" };
const choice = (value: string, confidence = 0.8) => Response.json({
  answers: { immediateWork: { type: "choice", choice: value, confidence } },
});

test("immediate work sends bounded game observations and aliases with the existing connection", async () => {
  let url = "", request: RequestInit & { proxy?: unknown } = {};
  const fetchFn = (async (input, init) => {
    url = String(input);
    request = init!;
    return Response.json({ answers: { immediateWork: { choice: "work2", probabilities: { work2: 0.92 } } } });
  }) as typeof fetch;
  const decider = createSystemOneDecider({ ...config, fetchFn });
  const here = { x: 17, y: 63, z: -13 };
  const state = {
    ...st, run: "PRIVATE_RUN", visit: 2, goal: "PRIVATE_CUSTOM_GOAL", objective: "PRIVATE_OBJECTIVE",
    user: "PRIVATE_USER", seed: 777777, prompt: "PRIVATE_PROMPT", facts: { actor: "PRIVATE_ACTOR" },
    queuedTasks: [{ id: "PRIVATE_ORDER", kind: "craft", target: "furnace", count: 1, source: "model" }],
    modelOrders: [{ id: "PRIVATE_SLOT", workId: "PRIVATE_ORDER", status: "waiting" }],
    onEnd: [{ job: "PRIVATE_JOB", when: "success", eligible: true, next: { ...st.activeTask, pos: [17, 63, -13] } }],
    fieldWork: [{ id: "PRIVATE_GRANT", when: "idle", kind: "mine_ore", target: "gold", count: 3 }],
    effects: { furnace: { phase: "cooking", item: "raw_iron", site: [17, 63, -13] }, meal: { needsProcurement: true } },
    tools: { stable: true, pickUses: 22 }, inventorySpace: { freeSlots: 6 },
    armor: { worn: { chest: "iron_chestplate", hidden: "PRIVATE" } },
    environment: { biome: "crimson_forest", seed: "PRIVATE_SEED", logLead: { ...here, account: "PRIVATE_ACCOUNT" },
      oreDeposits: { iron: { pickUses: 22, sites: [{ pos: [17, 63, -13], access: "walk", hidden: "PRIVATE_ORE" }] } },
      nearbyDrops: [{ item: "gold_ingot", count: 2, distance: 1, ...here }],
      audioCues: [{ kind: "blaze", dir: "W", proximity: "medium" }] },
    spatial: { inWater: false, directions: { N: "wall", S: "open", private: "PRIVATE" }, visibleEntities: ["blaze@12m"] },
    caves: { nearestEntrance: here }, nearbyFluids: { nearestStillLava: here },
    portal: { frame: { ready: false, needObsidian: 4, anchor: here, reason: "PRIVATE" } },
    travelLeads: { nearest: [{ ...here, kind: "spawner" }], masonry: { lastBlaze: here } },
    targets: [{ target: "blaze", distance: 12, entity: "PRIVATE_ENTITY" }],
    eyes: { bearings: [{ bearingDegrees: 90, direction: "S" }] },
    resourceExpedition: { netBlocks: 40, terrain: "underground", need: "PRIVATE_PURPOSE" },
    camp: { bed: [17, 63, -13], lastSeenSupplies: { bread: 3 } },
    earlierUnresolvedDeaths: [{ life: 2, missingItems: { iron_pickaxe: 1 } }],
  };
  const result = await decider.chooseWork!(state, choices, signal);
  expect(result).toMatchObject({ id: "local-job-B", confidence: 0.92 });
  expect(result!.latencyMs).toBeGreaterThanOrEqual(0);
  expect(url).toBe(config.apiUrl);
  expect(request.proxy).toBe(config.proxy);
  expect(request.redirect).toBe("error");
  expect(request.headers).toMatchObject({ Authorization: "Bearer " + config.apiKey });
  const body = String(request.body);
  expect(body).not.toMatch(/PRIVATE|777777|local-job-|test-bearer/);
  const payload = JSON.parse(body);
  expect(payload.model).toBe(config.model);
  expect(Object.keys(payload.questions)).toEqual(["immediateWork"]);
  expect(payload.questions.immediateWork).toMatchObject({ type: "choice", criteria: {
    work1: choices[0]!.description, work2: choices[1]!.description,
  } });
  expect(payload.questions.immediateWork.criteria).not.toHaveProperty("wait");
  expect(payload.state).toMatchObject({
    visit: 2, goal: "custom", pos: [16, 63, -13], dimension: st.dimension,
    inventory: st.inventory, tools: state.tools, inventorySpace: state.inventorySpace,
    activeTask: { kind: "explore" }, queuedTasks: [{ target: "furnace" }], recentReceipts: [{ outcome: "partial" }],
    fieldWork: [{ kind: "mine_ore" }], onEnd: [{ next: { pos: [17, 63, -13] } }], effects: state.effects,
    environment: { biome: "crimson_forest", logLead: here, nearbyDrops: state.environment.nearbyDrops,
      oreDeposits: { iron: { sites: [{ access: "walk" }] } }, audioCues: state.environment.audioCues },
    nearbyFluids: state.nearbyFluids, caves: state.caves, targets: [{ target: "blaze", distance: 12 }],
    spatial: { directions: { N: "wall" }, visibleEntities: ["blaze@12m"] },
    travelLeads: state.travelLeads, eyes: state.eyes, portal: { frame: { anchor: here, needObsidian: 4 } },
    resourceExpedition: { terrain: "underground", netBlocks: 40 }, camp: state.camp,
    earlierUnresolvedDeaths: state.earlierUnresolvedDeaths,
  });
  expect(decider.stats()).toMatchObject({ calls: 1, errors: 0 });
});

test("disabled, cancelled, diagnostic and invalid offers do not start a request", async () => {
  expect(await createSystemOneDecider(null).chooseWork!(st, choices, signal)).toBeNull();
  const decider = createSystemOneDecider({ ...config, fetchFn: (async () => choice("work1")) as unknown as typeof fetch });
  const offered = (description: string) => [{ id: "action", description }];
  for (const bad of [[], [...choices, ...choices], [{ id: "wait", description: "Move" }],
    Array.from({ length: 9 }, (_, i) => ({ id: String(i), description: "Move" })),
    offered(""), offered("x".repeat(241)), offered("go\noutside"), offered("Bearer sensitive"),
    offered("read /home/account/file"), offered("inspect https://example.invalid"), offered(config.apiKey)]) {
    expect(await decider.chooseWork!(st, bad, signal)).toBeNull();
  }
  const diagnostic = { ...st, diagnosticOreReveal: true };
  expect(await decider.chooseWork!(diagnostic, choices, signal)).toBeNull();
  expect(await decider.chooseWork!(st, choices, AbortSignal.abort())).toBeNull();
  expect(decider.stats()).toMatchObject({ calls: 0, errors: 0 });
});

test("the work projection caps repeated details and retains only recent coded results", async () => {
  let body = "";
  const fetchFn = (async (_input, init) => {
    body = String(init!.body);
    return choice("work1");
  }) as typeof fetch;
  const decider = createSystemOneDecider({ ...config, fetchFn });
  const crowded = {
    ...st,
    inventory: Object.fromEntries(Array.from({ length: 3000 }, (_, i) => ["item_" + i, 1])),
    environment: { nearbyDrops: Array(500).fill({ item: "stick", count: 2, arbitrary: "SECRET" }) },
    recentReceipts: Array.from({ length: 100 }, (_, tick) => ({ ...st.recentReceipts[0]!, tick })),
  };
  expect(await decider.chooseWork!(crowded, choices, signal)).toMatchObject({ id: "local-job-A" });
  const sent = JSON.parse(body).state;
  expect(Object.keys(sent.inventory)).toHaveLength(64);
  expect(sent.environment.nearbyDrops).toHaveLength(8);
  expect(sent.recentReceipts).toHaveLength(8);
  expect(sent.recentReceipts.at(-1).tick).toBe(99);
  expect(body).not.toMatch(/SECRET|PRIVATE/);
});

test("only offered aliases can settle a decision and wait is rejected", async () => {
  const replies = [
    choice("wait"), choice("work8"), choice("work9"), choice("local-job-A"), choice("constructor"),
    choice("work1", -0.5), choice("work2", 1.5), Response.json({ answers: { immediateWork: { choice: "work1" } } }),
    Response.json({ answers: { immediateWork: { type: "noul", choice: "work1", confidence: 1 } } }),
    Response.json({ answers: { shouldInterrupt: { noul: 1 } } }), new Response("broken"), new Response(null, { status: 503 }),
    Response.json({ answers: { shouldInterrupt: { noul: 0.1 } } }),
  ];
  const decider = createSystemOneDecider({ ...config, fetchFn: (async () => replies.shift()!) as unknown as typeof fetch });
  const eight = Array.from({ length: 8 }, (_, i) => ({ id: "id-" + i, description: "Try site " + i }));
  expect(await decider.chooseWork!(st, choices, signal)).toBeNull();
  expect(await decider.chooseWork!(st, eight, signal)).toMatchObject({ id: "id-7" });
  for (let i = 0; i < 10; i++) expect(await decider.chooseWork!(st, choices, signal)).toBeNull();
  expect(await decider.decide(st, signal)).toMatchObject({ shouldInterruptProb: 0.1 });
  expect(decider.stats()).toEqual({ enabled: true, model: config.model, calls: 13, errors: 11 });
});

test("work requests bind to the original offer and ignore cancelled late answers without charging an error", async () => {
  for (const cancelled of [true, false]) {
    const reply = Promise.withResolvers<Response>();
    const controller = new AbortController();
    const decider = createSystemOneDecider({ ...config, fetchFn: (async () => reply.promise) as unknown as typeof fetch });
    const actions = choices.map(item => ({ ...item }));
    const pending = decider.chooseWork!(st, actions, controller.signal);
    actions[0]!.id = "changed";
    if (cancelled) controller.abort();
    reply.resolve(choice("work1"));
    const result = await pending;
    expect(result?.id ?? null).toBe(cancelled ? null : "local-job-A");
    expect(decider.stats()).toMatchObject({ calls: 1, errors: 0 });
  }
});

test("a hung work request respects the shared transport timeout", async () => {
  const fetchFn = (async (_url, init) => new Promise<Response>((_resolve, reject) =>
    init!.signal!.addEventListener("abort", () => reject(new Error("timeout")), { once: true }))) as typeof fetch;
  const decider = createSystemOneDecider({ ...config, fetchFn });
  expect(await decider.chooseWork!(st, choices, signal)).toBeNull();
  expect(decider.stats()).toMatchObject({ calls: 1, errors: 1 });
}, 7000);
