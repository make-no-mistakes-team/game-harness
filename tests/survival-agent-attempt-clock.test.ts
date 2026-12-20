import { expect, test } from "bun:test";
import { AttemptClock } from "../src/agent/attempt-clock.ts";

const overworld = { tick: 20, life: 1, health: 20, dimension: "minecraft:overworld" };
const arrival = { ...overworld, tick: 30, dimension: "minecraft:the_nether", frame_blocks: 10, ignited: true };

test("the host clock excludes startup and continues through death and respawn", () => {
  let now = 0n;
  const clock = new AttemptClock(() => now);
  expect(clock.stamp().readyElapsedMs).toBeNull();
  expect(clock.summary()).toMatchObject({ startupMs: null, firstNetherTransfer: null });
  now += 52_000_000_000n;
  expect(clock.ready()).toEqual({ monotonicNs: "52000000000", elapsedMs: 52_000, readyElapsedMs: 0 });
  clock.observe(overworld);
  now += 37_000_000_000n;
  clock.observe(null);
  expect(clock.stamp().readyElapsedMs).toEqual(37_000);
  clock.observe({ ...overworld, life: 2, tick: 100 });
  now += 24_000_000_000n;
  expect(clock.observe({ ...arrival, life: 2, tick: 105 })).toMatchObject({ life: 2, readyElapsedMs: 61_000 });
  expect(clock.stamp().readyElapsedMs).toEqual(61_000);
});

test("host observation at an inclusive cutoff is distinct from a late poll, actor time and shutdown", () => {
  for (const [offsetNs, elapsedMs] of [[-1_000_000n, 59_999], [0n, 60_000], [1n, 60_001]] as const) {
    let now = 0n;
    const clock = new AttemptClock(() => now);
    now += 2_000_000_000n;
    clock.ready();
    const prior = { ...overworld, wall_ms: 20_000 };
    clock.observe(prior);
    now += 60_000_000_000n + offsetNs;
    const sample = { ...arrival, wall_ms: 0 };
    const event = clock.observe(sample);
    expect(event).toEqual({ priorTick: 20, tick: 30, life: 1, frame_blocks: 10, ignited: true,
      monotonicNs: now.toString(), elapsedMs: 2_000 + elapsedMs, readyElapsedMs: elapsedMs });
    now += 10_000_000_000n;
    clock.observe({ ...overworld, tick: 60 });
    expect(clock.observe({ ...arrival, tick: 90 })).toBeUndefined();
    clock.acceptOperatorStop();
    expect(clock.operatorStop?.monotonicNs).toBe(now.toString());
    now += 50_000_000n;
    clock.beginShutdown();
    now += 8_000_000_000n;
    expect(clock.summary()).toMatchObject({ startupMs: 2_000, operatorStopReadyElapsedMs: elapsedMs + 10_000,
      shutdownReadyElapsedMs: elapsedMs + 10_050, shutdownMs: 8_000,
      firstNetherTransfer: { tick: 30, readyElapsedMs: elapsedMs } });
  }
});

test("first sight in the Nether, a new life, a gap or an accepted stop cannot establish a crossing", () => {
  const inherited = new AttemptClock();
  inherited.ready();
  expect(inherited.observe(arrival)).toBeUndefined();
  expect(inherited.summary().firstNetherTransfer).toBeNull();
  for (const previous of [null, { ...overworld, life: 2 }, { ...overworld, tick: 30 },
    { ...overworld, health: 0 }, { ...overworld, dimension: "minecraft:the_end" }]) {
    const clock = new AttemptClock();
    clock.ready();
    clock.observe(overworld);
    clock.observe(previous);
    expect(clock.observe(arrival)).toBeUndefined();
    expect(clock.summary().firstNetherTransfer).toBeNull();
  }
  for (const phase of ["before_ready", "after_stop", "after_shutdown"]) {
    const clock = new AttemptClock();
    if (phase !== "before_ready") clock.ready();
    clock.observe(overworld);
    if (phase === "after_stop") clock.acceptOperatorStop();
    if (phase === "after_shutdown") clock.beginShutdown();
    expect(clock.observe(arrival)).toBeUndefined();
    expect(clock.summary().firstNetherTransfer).toBeNull();
  }
});
