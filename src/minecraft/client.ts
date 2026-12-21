import { spawn, type ChildProcessWithoutNullStreams } from "node:child_process";
import { createHash, randomUUID } from "node:crypto";
import { createReadStream } from "node:fs";
import {
  mkdir,
  readFile,
  writeFile,
  chmod,
  copyFile,
  access,
  rename,
  stat,
  symlink,
} from "node:fs/promises";
import { homedir } from "node:os";
import path from "node:path";
import { DATA_DIR } from "../agent/paths.ts";
import { z } from "zod";
import { LAN_GUEST_NAME, offlineUuid } from "./local-profile.ts";
import { canonicalPlayerId } from "./existing-world.ts";
import { javaProxyArguments } from "./java-network.ts";
import { OfficialSessionUnavailableError } from "./launch-fault.ts";
import { requireModelActorWire, ModelActorCompatibilityError } from "./mod-artifact.ts";
import {
  hasCompletedFabricInstallation,
  recordCompletedFabricInstallation,
  stageFabricServerArtifact,
  type FabricServerArtifactSource,
} from "./server-artifact.ts";
import {
  FABRIC_CLIENT_LIBRARIES,
  FABRIC_CLIENT_LOADER,
  FABRIC_CLIENT_MAVEN,
  FABRIC_CLIENT_MINECRAFT,
} from "./fabric-profile.ts";

export const JAVA = process.env.JAVA_HOME
  ? path.resolve(process.env.JAVA_HOME, "bin", "java")
  : (Bun.which("java") ?? "java");
export const LOADER = FABRIC_CLIENT_LOADER;
export const FABRIC_API = "0.119.4+1.21.4";
const CLIENT_OPTIONS =
  "version:4189\npauseOnLostFocus:false\nmaxFps:60\nenableVsync:false\nfullscreen:false\nrenderDistance:6\nsimulationDistance:6\nautoJump:false\nshowSubtitles:true\nchatVisibility:2\nonboardAccessibility:false\nskipMultiplayerWarning:true\ntutorialStep:none\n";

export interface LanAgentLaunchConfig extends Omit<AgentLaunchConfig, "beforeConnect"> {
  joinLan: true;
  lanGuest?: boolean;
  profileId?: string;
  writerFd?: number;
  beforeConnect?: (profileName: string, profileId: string) => Promise<void>;
}

export interface ClientOptions {
  dataDir?: string;
  java?: string;
  sourceMinecraft?: string;
}

export interface AgentLaunchConfig {
  runtimeCache: string;
  port: number;
  goal: string;
  evidenceDir: string;
  display: string;
  authority: string;
  stillOwned: () => boolean;
  revealOresDiagnostic?: boolean;
  onSetup?: (phase: "client_session_check" | "client_dependencies" | "client_startup") => void;
  beforeConnect?: (profileName: string) => Promise<void>;
}

// Constructed inside the launcher after session admission. Credentials remain in memory.
interface PreparedAgent {
  profile: { name: string; id: string };
  accessToken: string;
  userType: "msa" | "legacy";
  width: string;
  height: string;
  quickPlay: boolean;
  options: string;
  memory: string[];
  native: string[];
  stdio: ["pipe", "pipe", "pipe", ...number[]];
  beforeConnect?: () => Promise<void>;
}

