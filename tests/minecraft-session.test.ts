import { expect, test } from "bun:test";
import { mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";

for (const scenario of ["ready", "recheck", "host-denied", "mismatch-id", "mismatch-name", "http", "reader", "provider", "aborted",
    "pinned", "pinned-reader-mismatch", "pinned-service-mismatch"]) {
  test(`official session readiness uses the production verifier (${scenario})`, async () => {
    const child = Bun.spawn([process.execPath, join(import.meta.dir, "helpers/minecraft-session.fixture.ts"), scenario], {
      stdout: "pipe", stderr: "pipe",
    });
    const [code, stdout, stderr] = await Promise.all([
      child.exited, new Response(child.stdout).text(), new Response(child.stderr).text(),
    ]);
    expect({ code, stdout, stderr }).toEqual({ code: 0, stdout: "official-session fixture passed\n", stderr: "" });
  });
}

test("official Launcher reselects the pinned agent when the host switches the active account", async () => {
  const source = await mkdtemp(join(tmpdir(), "launcher-profiles-"));
  const helper = join(import.meta.dir, "../mod/bootstrap/launcher-auth.py");
  const agentId = "c50706b0-3ab7-4c89-8bb2-0721b4b1dbaf";
  const hostId = "5b9e71e3-ea29-4e96-841c-421dda290614";
  const agent = { id: agentId.replaceAll("-", "").toUpperCase(), name: "AgentFixture" };
  const host = { id: hostId, name: "HostFixture" };
  const run = async (pin?: string) => {
    const child = Bun.spawn(["/usr/bin/python3", helper, source, ...(pin ? [pin] : [])], { stdout: "pipe", stderr: "pipe" });
    const [code, stdout] = await Promise.all([child.exited, new Response(child.stdout).text()]);
    return { code, output: stdout ? JSON.parse(stdout) : null };
  };
  try {
    await writeFile(join(source, "launcher_accounts.json"), JSON.stringify({ activeAccountLocalId: "host", accounts: {
      host: { minecraftProfile: host, accessToken: "synthetic-host" },
      agent: { minecraftProfile: agent, accessToken: "synthetic-agent" },
    } }));
    expect(await run()).toEqual({ code: 0, output: { tokens: ["synthetic-host"], profile: host } });
    expect(await run(agentId)).toEqual({ code: 0, output: { tokens: ["synthetic-agent"], profile: agent } });
    expect(await run("5fb7d05b-5ba0-4129-ba03-aed41b2a3034")).toEqual({ code: 1, output: null });
  } finally { await rm(source, { recursive: true, force: true }); }
});

test("only the named LAN entry uses a local guest session", async () => {
  const { MinecraftClient } = await import("../src/minecraft/client.ts");
  const client = new MinecraftClient(process.cwd(), { sourceMinecraft: "/synthetic/never-read" });
  const config = { runtimeCache: "/synthetic", port: 25565, goal: "diamond", evidenceDir: "/synthetic",
    display: ":99", authority: "/synthetic", stillOwned: () => true };
  const reached = new Error("local dependencies entry");
  await expect(client.launchLanAgent({ ...config, joinLan: true, lanGuest: true, onSetup: phase => {
    expect(phase).toBe("client_dependencies"); throw reached;
  } }, new AbortController().signal)).rejects.toBe(reached);
  const official = new Error("official session entry");
  const oldConfig = { ...config, joinLan: true, lanGuest: true, onSetup: (phase: string) => {
    expect(phase).toBe("client_session_check"); throw official;
  } };
  await expect(client.launchAgent(oldConfig, new AbortController().signal)).rejects.toBe(official);
});
