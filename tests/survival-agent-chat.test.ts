import { expect, test } from "bun:test";
import { providerDelay } from "../src/strategist/strategist.ts";
import { playerMessage, readChatAnswer, type ChatAnswer } from "../src/strategist/player-chat.ts";

test("chat accepts a bounded in-game task or a plain reply", () => {
  const request: ChatAnswer = { action: "assign", job: "logs", count: 2, after: "resume", reply: "OK", onComplete: "Done.", steps: [] };
  expect(readChatAnswer(JSON.stringify(request))).toEqual(request);
  expect(readChatAnswer(JSON.stringify({ ...request, after: "main" }))?.after).toBe("main");
  for (const changes of [{ job: "command" }, { count: 0 }, { count: 100 }, { job: "nether_portal" }, { after: "unknown" }])
    expect(readChatAnswer(JSON.stringify({ ...request, ...changes }))).toBeUndefined();
  const say: ChatAnswer = { action: "say", job: "none", count: 1, after: "resume", reply: "Привет!", onComplete: "", steps: [] };
  expect(readChatAnswer(JSON.stringify(say))).toEqual(say);
  expect(readChatAnswer(JSON.stringify({ ...say, after: "main" }))).toBeUndefined();
  for (const reply of ["/stop", "\u202e/stop", "", "a".repeat(241)])
    expect(readChatAnswer(JSON.stringify({ ...say, reply }))).toBeUndefined();
  expect(playerMessage.safeParse({ id: 1, text: "а что потом?" }).success).toBe(true);
  expect(playerMessage.safeParse({ id: -1, text: "hi" }).success).toBe(false);
  expect(playerMessage.safeParse({ id: 2, text: " ".repeat(128) }).success).toBe(false);
});

test("the model can compose Survival work and speaker-bound actions but cannot supply a player identity", () => {
  const skill = (kind: string, target: string, count = 1) => ({ kind, target, count, x: null, y: null, z: null });
  const craft = skill("craft", "iron_chestplate"), give = skill("give", "iron_chestplate");
  const plan = { action: "plan", job: "none", count: 1, reply: "Starting", onComplete: "Delivered", after: "resume", steps: [craft, give] };
  const decode = (changes: object) => readChatAnswer(JSON.stringify({ ...plan, ...changes }));
  expect(decode({})).toMatchObject(plan);
  expect(decode({ action: "replace" })).toMatchObject({ ...plan, action: "replace" });
  expect(decode({ action: "replace", steps: [] })).toBeUndefined();
  expect(decode({ after: "main", reply: "I'll make it and bring it to you." })).toBeDefined();
  expect(decode({ reply: "/stop" })).toBeUndefined();
  const destination = { kind: "navigate" as const, target: "waypoint", count: 2, x: 9, y: 135, z: -1 };
  for (const target of ["", "9 135 -1", "near the entrance", "waypoint"])
    expect(decode({ steps: [{ ...destination, target }] })?.steps).toEqual([destination]);
  for (const changes of [{ target: "/stop" }, { target: "a\nb" }, { target: "x".repeat(65) }, { y: null },
    { count: 0 }, { count: 65 }, { y: 320 }, { z: 0.1 }, { x: 30000000 }, { kind: "craft", target: "a label" }])
    expect(decode({ steps: [{ ...destination, ...changes }] })).toBeUndefined();
  for (const step of [skill("approach", "speaker"), skill("follow", "speaker"), skill("give", "food", 4),
    skill("drop", "stone_pickaxe"), skill("place_block", "crafting_table"), skill("mine_ore", "iron", 24)])
    expect(decode({ steps: [step] })).toBeDefined();
  for (const steps of [[], [skill("command", "op")], [skill("place_block", "stone", 2)], [skill("give", "food", -1)],
    [skill("drop", "stone_pickaxe", 65)], [skill("follow", "another_player")], [skill("follow", "speaker"), give],
    [{ ...give, player: "someone" }], [{ ...give, x: 1 }], [skill("use_item", "/kill")], [skill("navigate", "there")],
    [skill("hunt_entity", "player")], Array(13).fill(craft)])
    expect(decode({ steps })).toBeUndefined();
  expect(decode({ action: "say", reply: "OK" })).toBeUndefined();
  expect(decode({ after: "stop", steps: [skill("follow", "speaker")] })).toBeUndefined();
});

test("respect the reported reset without exposing the provider message", () => {
  expect(providerDelay({ errorStatus: 429, errorClassificationMessage: "usage_limit_reached",
    errorMessage: "Try again in ~6581 min. Sensitive details" })).toEqual({ reason: "quota", wait: 6581 * 60_000 });
  expect(providerDelay({ errorStatus: 429 })).toEqual({ reason: "rate_limit", wait: 0 });
  expect(providerDelay({ errorStatus: 503 })).toEqual({ reason: "unavailable", wait: 0 });
});

test("model replies must be safe single chat lines, including deferred completion text", () => {
  const base = { action: "assign", job: "logs", reply: "OK", onComplete: "Done.", count: 3, steps: [], after: "resume" };
  for (const bad of ["", " ", "/command", "§cSpoof", "a\nb", "a\u202eb", "a".repeat(241)]) {
    for (const field of ["reply", "onComplete"]) {
      expect(readChatAnswer(JSON.stringify({ ...base, [field]: bad }))).toBeUndefined();
    }
  }
  expect(readChatAnswer(JSON.stringify({ ...base, action: "cancel", job: "none", count: 1 }))).toBeUndefined();
});

test("relative hunt bearings refine a search without granting blind attacks or arbitrary movement", () => {
  const step = { kind: "hunt_entity" as const, target: "skeleton", count: 1, x: null, y: null, z: null, bearing: 180 };
  const decode = (changes: object) => readChatAnswer(JSON.stringify({
    action: "plan", job: "none", count: 1, reply: "Checking", onComplete: "Done", after: "resume",
    steps: [{ ...step, ...changes }],
  }));
  expect(decode({})?.steps[0]).toEqual(step);
  expect(decode({ bearing: null })).toBeDefined();
  for (const changes of [{ bearing: -181 }, { bearing: 3.5 }, { target: "player" },
    { kind: "follow", target: "speaker" }, { x: 1, y: 1, z: 1 }]) expect(decode(changes)).toBeUndefined();
});