async function exists(file: string) {
  return access(file).then(
    () => true,
    () => false,
  );
}
export async function privateJson(file: string, value: unknown) {
  await mkdir(path.dirname(file), { recursive: true, mode: 0o700 });
  const temp = `${file}.${randomUUID()}.tmp`;
  await writeFile(temp, JSON.stringify(value), { mode: 0o600, flag: "wx" });
  await rename(temp, file);
  await chmod(file, 0o600);
}
async function download(
  url: string,
  file: string,
  expected?: string,
  algorithm = "sha1",
  signal?: AbortSignal,
) {
  const response = await fetch(url, {
    signal: signal
      ? AbortSignal.any([signal, AbortSignal.timeout(180000)])
      : AbortSignal.timeout(180000),
    redirect: "follow",
  });
  if (!response.ok)
    throw new Error("Pinned Minecraft dependency download failed.");
  const bytes = Buffer.from(await response.arrayBuffer());
  if (bytes.length > 160 * 1024 * 1024)
    throw new Error("Minecraft artifact exceeded its bound.");
  if (
    expected &&
    createHash(algorithm).update(bytes).digest("hex") !== expected.trim()
  )
    throw new Error("Minecraft artifact checksum mismatch.");
  await mkdir(path.dirname(file), { recursive: true, mode: 0o700 });
  await writeFile(file, bytes, { mode: 0o600 });
}
async function prepareFabricApi(directory: string, signal?: AbortSignal, cache?: string) {
  const api = path.join(directory, "mods/fabric-api.jar");
  if (!(await exists(api))) {
    if (cache && (await exists(cache))) {
      await copyFile(cache, api);
      return;
    }
    const url = `https://maven.fabricmc.net/net/fabricmc/fabric-api/fabric-api/${FABRIC_API}/fabric-api-${FABRIC_API}.jar`;
    const sum = await (
      await fetch(`${url}.sha1`, {
        signal: signal
          ? AbortSignal.any([signal, AbortSignal.timeout(30000)])
          : AbortSignal.timeout(30000),
      })
    ).text();
    await download(url, api, sum, "sha1", signal);
  }
}
export async function prepareFabricServer(
  projectRoot: string,
  directory: string,
  java = JAVA,
  signal?: AbortSignal,
  serverArtifact?: FabricServerArtifactSource,
) {
  signal?.throwIfAborted();
  const proxyArguments = javaProxyArguments(process.env);
  await mkdir(directory, { recursive: true, mode: 0o700 });
  const launcher = path.join(directory, "fabric-server-launch.jar");
  if (!(await hasCompletedFabricInstallation(directory, LOADER))) {
    if (serverArtifact) await stageFabricServerArtifact(projectRoot, directory, serverArtifact, signal);
    const installer = path.join(directory, "fabric-installer-1.0.1.jar");
    const url =
      "https://maven.fabricmc.net/net/fabricmc/fabric-installer/1.0.1/fabric-installer-1.0.1.jar";
    const sum = await (
      await fetch(`${url}.sha1`, {
        signal: signal
          ? AbortSignal.any([signal, AbortSignal.timeout(30000)])
          : AbortSignal.timeout(30000),
      })
    ).text();
    await download(url, installer, sum, "sha1", signal);
    signal?.throwIfAborted();
    const installation = Promise.withResolvers<void>();
    const child = spawn(
      java,
      [
        ...proxyArguments,
        "-jar",
        installer,
        "server",
        "-mcversion",
        "1.21.4",
        "-loader",
        LOADER,
        "-downloadMinecraft",
        "-dir",
        directory,
      ],
      {
        stdio: "ignore",
        cwd: directory,
        env: { PATH: "/usr/bin:/bin", HOME: directory, LANG: "C.UTF-8" },
      },
    );
    let reason: "caller_abort" | "timeout" | "spawn_failure" | null = null;
    const abort = () => { reason ??= "caller_abort"; child.kill("SIGKILL"); };
    signal?.addEventListener("abort", abort, { once: true });
    if (signal?.aborted) abort();
    const timer = setTimeout(() => { reason ??= "timeout"; child.kill("SIGKILL"); }, 240000);
    child.once("error", () => { reason = "spawn_failure"; });
    child.once("close", (code, exitSignal) => {
      clearTimeout(timer);
      signal?.removeEventListener("abort", abort);
      code === 0 && !signal?.aborted && reason === null
        ? installation.resolve()
        : installation.reject(
            new Error(`Fabric server installation failed (stage=installer; reason=${reason ?? (signal?.aborted ? "caller_abort" : "nonzero_exit")}; exit=${code}; signal=${exitSignal && /^SIG[A-Z0-9]+$/.test(exitSignal) ? exitSignal : "none"}).`),
          );
    });
    await installation.promise;
    signal?.throwIfAborted();
    await recordCompletedFabricInstallation(directory, LOADER, signal);
  }
  signal?.throwIfAborted();
  return launcher;
}

