import { mkdtemp, open, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { basename, join } from "node:path";
import { expect, test } from "bun:test";
import { poolInterruptions, type ReviewedPlay } from "../src/agent/interruptions.ts";
import { finalPauseEvidence, reviewPauseJournal, type ProviderPendingSpan } from "../src/agent/pause-evidence.ts";

const ns = (ms: number) => 4_000_000_000n + BigInt(Math.round(ms * 1e6));
type Change = [ms: number, state: string];

function playback(changes: Change[], end: number, options: {
  sealed?: boolean;
  input?: boolean;
  providerSpans?: ProviderPendingSpan[];
  reviewedPlay?: ReviewedPlay[];
} = {}) {
  const lines = ["v1\tfixture"];
  for (const [i, [at, state]] of changes.entries()) {
    lines.push(`state\t${ns(at)}\t${i}\t${state}`);
    if (!i && options.input !== false) lines.push(`input\t${ns(at)}\t0`);
  }
  lines.push(options.sealed === false ? `pulse\t${ns(end)}\t${changes.length}`
    : `end\t${ns(end)}\t${changes.length}\tgoal_completed`, "");
  return reviewPauseJournal(lines.join("\n"), {
    run: "fixture", runStartedNs: 0n, cutoffNs: ns(end + 1_500),
    providerSpans: options.providerSpans ?? [], reviewedPlay: options.reviewedPlay,
  });
}

function part(start: number, end: number, disposition: ReviewedPlay["disposition"], evidence: string,
              extra: Partial<ReviewedPlay> = {}): ReviewedPlay {
  return { startNs: ns(start), endNs: ns(end), disposition, evidence, ...extra };
}

test("v2 retains strict rolling and single alerts while interruption floors are inclusive", () => {
  const result = playback([
    [0, "idle"], [500, "route"], [2_000, "idle"], [3_000, "crack"],
    [12_000, "idle"], [15_000, "crack"], [22_000, "idle"], [22_501, "route"],
    [42_000, "idle"], [43_001, "route"],
  ], 44_000);
  expect(result).toMatchObject({
    version: "survival-pause/v2", diagnostic: "threshold_flagged",
    allGameplay: {
      longestIdleMs: 3_000, over3000: { count: 0 },
      over500In20s: { qualifyingEpisodes: 4, maxInWindow: 2, violationPairCount: 2 },
      over1000In30s: { qualifyingEpisodes: 2, maxInWindow: 1, violationPairCount: 0 },
    },
    interruptions: {
      source: "native_candidates", assessment: "review_required", initialMs: 500,
      atLeast500Ms: { count: 5, maxMs: 3_000, medianMs: 1_000 },
      atLeast1000Ms: { count: 3, maxMs: 3_000 },
    },
  });
  const fine = playback([[0, "idle"], [499.999999, "route"], [1_000, "idle"], [4_000.000001, "gui"]], 5_000);
  expect(fine.interruptions).toMatchObject({
    subFloorCount: 1, atLeast500Ms: { count: 1, meanMs: 3_000.000001, over3000: 1 }, meanAboveLimit: true,
  });
});

test("tiny intervals cannot dilute a thirty-five second freeze", () => {
  const changes: Change[] = [];
  for (let i = 0; i < 100; ++i) changes.push([i * 1_000, "idle"], [i * 1_000 + 100, "route"]);
  changes.push([100_000, "blocked"], [135_000, "crack"]);
  const report = playback(changes, 136_000);
  expect(report.allGameplay).toMatchObject({ count: 101, idleMs: 45_000 });
  expect(report.interruptions).toMatchObject({
    subFloorCount: 100, subFloorMs: 10_000,
    atLeast500Ms: { count: 1, meanMs: 35_000, lostMs: 35_000 },
    atLeast1000Ms: { count: 1, meanMs: 35_000, p95Ms: 35_000 },
    meanAboveLimit: true, tailAboveLimit: true, lostAboveLimit: true,
  });
});

function unevenPauses(shortMs: number, durationMs = 450_000) {
  const changes: Change[] = [[0, "route"]];
  const review: ReviewedPlay[] = [];
  let previous = 0;
  for (let i = 1; i <= 20; i++) {
    const start = i * 20_000, end = start + (i === 20 ? 9_500 : shortMs);
    changes.push([start, "idle"], [end, "route"]);
    review.push(part(previous, start, "useful", "fresh progress toward the marked entrance"),
      part(start, end, "avoidable", "no progress at empty queue", { transition: i === 20 ? "arrival" : "handoff" }));
    previous = end;
  }
  review.push(part(previous, durationMs, "useful", "entered the cave"));
  return playback(changes, durationMs, { reviewedPlay: review }).interruptions!;
}

test("a 9.5s transition escapes the first mean, p95 and loss guard but fails the 1s mean", () => {
  expect(unevenPauses(600)).toMatchObject({
    assessment: "above_limits", longAvoidable: true, meanAboveLimit: true, tailAboveLimit: false, lostAboveLimit: false,
    atLeast500Ms: { count: 20, meanMs: 1_045, medianMs: 600, p90Ms: 600, p95Ms: 600, maxMs: 9_500,
      lostMs: 20_900, lostFraction: 20_900 / 450_000, over3000: 1 },
    atLeast1000Ms: { count: 1, meanMs: 9_500 },
    byTransition: { arrival: { atLeast500Ms: { count: 1, meanMs: 9_500 } } },
  });
  // Even when both conditional means are low, the avoidable delay remains.
  expect(unevenPauses(1_000, 600_000)).toMatchObject({
    assessment: "above_limits", longAvoidable: true, meanAboveLimit: false, tailAboveLimit: false, lostAboveLimit: false,
  });
});

test("one reviewed idle gap over ten seconds blocks continuity even when both means, loss and p95 pass", () => {
  const review: ReviewedPlay[] = [];
  for (let i = 0; i < 20; i++) {
    const start = i * 40_000;
    review.push(part(start, start + 1_000, "idle", "waiting for a task"),
      part(start + 1_000, start + 40_000, "useful", "making new ground"));
  }
  const assess = (duration: number) => playback([[0, "route"], [800_000, "idle"],
    [800_000 + duration, "route"]], 850_000, { reviewedPlay: [...review,
    part(800_000, 800_000 + duration, "idle", "queue drained", { transition: "handoff" }),
    part(800_000 + duration, 850_000, "useful", "opened passage")] });
  expect(assess(10_000).interruptions).toMatchObject({
    assessment: "within_reviewed_limits", singleAboveLimit: false, over10000: { count: 0 },
  });
  const report = assess(10_000.000001);
  expect(report.allGameplay?.over10000).toMatchObject({ count: 1, witnesses: [{ startTick: 1, endTick: 2 }] });
  expect(report.interruptions).toMatchObject({
    assessment: "above_limits", longAvoidable: false, singleAboveLimit: true,
    meanAboveLimit: false, tailAboveLimit: false, lostAboveLimit: false,
    over10000: { count: 1, witnesses: [{ onsetMs: 800_000, durationMs: 10_000.000001, transition: "handoff" }] },
  });
  expect(poolInterruptions([assess(10_000).interruptions, report.interruptions])).toMatchObject({
    singleAboveLimit: true, allRunsWithinReviewedLimits: false,
  });
});

test("ten-second witnesses keep native candidates separate from reviewed waits and join unverified input", () => {
  const changes: Change[] = [[0, "mechanical_wait"], [20_000, "route"], [21_000, "idle"],
    [26_000, "gui"], [26_100, "aim_unverified"], [32_000, "route"]];
  const raw = playback(changes, 33_000);
  expect(raw.interruptions).toMatchObject({ assessment: "review_required", over10000: { count: 2 } });
  const reviewed = playback(changes, 33_000, { reviewedPlay: [
    part(0, 20_000, "necessary_wait", "required furnace batch with no safe overlap"),
    part(20_000, 21_000, "useful", "collected output"),
    part(21_000, 32_000, "idle", "opened the same empty menu", { transition: "transfer" }),
    part(32_000, 33_000, "useful", "resumed cutting"),
  ] });
  expect(reviewed.allGameplay?.over10000).toMatchObject({ count: 1, witnesses: [{ onsetMs: 0 }] });
  expect(reviewed.interruptions?.over10000).toMatchObject({ count: 1, witnesses: [{ onsetMs: 21_000 }] });
});

test("gaze, key presses and brief apparent work cannot split a candidate, even across a response", () => {
  const report = playback([
    [0, "idle"], [1_000, "input_unverified"], [2_000, "aim_unverified"], [3_000, "route"],
    [3_100, "gui"], [3_250, "safety"], [3_300, "blocked"], [7_000, "crack"],
  ], 8_000, { providerSpans: [
    { startNs: ns(2_000), endNs: ns(5_000), terminalObserved: true, purpose: "read" },
    { startNs: ns(4_000), endNs: ns(6_000), terminalObserved: true, purpose: "live", admittedNs: ns(6_500) },
  ] });
  expect(report.allGameplay).toMatchObject({ count: 2, idleMs: 6_700 });
  expect(report.interruptions).toMatchObject({
    initialMs: 7_000, intervals: [{ onsetMs: 0, durationMs: 7_000, pendingOverlapMs: 4_000, transition: "startup" }],
    requests: [{ firstUsefulMs: null }, { dispatchToAdmissionMs: 2_500, nextActivityOnsetMs: 7_000, firstUsefulMs: null }],
  });
});

test("review can verify a short useful act, but cannot attribute it to a pending response", () => {
  const changes: Change[] = [[0, "idle"], [2_000, "gui"], [2_100, "blocked"], [4_100, "route"]];
  const providerSpans = [{ startNs: ns(0), endNs: ns(3_000), terminalObserved: true, admittedNs: ns(3_200) }];
  const reviewedPlay = [
    part(0, 2_000, "idle", "waited at a table"),
    part(2_000, 2_100, "useful", "collected the crafted tool"),
    part(2_100, 4_100, "idle", "waited for the next order"),
    part(4_100, 100_000, "useful", "advanced toward the worksite", { providerIndex: 0 }),
  ];
  expect(playback(changes, 100_000).interruptions?.atLeast500Ms).toMatchObject({ count: 1, meanMs: 4_100 });
  expect(playback(changes, 100_000, { providerSpans, reviewedPlay }).interruptions).toMatchObject({
    assessment: "within_reviewed_limits", firstUsefulMs: 2_000, requests: [{ firstUsefulMs: 4_100 }],
    atLeast500Ms: { count: 2, meanMs: 2_000 },
  });
  const early = reviewedPlay.map((p, i) => ({ ...p, providerIndex: i === 1 ? 0 : undefined }));
  expect(playback(changes, 100_000, { providerSpans, reviewedPlay: early }).interruptions).toMatchObject({
    assessment: "insufficient_evidence", reviewInvalid: true, requests: [{ firstUsefulMs: null }],
  });
});

test("an early grant during ongoing work has no inferred handoff, even on a sealed timeline", () => {
  const providerSpans: ProviderPendingSpan[] = [
    { startNs: ns(-2_000), endNs: ns(1_500), terminalObserved: true, admittedNs: ns(2_000),
      stage: "pre_spawn_goal_only", purpose: "pre_spawn" },
    { startNs: ns(4_000), endNs: ns(5_000), terminalObserved: true, purpose: "read" },
    { startNs: ns(5_500), endNs: ns(7_500), terminalObserved: true, admittedNs: ns(8_000), purpose: "live" },
  ];
  const changes: Change[] = [[0, "route"], [4_000, "idle"], [8_500, "gui"]];
  const raw = playback(changes, 10_000, { providerSpans });
  expect(raw).toMatchObject({
    startupProviderPendingBeforeGameplayMs: 2_000,
    providerOverlap: { pendingGameplayMs: 4_500, usefulOverlapMs: 1_500, idleOverlapMs: 3_000 },
    providerSpans: [{ stage: "pre_spawn_goal_only", purpose: "pre_spawn", admittedMs: 2_000 },
      { purpose: "read" }, { stage: "live_observation", purpose: "live" }],
  });
  expect(raw.interruptions?.requests?.[0]).toMatchObject({
    pendingActivityMs: 1_500, activityAtAdmission: true, firstUsefulMs: null, nextActivityOnsetMs: null,
  });
  const reviewed = playback(changes, 10_000, { providerSpans, reviewedPlay: [
    part(0, 3_000, "defense", "leaving immediate danger"),
    part(3_000, 4_000, "useful", "approached the selected tree", { providerIndex: 0 }),
    part(4_000, 8_500, "idle", "no work during request chain", { transition: "read" }),
    part(8_500, 10_000, "useful", "first crafting transfer", { providerIndex: 2 }),
  ] });
  expect(reviewed.interruptions).toMatchObject({
    defenseMs: 3_000, atLeast500Ms: { count: 1, meanMs: 4_500 },
    requests: [
      { dispatchToAdmissionMs: 4_000, firstUsefulMs: 3_000, dispatchToFirstUsefulMs: 5_000 },
      { dispatchToAdmissionMs: null, firstUsefulMs: null },
      { dispatchToAdmissionMs: 2_500, firstUsefulMs: 8_500, dispatchToFirstUsefulMs: 3_000 },
    ],
  });
  expect(() => JSON.stringify(reviewed)).not.toThrow();
});

test("a disputed furnace wait counts in full until independent review identifies necessary time", () => {
  const changes: Change[] = [[0, "idle"], [1_000, "mechanical_wait"], [111_000, "idle"], [113_000, "gui"]];
  const raw = playback(changes, 120_000);
  expect(raw.interruptions).toMatchObject({
    disputedWaitMs: 110_000, necessaryWaitMs: 0, atLeast500Ms: { count: 1, meanMs: 113_000 },
  });
  const reviewed = playback(changes, 120_000, { reviewedPlay: [
    part(0, 1_000, "avoidable", "late start"),
    part(1_000, 111_000, "necessary_wait", "required batch cooking, no safe concurrent work"),
    part(111_000, 113_000, "avoidable", "late pickup"),
    part(113_000, 120_000, "useful", "collected the ingots"),
  ] });
  expect(reviewed).toMatchObject({
    diagnostic: "threshold_flagged", allGameplay: { longestIdleMs: 113_000 },
    interruptions: { assessment: "within_reviewed_limits", necessaryWaitMs: 110_000, disputedWaitMs: 0,
      avoidableMs: 3_000, atLeast500Ms: { count: 2, meanMs: 1_500, lostFraction: 0.025 } },
  });
});

test("review can reject prolonged shuffling and repeated defense despite continuous native activity", () => {
  const changes: Change[] = [[0, "route"], [5_000, "safety"], [10_000, "gui"]];
  const raw = playback(changes, 120_000);
  expect(raw.interruptions).toMatchObject({ assessment: "review_required", atLeast500Ms: { count: 0, meanMs: null } });
  const reviewed = playback(changes, 120_000, { reviewedPlay: [
    part(0, 4_000, "useful", "new footing"),
    part(4_000, 5_000, "loop", "repeated same two steps"),
    part(5_000, 5_500, "idle", "shield held after threat left"),
    part(5_500, 10_000, "defense", "blocked incoming arrows"),
    part(10_000, 120_000, "useful", "crafting supplies"),
  ] });
  expect(reviewed.interruptions).toMatchObject({
    assessment: "above_limits", loopMs: 1_000, defenseMs: 4_500, meanAboveLimit: false,
    atLeast500Ms: { count: 1, meanMs: 1_500 },
  });
});

test("no pauses have a null mean and zero lost time, excluding only documented unplayable time", () => {
  expect(playback([[0, "gui"]], 15_000, { reviewedPlay: [
    part(0, 5_000, "useful", "loaded furnace"),
    part(5_000, 6_000, "uncontrollable", "client could not accept input"),
    part(6_000, 15_000, "useful", "moved remaining supplies"),
  ] }).interruptions).toMatchObject({
    assessment: "within_reviewed_limits", uncontrollableMs: 1_000, gameplayMs: 14_000,
    atLeast500Ms: { count: 0, meanMs: null, p95Ms: null, lostMs: 0, lostFraction: 0 },
    atLeast1000Ms: { count: 0, meanMs: null, maxMs: null, lostMs: 0, lostFraction: 0 },
  });
});

test("a transfer without control neither dilutes a pause nor earns pending overlap", () => {
  const report = playback([[0, "route"], [1_000, "idle"], [9_000, "route"]], 100_000, {
    providerSpans: [{ startNs: ns(2_000), endNs: ns(8_500), terminalObserved: true }],
    reviewedPlay: [
      part(0, 1_000, "useful", "entered the portal"),
      part(1_000, 3_000, "avoidable", "no progress while portal was still controllable", { transition: "transfer" }),
      part(3_000, 7_000, "uncontrollable", "no controllable player"),
      part(7_000, 9_000, "avoidable", "stood still after control returned"),
      part(9_000, 100_000, "useful", "crossed the shore"),
    ],
  });
  expect(report.interruptions).toMatchObject({
    gameplayMs: 96_000, atLeast500Ms: { count: 1, meanMs: 4_000 }, assessment: "above_limits",
    intervals: [{ transition: "transfer", onsetMs: 1_000, durationMs: 4_000, firstUsefulMs: 9_000,
      uncontrollableMs: 4_000, pendingOverlapMs: 2_500 }],
  });
});

test("unobserved tails, unsampled time and gaps in review prevent a favorable assessment", () => {
  const tail = playback([[0, "route"], [800, "idle"]], 4_000, { sealed: false });
  expect(tail).toMatchObject({
    rightCensored: true, unobservedTailMs: 1_500, diagnostic: "threshold_flagged",
    interruptions: { assessment: "insufficient_evidence", tailMs: 3_200,
      intervals: [{ onsetMs: 800, durationMs: 3_200, rightCensored: true }] },
  });
  const reviewedPlay = [part(0, 4_000, "useful", "approach")];
  const unknown = playback([[0, "route"], [1_000, "unsampled"], [1_500, "route"]], 4_000, { reviewedPlay });
  expect(unknown.interruptions).toMatchObject({ unsampledMs: 500, assessment: "insufficient_evidence" });
  for (const options of [{ reviewedPlay: [part(10, 4_000, "useful", "late")] },
    { reviewedPlay: [part(0, 4_000, "useful", "")] }, { reviewedPlay, input: false },
    { reviewedPlay, providerSpans: [{ startNs: ns(500), endNs: null, terminalObserved: false }] }]) {
    expect(playback([[0, "route"]], 4_000, options).interruptions?.assessment).toBe("insufficient_evidence");
  }
  expect(reviewPauseJournal("", { run: "fixture", runStartedNs: 0n, cutoffNs: ns(0) }).interruptions).toBeNull();
});

test("pooling weights individual pauses, retains missing attempts and never erases a failed run", () => {
  const single = playback([[0, "idle"], [2_000, "route"]], 50_000, { reviewedPlay: [
    part(0, 2_000, "idle", "waiting at spawn"), part(2_000, 50_000, "useful", "crossed the valley"),
  ] });
  expect(poolInterruptions([unevenPauses(600), single.interruptions, null])).toMatchObject({
    attempts: 3, missing: 1, allRunsWithinReviewedLimits: false, gameplayMs: 500_000,
    atLeast500Ms: { count: 21, meanMs: 22_900 / 21, lostFraction: 22_900 / 500_000 },
    atLeast1000Ms: { count: 2, meanMs: 5_750 },
  });
});

test("every long pause survives the report and every rolling pair has the original onset", () => {
  const changes: Change[] = [];
  for (let i = 0; i < 30; i++) changes.push([i * 4_000, "idle"], [i * 4_000 + 3_900, "route"]);
  const evidence = playback(changes, 120_000, { providerSpans: [
    {startNs:ns(0),endNs:ns(120_000),terminalObserved:true}
  ]});
  for (const data of [evidence.allGameplay!,evidence.providerOverlap!.episodes]) {
    expect(data.over3000.count).toBe(30);
    expect(data.over3000.witnesses.map(w => w.startTick)).toEqual(changes.filter((_,i) => i%2===0).map((_,i) => i*2));
    const roll = data.over500In20s;
    expect(roll.violationPairCount).toBe(110);
    expect(roll.qualifyingOnsetsMs).toEqual(Array.from({length:30},(_,i) => i*4_000));
    expect(roll.pairRanges.at(-1)).toEqual([25,29]);
    expect(roll.pairRanges.reduce((n,[first, end]) => n+end-first,0)).toBe(roll.violationPairCount);
  }
});

test("streamed journals can grow through several hours of pulses without hiding a late stall", async () => {
  const dir = await mkdtemp(join(tmpdir(), "pause-review-"));
  const file = join(dir, "native-pause-timeline.tsv");
  try {
    const handle = await open(file, "wx", 0o600);
    const rows = 362_000;
    try {
      await handle.writeFile(`v1\t${basename(dir)}\nstate\t${ns(0)}\t0\troute\n`);
      for (let first = 0; first < rows; first += 1000) {
        let block = "";
        for (let i = first + 1; i <= first + 1000; i++)
          block += `pulse\t${ns(500*i)}\t${10*i}\n`;
        await handle.writeFile(block);
      }
      await handle.writeFile(`state\t${ns(rows*500)}\t${rows*10}\tidle\nend\t${ns(rows*500+9400)}\t${rows*10+188}\tgoal_completed\n`);
      expect((await handle.stat()).size).toBeGreaterThan(10_240_000);
    } finally { await handle.close(); }
    const result = await finalPauseEvidence(dir,{runStartedNs:0n,cutoffNs:ns(rows*500+10000)});
    expect(result).toMatchObject({reason:"goal_completed",rightCensored:false,
      allGameplay:{over3000:{count:1,witnesses:[{startTick:rows*10,durationMs:9400}]}}});
  } finally { await rm(dir,{recursive:true,force:true}); }
});
