import { expect, test } from "bun:test";
import { mkdtempSync, rmSync, writeFileSync, chmodSync, symlinkSync, linkSync, unlinkSync } from "node:fs";
import { join } from "node:path";
import { tmpdir } from "node:os";
import { Advice, type AdvisoryEvent } from "../src/player/advice.ts";
import type { Observation } from "../src/player/link.ts";

const env = {
  TYPESAFE_API_KEY: "fixture-private-value",
  TYPESAFE_API_URL: "http://localhost:3410/jevadvice",
  HTTPS_PROXY: "http://proxy.invalid",
};
const origin = { x: 14693, y: 64, z: -2385 };
const a = {
  id: "opaque-tree",
  score: 83,
  reason: "internal-tree",
  verb: "mine",
  subject: "spruce_log",
  at: { ...origin, x: 14695 },
};
const b = {
  id: "opaque-rock",
  score: 75,
  reason: "internal-rock",
  verb: "inspect",
  subject: "iron_ore",
  at: { ...origin, z: -2380 },
};
const st: Observation = {
  tick: 12,
  life: 1,
  visit: 1,
  dimension: "minecraft:overworld",
  revision: 5,
  ...origin,
  health: 18,
  food: 19,
  inventory: { iron_ingot: 2, shield: 1, sensitive: 3 },
  method: "internal-method",
  reason: "internal-reason",
  effect: "internal-effect",
  goal: "internal-goal",
  choices: [a, b],
  rejected: ["internal-rejection"],
  landmarks: [
    { cell: { ...origin, x: 14690 }, id: "iron_ore", age: 6 },
    { cell: origin, id: "internal-landmark", age: 5 },
  ],
  contacts: [
    {
      id: 972943,
      kind: "zombie",
      position: { ...origin, z: -2384 },
      hostile: true,
      attacking: true,
      drop: "internal-drop",
    },
  ],
};

const response = (answer: unknown) => Response.json({ answers: { tactic: answer } });
const valid = () => response({ choice: "option2", probabilities: { option1: 0.16, option2: 0.84 } });
const tick = () => Bun.sleep(0);

test("only bounded, allowlisted game facts reach the provider, with local IDs restored on delivery", async () => {
  const events: AdvisoryEvent[] = [];
  const delivered: unknown[] = [];
  let outgoing: RequestInit & { proxy?: string } = {},
    destination = "";
  const advice = new Advice(new AbortController().signal, {
    env,
    report: (event) => events.push(event),
    request: async (url, request) => {
      outgoing = request;
      destination = url;
      return valid();
    },
  });
  advice.observe({ ...st, choices: [{ ...a, subject: "internal-subject" }, b] }, (id, c) =>
    delivered.push([id, c]),
  );
  await tick();
  await advice.close();
  expect(destination).toBe(env.TYPESAFE_API_URL);
  expect(outgoing.redirect).toBe("error");
  expect(outgoing.proxy).toBeUndefined();
  expect(new Headers(outgoing.headers).get("authorization")).toBe("Bearer " + env.TYPESAFE_API_KEY);
  const body = String(outgoing.body);
  expect(body).not.toMatch(/internal|opaque|14693|14695|2380|sensitive|972943|fixture-private-value/);
  const json = JSON.parse(body);
  expect(json.model).toBe("jev-latest");
  expect(json.state.inventory).toEqual({ iron_ingot: 2, shield: 1 });
  expect(json.state.contacts[0]).toEqual({ kind: "zombie", offset: [0, 0, 1], hostile: true, attacking: true });
  expect(json.state.terrain).toEqual([{ kind: "iron_ore", offset: [-3, 0, 0], age: 6 }]);
  expect(json.questions.tactic.criteria).toEqual({
    option1: "mine relative XYZ 2 0 0",
    option2: "inspect iron_ore relative XYZ 0 0 5",
  });
  expect(delivered).toEqual([[b.id, 0.84]]);
  expect(events.at(-1)).toMatchObject({ status: "recommended", defaultId: a.id, selectedId: b.id, basisTick: 12 });
  expect(advice.stats()).toEqual({ enabled: true, model: "jev-latest", calls: 1, errors: 0 });
});