export async function prepareFabricClientClasspath(
  source: string,
  dataDir: string,
  signal: AbortSignal,
  cachedLibraries?: string,
) {
  const vanilla = path.join(source, "versions", FABRIC_CLIENT_MINECRAFT, FABRIC_CLIENT_MINECRAFT);
  const version = JSON.parse(await readFile(`${vanilla}.json`, "utf8"));
  signal.throwIfAborted();
  if (version.id !== FABRIC_CLIENT_MINECRAFT)
    throw new Error("Expected the official Minecraft 1.21.4 client profile.");
  const librariesByName = new Map<string, string>();
  for (const lib of version.libraries) {
    if (
      lib.rules &&
      !lib.rules.some(
        (r: { action: string; os?: { name?: string } }) =>
          r.action === "allow" && (!r.os || r.os.name === "linux"),
      )
    )
      continue;
    if (
      lib.rules?.some(
        (r: { action: string; os?: { name?: string } }) =>
          r.action === "disallow" && (!r.os || r.os.name === "linux"),
      )
    )
      continue;
    const artifact = lib.downloads?.artifact;
    if (!artifact) continue;
    const file = path.join(source, "libraries", artifact.path);
    if (!(await exists(file)))
      throw new Error(
        "The official installed Minecraft libraries are incomplete. Install Minecraft 1.21.4 using the official Launcher.",
      );
    const coordinate = String(lib.name).split(":");
    librariesByName.set(
      `${coordinate[0]}:${coordinate[1]}:${coordinate[3] ?? ""}`,
      file,
    );
  }
  for (const [group, name, revision, sha256] of FABRIC_CLIENT_LIBRARIES) {
    signal.throwIfAborted();
    const relative = `${group.replaceAll(".", "/")}/${name}/${revision}/${name}-${revision}.jar`;
    const installed = path.join(dataDir, "native-libraries", relative);
    let cached = cachedLibraries && path.join(cachedLibraries, relative);
    if (!cached || !(await exists(cached)))
      cached = (await exists(installed)) ? installed : undefined;
    if (cached) {
      const hash = createHash("sha256");
      for await (const bytes of createReadStream(cached, { signal })) hash.update(bytes);
      if (hash.digest("hex") !== sha256)
        throw new Error(`Cached Fabric library checksum mismatch (${group}:${name}:${revision}).`);
    } else {
      await download(`${FABRIC_CLIENT_MAVEN}${relative}`, installed, sha256, "sha256", signal);
    }
    librariesByName.set(`${group}:${name}:`, cached ?? installed);
  }
  return {
    libraries: [...librariesByName.values(), `${vanilla}.jar`],
    assetIndex: String(version.assetIndex.id),
  };
}

/** Give Minecraft its own mutable skin cache without duplicating installed content-addressed assets. */
export async function prepareAgentAssets(source: string, directory: string, assetIndex: string) {
  if (!/^[A-Za-z0-9_-]+$/.test(assetIndex)) throw new Error("Invalid installed Minecraft asset index.");
  const installed = path.resolve(source, "assets");
  const objects = path.join(installed, "objects");
  if (!(await stat(objects)).isDirectory()) throw new Error("Installed Minecraft asset objects are unavailable.");
  const assets = path.join(directory, "assets");
  const indexes = path.join(assets, "indexes");
  await mkdir(assets, { mode: 0o700 });
  await mkdir(indexes, { mode: 0o700 });
  const indexDest = path.join(indexes, `${assetIndex}.json`);
  await copyFile(path.join(installed, "indexes", `${assetIndex}.json`), indexDest);
  await chmod(indexDest, 0o600);
  // Vanilla's ResourceIndex only reads these objects. PlayerSkinProvider writes under assets/skins instead.
  await symlink(objects, path.join(assets, "objects"), "dir");
  return assets;
}

