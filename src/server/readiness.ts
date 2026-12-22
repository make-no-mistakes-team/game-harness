import { Database } from "bun:sqlite";
import { execFile } from "node:child_process";
import { constants, existsSync } from "node:fs";
import { access, readFile } from "node:fs/promises";
import { macRecorderProblem } from "../agent/recorder-tools.ts";
import { captureTools, minecraftHome, minecraftVersion, toolPath } from "../agent/platform.ts";
import path from "node:path";
import { promisify } from "node:util";
import { launchMemory, systemMemory } from "../agent/memory-pressure.ts";
import { requireModelActorWire } from "../minecraft/mod-artifact.ts";
import type { SurvivalReadiness } from "../shared/gui.ts";

const inspect = promisify(execFile);
const readable = (file: string) => access(file, constants.R_OK).then(() => true, () => false);
export function laneBusy(root: string, ownActive = false): boolean {
  const directory = path.join(root, "local/survival-pilot");
  for (const [lane, file] of [["survival", "owner.sqlite"], ["diagnostic", "diagnostic-owner.sqlite"]] as const) {
    if (lane === "survival" && ownActive || !existsSync(path.join(directory, file))) continue;
    let db;
    try { db = new Database(path.join(directory, file), { readwrite: true }); db.exec("PRAGMA busy_timeout=0; BEGIN IMMEDIATE; ROLLBACK;"); }
    catch { return true; }
    finally { db?.close(); }
  }
  const ledger = path.join(directory, "admission.sqlite");
  if (!existsSync(ledger)) return false;
  let db;
  try {
    db = new Database(ledger, { readonly: true });
    const state = db.query<{ survival: number; diagnostic: number }, []>("SELECT survival, diagnostic FROM reservations WHERE id=1").get();
    return !!state && ((!ownActive && state.survival > 0) || state.diagnostic > 0);
  } catch { return true; }
  finally { db?.close(); }
}
export async function eulaAccepted(root: string, directory: string) {
  for (const dir of new Set([directory, path.join(root, "local/runtime")])) {
    const value = await readFile(path.join(dir, "provisioning-consent.json"), "utf8").then(text => JSON.parse(text)).catch(() => null);
    if (value?.eulaAccepted === true && value.minecraftVersion === "1.21.4" && value.eulaUrl === "https://www.minecraft.net/en-us/eula") return true;
  }
  return false;
}
export class Readiness {
  private cached: { until: number; task: Promise<SurvivalReadiness["checks"]> } | null = null;
  constructor(private readonly root: string, private readonly directory: string) {}
  private probes() {
    if (this.cached && this.cached.until > Date.now()) return this.cached.task;
    const task = (async () => {
      const tools = captureTools();
      const java21 = "/usr/lib/jvm/java-21-openjdk-amd64/bin/java";
      const java = process.env.JAVA_HOME ? path.resolve(process.env.JAVA_HOME, "bin/java") : await readable(java21) ? java21 : Bun.which("java", { PATH: toolPath });
      const output = async (command: string | null | undefined, args: string[]) => command ? inspect(command, args, { timeout: 5000, maxBuffer: 1024 * 1024 }).then(({ stdout, stderr }) => `${stdout}\n${stderr}`, () => "") : "";
      const [version, macProblem, encoders, devices, mod] = await Promise.all([
        output(java, ["-version"]), tools.kind === "mac" ? macRecorderProblem(tools.ffmpeg) : null,
        tools.kind === "x11" ? output(tools.ffmpeg, ["-hide_banner", "-encoders"]) : "",
        tools.kind === "x11" ? output(tools.ffmpeg, ["-hide_banner", "-devices"]) : "",
        requireModelActorWire(path.join(this.root, "mod/build/libs/survival-agent-1.0.jar")).then(() => true, () => false),
      ]);
      return [
        ...(tools.kind === "mac" ? [
          { id: "coreutils", label: "GNU coreutils (gdu, gcp)", ready: !!tools.du && !!Bun.which("gcp", { PATH: toolPath }) },
          { id: "ffmpeg", label: macProblem ?? "FFmpeg (libx264, mjpeg, mpjpeg)", ready: !macProblem },
          { id: "launcher", label: "Official Minecraft Launcher profile", ready: await readable(path.join(minecraftHome, "launcher_accounts.json")) },
        ] : [
          { id: "xvfb", label: "Xvfb", ready: !!tools.xvfb && !!tools.wrapper },
          { id: "xauth", label: "xauth", ready: !!tools.xauth },
          { id: "ffmpeg", label: "FFmpeg (x11grab, libx264)", ready: /\blibx264\b/.test(encoders) && /\bx11grab\b/.test(devices) },
        ]),
        { id: "mod", label: "Built player mod", ready: mod },
        { id: "minecraft", label: "Minecraft 1.21.4", ready: await readable(`${minecraftVersion}.jar`) && await readable(`${minecraftVersion}.json`) },
        { id: "java", label: "Java 21", ready: /\bversion "21(?:[."])/.test(version) },
      ];
    })();
    this.cached = { until: Date.now() + 30_000, task };
    return task;
  }
  async snapshot(ownActive = false): Promise<SurvivalReadiness> {
    const [checks, consent] = await Promise.all([this.probes(), eulaAccepted(this.root, this.directory)]);
    return { checks: [...checks, launchMemory(systemMemory()), { id: "eula", label: "Minecraft EULA consent", ready: consent }], laneBusy: laneBusy(this.root, ownActive) };
  }
}