test("no key or no meaningful comparison causes zero requests", async () => {
  const dir = mkdtempSync(join(tmpdir(), "advice-fixture-"));
  const file = join(dir, "typesafe-api-key.txt"),
    source = join(dir, "private.txt");
  const signal = new AbortController().signal;
  let calls = 0;
  const options = {
    authDirectory: dir,
    env: {},
    request: async () => {
      calls++;
      return valid();
    },
  };
  try {
    expect(new Advice(signal, options).stats().enabled).toBeFalse();
    writeFileSync(source, "TYPESAFE_API_KEY=fixture-only\n", { mode: 0o600 });
    symlinkSync(source, file);
    expect(new Advice(signal, options).stats().enabled).toBeFalse();
    unlinkSync(file);
    linkSync(source, file);
    expect(new Advice(signal, options).stats().enabled).toBeFalse();
    unlinkSync(source);
    chmodSync(file, 0o644);
    expect(new Advice(signal, options).stats().enabled).toBeFalse();
    chmodSync(file, 0o600);
    const advice = new Advice(signal, options);
    expect(advice.stats().enabled).toBeTrue();
    for (const choices of [
      [],
      [a],
      [a, a],
      [a, { ...a, id: "another" }],
      [a, { ...b, verb: "wait" }],
      [a, { ...b, verb: "dangerous free text" }],
    ])
      advice.observe({ ...st, choices }, () => {
        throw Error("unexpected decision");
      });
    await advice.close();
    expect(calls).toBe(0);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("low confidence, stale choice aliases and malformed answers abstain without seizing control", async () => {
  for (const answer of [
    { choice: "option2", confidence: 0.49 },
    { choice: "option1", confidence: 1.04 },
    { choice: "wait", confidence: 0.99 },
    { choice: b.id, confidence: 1 },
    { choice: "option1", confidence: "0.8" },
    { type: "number", choice: "option2", confidence: 0.7 },
    { choice: "option2" },
    null,
  ]) {
    const events: AdvisoryEvent[] = [];
    const advice = new Advice(new AbortController().signal, {
      env,
      report: (e) => events.push(e),
      request: async () => response(answer),
    });
    const delivered: string[] = [];
    advice.observe(st, (id) => delivered.push(id));
    await tick();
    await advice.close();
    expect(delivered).toEqual([]);
    expect(events.at(-1)?.status).toBe("abstained");
  }
});

test("a reply cannot cross life, visit, policy, health, stock, threats, target or age changes", async () => {
  for (const patch of [
    { life: 2 },
    { visit: 2 },
    { x: st.x + 5 },
    { dimension: "minecraft:the_nether" },
    { revision: 6 },
    { health: 11 },
    { inventory: { ...st.inventory, shield: 0 } },
    { contacts: [] },
    { choices: [a] },
    { choices: [a, { ...b, at: origin }] },
    { tick: st.tick + 25 },
    { tick: st.tick - 1 },
    { food: 2 },
  ]) {
    const delayed = Promise.withResolvers<Response>();
    const events: AdvisoryEvent[] = [];
    const advice = new Advice(new AbortController().signal, {
      env,
      report: (e) => events.push(e),
      request: () => delayed.promise,
    });
    const delivered: string[] = [];
    advice.observe(st, (id) => delivered.push(id));
    advice.observe({ ...st, ...patch }, (id) => delivered.push(id));
    delayed.resolve(valid());
    await tick();
    await advice.close();
    expect(delivered).toEqual([]);
    expect(events.at(-1)?.status).toBe("stale");
    expect(advice.stats().errors).toBe(0);
  }
});

test("one request in flight, local play is never held, and the basis alias survives reordering", async () => {
  let now = 0;
  const delayed = Promise.withResolvers<Response>();
  const advice = new Advice(new AbortController().signal, { env, now: () => now, request: () => delayed.promise });
  const delivered: string[] = [];
  expect(advice.observe(st, (id) => delivered.push(id))).toBeUndefined();
  now = 320;
  advice.observe({ ...st, tick: 18, choices: [b, a] }, (id) => delivered.push(id));
  expect(advice.stats().calls).toBe(1);
  delayed.resolve(valid());
  await tick();
  expect(delivered).toEqual([b.id]);
  advice.observe({ ...st, revision: 6 }, (id) => delivered.push(id));
  expect(advice.stats().calls).toBe(1);
  await advice.close();
});

test("late, failed and cancelled transports cannot impose a delay on observe", async () => {
  for (const mode of ["late", "error", "closed", "aborted"]) {
    let now = 0;
    const controller = new AbortController();
    const delayed = Promise.withResolvers<Response>();
    const events: AdvisoryEvent[] = [];
    const advice = new Advice(controller.signal, {
      env,
      now: () => now,
      report: (e) => events.push(e),
      request: () => delayed.promise,
    });
    const delivered: string[] = [];
    advice.observe(st, (id) => delivered.push(id));
    if (mode === "late") now = 1240;
    if (mode === "aborted") controller.abort();
    const closing = mode === "closed" ? advice.close() : undefined;
    delayed.resolve(mode === "error" ? new Response("", { status: 503 }) : valid());
    await tick();
    await (closing ?? advice.close());
    expect(delivered).toEqual([]);
    expect(events.at(-1)?.status).toBe(mode === "late" ? "expired" : mode === "error" ? "error" : "cancelled");
    expect(advice.stats().errors).toBe(mode === "error" ? 1 : 0);
  }
});

test("do not transmit malformed scalar fields or confuse a remote hostname with a local address", async () => {
  for (const [url, proxy] of [
    ["https://localhost.example.com", env.HTTPS_PROXY],
    ["http://10.2.3.4:6000", undefined],
    ["http://[::1]", undefined],
    ["https://example.com", env.HTTPS_PROXY],
  ]) {
    let count = 0;
    let sent: RequestInit & { proxy?: string } = {};
    const advice = new Advice(new AbortController().signal, {
      env: { ...env, TYPESAFE_API_URL: url },
      request: async (_, init) => {
        count++;
        sent = init;
        return valid();
      },
    });
    const damaged = JSON.parse(JSON.stringify(st));
    damaged.health = "freeform";
    advice.observe(damaged, () => {});
    damaged.health = 15;
    damaged.contacts[0].hostile = "freeform";
    damaged.landmarks[0].age = "freeform";
    advice.observe(damaged, () => {});
    await tick();
    await advice.close();
    expect(count).toBe(1);
    expect(String(sent.body)).not.toContain("freeform");
    expect(sent.proxy).toEqual(proxy);
  }
});

test("bound the response and back off errors without turning a delay into an action", async () => {
  let now = 0;
  const events: AdvisoryEvent[] = [];
  const advice = new Advice(new AbortController().signal, {
    env,
    now: () => now,
    report: (e) => events.push(e),
    request: async () => response({ choice: "option1", confidence: 0.92, extra: "x".repeat(17_000) }),
  });
  const delivered: string[] = [];
  advice.observe(st, (id) => delivered.push(id));
  await tick();
  now = 1500;
  advice.observe({ ...st, revision: 6 }, (id) => delivered.push(id));
  await advice.close();
  expect(advice.stats()).toMatchObject({ calls: 1, errors: 1 });
  expect(events.at(-1)?.status).toBe("error");
  expect(delivered).toEqual([]);
});
