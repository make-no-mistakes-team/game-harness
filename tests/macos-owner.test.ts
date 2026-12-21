import { expect, test } from "bun:test";
import { Database } from "bun:sqlite";
import { cp, mkdir, mkdtemp, readFile, realpath, rm, symlink, writeFile } from "node:fs/promises";
import { existsSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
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
test.skipIf(process.platform !== "darwin")("backend death after agent_ready drains the Mac run and leaves the CLI lane alive", async () => {
  const root = await mkdtemp(join(await realpath(tmpdir()), "desktop-owner-"));
  const project = join(import.meta.dir, "..");
  const live = join(root, "local/survival-agent");
  const runs = join(live, "runs");
  const env = { PATH: toolPath, HOME: root, JAVA_HOME: root };
  let parent, cli;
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
        console.log("ThreadedAnvilChunkStorage: All dimensions are saved");
        process.exit(0);
      });
    `, { mode: 0o700 });
    await writeFile(join(root, "client.ts"), `
      import { open, access, writeFile } from "node:fs/promises";
      import { dirname, basename, join } from "node:path";
      import { osMonotonicNs } from "./src/agent/paths.ts";
      const [pipe, dir, goal] = process.argv.slice(2);
      const output = await open(pipe, "w");
      await writeFile(join(dirname(pipe), "start"), String(osMonotonicNs()));
      const frame = Buffer.alloc(1280*720*4);
      await output.writeFile(frame);
      await writeFile(join(dir, "progress.json"), JSON.stringify({
        goal, tick: 1, status: "playing", alive: true, health: 20, x: 1, y: 1, z: 1, won: false, inventory: {},
      }));
      for (let i=0; i<500; i++) {
        if (await access(join(dir, "runner-stop-"+basename(dir))).then(()=>true,()=>false)) {
          await output.close();
          process.exit(0);
        }
        await output.writeFile(frame);
        await Bun.sleep(33);
      }
      process.exit(2);
    `);
    await writeFile(join(root, "src/minecraft/client.ts"), `
      MinecraftClient.prototype.stageAgentArtifact = async () => "a".repeat(64);
      MinecraftClient.prototype.launchAgent = async config => {
        const child = spawn(process.execPath, ["client.ts", config.framePipe, config.evidenceDir, config.goal],
          { detached: true, stdio: "ignore" });
        const closed = new Promise(resolve => child.once("close", (code, signal) => resolve({code,signal})));
        return { child, closed, diagnostics: new Set() };
      };
    `, { flag: "a" });
    await writeFile(join(root, "backend.ts"), `
      import { SurvivalAgent } from "./src/server/survival-agent.ts";
      const manager = new SurvivalAgent(process.cwd(), process.cwd()+"/local/runtime");
      manager.prerequisites = async () => ({kind:"mac", ffmpeg: Bun.which("ffmpeg")});
      manager.start({goal:"diamond_pickaxe",strategy:"deterministic"});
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
    parent.kill("SIGKILL");
    await parent.exited;
    const outcome = await until(async () => {
      const file = join(primary, "outcome.json");
      if (existsSync(file)) return JSON.parse(await readFile(file, "utf8"));
    });
    expect(outcome).toMatchObject({ status: "interrupted", reason: "The desktop backend exited.",
      exits: { server: { code: 0 }, client: { code: 0 }, recorder: { code: 0 } } });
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
    await rm(root, { recursive: true, force: true });
  }
}, 45000);
