import { expect, test } from "bun:test";
import { ContinuityReview } from "../src/agent/continuity-review.ts";

const time = (ms: number) => String(10_000_000_000n + BigInt(ms) * 1_000_000n);

test("account for a 45s loss across handoffs and do not infer progress from key or gaze changes", () => {
  const view = new ContinuityReview();
  view.native("v1\tstandby");
  for (const [ms,state] of [[0,"route"], [2_000,"idle"], [9_000,"input_unverified"],
      [11_000,"aim_unverified"], [19_000,"blocked"], [45_000,"route"]] as const)
    view.native(`state\t${time(ms)}\t${ms/50}\t${state}`);
  view.native(`end\t${time(46_000)}\t920\trunner_stop`);
  view.event({event:"decision_started", request:1, monoNs:time(0)});
  view.event({event:"decision_returned", request:1, monoNs:time(40_000)});
  view.event({event:"decision_started", request:2, monoNs:time(43_500)});
  view.event({event:"decision_returned", request:2, monoNs:time(45_000)});
  view.event({t:"dispatch_options",tick:39,monoNs:time(1950), fastOptions:[],lastBranch:{reason:"unsafe"}});
  view.event({event:"plan_declined",request:1,monoNs:time(40_020),reason:"changed",rationale:"do not print"});
  const result = view.report();
  expect(result).toMatchObject({sealed:true,blockers:1,count:1,meanMs:43000,maxMs:43000,p95Ms:43000,
    episodes:[{tick:40,lastTick:900,atStart:{tick:39,lastBranch:{reason:"unsafe"}},
      overlaps:[{request:1,ms:38000},{request:2,ms:1500}]}]});
  expect(JSON.stringify(result)).not.toContain("do not print");
});

test("capture all occurrences, including the live tail and held safety that needs review", () => {
  const view = new ContinuityReview();
  for (let i=0;i<32;i++) {
    const t=i*12000;
    view.native(`state\t${time(t)}\t${t/50}\tidle`);
    view.native(`state\t${time(t+10000+(i?1:0))}\t${t/50+200}\tsafety`);
  }
  view.native(`state\t${time(400000)}\t8000\tidle`);
  view.native(`pulse\t${time(411000)}\t8220`);
  view.event({monoNs:time(398000),t:"continuity",tick:7960,safety:true,sameRegionMs:14000});
  const result = view.report();
  expect(result.count).toBe(33);
  expect(result.blockers).toBe(32);
  expect(result.sealed).toBeFalse();
  expect(result.episodes.at(-1)?.open).toBeTrue();
  expect(result.regionsForReview).toMatchObject([{safety:true,ms:14000}]);
});
