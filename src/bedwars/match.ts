import { spawn } from "node:child_process";
import { randomUUID } from "node:crypto";
import { writeSync } from "node:fs";
import { copyFile, mkdir, mkdtemp, open, readFile, unlink, writeFile } from "node:fs/promises";
import path from "node:path";
import { z } from "zod";
import type { AuthManager } from "../auth/manager.ts";
import { JAVA, MinecraftClient, prepareFabricApi, prepareFabricServer, privateJson } from "../minecraft/client.ts";
import { openNativeRecording } from "./native-recording.ts";
import { openDisplay, ownProcess, recordDisplay, stopProcess, waitFor, watchLines, type OwnedProcess } from "./processes.ts";
import { playSlot, readObservedFrame, readSlotFrame, readSlotObservation, type SlotUsage } from "./player.ts";
import { eventSchema, slotIds, type BedWarsEvent } from "./protocol.ts";
import { admitBedWarsArtifacts, BEDWARS_ARTIFACT_REGISTRATION } from "./storage.ts";
import { defaultBedWarsInstallation, localBedWarsProfile } from "./tlauncher.ts";

const STARTUP_MS = 180_000;
const EVIDENCE_RESERVATION_BYTES = 3 * 1024 ** 3;
const colors = ["#f46c69", "#649dff", "#5ebc7e", "#e9be45"] as const;
const consentSchema = z.object({
  eulaAccepted: z.literal(true), minecraftVersion: z.literal("1.21.4"),
  eulaUrl: z.literal("https://www.minecraft.net/en-us/eula"),
});
const states = {
  setup: "Select a model for each player",
  preparing: "Starting the server and four clients",
  playing: "Match in progress",
  stopping: "Draining match resources",
  finished: "Match complete",
  stopped: "Stopped by operator",
  failed: "Match interrupted",
} as const;
type Phase = keyof typeof states;

export interface MatchOptions {
  projectRoot: string;
  dataDir: string;
  sourceMinecraft?: string;
  launcher?: "official" | "tlauncher";
  profiles: readonly string[];
  durationSeconds: number;
  maxRequests: number;
  auth: AuthManager;
}

export interface MatchSelection { slotId: string; modelId: string }
interface Slot {
  id: typeof slotIds[number]; name: string; team: string; color: string;
  modelId: string; status: string; directory: string | null; usage: SlotUsage;
  life: "waiting" | "alive" | "dead" | "eliminated" | "disconnected";
}
function emptyUsage(): SlotUsage { return { requests: 0, input: 0, cacheRead: 0, cacheWrite: 0, output: 0 }; }

export class BedWarsMatch {
  private readonly slots: Slot[];
  private phase: Phase = "setup";
  private status: string = states.setup;
  private matchId = "";
  private result: BedWarsEvent | null = null;
  private active: { controller: AbortController; done: Promise<void> } | null = null;

  constructor(private readonly options: MatchOptions) {
    this.slots = slotIds.map((id, index) => ({ id, team: id, color: colors[index]!, name: options.profiles[index]!,
      modelId: "", status: "Waiting", directory: null, usage: emptyUsage(), life: "waiting" }));
  }

  snapshot() {
    return {
      matchId: this.matchId, phase: this.phase, status: this.status,
      configurable: this.active === null, winner: this.result?.winner ?? null,
      totalRequests: this.slots.reduce((total, slot) => total + slot.usage.requests, 0),
      slots: this.slots.map(({ directory: _directory, usage, ...slot }) => ({ ...slot, usage: { ...usage } })),
    };
  }

  frame(slotId: string) {
    const slot = this.slots.find(slot => slot.id === slotId);
    return slot?.directory ? readSlotFrame(slot.directory) : Promise.resolve(null);
  }

