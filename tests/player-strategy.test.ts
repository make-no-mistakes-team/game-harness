import { expect, test, mock } from "bun:test";
import { z } from "zod";
import { strict as assert } from "node:assert";
import { mkdtemp, readFile, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { explicitLimits, proposal, readScene, research, revise } from "../src/player/strategy-policy.ts";
import type { Observation, Policy } from "../src/player/link.ts";
import { reference } from "../src/player/strategy-reference.ts";

const place = { x: 12, y: 64, z: -3 };
const scene: Observation = {
  ...place,
  tick: 20,
  life: 1,
  visit: 1,
  dimension: "minecraft:overworld",
  health: 20,
  food: 20,
  inventory: { oak_log: 2 },
  method: "collect",
  reason: "visible drop",
  effect: "new stock",
  goal: "logs",
  choices: [],
  rejected: [],
  revision: 1,
  contacts: [],
  landmarks: [{ id: "oak_log", cell: place, age: 3 }],
};
const goal = { want: "STOCK", subject: "logs", count: 8, at: null, priority: 89 };
const answer = {
  goals: [goal],
  forbidden: [],
  reserve: [{ item: "gold_ingot", count: 3 }],
  preference: [{ method: "mine", weight: 1 }],
  watch: ["oak_log"],
  remember: "Keep the protected gold.",
  complete: false,
};
const objective = "Collect 8 logs. Do not trade, build or attack.";

if (process.argv.includes("--isolated-player-strategy")) {
  const model = { provider: "fixture", modelId: "selected", reasoning: "high" as const };
  const signal = new AbortController().signal;
  let latest: Observation | undefined;
  const calls: string[][] = [];
  let mode = "opening",
    closed = 0;
  const pending = Promise.withResolvers<void>();
  let old = 0;
  mock.module("../src/auth/manager.ts", () => ({
    AuthManager: {
      create: async (
        _dir: string,
        _listen: unknown,
        settings: { reasoning: string; singleInferenceDispatch: boolean },
      ) => {
        assert.equal(settings.reasoning, "high");
        assert.equal(settings.singleInferenceDispatch, true);
        return {
          snapshot: () => ({
            status: "ready",
            authenticated: true,
            provider: "fixture",
            models: [{ provider: "fixture", id: model.modelId }],
          }),
          createInferenceSession: (opt: { modelId: string }) => {
            assert.equal(opt.modelId, model.modelId);
            return {
              model: { ...model, id: model.modelId, contextWindow: mode === "handoff" ? 4350 : 128000 },
              signal,
              accountScope: "fixture",
              sessionId: "fixture",
              thinkingLevel: "high",
              getApiKey: () => "",
              close: async () => {
                closed++;
              },
              streamFn: (
                _m: unknown,
                context: { messages: { content: unknown }[] },
                options: { signal: AbortSignal },
              ) => ({
                async *[Symbol.asyncIterator]() {},
                result: async () => {
                  calls.push(context.messages.map((m) => JSON.stringify(m.content)));
                  const index = calls.length - old;
                  if (mode === "quota") return { stopReason: "error", errorStatus: 429, content: [] };
                  if (mode === "invalid") return { stopReason: "error", errorStatus: 413, content: [] };
                  if (mode === "network") return { stopReason: "error", errorStatus: 503, content: [] };
                  if (mode === "cancel") {
                    if (!options.signal.aborted)
                      await new Promise<void>((r) =>
                        options.signal.addEventListener("abort", () => r(), { once: true }),
                      );
                    return { stopReason: "aborted", content: [] };
                  }
                  if (index === 1) await pending.promise;
                  if (mode === "handoff") {
                    if (index === 2)
                      return {
                        stopReason: "toolUse",
                        content: [
                          {
                            type: "toolCall",
                            id: "inspect",
                            name: "inspect_observations",
                            arguments: { subjects: ["oak_log"], include: "inventory" },
                          },
                        ],
                      };
                    return {
                      stopReason: "toolUse",
                      content: [
                        {
                          type: "toolCall",
                          id: "policy" + index,
                          name: "revise_policy",
                          arguments: { ...answer, complete: index >= 3 },
                        },
                      ],
                    };
                  }
                  if (index === 2) latest = { ...scene, life: 2, tick: 100, revision: 1 };
                  return {
                    stopReason: "toolUse",
                    content: [
                      {
                        type: "toolCall",
                        id: "change" + index,
                        name: "revise_policy",
                        arguments: { ...answer, complete: index >= 3 },
                      },
                    ],
                  };
                },
              }),
            };
          },
          close: async () => {
            closed++;
          },
        };
      },
    },
  }));
  const { composePlayerStrategy } = await import("../src/player/strategy.ts");
  const until = async (check: () => boolean) => {
    const end = Date.now() + 5500;
    while (!check() && Date.now() < end) await Bun.sleep(8);
    assert(check(), "mock did not reach expected lifecycle state");
  };
  for (mode of ["opening", "handoff", "quota", "invalid", "cancel", "network"]) {
    const dir = await mkdtemp(join(tmpdir(), "player-strategy-"));
    const published: Policy[] = [],
      failures: string[] = [];
    old = calls.length;
    latest = undefined;
    const owner = composePlayerStrategy({
      dir,
      model,
      goal: "custom",
      objective,
      authDirectory: dir,
      signal,
      assertDisplay() {},
      onFailure(_text, kind) {
        failures.push(kind);
      },
      link: {
        latest: () => latest,
        publish(policy) {
          published.push(policy);
        },
      },
    });
    try {
      await owner.prepare();
      assert.equal(calls.length, old, "no inference while awaiting profile validation");
      await owner.start();
      await until(() => calls.length > old);
      if (mode === "opening") {
        assert.equal(published.length, 0, "host returned before provider answered");
        pending.resolve();
        await until(() => published.length === 1);
        assert.equal(owner.outcome().plansApplied, 0);
        assert.deepEqual(published[0]?.forbidden, ["trade", "build", "attack", "hunt"]);
        latest = scene;
        await until(() => published.length === 2);
        assert.equal(calls.length, old + 3);
        assert.equal(calls[old + 1]?.length, 4, "user, assistant, tool result and current user basis");
        assert(calls[old + 2]?.at(-1)?.includes("expired"));
        latest = { ...scene, life: 2, tick: 110, revision: 2 };
        await until(() => !!owner.completionReport());
        assert.equal(owner.outcome().plansApplied, 2);
        assert.equal(owner.providerTimeline().length, 3);
        assert.equal(failures.length, 0);
      } else if (mode === "handoff") {
        await until(() => published.length === 1);
        latest = { ...scene, reason: "visible ".repeat(1200) };
        await until(() => published.length === 2 || failures.length > 0);
        assert.equal(failures.length, 0);
        assert.equal(calls.length - old, 3);
        assert.equal(calls[old + 2]?.length, 1);
        assert(calls[old + 2]![0]!.includes("oak_log"));
        assert(calls[old + 2]![0]!.includes("inspection"));
        assert(calls[old + 2]![0]!.includes("Keep the protected gold."));
        assert(owner.outcome().compaction.handoffs > 0);
      } else if (mode !== "cancel") {
        await until(() => failures.length > 0);
        assert.deepEqual(failures, [mode === "invalid" ? "provider" : mode]);
        assert.equal(calls.length - old, mode === "network" ? 2 : 1);
        assert.equal(published.length, 0);
      }
    } finally {
      await owner.stop();
      const evidence = await readFile(join(dir, "player", "strategy.jsonl"), "utf8");
      assert(!evidence.includes(objective));
      assert(!evidence.includes(answer.remember));
      assert.equal(owner.outcome().drain, "closed");
      await rm(dir, { recursive: true, force: true });
    }
  }
  assert.equal(closed, 12);
  console.log("strategy lifecycle verified");
} else {
  test("a complete outcome is carried across revisions, stale waypoints and duplicate reservations fail closed", () => {
    const limits = explicitLimits(objective);
    expect(limits).toEqual(["trade", "build", "attack", "hunt"]);
    expect(proposal(answer, false, 1, limits)?.policy).toMatchObject({
      revision: 1,
      goals: [goal],
      forbidden: limits,
      reserve: { gold_ingot: 3 },
      preference: { mine: 1 },
    });
    const target = { ...answer, goals: [{ ...goal, want: "REACH", at: place }] };
    expect(proposal(target, false, 2, limits)).toBeUndefined();
    expect(proposal(target, false, 2, limits, scene, scene)?.policy.goals[0]?.at).toEqual(place);
    for (const patch of [
      { landmarks: [] },
      { visit: 2 },
      { life: 2 },
      { dimension: "minecraft:the_nether" },
      { revision: 2 },
      { tick: 2 },
    ])
      expect(proposal(target, false, 2, limits, scene, { ...scene, ...patch })).toBeUndefined();
    expect(proposal({ ...answer, reserve: [...answer.reserve, ...answer.reserve] }, false, 2, limits)).toBeUndefined();
    expect(proposal({ ...answer, preference: [{ method: "mine", weight: 0.6 }] }, false, 2, limits)).toBeUndefined();
  });

  test("strict policy schema round-trips through the provider validator, observation reads expose only the selected evidence", () => {
    expect(z.fromJSONSchema(JSON.parse(JSON.stringify(revise.parameters))).parse(answer)).toEqual(answer);
    const lookup = { ...answer, reference: "bartering" };
    expect(z.fromJSONSchema(JSON.parse(JSON.stringify(research.parameters))).parse(lookup)).toEqual(lookup);
    expect(proposal(lookup, false, 2, [])).toBeUndefined();
    expect(proposal(lookup, true, 2, [])?.reference).toEqual("bartering");
    expect(readScene({ subjects: ["oak_log"], include: "inventory" }, scene)?.values).toEqual({ oak_log: 2 });
    expect(readScene({ subjects: ["oak_log"], include: "secrets" }, scene)).toBeUndefined();
  });

  test("reject arbitrary reference topics before dispatch", async () => {
    // @ts-expect-error untrusted input at runtime
    await expect(reference("coordinates", new AbortController().signal)).rejects.toThrow("Unrecognized reference");
  });

  test("host does not block startup, preserves conversation, reconciles late answers, stops on access loss, and drains on cancellation", async () => {
    const child = Bun.spawn([process.execPath, import.meta.path, "--isolated-player-strategy"], {
      stdout: "pipe",
      stderr: "pipe",
      timeout: 14000,
    });
    const [exit, stdout, stderr] = await Promise.all([
      child.exited,
      new Response(child.stdout).text(),
      new Response(child.stderr).text(),
    ]);
    expect({ exit, stderr }).toEqual({ exit: 0, stderr: "" });
    expect(stdout).toContain("strategy lifecycle verified");
  }, 16000);
}