/** Trusted local launcher. Credentials exist only in memory and a private child stdin pipe. */
export class MinecraftClient {
  readonly dataDir: string;
  readonly directory: string;
  private readonly source: string;
  private readonly java: string;
  constructor(
    private readonly projectRoot: string,
    options: ClientOptions = {},
  ) {
    this.dataDir = options.dataDir ?? DATA_DIR;
    this.directory = path.join(this.dataDir, "native-client");
    this.source = options.sourceMinecraft ?? path.join(homedir(), ".minecraft");
    this.java = options.java ?? JAVA;
  }
  /** Join the selected local world with a distinct player identity. */
  async launchLanAgent(config: LanAgentLaunchConfig, signal: AbortSignal) {
    signal.throwIfAborted();
    if (config.joinLan !== true || !Number.isInteger(config.port) || config.port < 1 || config.port > 65535
        || config.lanGuest && config.profileId) throw new Error("A local guest requires a local LAN world.");
    if (!config.lanGuest) config.onSetup?.("client_session_check");
    const { accessToken, profile } = config.lanGuest
      ? { accessToken: "0", profile: { name: LAN_GUEST_NAME, id: offlineUuid(LAN_GUEST_NAME).replaceAll("-", "") } }
      : await this.verifyOfficialSession(signal, config.profileId);
    const common: AgentLaunchConfig = { ...config, beforeConnect: undefined };
    const prepared = this.prepareAgent(common, accessToken, profile);
    prepared.beforeConnect = config.beforeConnect ? () => config.beforeConnect!(profile.name, profile.id) : undefined;
    prepared.userType = config.lanGuest ? "legacy" : "msa";
    prepared.quickPlay = !config.lanGuest;
    const playerChat = !config.revealOresDiagnostic;
    prepared.options = CLIENT_OPTIONS.replace("chatVisibility:2\n", `chatVisibility:${playerChat ? 0 : 2}\n`) + "joinedFirstServer:true\n";
    prepared.native = [
      ...(playerChat ? ["-Dgh.agent.playerChat=true"] : []),
      ...(config.lanGuest ? [`-Dgh.agent.localLanPort=${config.port}`] : []),
      ...(config.lanGuest && process.env.GAMEHARNESS_TOGETHER_LISTING
        ? [`-Dgh.together.listing=${process.env.GAMEHARNESS_TOGETHER_LISTING}`] : []),
    ];
    if (config.writerFd !== undefined) prepared.stdio.push(config.writerFd);
    return this.launchPreparedAgent(common, prepared, signal);
  }

  /** Explicit playing-caller preflight before billable Source authoring.
   * Returns no identity or credentials and grants no cached launch authority.
   * Pure source authoring need not call it. launchAgent() always verifies again. */
  async assertOfficialSessionReady(signal: AbortSignal): Promise<void> {
    await this.verifyOfficialSession(signal);
  }