  async start(selections: MatchSelection[]) {
    if (this.active) throw new Error("Close the active match before starting another.");
    const catalog = this.options.auth.snapshot();
    if (catalog.status !== "ready") throw new Error("Connect a GameHarness model account first.");
    const bySlot = new Map(selections.map(selection => [selection.slotId, selection.modelId]));
    if (selections.length !== 4 || bySlot.size !== 4) throw new Error("Select a model for every slot.");
    const choices = this.slots.map(slot => {
      const model = catalog.models.find(model => `${model.provider}/${model.id}` === bySlot.get(slot.id));
      if (!model?.input_modalities?.includes("image")) throw new Error(`Select an available image-capable model for ${slot.id}.`);
      return model;
    });
    this.result = null;
    this.matchId = randomUUID();
    this.slots.forEach((slot, index) => {
      const model = choices[index]!;
      slot.modelId = `${model.provider}/${model.id}`;
      slot.directory = null;
      slot.status = "Preparing";
      slot.life = "waiting";
      slot.usage = emptyUsage();
    });
    this.phase = "preparing";
    this.status = states.preparing;
    const controller = new AbortController();
    const done = Promise.resolve().then(() => this.run(this.matchId!, choices.map(model => model.id), controller))
      .catch(error => {
        this.phase = "failed";
        this.status = error instanceof Error ? error.message.slice(0, 240) : states.failed;
      }).finally(() => { this.active = null; });
    this.active = { controller, done };
  }

  async stop() {
    const active = this.active;
    if (!active) return;
    this.phase = "stopping";
    this.status = states.stopping;
    active.controller.abort(new Error("Stopped by operator"));
    await active.done;
  }

