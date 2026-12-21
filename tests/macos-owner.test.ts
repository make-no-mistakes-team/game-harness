import { expect, test } from "bun:test";
import { Database } from "bun:sqlite";
import { cp, mkdir, mkdtemp, readFile, realpath, rename, rm, symlink, writeFile } from "node:fs/promises";
import { existsSync } from "node:fs";
import { tmpdir } from "node:os";
import { basename, dirname, join } from "node:path";
import { RunHistory } from "../src/server/history.ts";
import { readOrdinaryLiveRun, requestOperatorStop } from "../src/agent/operator-stop.ts";
import { toolPath } from "../src/agent/platform.ts";

async function until<T>(probe: () => Promise<T | undefined>) {
  for (let i = 0; i < 200; i++) {
    const value = await probe();
    if (value !== undefined) return value;
    await Bun.sleep(50);
  }
  throw new Error("Timed out waiting for ownership fixture");
}

// Use an isolated copy of the real desktop manager and runner. Substitute
// only the external Minecraft endpoints and installation prerequisites.
// No game, account, network access or real world is involved.
for (const scenario of ["backend death", "capture displacement", "extra file on win", "stalled recorder", "stall at win", "recovered before win"] as const)
test.skipIf(process.platform !== "darwin")(`Mac supervision after agent_ready: ${scenario} leaves the other lane alive`, async () => {
  const root = await mkdtemp(join(await realpath(tmpdir()), "desktop-owner-"));
  const project = join(import.meta.dir, "..");
  const live = join(root, "local/survival-agent");
  const runs = join(live, "runs");
  const env = { PATH: toolPath, HOME: root, JAVA_HOME: root };
  let parent, cli;
  const preserved: string[] = [];
  try {
    await cp(join(project, "src"), join(root, "src"), { recursive: true });
    await symlink(join(project, "node_modules"), join(root, "node_modules"), "dir");
    for (const dir of ["bin", "mod/src/main/resources", "mod/build/libs", "local/runtime/minecraft"])
      await mkdir(join(root, dir), { mode: 0o700, recursive: true });
    await cp(join(project, "mod/src/main/resources/fabric.mod.json"), join(root, "mod/src/main/resources/fabric.mod.json"));
    await writeFile(join(root, "mod/build/libs/survival-agent-1.0.jar"), "fixture");
    await writeFile(join(root, "local/runtime/minecraft/server-1.21.4.jar"), "fixture");
    await writeFile(join(root, "local/runtime/provisioning-consent.json"), JSON.stringify({
      eulaAccepted: true, minecraftVersion: "1.21.4", eulaUrl: "https://www.minecraft.net/en-us/eula",
    }));
    await writeFile(join(root, "bin/java"), `#!${process.execPath}
      setTimeout(() => process.exit(2), 20000).unref();
      console.log('Done (1.0s)! For help, type "help"');
      process.stdin.once("data", async bytes => {
        if (bytes.toString() !== "stop\\n") process.exit(1);
        await Bun.write("save-receipt", "saved");
        await Bun.write("world/stats/00000000-0000-4000-8000-000000000001.json", JSON.stringify({ stats: {
          "minecraft:mined": { "minecraft:diamond_ore": 3 }, "minecraft:picked_up": { "minecraft:diamond": 3 },
          "minecraft:crafted": { "minecraft:diamond_pickaxe": 1 },
        } }));
        console.log("ThreadedAnvilChunkStorage: All dimensions are saved");
        process.exit(0);
      });
    `, { mode: 0o700 });
    await writeFile(join(root, "client.ts"), `
      import { open, access, writeFile, rename } from "node:fs/promises";
      import { writeSync, constants, existsSync } from "node:fs";
      import { basename, join } from "node:path";
      import { osMonotonicNs } from "./src/agent/paths.ts";
      const [dir, goal] = process.argv.slice(2);
      const output = await open("/dev/fd/3", constants.O_WRONLY);
      const start = osMonotonicNs();
      writeSync(4, String(start));
      const frame = Buffer.alloc(1280*720*4);
      await output.writeFile(frame);
      const report = async (tick, won) => {
        await writeFile(join(dir, "new-progress"), JSON.stringify({
          goal, tick, status: "playing", alive: true, health: 20, x: 1, y: 1, z: 1, won,
          inventory: won ? { ["minecraft:" + goal]: 1 } : {},
        }));
        await rename(join(dir, "new-progress"), join(dir, "progress.json"));
      };
      await report(1, false);
      let tick = 1;
      setInterval(() => report(++tick, existsSync(join(dir, "win"))), 150).unref();
      for (let i=0; i<500; i++) {
        if (await access(join(dir, "runner-stop-"+basename(dir))).then(()=>true,()=>false)) {
          await output.close();
          process.exit(0);
        }
        // Match the native writer's uptime grid, including catch-up after a brief pause.
        const remaining = start + BigInt(i + 1) * 1_000_000_000n / 30n - osMonotonicNs();
        if (remaining > 0) await Bun.sleep(Number(remaining) / 1e6);
        await output.writeFile(frame);
      }
      process.exit(2);
    `);
    await writeFile(join(root, "src/minecraft/client.ts"), `
      MinecraftClient.prototype.stageAgentArtifact = async () => "a".repeat(64);
      MinecraftClient.prototype.launchAgent = async config => {
        const child = spawn(process.execPath, ["client.ts", config.evidenceDir, config.goal],
          { detached: true, stdio: ["ignore", "ignore", "inherit", ...config.frameDescriptors] });
        const closed = new Promise(resolve => child.once("close", (code, signal) => resolve({code,signal})));
        return { child, closed, diagnostics: new Set() };
      };
    `, { flag: "a" });
    if (scenario === "stalled recorder" || scenario === "stall at win" || scenario === "recovered before win") {
      await writeFile(join(root, "src/agent/mac-capture.ts"), `
        // Keep the encoder alive with the input open but stop consuming bytes.
        const original = macCapture;
        macCapture = async () => {
          const source = await original();
          const launch = source.startRecorder.bind(source);
          source.startRecorder = (...args) => {
            const child = launch(...args);
            const dir = args[2];
            const check = setInterval(async () => {
              if (await Bun.file(path.join(dir, "runner-stop-" + path.basename(dir))).exists() ||
                  await Bun.file(path.join(dir, "resume")).exists()) {
                child.kill("SIGCONT");
                clearInterval(check);
              } else if (await Bun.file(path.join(dir, "stall")).exists()) {
                child.kill("SIGSTOP");
                await Bun.write(path.join(dir, "paused"), "");
              }
            }, 50);
            child.once("close", () => clearInterval(check));
            return child;
          };
          return source;
        };
      `, { flag: "a" });
    }
    await writeFile(join(root, "backend.ts"), `
      import { SurvivalAgent } from "./src/server/survival-agent.ts";
      const manager = new SurvivalAgent(process.cwd(), process.cwd()+"/local/runtime");
      manager.prerequisites = async () => ({kind:"mac", ffmpeg: Bun.which("ffmpeg")});
      manager.start({goal:"diamond_pickaxe",strategy:"deterministic"});
      while (manager.busy()) {
        if (await Bun.file("close-desktop").exists()) await manager.close();
        await Bun.sleep(50);
      }
      await Bun.write("desktop-result", JSON.stringify(manager.snapshot()));
    `);
    parent = Bun.spawn([process.execPath, "backend.ts"], { cwd: root, env, stdout: "ignore", stderr: "inherit" });
    const ready = async (slot: "primary" | "parallel") => until(async () => {
      const current = await readOrdinaryLiveRun(live, slot);
      if (!current) return;
      const path = join(runs, current.run);
      const records = await readFile(join(path, "history.jsonl"), "utf8").catch(() => "");
      if (records.includes('"agent_ready"')) return path;
    });
    const primary = await ready("primary");
    cli = Bun.spawn([process.execPath, "src/agent/run.ts", "--parallel-world", "diamond"], {
      cwd: root, env, stdin: "ignore", stdout: "ignore", stderr: "inherit",
    });
    const parallel = await ready("parallel");
    const primarySource = (await readOrdinaryLiveRun(live, "primary"))!;
    const captureDir = dirname(primarySource.authority);
    expect(captureDir).toMatch(/^\/tmp\/gameharness-frames-[A-Za-z0-9]+$/);
    if (scenario === "backend death") {
      parent.kill("SIGKILL");
      await parent.exited;
    } else if (scenario === "capture displacement") {
      await rename(captureDir, captureDir + "-original");
      preserved.push(captureDir + "-original");
      await mkdir(captureDir, { mode: 0o700 });
      preserved.push(captureDir);
      await writeFile(join(captureDir, "sentinel"), "unrelated");
      expect(await requestOperatorStop(live, { run: primarySource.run })).toBeNull();
      expect(await requestOperatorStop(live, { display: primarySource.display, authority: primarySource.authority })).toBeNull();
      await writeFile(join(root, "close-desktop"), "");
    } else if (scenario === "extra file on win") {
      preserved.push(captureDir);
      await writeFile(join(captureDir, "sentinel"), "unrelated");
      await writeFile(join(primary, "win"), "");
    } else {
      await writeFile(join(primary, "stall"), "");
      if (scenario !== "stalled recorder") {
        await until(async () => existsSync(join(primary, "paused")) || undefined);
        await Bun.sleep(800);
        if (scenario === "recovered before win") {
          await writeFile(join(primary, "resume"), "");
          await Bun.sleep(800);
        }
        await writeFile(join(primary, "win"), "");
      }
    }
    const outcome = await until(async () => {
      const file = join(primary, "outcome.json");
      if (existsSync(file)) return JSON.parse(await readFile(file, "utf8"));
    });
    if (scenario === "backend death") {
      expect(outcome).toMatchObject({ status: "interrupted", reason: "The desktop backend exited." });
    } else {
      const result = await until(async () => {
        const file = join(root, "desktop-result");
        if (existsSync(file)) return JSON.parse(await readFile(file, "utf8"));
      });
      if (scenario === "extra file on win" || scenario === "recovered before win") {
        expect(outcome.status).toBe("won");
        expect(outcome.recordingCoverage.coversClaim).toBe(true);
        // The end card requires a zero runner exit as well as a verified outcome.
        expect(result).toMatchObject({ phase: "ended", result: "won", won: true });
        expect((await new RunHistory(root).replay(basename(primary))).run).toMatchObject({ result: "won", won: true });
      } else if (scenario === "stall at win") {
        expect(outcome.status).toBe("recorder_exit");
        expect(outcome.verification.verified).toBe(true);
        expect(outcome.benchmark.confirmed).toBe(false);
        expect(outcome.recordingCoverage.coversClaim).toBe(false);
        expect(outcome.recordingBytes).toBeGreaterThan(0);
        expect(result).toMatchObject({ phase: "ended", result: "recorder_exit", won: false });
        expect((await new RunHistory(root).replay(basename(primary))).run.result).toBe("recorder_exit");
      } else {
        expect(result).toMatchObject({ phase: "ended", result: "recorder_exit", won: false });
        expect(outcome.reason).toContain(scenario === "capture displacement" ? "lost ownership" : "stopped advancing");
      }
      if (preserved.length) expect(await readFile(join(captureDir, "sentinel"), "utf8")).toBe("unrelated");
    }
    expect(outcome.exits.server.code).toBe(0);
    if (scenario !== "stalled recorder") {
      expect(outcome.exits.client.code).toBe(0);
      expect(outcome.exits.recorder.code).toBe(0);
    } else expect(outcome.progress.tick).toBeGreaterThan(10);
    expect(await readFile(join(primary, "server/save-receipt"), "utf8")).toBe("saved");
    expect(await readFile(join(primary, "history.jsonl"), "utf8")).toContain('"dimensionsSaved":true');
    const lock = new Database(join(root, "local/survival-pilot/owner.sqlite"));
    try {
      await until(async () => {
        try { lock.exec("PRAGMA busy_timeout=0; BEGIN IMMEDIATE; ROLLBACK"); return true; }
        catch { return; }
      });
    } finally { lock.close(); }
    expect(cli.exitCode).toBeNull();
    expect(existsSync(join(parallel, "outcome.json"))).toBe(false);
    const source = await readOrdinaryLiveRun(live, "parallel");
    expect(await requestOperatorStop(live, { run: source!.run })).toBe(source!.run);
    await cli.exited;
    expect(JSON.parse(await readFile(join(parallel, "outcome.json"), "utf8")).operatorStop.serverSaved).toBe(true);
  } finally {
    for (const child of [parent, cli]) {
      if (child?.exitCode === null && !child.signalCode) child.kill();
      if (child) await child.exited;
    }
    for (const dir of preserved) await rm(dir, { recursive: true, force: true });
    await rm(root, { recursive: true, force: true });
  }
}, 45000);
