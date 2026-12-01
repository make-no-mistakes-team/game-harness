import { spawn } from "node:child_process";
import { mkdir, mkdtemp, open, writeFile, rm } from "node:fs/promises";
import path from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import { copyWorldTree, drainVanillaServer, loopbackPort, own, serverProperties } from "../agent/run.ts";
import { serverSaveEvidence } from "../agent/operator-stop.ts";
import { admitRun, diskBytes } from "../agent/storage.ts";
import { createWriterLease } from "../agent/writer-lease.ts";
import { privateJson } from "../minecraft/client.ts";
import { canonicalPlayerId, publishLanWorld, stageLanWorld, type ExistingWorld } from "../minecraft/existing-world.ts";

// The server receives a vanilla stop request even if the desktop process dies.
const watchParent = `
import os
import select
import subprocess
import sys

server = subprocess.Popen(sys.argv[1:], stdin=subprocess.PIPE, pass_fds=(3, 4))
while server.poll() is None:
    if not select.select([0], [], [], .25)[0]:
        continue
    data = os.read(0, 4096)
    try:
        server.stdin.write(data or b"stop\\n")
        server.stdin.flush()
    except BrokenPipeError:
        break
    if not data:
        try:
            sys.exit(server.wait(timeout=60))
        except subprocess.TimeoutExpired:
            server.terminate()
            try:
                sys.exit(server.wait(timeout=5))
            except subprocess.TimeoutExpired:
                server.kill()
                break
sys.exit(server.wait())
`;

export async function startManagedLan(root: string, source: ExistingWorld, agent: { id: string; name: string },
    java: string, signal: AbortSignal) {
  const runs = path.join(root, "local/survival-agent/runs");
  await mkdir(runs, { recursive: true, mode: 0o700 });
  const directory = await mkdtemp(path.join(runs, `${new Date().toISOString().replaceAll(":", "-")}-lan-world-`));
  const serverDir = path.join(directory, "server");
  const world = path.join(serverDir, "world");
  let lease: Awaited<ReturnType<typeof createWriterLease>> | undefined;
  let release: (() => void) | undefined;
  let server: ReturnType<typeof own> | undefined;
  let completed: Promise<boolean> | undefined;
  let hostId: string | undefined;
  let hostQuery: ReturnType<typeof Promise.withResolvers<boolean | null>> | undefined;
  let ready = false;
  let failure = false;
  const reserve = source.bytes + 1_000_000_000;
  const env = { PATH: "/usr/bin:/bin", HOME: serverDir, LANG: "C.UTF-8" };
  const copy = (from: string, to: string, activeSignal: AbortSignal, fd?: number) =>
    copyWorldTree(from, to, activeSignal, env, fd, lease?.fd);

  function close(save: boolean) {
    return completed ??= (async () => {
      try {
        if (!server && !release) await rm(directory, { recursive: true, force: true });
        const evidence = await drainVanillaServer(server);
        if (!save || !server || !ready || !hostId || !lease || serverSaveEvidence(server, evidence) !== true) return false;
        await publishLanWorld(source, world, hostId, copy, AbortSignal.timeout(120_000), lease.fd);
        return true;
      } finally {
        try { if (!server || server.exit) release?.(); }
        finally { await lease?.close(); }
      }
    })();
  }

  try {
    lease = await createWriterLease(directory, signal);
    // A retained world occupies the existing second local slot. The agent can
    // reconnect through the normal primary LAN runner with its remaining budget.
    release = await admitRun(reserve, "diagnostic", undefined, undefined, lease.receipt);
    const port = await loopbackPort();
    await mkdir(serverDir, { mode: 0o700 });
    const players = await stageLanWorld(source, world, agent.id, copy, signal);
    hostId = players.hostId;
    await privateJson(path.join(directory, "recovery.json"), { source: source.location, hostId, agentId: agent.id });
    const properties = serverProperties(port).replace("online-mode=false", "online-mode=true")
      .replace("difficulty=normal", `difficulty=${players.difficulty}`).replace("hardcore=false", `hardcore=${players.hardcore}`)
      .replace("max-players=1", "max-players=2\nwhite-list=true\nenforce-whitelist=true");
    await Promise.all([
      writeFile(path.join(serverDir, "server.properties"), properties, { mode: 0o600 }),
      writeFile(path.join(serverDir, "eula.txt"), "eula=true\n", { mode: 0o600 }),
      // Vanilla validates whitelist membership by UUID. The host's display name
      // is learned from the authenticated login, so it need not be stored here.
      privateJson(path.join(serverDir, "whitelist.json"), [{ uuid: hostId, name: "LANHost" }, { uuid: agent.id, name: agent.name }]),
    ]);
    const log = await open(path.join(directory, "server.stderr.log"), "wx", 0o600);
    try {
      signal.throwIfAborted();
      const runtime = path.join(root, "local/runtime/minecraft/server-1.21.4.jar");
      server = own(spawn("/usr/bin/python3", ["-I", "-S", "-c", watchParent, java,
        "-Xms512M", "-Xmx2048M", "-XX:-CreateCoredumpOnCrash", `-Duser.home=${serverDir}`, "-jar", runtime, "nogui"], {
        cwd: serverDir, env, detached: true, stdio: ["pipe", "pipe", log.fd, lease.fd, source.sessionFd],
      }));
    } finally { await log.close(); }
    let pending = "";
    server.child.stdout!.on("data", (chunk: Buffer) => {
      const lines = (pending + chunk.toString("utf8")).split("\n");
      pending = (lines.pop() ?? "").slice(-8192);
      for (const line of lines) {
        if (/\[Server thread\/INFO\]: Done \([^)]+\)! For help, type "help"/.test(line)) ready = true;
        const listed = /\[Server thread\/INFO\]: There are (\d+) of a max of \d+ players online(?::\s*(.*))?$/.exec(line.trimEnd());
        if (!listed || !hostQuery) continue;
        const profiles = [...(listed[2] ?? "").matchAll(/\(([0-9a-f-]{36})\)/g)].map(value => canonicalPlayerId(value[1]!));
        const query = hostQuery;
        hostQuery = undefined;
        query.resolve(profiles.length === Number(listed[1]) && profiles.every(Boolean) ? profiles.includes(hostId) : null);
      }
    });
    const running = server;
    void running.closed.then(() => hostQuery?.resolve(null));
    while (!ready) {
      if (running.exit) throw new Error("The shared server exited during startup.");
      await delay(100, undefined, { signal });
    }
    // Apply the same physical storage protection as the ordinary owned server.
    const meter = (async () => {
      while (!running.exit && !completed) {
        if (await diskBytes(directory) >= reserve - 128_000_000) { failure = true; return; }
        await delay(1000);
      }
    })().catch(() => { failure = true; });
    return {
      port,
      alive: () => !running.exit && !failure,
      async hostPresent() {
        if (running.exit) return null;
        if (hostQuery) return hostQuery.promise;
        const query = hostQuery = Promise.withResolvers<boolean | null>();
        // Keep an expired query in place until its reply is consumed, so an old
        // player list cannot answer a newer check about whether the host is online.
        const timer = setTimeout(() => query.resolve(null), 2000);
        running.child.stdin!.write("list uuids\n", error => { if (error) query.resolve(null); });
        try { return await query.promise; }
        finally { clearTimeout(timer); }
      },
      async close(save: boolean) {
        const result = await close(save);
        await meter;
        return result;
      },
    };
  } catch (error) {
    await close(false);
    throw error;
  }
}

export type ManagedLan = Awaited<ReturnType<typeof startManagedLan>>;