  private async run(matchId: string, modelIds: string[], controller: AbortController) {
    const { options } = this;
    const local = options.launcher === "tlauncher";
    const startup = AbortSignal.any([controller.signal, AbortSignal.timeout(STARTUP_MS)]);
    const root = path.join(options.dataDir, "bedwars");
    const archive = path.join(root, "matches");
    await mkdir(archive, { recursive: true, mode: 0o700 });
    const lockPath = path.join(root, "active.lock");
    const lease = await open(lockPath, "wx", 0o600).catch(() => {
      throw new Error("A BedWars owner already holds this data directory.");
    });
    const displays: Awaited<ReturnType<typeof openDisplay>>[] = [];
    const clients: OwnedProcess[] = [];
    const recorders: OwnedProcess[] = [];
    const nativeRecorders: Awaited<ReturnType<typeof openNativeRecording>>[] = [];
    const players: Promise<void>[] = [];
    let server: OwnedProcess | undefined;
    let serverLog: Awaited<ReturnType<typeof open>> | undefined;
    let directory: string | undefined;
    let failure: unknown;
    let drained = true;
    let serverSaved = false;
    const abortGame = new AbortController();
    try {
      await lease.writeFile(JSON.stringify({ matchId, pid: process.pid }));
      const receipt = await readFile(path.join(options.dataDir, "provisioning-consent.json"), "utf8")
        .then(raw => JSON.parse(raw)).catch(() => null);
      if (!consentSchema.safeParse(receipt).success) throw new Error("BedWars requires explicit Minecraft 1.21.4 EULA consent.");
      const artifacts = await admitBedWarsArtifacts(archive, EVIDENCE_RESERVATION_BYTES, startup);
      directory = await mkdtemp(path.join(archive, `${matchId}-`));
      await privateJson(path.join(directory, "declaration.json"), {
        matchId, startedAt: new Date().toISOString(), format: "four-solo-teams", rules: "bedwars-islands-v1",
        launcher: options.launcher ?? "official",
        durationSeconds: options.durationSeconds, maxRequestsPerPlayer: options.maxRequests,
        startupMs: STARTUP_MS, recordingLimitBytesPerPlayer: 256 * 1024 ** 2,
        artifactRetention: BEDWARS_ARTIFACT_REGISTRATION, artifactReservationBytes: artifacts.reservationBytes,
        slots: this.slots.map(({ id, name, modelId }) => ({ id, name, modelId })),
      });
      const artifact = path.join(options.projectRoot, "mod/build/libs/survival-agent-1.0.jar");
      const launchers = this.slots.map(slot => new MinecraftClient(options.projectRoot, {
        sourceMinecraft: options.sourceMinecraft ?? (local ? defaultBedWarsInstallation() : undefined),
        officialProfileName: slot.name,
        dataDir: path.join(directory!, slot.id),
      }));
      const profiles = local ? this.slots.map(slot => localBedWarsProfile(slot.name)) :
        (await Promise.allSettled(launchers.map(launcher => launcher.officialProfile(startup))))
          .flatMap(result => result.status === "fulfilled" ? [result.value] : []);
      if (profiles.length !== 4 || new Set(profiles.map(profile => profile.name.toLowerCase())).size !== 4 ||
          new Set(profiles.map(profile => profile.id.toLowerCase())).size !== 4)
        throw new Error(local ? "Select four distinct local BedWars players." :
          "BedWars needs four distinct, authenticated official Launcher profiles.");

      const world = path.join(directory, "server");
      const launcher = await prepareFabricServer(options.projectRoot, world, JAVA, startup);
      await mkdir(path.join(world, "mods"), { mode: 0o700 });
      await copyFile(artifact, path.join(world, "mods/gameharness.jar"));
      await prepareFabricApi(world, startup, path.join(options.dataDir, "native-client/mods/fabric-api.jar"));
      const reservation = Bun.listen({ hostname: "127.0.0.1", port: 0, socket: { data() {} } });
      const port = reservation.port;
      reservation.stop(true);
      await privateJson(path.join(world, "whitelist.json"), profiles.map(profile => ({
        uuid: profile.id.replace(/^(\w{8})(\w{4})(\w{4})(\w{4})(\w{12})$/, "$1-$2-$3-$4-$5"),
        name: profile.name,
      })));
      await writeFile(path.join(world, "eula.txt"), "eula=true\n", { mode: 0o600 });
      await writeFile(path.join(world, "server.properties"), [
        "server-ip=127.0.0.1", `server-port=${port}`, `online-mode=${!local}`, "white-list=true", "enforce-whitelist=true",
        ...(local ? ["enforce-secure-profile=false"] : []),
        "max-players=4", "enable-rcon=false", "enable-query=false", "gamemode=survival", "difficulty=peaceful",
        "spawn-protection=0", "max-tick-time=60000", "level-type=minecraft:flat", "generate-structures=false",
        'generator-settings={"biome":"minecraft:the_void","layers":[{"block":"minecraft:air","height":1}],"lakes":false,"features":false,"structure_overrides":[]}',
        "view-distance=6", "simulation-distance=5", "",
      ].join("\n"), { mode: 0o600 });

      serverLog = await open(path.join(directory, "match-events.jsonl"), "wx", 0o600);
      let logBytes = 0, lastSequence = -1;
      let serverStarted = false, ready = false, started = false;
      const serverChild = spawn(JAVA, ["-Xms512M", "-Xmx2048M", "-XX:-CreateCoredumpOnCrash",
        "-Dgh.bedwars.server=true", `-Dgh.bedwars.players=${profiles.map(profile => profile.name).join(",")}`,
        `-Dgh.bedwars.durationSeconds=${options.durationSeconds}`, "-jar", launcher, "nogui"], {
        cwd: world, env: { PATH: "/usr/bin:/bin", HOME: world, LANG: "C.UTF-8" },
        stdio: ["pipe", "pipe", "pipe"],
      });
      server = ownProcess(serverChild);
      watchLines(serverChild, line => {
        if (/Done \([\d.]+s\)! For help/.test(line)) serverStarted = true;
        if (line.includes("ThreadedAnvilChunkStorage: All dimensions are saved")) serverSaved = true;
        const json = /^(?:\[.*?\] \[Server thread\/INFO\]: )?BEDWARS_EVENT (.{1,16384})$/.exec(line)?.[1];
        if (!json || abortGame.signal.aborted) return;
        try {
          const event = eventSchema.parse(JSON.parse(json));
          if (event.sequence <= lastSequence) throw new Error("Non-monotonic game event");
          lastSequence = event.sequence;
          logBytes += Buffer.byteLength(json) + 1;
          if (logBytes > 2 * 1024 ** 2) throw new Error("Match event storage limit reached");
          writeSync(serverLog!.fd, json + "\n");
          const slot = this.slots.find(candidate => candidate.name === event.player);
          if (slot) {
            if (event.type === "death") slot.life = "dead";
            else if (event.type === "respawn") slot.life = "alive";
            else if (event.type === "eliminated") slot.life = "eliminated";
            else if (event.type === "player_left") slot.life = "disconnected";
          }
          if (event.type === "ready") ready = true;
          if (event.type === "started") started = true;
          if (event.type === "finished") this.result = event;
        } catch (error) { abortGame.abort(error); }
      });
      const preparation = AbortSignal.any([startup, abortGame.signal]);
      await waitFor(() => {
        if (server?.exit) throw new Error("BedWars game server exited before readiness.");
        return serverStarted ? true : undefined;
      }, preparation);
      for (const [index, slot] of this.slots.entries()) {
        const clientRoot = path.join(directory, slot.id);
        const bridge = path.join(clientRoot, "bedwars");
        await mkdir(bridge, { recursive: true, mode: 0o700 });
        slot.directory = bridge;
        const display = local ? undefined : await openDisplay(clientRoot, preparation);
        if (display) displays.push(display);
        const recorder = local ? await openNativeRecording(clientRoot, options.durationSeconds + 15) : undefined;
        if (recorder) {
          nativeRecorders.push(recorder);
          void recorder.ready.catch(error => abortGame.abort(error));
        }
        const client = launchers[index]!;
        await client.stageAgentArtifact(artifact);
        const launched = await client.launchAgent({
          runtimeCache: options.dataDir, port, evidenceDir: bridge,
          display: display?.display, authority: display?.authority,
          stillOwned: () => !preparation.aborted && !display?.process.exit && !recorder?.process.exit,
          bedwars: { matchId, slotId: slot.id, profileId: profiles[index]!.id,
            localProfileName: local ? profiles[index]!.name : undefined,
            recording: recorder && { port: recorder.port, token: recorder.token } },
        }, preparation);
        clients.push(ownProcess(launched.child));
        slot.status = "Connecting";
      }
      let recordingReady = nativeRecorders.length === 0;
      void Promise.all(nativeRecorders.map(recorder => recorder.ready)).then(() => { recordingReady = true; }, () => {});
      await waitFor(async () => {
        if (server?.exit || clients.some(client => client.exit)) throw new Error("A BedWars client or server exited before the shared start.");
        if (!ready || !recordingReady) return;
        const joined = await Promise.all(this.slots.map(async slot => {
          const observation = await readSlotObservation(slot.directory!, matchId, slot.id);
          return observation?.connected && observation.life === "alive" && observation.screen === "none" &&
            Date.now() - observation.observed_at <= 2500 && await readObservedFrame(slot.directory!, observation);
        }));
        return joined.every(Boolean) ? true : undefined;
      }, preparation);
      for (const [index, display] of displays.entries()) {
        recorders.push(await recordDisplay(path.dirname(this.slots[index]!.directory!), display.display, display.authority,
          options.durationSeconds + 15));
      }
      preparation.throwIfAborted();
      for (const recorder of nativeRecorders) recorder.start();
      serverChild.stdin.write("bedwars-start\n");
      await waitFor(() => {
        if (server?.exit) throw new Error("BedWars did not acknowledge the shared start.");
        return started ? true : undefined;
      }, preparation);
      this.phase = "playing";
      this.status = states.playing;
      this.slots.forEach(slot => { slot.life = "alive"; });
      const duration = AbortSignal.timeout(options.durationSeconds * 1000);
      const matchSignal = AbortSignal.any([controller.signal, abortGame.signal, duration]);
      players.push(...this.slots.map((slot, index) => playSlot({
        directory: slot.directory!, slotId: slot.id, matchId, auth: options.auth, modelId: modelIds[index]!,
        maxRequests: options.maxRequests, usage: slot.usage, signal: matchSignal,
        status: status => { slot.status = status; },
      })));
      for (const player of players) void player.catch(error => abortGame.abort(error));
      // A tick-based referee can publish slightly after the host has fenced requests.
      const refereeSignal = AbortSignal.any([
        controller.signal, abortGame.signal, AbortSignal.timeout(options.durationSeconds * 1000 + 5000),
      ]);
      await waitFor(() => {
        if (this.result !== null) return this.result;
        if (server?.exit || clients.some(client => client.exit))
          throw new Error("A game process exited before a confirmed result.");
        if (recorders.some(recorder => recorder.exit) ||
            nativeRecorders.some(recorder => recorder.process.exit || recorder.snapshot().error))
          throw new Error("A recording could not continue under its evidence bound.");
      }, refereeSignal);
    } catch (error) {
      failure = error;
    } finally {
      this.phase = "stopping";
      this.status = states.stopping;
      abortGame.abort();
      const stopMarkers = await Promise.allSettled(clients.map((_, index) =>
        writeFile(path.join(this.slots[index]!.directory!, "stop"), "", { mode: 0o600 })));
      const joining = Promise.allSettled(players);
      const recordings = await Promise.allSettled([
        ...recorders.map(recorder => stopProcess(recorder, "SIGINT")),
        ...nativeRecorders.map(recorder => recorder.stop()),
      ]);
      const connections = await Promise.allSettled(clients.map(async (client, index) => {
        if (stopMarkers[index]?.status === "fulfilled")
          await Promise.race([client.closed, Bun.sleep(2000)]);
        await stopProcess(client, "SIGTERM");
      }));
      if (server) {
        const child = server.child;
        if (!server.exit) child.stdin?.end("stop\n");
        const exited = await Promise.race([server.closed, Bun.sleep(10_000).then(() => null)]);
        if (!exited) {
          try { await stopProcess(server, "SIGTERM"); } catch { drained = false; }
          failure ??= new Error("Server forced to close before a confirmed world save.");
        } else if (exited.code !== 0 || !serverSaved) failure ??= new Error("Server did not confirm a clean world save.");
      }
      const screens = await Promise.allSettled(displays.map(display => stopProcess(display.process, "SIGTERM")));
      const joined = await joining;
      drained &&= [...joined, ...recordings, ...connections, ...screens].every(result => result.status === "fulfilled");
      try {
        await serverLog?.close();
        if (directory) await privateJson(path.join(directory, "outcome.json"), {
          matchId, endedAt: new Date().toISOString(), drained, serverSaved, result: this.result,
          failure: failure instanceof Error ? failure.message.slice(0, 240) : failure ? "Match interrupted" : null,
          nativeRecordings: nativeRecorders.map(recorder => recorder.snapshot()),
          slots: this.slots.map(({ id, name, modelId, usage, status }) => ({ id, name, modelId, usage, status })),
        });
      } finally {
        await lease.close();
        if (drained) await unlink(lockPath);
      }
    }
    if (!drained) throw new Error("Match resources did not confirm closure; new admission is fenced.");
    if (controller.signal.aborted && failure === controller.signal.reason) {
      this.phase = "stopped";
      this.status = states.stopped;
      return;
    }
    if (failure) throw failure;
    this.phase = "finished";
    const reason = this.result?.reason;
    this.status = reason && reason !== "last_team" ? `Match ended · ${reason.replaceAll("_", " ")}` : states.finished;
  }
}
