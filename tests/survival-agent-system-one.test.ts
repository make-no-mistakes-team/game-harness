import { expect, test } from "bun:test";
import {
  buildSystemOneQuestions,
  createSystemOneDecider,
  parseApiKeyText,
  type SystemOneInputState,
} from "../src/strategist/system-one.ts";

function baseState(): SystemOneInputState {
  return {
    tick: 1200,
    life: 1,
    goal: "nether_portal",
    health: 18,
    food: 18,
    x: 10,
    y: 64,
    z: -12,
    dimension: "minecraft:overworld",
    status: "exploring",
    inventory: { stone_pickaxe: 1, water_bucket: 1 },
    activeTask: { id: "t1", kind: "explore", target: "surface", count: 20, source: "model" },
    queuedTasks: [],
    recentReceipts: [],
  };
}

test("parseApiKeyText accepts raw keys, dotenv format, and ignores comments", () => {
  expect(parseApiKeyText("\n# comment\nts_live_abc123\n")).toBe("ts_live_abc123");
  expect(parseApiKeyText('TYPESAFE_API_KEY="ts_live_xyz789"\n')).toBe("ts_live_xyz789");
  expect(parseApiKeyText("# only comments\n   \n")).toBeNull();
});

test("buildSystemOneQuestions includes only relevant tactical questions plus shouldInterrupt", () => {
  const calm = buildSystemOneQuestions(baseState());
  expect(Object.keys(calm)).toEqual(["shouldInterrupt"]);

  const busy = buildSystemOneQuestions({
    ...baseState(),
    health: 10,
    combat: {
      stance: "auto", action: "fight", armed: true, hasShield: true, hasFood: true,
      trapped: false, inShelter: false, shelterSealed: false,
      visibleThreatCount: 2, occludedThreatCount: 0, incomingArrow: false,
      threats: [{ kind: "skeleton", dist: 9, occluded: false, drawing: true }],
    },
    lastDeath: {
      life: 1, dist: 35, despawnRemainingSec: 240, cause: "mob",
      itemsBurnedLikely: false, worthScore: 95, surfaceAccessible: true,
      recovered: false, needsPickaxeForUnderground: false, notableItems: ["water_bucket"],
    },
    descent: {
      nearbyDrop: true, dropDepth: 18, floorObserved: false, landingSurface: "none",
      landingLava: false, landingHazard: false, landingHostiles: 0,
      hasCliffWall: true, hasSteppedShelf: false, recommendedMethod: "cliff_stair", activePhase: "idle",
    },
    macroLoopAlert: {
      active: true, seq: 1, minutesWithoutProgress: 4, regionSpanBlocks: 18, ySpanBlocks: 6,
      repeatedFailedKind: "fill_water", repeatedFailedCount: 3, diagnosis: "repeated_fill_water_failures",
    },
  });
  expect(Object.keys(busy).sort()).toEqual([
    "combatStance", "corpseRun", "descentChoice", "progressVerdict", "shouldInterrupt",
  ]);
});

test("createSystemOneDecider falls back cleanly when disabled and parses System One answers when enabled", async () => {
  const disabled = createSystemOneDecider(null);
  expect(disabled.enabled).toBe(false);
  expect(await disabled.decide(baseState(), new AbortController().signal)).toBeNull();

  let capturedAuth = "";
  let capturedBody: Record<string, unknown> = {};
  const mockFetch = (async (_url: string | URL | Request, init?: RequestInit) => {
    capturedAuth = (init?.headers as Record<string, string>)?.Authorization ?? "";
    capturedBody = JSON.parse(String(init?.body ?? "{}")) as Record<string, unknown>;
    return new Response(JSON.stringify({
      model: "jev-latest",
      answers: {
        combatStance: {
          type: "choice",
          choice: "defensive",
          probabilities: { defensive: 0.84, flee: 0.12, auto: 0.04 },
          confidence: 0.84,
        },
        progressVerdict: {
          type: "choice",
          choice: "stuck_pivot_now",
          probabilities: { stuck_pivot_now: 0.91, minor_detour: 0.09 },
          confidence: 0.91,
        },
        shouldInterrupt: { type: "noul", noul: 0.88 },
      },
    }), { status: 200, headers: { "Content-Type": "application/json" } });
  }) as unknown as typeof fetch;

  const decider = createSystemOneDecider({
    apiKey: "ts_test_key",
    apiUrl: "https://api.typesafe.ai/v1/systemone",
    model: "jev-latest",
    fetchFn: mockFetch,
  });

  const decision = await decider.decide({
    ...baseState(),
    health: 10,
    environment: { visibleLogs: 4, onSurface: true, timePhase: "day" },
    spatial: { directions: { north: "open" } },
    caves: { inCave: false, unexploredEntrances: 2 },
    portal: { active: false, hasKit: true, lavaPoolObserved: false },
    stallAlert: { active: true, seq: 1, durationSec: 45, diagnosis: "spatial_loop_trapped", loopDetected: true },
  }, new AbortController().signal);

  expect(capturedAuth).toBe("Bearer ts_test_key");
  expect(capturedBody.model).toBe("jev-latest");
  const sentState = capturedBody.state as Record<string, unknown>;
  expect(sentState.environment).toEqual({ visibleLogs: 4, onSurface: true, timePhase: "day" });
  expect(sentState.spatial).toEqual({ directions: { north: "open" } });
  expect(sentState.caves).toEqual({ inCave: false, unexploredEntrances: 2 });
  expect(sentState.portal).toEqual({ active: false, hasKit: true, lavaPoolObserved: false });
  expect(decision?.combatStance?.choice).toBe("defensive");
  expect(decision?.combatStance?.confidence).toBe(0.84);
  expect(decision?.progressVerdict?.choice).toBe("stuck_pivot_now");
  expect(decision?.shouldInterruptProb).toBe(0.88);
  expect(decider.stats()).toEqual({ enabled: true, model: "jev-latest", calls: 1, errors: 0 });
});