  private async verifyOfficialSession(signal: AbortSignal, profileId?: string) {
    signal.throwIfAborted();
    const pinned = profileId === undefined ? undefined : canonicalPlayerId(profileId);
    if (profileId !== undefined && !pinned) throw new OfficialSessionUnavailableError();
    const credentials = Promise.withResolvers<Buffer>();
    const reader = spawn(
      "/usr/bin/python3",
      [
        path.join(this.projectRoot, "mod/bootstrap/launcher-auth.py"),
        this.source,
        ...(pinned ? [pinned] : []),
      ],
      {
        stdio: ["ignore", "pipe", "pipe"],
        env: { PATH: "/usr/bin:/bin", HOME: homedir() },
      },
    );
    const abortReader = () => reader.kill("SIGKILL");
    signal.addEventListener("abort", abortReader, { once: true });
    if (signal.aborted) abortReader();
    const chunks: Buffer[] = [];
    let credentialBytes = 0;
    reader.stdout.on("data", (bytes: Buffer) => {
      credentialBytes += bytes.length;
      if (credentialBytes > 65536) reader.kill("SIGKILL");
      else chunks.push(bytes);
    });
    reader.stderr.on("data", () => {});
    const credentialTimer = setTimeout(() => reader.kill("SIGKILL"), 10000);
    let readerFailed = false;
    reader.once("error", () => { readerFailed = true; });
    reader.once("close", (code) => {
      clearTimeout(credentialTimer);
      signal.removeEventListener("abort", abortReader);
      if (signal.aborted) credentials.reject(signal.reason);
      else if (!readerFailed && code === 0 && credentialBytes <= 65536)
        credentials.resolve(Buffer.concat(chunks));
      else credentials.reject(new OfficialSessionUnavailableError());
    });
    let credentialBuffer: Buffer | undefined;
    try {
      credentialBuffer = await credentials.promise;
      const account = z
        .object({
          tokens: z.array(z.string().min(1).max(16384)).min(1).max(8),
          profile: z.object({ id: z.string().min(1), name: z.string().min(1) }),
        })
        .parse(JSON.parse(credentialBuffer.toString("utf8")));
      credentialBuffer.fill(0);
      for (const bytes of chunks) bytes.fill(0);
      if (pinned && canonicalPlayerId(account.profile.id) !== pinned) throw new OfficialSessionUnavailableError();
      // Verify cached candidates against the official service; never substitute an offline profile.
      for (const candidate of account.tokens) {
        const auth = await fetch(
          "https://api.minecraftservices.com/minecraft/profile",
          {
            headers: { Authorization: `Bearer ${candidate}` },
            signal: AbortSignal.any([signal, AbortSignal.timeout(15000)]),
          },
        );
        if (!auth.ok) continue;
        const actual = z
          .object({ id: z.string(), name: z.string() })
          .parse(await auth.json());
        const matchedId = pinned ? canonicalPlayerId(actual.id) === pinned : actual.id === account.profile.id;
        if (matchedId && actual.name === account.profile.name) {
          signal.throwIfAborted();
          return { accessToken: candidate, profile: account.profile };
        }
      }
      signal.throwIfAborted();
      throw new OfficialSessionUnavailableError();
    } finally {
      credentialBuffer?.fill(0);
      for (const bytes of chunks) bytes.fill(0);
    }
  }

  private gameArguments(
    profile: { name: string; id: string },
    accessToken: string,
    assetIndex: string,
    address: string,
    assetsDir: string,
    settings: Pick<PreparedAgent, "userType" | "width" | "height" | "quickPlay">,
  ) {
    return [
      "--username", profile.name,
      "--uuid", profile.id,
      "--accessToken", accessToken,
      "--userType", settings.userType,
      "--version", "1.21.4",
      "--versionType", "release",
      "--gameDir", this.directory,
      "--assetsDir", assetsDir,
      "--assetIndex", assetIndex,
      "--width", settings.width,
      "--height", settings.height,
      ...(settings.quickPlay ? ["--quickPlayMultiplayer", address] : []),
    ];
  }

  /** Stage and hash the exact Minecraft Survival Agent JAR the fresh client will load. */
  async stageAgentArtifact(artifact: string, requireModelWorkWire = false) {
    const mods = path.join(this.directory, "mods");
    await mkdir(this.directory, { recursive: true, mode: 0o700 });
    await mkdir(mods, { mode: 0o700 });
    const installed = path.join(mods, "survival-agent.jar");
    await copyFile(artifact, installed).catch((error: NodeJS.ErrnoException) => {
      if (requireModelWorkWire && (error.code === "ENOENT" || error.code === "EISDIR"))
        throw new ModelActorCompatibilityError();
      throw error;
    });
    if (requireModelWorkWire) {
      await chmod(installed, 0o400);
      return requireModelActorWire(installed);
    }
    const hash = createHash("sha256");
    for await (const chunk of createReadStream(installed)) hash.update(chunk);
    return hash.digest("hex");
  }

