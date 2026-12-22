import { expect, test } from "bun:test";
import { mkdtemp, readFile, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { assertLaunchMemory, darwinMemory, launchMemory, parseMemory, watchMemory,
  MEMORY_BUSY, MEMORY_UNAVAILABLE, type MemorySample } from "../src/agent/memory-pressure.ts";
import { modelStopChannel } from "../src/agent/run.ts";
import { MODEL_STOP } from "../src/agent/world-memory.ts";
import { closedModelStop, savingModelStop } from "../src/server/reconnect.ts";
import { modelStopNotice } from "../src/shared/model-stop.ts";

const good: MemorySample = {availableMiB: 10*1024, reserveMiB:4096, some:0, full:0};
function system(available: number, some=0, full=0) {
  return parseMemory("MemTotal:       33554432 kB\nMemFree:          10000 kB\nMemAvailable:   " +
    available*1024 + " kB\nSwapFree:          0 kB\n",
    "some avg10=" + some + " avg60=2.1 avg300=0.1 total=11\nfull avg10=" + full + " avg60=0 avg300=0 total=1\n")!;
}

test("Darwin admission consumes a read-only system percentage, independent of page size", () => {
  const total = 16 * 1024 ** 3;
  const sample = (p: string) => darwinMemory("Host summary\nSystem-wide memory free percentage: " + p + "%\n", total);
  expect(sample("50")).toEqual({availableMiB:8192,reserveMiB:2048});
  expect(launchMemory(sample("50")).ready).toBeTrue();
  expect(launchMemory(sample("40")).ready).toBeFalse();
  expect(sample("0")?.availableMiB).toBe(0);
  for (const p of ["", "101", "-1", "unknown", "5.5"]) expect(sample(p)).toBeUndefined();
  expect(darwinMemory("Pages free: 20",total)).toBeUndefined();
});

test("launch checks available RAM plus pressure before opening a client or contacting the model", () => {
  expect(system(10*1024)).toEqual(good);
  expect(launchMemory(system(9216)).ready).toBe(true);
  for (const bad of [system(9215), system(987,42.64,35.86), system(12000,5), system(12000,2,1)]) {
    expect(launchMemory(bad).ready).toBe(false);
    expect(() => assertLaunchMemory(()=>bad)).toThrow(MEMORY_BUSY);
  }
  expect(launchMemory(undefined).ready).toBe(false);
  expect(()=>assertLaunchMemory(()=>undefined)).toThrow(MEMORY_UNAVAILABLE);
  const optional = parseMemory("MemTotal: 8388608 kB\nMemAvailable: 7864320 kB\n");
  expect(optional?.reserveMiB).toBe(2048);
  expect(launchMemory(optional).ready).toBe(true);
  for (const meminfo of ["", "MemAvailable: 1 kB", "MemTotal: 200 kB\nMemAvailable: 400 kB",
    "MemTotal: 200 kB\nMemAvailable: -1 kB"]) expect(parseMemory(meminfo)).toBeUndefined();
});

test("a cache dip recovers, sustained pressure stops once, and a stopped run never restarts", () => {
  const stops: string[] = [];
  let sample = good;
  const controller = new AbortController();
  const check = watchMemory(controller.signal, reason=>stops.push(reason),()=>sample);
  sample=system(3800); check();
  sample=good; check();
  sample=system(3800); check();
  expect(stops).toHaveLength(0);
  check();
  sample=good; check();
  sample=system(400); check();
  expect(stops).toEqual(["reserve"]);
  const owner = new AbortController();
  sample=good;
  const cancelled=watchMemory(owner.signal,()=>stops.push("late"),()=>sample);
  owner.abort();
  sample=system(40); cancelled();
  expect(stops).toHaveLength(1);
});

test("the pressure guard fails closed on a persistent loss of memory telemetry", () => {
  let reason = "";
  let sample: MemorySample | undefined;
  const check = watchMemory(new AbortController().signal, r=>reason=r, ()=>sample);
  check();
  sample=good; check();
  sample=undefined; check(); check();
  expect(reason).toBe("");
  check();
  expect(reason).toBe("unavailable");
});

test("critical memory enters the regular save path and the desktop waits for evidence", async () => {
  const dir = await mkdtemp(join(tmpdir(),"memory-stop-"));
  try {
    for (const [trigger,critical] of [["reserve",system(2500)],["pressure",system(5200,4,2)]] as const) {
      const owner = new AbortController();
      const channel=modelStopChannel(dir,owner.signal,(state)=>owner.abort(state));
      const stops:string[]=[];
      let sample=good;
      const check=watchMemory(owner.signal, reason=>{
        stops.push(reason);
        channel.onFailure("Low system memory.", "memory");
      },()=>sample);
      sample=critical; check(); check();
      expect(stops).toEqual([trigger]);
      expect(owner.signal.reason).toBe("interrupted");
      const closed = await channel.result(true);
      const during = savingModelStop(JSON.parse(await readFile(join(dir,MODEL_STOP),"utf8")))!;
      expect(during).toMatchObject({kind:"memory",stage:"saving",serverSaved:false,reconnectable:false});
      expect(modelStopNotice(during).detail).toContain("Saving");
      const desktop = await closedModelStop(dir,"test",closed);
      expect(desktop).toMatchObject({stage:"saved",serverSaved:true,reconnectable:false});
      expect(modelStopNotice(desktop!).detail).toContain("World saved");
      expect(modelStopNotice((await closedModelStop(dir,"test",await channel.result(false)))!).detail)
        .toContain("Could not confirm");
    }
  } finally { await rm(dir,{recursive:true,force:true}); }
});
