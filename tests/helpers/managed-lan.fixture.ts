import assert from "node:assert/strict";
import { mock } from "bun:test";
import { mkdir, mkdtemp, open, readFile, readdir, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import path from "node:path";
import { LAN_GUEST_NAME, offlineUuid } from "../../src/minecraft/local-profile.ts";
import type { ExistingWorld } from "../../src/minecraft/existing-world.ts";

const scenario = process.argv[2];
const hostId = "5b9e71e3-ea29-4e96-841c-421dda290614";
const agentId = "c50706b0-3ab7-4c89-8bb2-0721b4b1dbaf";
const guest = scenario === "guest";
const serverHostId = guest ? offlineUuid("HostFixture") : hostId;
const agent = guest ? { id: offlineUuid(LAN_GUEST_NAME), name: LAN_GUEST_NAME } : { id: agentId, name: "AgentFixture" };
const measured = Promise.withResolvers<number>();
if (["startup-timeout", "admission-timeout"].includes(scenario ?? "")) {
  const timeout = AbortSignal.timeout;
  AbortSignal.timeout = ms => timeout(ms === 300_000 ? 150 : ms);
}
let published = 0;
let released = 0;
const storage = await import("../../src/agent/storage.ts");
const worlds = await import("../../src/minecraft/existing-world.ts");
mock.module("../../src/agent/storage.ts", () => ({ ...storage,
  admitRun: async (_bytes: number, _lane: string, _recovery: unknown, _policy: unknown, _lease: unknown, signal: AbortSignal) => {
    assert(signal instanceof AbortSignal);
    if (scenario === "admission-timeout") {
      await new Promise<void>((_resolve, reject) => signal.addEventListener("abort", () => reject(signal.reason), { once: true }));
    }
    return () => { released++; };
  },
  diskBytes: () => measured.promise,
}));
mock.module("../../src/minecraft/existing-world.ts", () => ({ ...worlds,
  async stageLanWorld(_source: ExistingWorld, destination: string, id: string, _copy: unknown, _signal: unknown, local?: string) {
    assert.equal(id, agent.id);
    assert.equal(local, guest ? serverHostId : undefined);
    await mkdir(destination, { recursive: true });
    return { hostId, difficulty: "normal", hardcore: false };
  },
  async publishLanWorld(_source: ExistingWorld, checkpoint: string, target: string, _copy: unknown,
      _signal: unknown, _fd: number, mapping: unknown) {
    assert.deepEqual(mapping, guest ? { localHostId: serverHostId, agentId: agent.id } : undefined);
    assert.equal(target, hostId);
    assert.equal(await readFile(path.join(checkpoint, "fixture-human-change"), "utf8"), "human played before the agent started\n");
    published++;
  },
}));

const directory = await mkdtemp(path.join(tmpdir(), "managed-lan-"));
const sourceLock = await open(path.join(directory, "session.lock"), "w+");
try {
  const java = path.join(directory, "java-fixture");
  // A subprocess with the same console protocol as vanilla. The real managed
  // server owner, guard, stop evidence, and proxy argument path stay in use.
  await writeFile(java, `#!/bin/sh
printf '%s\n' "$$" > "$HOME/fixture-pid"
printf '%s\n' "$@" > "$HOME/fixture-argv"
printf '%s\n' 'human played before the agent started' > "$HOME/world/fixture-human-change"
${["startup-timeout", "admission-timeout"].includes(scenario ?? "") ? "" : `echo '[12:00:00] [Server thread/INFO]: Done (1.0s)! For help, type "help"'`}
${scenario === "save-failure" ? `echo '[12:00:00] [Server thread/WARN]: Failed to save player data for Fixture'` : ""}
IFS= read -r command || exit 1
if test "$command" = "list uuids"; then
  echo '[12:00:00] [Server thread/INFO]: There are 1 of a max of 2 players online: HostFixture (${serverHostId})'
  IFS= read -r command || exit 1
fi
test "$command" = stop || exit 2
echo '[12:00:01] [Server thread/INFO]: Stopping server'
echo '[12:00:01] [Server thread/INFO]: Saving worlds'
echo '[12:00:01] [Server thread/INFO]: ThreadedAnvilChunkStorage: All dimensions are saved'
`, { mode: 0o700 });
  const { startManagedLan } = await import("../../src/server/managed-lan.ts");
  const source = { bytes: 0, location: directory, sessionFd: sourceLock.fd } as ExistingWorld;
  const starting = startManagedLan(directory, source, agent, java, AbortSignal.timeout(5000), guest ? "HostFixture" : undefined);
  if (["startup-timeout", "admission-timeout"].includes(scenario ?? "")) {
    await assert.rejects(starting);
    assert.equal(published, 0);
    assert.equal(released, scenario === "admission-timeout" ? 0 : 1);
  } else {
  const managed = await starting;
  try {
    const runs = path.join(directory, "local/survival-agent/runs");
    const [run] = await readdir(runs);
    const server = path.join(runs, run!, "server");
    const args = (await readFile(path.join(server, "fixture-argv"), "utf8")).split("\n");
    assert(args.includes("-Dhttps.proxyHost=fixture.invalid"));
    assert(args.includes("-Dhttps.proxyPort=8443"));
    assert(args.find(arg => arg.startsWith("-Dhttp.nonProxyHosts="))?.includes("|127.*|"));

    const properties = (await readFile(path.join(server, "server.properties"), "utf8")).split("\n");
    for (const setting of ["server-ip=127.0.0.1", "max-players=2", "white-list=true", "enforce-whitelist=true", `online-mode=${!guest}`])
      assert(properties.includes(setting));
    assert.deepEqual(JSON.parse(await readFile(path.join(server, "whitelist.json"), "utf8")), [
      { uuid: serverHostId, name: guest ? "HostFixture" : "LANHost" }, { uuid: agent.id, name: agent.name },
    ]);
    if (guest || scenario === "normal" || scenario === "save-failure") {
      assert.equal(await managed.hostPresent(), true);
      measured.resolve(0);
    } else {
      if (scenario === "limit") measured.resolve(1_000_000_000);
      else measured.reject(new Error("private-fixture-path"));
      const pid = Number(await readFile(path.join(server, "fixture-pid"), "utf8"));
      const deadline = AbortSignal.timeout(3000);
      // The writer must be gone before the caller asks the server to close.
      while (await Bun.file(`/proc/${pid}/stat`).exists()) {
        deadline.throwIfAborted();
        await Bun.sleep(20);
      }
      assert(managed.shutdown.aborted);
      assert.match(managed.shutdown.reason.message, scenario === "limit" ? /storage limit/ : /verify shared world storage/);
      assert(!managed.shutdown.reason.message.includes("private-fixture-path"));
    }
    assert.equal(await managed.close(), scenario !== "save-failure");
    assert.equal(await managed.close(), scenario !== "save-failure");
    assert.equal(published, scenario === "save-failure" ? 0 : 1);
    assert.equal(released, 1);
  } finally {
    measured.resolve(0);
    await managed.close();
  }
  }
} finally {
  await sourceLock.close();
  await rm(directory, { recursive: true, force: true });
}
