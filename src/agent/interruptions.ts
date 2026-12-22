import type { ProviderPendingSpan } from "./pause-evidence.ts";

const FLOOR_MS = 500;
const MEAN_LIMIT_MS = 3_000;
const TAIL_LIMIT_MS = 6_000;
export const SINGLE_LIMIT_MS = 10_000;
const LOST_LIMIT = 0.05;
const ms = (ns: bigint) => Number(ns) / 1e6;

type Window = { start: bigint; end: bigint };
const transitions = ["startup", "arrival", "transfer", "respawn", "read", "recovery", "handoff", "other"] as const;
type Transition = typeof transitions[number];
const dispositions = ["useful", "defense", "necessary_wait", "uncontrollable", "idle", "avoidable",
  "disputed_wait", "loop", "unknown"] as const;

/** Independent, consecutive 1× review on the native clock. Cite the physical
 * evidence and purpose for each decision, including why no useful concurrent
 * action was possible during a necessary wait. Omit the review if unavailable.
 */
export interface ReviewedPlay {
  startNs: bigint;
  endNs: bigint;
  disposition: typeof dispositions[number];
  evidence: string;
  transition?: Transition;
  /** Only on the first useful act attributable to this accepted request. */
  providerIndex?: number;
}

type Part = Window & {
  kind: ReviewedPlay["disposition"] | "activity";
  transition?: Transition;
};
type Gap = {
  onsetMs: number;
  durationMs: number;
  pendingOverlapMs: number | null;
  transition: Transition;
  uncontrollableMs?: number;
  firstUsefulMs?: number | null;
  rightCensored?: true;
};
interface Timeline {
  segments: readonly (Window & { state: string })[];
  activity: ReadonlySet<string>;
  sealed: boolean;
  firstInput?: bigint;
  provider: readonly Window[] | null;
  spans?: readonly ProviderPendingSpan[];
  review?: readonly ReviewedPlay[];
}

function reviewedParts(review: readonly ReviewedPlay[], spans: readonly ProviderPendingSpan[], first: bigint, last: bigint) {
  const parts: Part[] = [];
  const linked = new Map<number, bigint>();
  let next = first;
  for (const { startNs: start, endNs: end, disposition: kind, evidence, transition, providerIndex } of review) {
    if (start !== next || end <= start || end > last || !dispositions.includes(kind) ||
        typeof evidence !== "string" || !evidence.trim() || (transition && !transitions.includes(transition))) return null;
    if (providerIndex !== undefined) {
      const call = spans[providerIndex];
      if (!call?.terminalObserved || call.admittedNs === undefined || call.endNs === null || start < call.endNs ||
          linked.has(providerIndex) || (kind !== "useful" && kind !== "defense")) return null;
      linked.set(providerIndex, start);
    }
    parts.push({ start, end, kind, transition });
    next = end;
  }
  return next === last ? { parts, linked } : null;
}

// The actor records motion, reflexes, mining and GUI activity. None proves
// relevance. Keep brief isolated bursts inside the surrounding review window.
// Only independent review can credit a real short act or reject a long shuffle.
function nativeParts({ segments, activity }: Timeline) {
  const parts: Part[] = [];
  for (const { start, end, state } of segments) {
    const kind = activity.has(state) ? "activity" : state === "mechanical_wait" ? "disputed_wait"
      : state === "unsampled" ? "unknown" : "idle";
    const previous = parts.at(-1);
    if (previous?.kind === kind) previous.end = end;
    else parts.push({ start, end, kind });
  }
  for (let i = 1; i < parts.length - 1; i++) {
    const part = parts[i]!;
    if (part.kind === "activity" && ms(part.end - part.start) < FLOOR_MS) part.kind = "idle";
  }
  return parts;
}

// Half-open disjoint intervals. Prefix sums keep per-request and per-pause
// overlap independent of provider latency and the number of journal entries.
function index(windows: readonly Window[]) {
  const prefix = [0n];
  for (const w of windows) prefix.push(prefix.at(-1)! + w.end - w.start);
  function atOrAfter(t: bigint) {
    let lo = 0, hi = windows.length;
    while (lo < hi) {
      const mid = (lo + hi) >>> 1;
      if (windows[mid]!.end <= t) lo = mid + 1;
      else hi = mid;
    }
    return lo;
  }
  function before(t: bigint) {
    const i = atOrAfter(t), w = windows[i];
    return prefix[i]! + (w && w.start < t ? t - w.start : 0n);
  }
  return {
    overlap: (start: bigint, end: bigint) => ms(before(end) - before(start)),
    next: (t: bigint) => windows[atOrAfter(t)],
  };
}