  /** Visible, one-shot singleplayer host. Only the save list is shared with the installed client. */
  async launchTogetherHost(rendezvous: string, runtimeCache: string, signal: AbortSignal) {
    const { accessToken, profile } = await this.verifyOfficialSession(signal);
    if (profile.name.toLowerCase() === LAN_GUEST_NAME.toLowerCase()
        || canonicalPlayerId(profile.id) === offlineUuid(LAN_GUEST_NAME)) {
      throw new Error("The host and agent must have distinct Minecraft profiles.");
    }
    await this.stageAgentArtifact(path.join(this.projectRoot, "mod/build/libs/survival-agent-1.0.jar"), true);
    await prepareFabricApi(this.directory, signal, path.join(runtimeCache, "native-client/mods/fabric-api.jar"));
    const { libraries, assetIndex } = await prepareFabricClientClasspath(
      this.source, this.dataDir, signal, path.join(runtimeCache, "native-libraries"),
    );
    const assets = await prepareAgentAssets(this.source, this.directory, assetIndex);
    const saves = path.join(this.source, "saves");
    await mkdir(saves, { recursive: true });
    await symlink(saves, path.join(this.directory, "saves"), "dir");
    const options = path.join(this.source, "options.txt");
    if (await exists(options)) await copyFile(options, path.join(this.directory, "options.txt"));
    const args = this.gameArguments(profile, accessToken, assetIndex, "", assets,
      { userType: "msa", width: "1280", height: "720", quickPlay: false });
    signal.throwIfAborted();
    const child = spawn(this.java, [
      ...javaProxyArguments(process.env),
      ...(process.platform === "darwin" ? ["-XstartOnFirstThread"] : []),
      "-Xms384M", "-Xmx2048M", "-XX:-CreateCoredumpOnCrash", "-Djava.awt.headless=true",
      `-Duser.home=${this.directory}`, `-Dgh.together.host=${rendezvous}`,
      "-cp", libraries.join(path.delimiter), path.join(this.projectRoot, "mod/bootstrap/Bootstrap.java"),
    ], {
      cwd: this.directory, detached: true, stdio: ["pipe", "ignore", "ignore"],
      env: { PATH: "/usr/bin:/bin", HOME: this.directory, LANG: "C.UTF-8",
        DISPLAY: process.env.DISPLAY, XAUTHORITY: process.env.XAUTHORITY ?? path.join(homedir(), ".Xauthority"),
        WAYLAND_DISPLAY: process.env.WAYLAND_DISPLAY,
        XDG_RUNTIME_DIR: process.env.XDG_RUNTIME_DIR },
    });
    let ended = false;
    child.once("error", () => { ended = true; });
    child.once("exit", () => { ended = true; });
    child.stdin.on("error", () => {});
    child.stdin.end(JSON.stringify({ args }));
    // A user may keep playing after stopping the agent or closing GameHarness.
    child.unref();
    return { exited: () => ended };
  }

  /** Launch the standalone agent without the native bridge or its session file. */
  async launchAgent(config: AgentLaunchConfig, signal: AbortSignal) {
    config.onSetup?.("client_session_check");
    const { accessToken, profile } = await this.verifyOfficialSession(signal);
    return this.launchPreparedAgent(config, this.prepareAgent(config, accessToken, profile), signal);
  }

