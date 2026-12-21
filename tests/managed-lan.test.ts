import { expect, test } from "bun:test";
import { join } from "node:path";
import { offlineUuid } from "../src/minecraft/local-profile.ts";
import { LanHostPresence } from "../src/server/managed-lan.ts";

test("shared host departures are latched from authenticated connections between polls", () => {
  const hostId = "5b9e71e3-ea29-4e96-841c-421dda290614";
  const agentId = "c50706b0-3ab7-4c89-8bb2-0721b4b1dbaf";
  const presence = new LanHostPresence(hostId);
  const first = presence.nextDeparture;
  const authenticate = (name: string, id: string) => presence.observe(`[12:00:00] [User Authenticator #1/INFO]: UUID of player ${name} is ${id}`);
  const join = (name: string) => presence.observe(`[12:00:01] [Server thread/INFO]: ${name}[/127.0.0.1:41320] logged in with entity id 7 at (0.0, 65.0, 0.0)`);
  const leave = (name: string) => presence.observe(`[12:00:02] [Server thread/INFO]: ${name} lost connection: Disconnected`);

  authenticate("AgentFixture", agentId);
  join("AgentFixture");
  leave("AgentFixture");
  authenticate("HostFixture", hostId);
  leave("HostFixture"); // Authentication alone is insufficient to enter a play session.
  expect(first.aborted).toBe(false);
  join("HostFixture");
  leave("HostFixture");
  expect(first.aborted).toBe(true);
  const next = presence.nextDeparture;
  leave("HostFixture");
  expect(next.aborted).toBe(false);
  authenticate("RenamedHost", hostId);
  join("RenamedHost");
  leave("RenamedHost");
  expect(next.aborted).toBe(true);
});

test("a local guest leaves the host signal intact across repeated visits", () => {
  const presence = new LanHostPresence(offlineUuid("HostOne"), "HostOne");
  const join = (name: string) => presence.observe(`[12:00:01] [Server thread/INFO]: ${name}[IP hidden] logged in with entity id 3 at (1, 2, 3)`);
  const leave = (name: string) => presence.observe(`[12:00:02] [Server thread/INFO]: ${name} lost connection: Disconnected`);
  for (let i = 0; i < 2; i++) {
    const next = presence.nextDeparture;
    join("HostOne");
    join("HarnessAgent");
    leave("HarnessAgent");
    expect(next.aborted).toBe(false);
    leave("HostOne");
    expect(next.aborted).toBe(true);
  }
  expect(() => new LanHostPresence(offlineUuid("Other"), "HostOne")).toThrow("mismatch");
});

for (const scenario of ["normal", "guest", "limit", "accounting", "startup-timeout", "admission-timeout", "save-failure"]) {
  test(`shared server publishes a clean human save and owns its disk stop (${scenario})`, async () => {
    const child = Bun.spawn([process.execPath, join(import.meta.dir, "helpers/managed-lan.fixture.ts"), scenario], {
      env: { ...process.env, HTTP_PROXY: "http://fixture.invalid:8080", HTTPS_PROXY: "http://fixture.invalid:8443", NO_PROXY: "localhost" },
      stdout: "pipe", stderr: "pipe",
    });
    const [code, stdout, stderr] = await Promise.all([
      child.exited, new Response(child.stdout).text(), new Response(child.stderr).text(),
    ]);
    expect({ code, stdout, stderr }).toEqual({ code: 0, stdout: "", stderr: "" });
  }, 10_000);
}

for (const scenario of ["guest-ask", "guest-stop", "guest-end", "guest-no-name", "guest-wrong-profile",
    "early-departure", "human-save", "wrong-player", "observer-failure", "replaced-before-progress", "operator-stop", "player-stop", "heartbeat-stop", "repeat-save-failure"]) {
  test(`shared LAN supervisor applies host exit and reconnect policy (${scenario})`, async () => {
    const child = Bun.spawn([process.execPath, join(import.meta.dir, "helpers/shared-lan-run.fixture.ts"), scenario], {
      stdout: "pipe", stderr: "pipe",
    });
    const [code, stdout, stderr] = await Promise.all([
      child.exited, new Response(child.stdout).text(), new Response(child.stderr).text(),
    ]);
    expect({ code, stdout, stderr }).toEqual({ code: 0, stdout: "", stderr: "" });
  }, 10_000);
}

test("player-save failure monitoring is confined to the shared-world owner", async () => {
  const { own } = await import("../src/agent/run.ts");
  const { EventEmitter } = await import("node:events");
  const { PassThrough } = await import("node:stream");
  const make = () => Object.assign(new EventEmitter(), { stdout: new PassThrough(), stdin: new PassThrough() });
  const solo = make(), shared = make();
  const closed = Promise.resolve({ code: 0, signal: null });
  const normal = own(solo as unknown as Parameters<typeof own>[0], closed);
  const managed = own(shared as unknown as Parameters<typeof own>[0], closed, true);
  const line = "[12:00:00] [Server thread/ERROR]: Failed to save player data for Player\n";
  solo.stdout.write(line);
  shared.stdout.write(line);
  expect(normal.playerSaveFailed).toBeUndefined();
  expect(managed.playerSaveFailed).toBe(true);
  solo.stdout.destroy(); solo.stdin.destroy(); shared.stdout.destroy(); shared.stdin.destroy();
});