function distribution(sorted: readonly number[], gameplayMs: number, floorMs: number) {
  const values = sorted.filter(duration => duration >= floorMs);
  const count = values.length;
  const rank = (p: number) => values[Math.ceil(count * p / 100) - 1] ?? null;
  const lostMs = values.reduce((sum, duration) => sum + Math.round(duration * 1e6), 0) / 1e6;
  return {
    floorMs, count, meanMs: count ? lostMs / count : null, medianMs: rank(50), p90Ms: rank(90),
    p95Ms: rank(95), maxMs: rank(100), lostMs, lostFraction: gameplayMs ? lostMs / gameplayMs : null,
    over3000: values.filter(d => d > MEAN_LIMIT_MS).length, over6000: values.filter(d => d > TAIL_LIMIT_MS).length,
  };
}

function summarize(intervals: readonly Gap[], gameplayMs: number) {
  const durations = intervals.map(g => g.durationMs).sort((a, b) => a - b);
  const atLeast500Ms = distribution(durations, gameplayMs, FLOOR_MS);
  const atLeast1000Ms = distribution(durations, gameplayMs, 1_000);
  const byTransition = Object.fromEntries([...new Set(intervals.map(g => g.transition))].map(transition => {
    const times = intervals.filter(g => g.transition === transition).map(g => g.durationMs).sort((a, b) => a - b);
    return [transition, { atLeast500Ms: distribution(times, gameplayMs, FLOOR_MS),
      atLeast1000Ms: distribution(times, gameplayMs, 1_000) }];
  }));
  return {
    atLeast500Ms, atLeast1000Ms, byTransition,
    meanAboveTarget: [atLeast500Ms, atLeast1000Ms].some(d => (d.meanMs ?? 0) > 2_000),
    meanAboveLimit: [atLeast500Ms, atLeast1000Ms].some(d => (d.meanMs ?? 0) > MEAN_LIMIT_MS),
    tailAboveLimit: (atLeast500Ms.p95Ms ?? 0) > TAIL_LIMIT_MS,
    singleAboveLimit: (atLeast500Ms.maxMs ?? 0) > SINGLE_LIMIT_MS,
    lostAboveLimit: (atLeast500Ms.lostFraction ?? 0) > LOST_LIMIT,
  };
}