  private prepareAgent(config: AgentLaunchConfig, accessToken: string, profile: PreparedAgent["profile"]): PreparedAgent {
    return {
      profile, accessToken, userType: "msa", width: "1280", height: "720", quickPlay: true,
      options: CLIENT_OPTIONS, memory: ["-Xms512M", "-Xmx2048M"],
      native: [`-Dgh.agent.ownedSinglePlayerPort=${config.port}`], stdio: ["pipe", "pipe", "pipe"],
      beforeConnect: config.beforeConnect ? () => config.beforeConnect!(profile.name) : undefined,
    };
  }

  private async launchPreparedAgent(config: AgentLaunchConfig, prepared: PreparedAgent, signal: AbortSignal) {
    const { accessToken, profile } = prepared;
    config.onSetup?.("client_dependencies");
    const tmp = path.join(this.directory, "tmp");
    await mkdir(tmp, { mode: 0o700 });
    await prepareFabricApi(this.directory, signal,
      path.join(config.runtimeCache, "native-client/mods/fabric-api.jar"));
    const { libraries, assetIndex } = await prepareFabricClientClasspath(
      this.source, this.dataDir, signal, path.join(config.runtimeCache, "native-libraries"),
    );
    const assetsDir = await prepareAgentAssets(this.source, this.directory, assetIndex);
    await writeFile(
      path.join(this.directory, "options.txt"),
      prepared.options,
      { mode: 0o600 },
    );
    config.onSetup?.("client_startup");
    if (prepared.beforeConnect) {
      signal.throwIfAborted();
      await prepared.beforeConnect();
    }
    signal.throwIfAborted();
    if (!config.stillOwned()) throw new Error("The run no longer owns its private Minecraft display.");
    const child = spawn(this.java, [
      ...javaProxyArguments(process.env),
      ...prepared.memory,
      "-XX:-CreateCoredumpOnCrash",
      "-Djava.awt.headless=true",
      `-Duser.home=${this.directory}`,
      `-Djava.io.tmpdir=${tmp}`,
      `-Dgh.agent.dir=${config.evidenceDir}`,
      `-Dgh.agent.goal=${config.goal}`,
      ...(process.env.GAMEHARNESS_GUI_TELEMETRY === "1" ? ["-Dgh.agent.gui_slots=true"] : []),
      ...(config.revealOresDiagnostic ? ["-Dgh.agent.reveal_ores=true"] : []),
      ...prepared.native,
      "-cp",
      libraries.join(path.delimiter),
      path.join(this.projectRoot,
        "mod/bootstrap/Bootstrap.java"),
    ], {
      cwd: this.directory,
      detached: true,
      stdio: prepared.stdio,
      env: {
        PATH: "/usr/bin:/bin", HOME: this.directory, TMPDIR: tmp, LANG: "C.UTF-8",
        ALSOFT_DRIVERS: "null",
        DISPLAY: config.display, XAUTHORITY: config.authority,
      },
    }) as ChildProcessWithoutNullStreams;
    const closed = new Promise<{ code: number | null; signal: NodeJS.Signals | null }>(
      (resolve) => child.once("close", (code, signal) => resolve({ code, signal })),
    );
    child.on("error", () => {});
    child.stdin.on("error", () => {});
    // Drain output without persisting third-party messages that could include launch arguments.
    const diagnostics = new Set<string>();
    const diagnose = (bytes: Buffer) => {
      for (const match of bytes.toString("utf8").matchAll(
        /(?:^|\n)(?:GameHarness launch category: ([A-Za-z0-9_.$]+)|GHFRAME ([A-Za-z0-9_.$]+:\d+))(?=\r?\n|$)/g,
      )) {
        const entry = match[1] ?? match[2]!;
        if (diagnostics.size < 24) diagnostics.add(entry);
      }
    };
    child.stdout.on("data", diagnose);
    child.stderr.on("data", diagnose);
    const args = this.gameArguments(profile, accessToken, assetIndex, `127.0.0.1:${config.port}`, assetsDir, prepared);
    child.stdin.end(JSON.stringify({ args }));
    return { child, closed, diagnostics };
  }


}