export function interruptionEvidence(input: Timeline) {
  const { segments, sealed, provider, spans, review } = input;
  const first = segments[0]!.start, last = segments.at(-1)!.end;
  const reviewed = review && reviewedParts(review, spans ?? [], first, last);
  const parts = reviewed?.parts ?? nativeParts(input);
  const activity = index(parts.filter(p => p.kind === "activity" || p.kind === "useful" || p.kind === "defense"));
  const firstActivity = activity.next(first);
  const pending = provider && index(provider);
  const total = (kind: Part["kind"]) => ms(parts.reduce((sum, p) => p.kind === kind ? sum + p.end - p.start : sum, 0n));
  const unsampledMs = ms(segments.reduce((sum, s) => s.state === "unsampled" ? sum + s.end - s.start : sum, 0n));
  const uncontrollableMs = total("uncontrollable");
  const gameplayMs = ms(last - first) - uncontrollableMs;
  const intervals: Gap[] = [];
  let start: bigint | undefined, transition: Transition | undefined;
  let subFloorMs = 0, subFloorCount = 0, initialMs = 0, tailMs = 0;
  let avoidableMs = 0, longAvoidable = false, unclassifiedOver3000 = 0;
  let initial = true, excluded = 0n, excludedPendingMs = 0;
  function finish(end: bigint) {
    if (start === undefined) return;
    const durationMs = ms(end - start - excluded);
    if (initial) initialMs = durationMs;
    if (end === last) tailMs = durationMs;
    if (durationMs >= FLOOR_MS) {
      const resumed = activity.next(end);
      intervals.push({
        onsetMs: ms(start - first), durationMs,
        pendingOverlapMs: pending ? pending.overlap(start, end) - excludedPendingMs : null,
        transition: initial ? "startup" : transition ?? "other",
        ...(reviewed ? { firstUsefulMs: resumed ? ms(resumed.start - first) : null } : {}),
        ...(excluded ? { uncontrollableMs: ms(excluded) } : {}),
        ...(end === last ? { rightCensored: true } : {}),
      });
      if (avoidableMs > TAIL_LIMIT_MS) longAvoidable = true;
      if (durationMs > MEAN_LIMIT_MS && !initial && !transition) unclassifiedOver3000++;
    } else {
      subFloorMs += durationMs;
      subFloorCount++;
    }
    start = undefined;
    transition = undefined;
    excluded = 0n;
    excludedPendingMs = avoidableMs = 0;
  }
  for (const p of parts) {
    if (p.kind === "uncontrollable") {
      // Excluded wall time is not a new act. Never give it a chance to split
      // a delay into two shorter pauses or claim transport overlap twice.
      if (start !== undefined) {
        excluded += p.end - p.start;
        excludedPendingMs += pending?.overlap(p.start, p.end) ?? 0;
      }
    } else if (p.kind === "useful" || p.kind === "activity" || p.kind === "defense" || p.kind === "necessary_wait") {
      finish(p.start);
      initial = false;
    } else {
      start ??= p.start;
      transition ??= p.transition;
      if (p.kind === "avoidable") avoidableMs += ms(p.end - p.start);
    }
  }
  finish(last);

  const invalidAdmission = spans?.some(s => s.admittedNs !== undefined &&
    (!s.terminalObserved || s.endNs === null || s.admittedNs < s.endNs)) ?? false;
  const requests = spans?.map((call, providerIndex) => {
    const admitted = call.admittedNs;
    const next = admitted === undefined ? undefined : activity.next(admitted);
    const linked = reviewed?.linked.get(providerIndex);
    // A grant can arrive while a different job is still running. Neither its
    // acknowledgment nor a later arbitrary key press identifies the handoff.
    return {
      providerIndex,
      pendingActivityMs: call.endNs === null || !pending ? null : activity.overlap(call.startNs, call.endNs),
      dispatchToAdmissionMs: admitted === undefined ? null : ms(admitted - call.startNs),
      activityAtAdmission: admitted === undefined || admitted < first || admitted >= last ? null
        : !!next && next.start < admitted,
      nextActivityOnsetMs: next && admitted !== undefined && next.start >= admitted ? ms(next.start - first) : null,
      firstUsefulMs: linked === undefined ? null : ms(linked - first),
      dispatchToFirstUsefulMs: linked === undefined ? null : ms(linked - call.startNs),
    };
  }) ?? null;
  const summary = summarize(intervals, gameplayMs);
  const witnesses = intervals.filter(g => g.durationMs > SINGLE_LIMIT_MS);
  const loopMs = total("loop"), disputedWaitMs = total("disputed_wait"), unknownMs = total("unknown");
  const incomplete = !sealed || !gameplayMs || input.firstInput === undefined || unsampledMs > 0 ||
    unknownMs > 0 || !provider || invalidAdmission || reviewed === null;
  const aboveLimits = longAvoidable || loopMs > 0 || summary.meanAboveLimit ||
    summary.singleAboveLimit || summary.tailAboveLimit || summary.lostAboveLimit;
  return {
    source: reviewed ? "independent_review" : "native_candidates",
    assessment: incomplete ? "insufficient_evidence" : !reviewed || disputedWaitMs || unclassifiedOver3000 ? "review_required"
      : aboveLimits ? "above_limits" : "within_reviewed_limits",
    reviewInvalid: reviewed === null, invalidAdmission, unclassifiedOver3000,
    gameplayMs, uncontrollableMs, unsampledMs, unknownMs,
    firstActivityMs: firstActivity ? ms(firstActivity.start - first) : null,
    firstUsefulMs: reviewed && firstActivity ? ms(firstActivity.start - first) : null,
    initialMs, tailMs, subFloorMs, subFloorCount, activityMs: activity.overlap(first, last),
    necessaryWaitMs: total("necessary_wait"), disputedWaitMs, defenseMs: total("defense"), loopMs,
    avoidableMs: total("avoidable"), longAvoidable, ...summary, intervals, requests,
    over10000: { count: witnesses.length, witnesses },
  };
}

/** Pool individual pauses, never run means. Missing attempts and individual
 * violations remain visible even if the combined distribution looks good. */
export function poolInterruptions(runs: readonly (ReturnType<typeof interruptionEvidence> | null)[]) {
  const gameplayMs = runs.reduce((sum, run) => sum + (run?.gameplayMs ?? 0), 0);
  return {
    attempts: runs.length, gameplayMs,
    missing: runs.filter(run => !run).length,
    allRunsWithinReviewedLimits: runs.length > 0 && runs.every(run => run?.assessment === "within_reviewed_limits"),
    ...summarize(runs.flatMap(run => run?.intervals ?? []), gameplayMs),
  };
}
