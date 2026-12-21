import { expect, test } from "bun:test";
import { once } from "node:events";
import { spawn } from "node:child_process";
import { mkdtemp, open, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { macCapture, macRecorderArgs } from "../src/agent/mac-capture.ts";
import { macOS, captureTools } from "../src/agent/platform.ts";
import { clientLibraryAllowed } from "../src/minecraft/client.ts";
import { lockMacDesktop } from "../src/server/desktop-lock.ts";
import { AgentVideo } from "../src/server/video.ts";

test("Minecraft selects one LWJGL architecture when both have the same osx rule", () => {
  const apple = (classifier: string) => ({
    name: `org.lwjgl:lwjgl:3.3.3:${classifier}`, rules: [{ action: "allow", os: { name: "osx" } }],
  });
  const libraries = [apple("natives-macos"), apple("natives-macos-arm64")];
  expect(libraries.filter(lib => clientLibraryAllowed(lib, "darwin", "arm64"))).toEqual([libraries[1]!]);
  expect(libraries.filter(lib => clientLibraryAllowed(lib, "darwin", "x64"))).toEqual([libraries[0]!]);
  expect(libraries.filter(lib => clientLibraryAllowed(lib, "linux", "x64"))).toEqual([]);
  expect(clientLibraryAllowed({ name: "common" }, "darwin", "arm64")).toBe(true);
});

test.skipIf(!macOS)("native desktop holds the exclusive data lock through shutdown", async () => {
  const root = await mkdtemp(join(tmpdir(), "desktop-lock-"));
  try {
    const release = lockMacDesktop(root);
    try { expect(() => lockMacDesktop(root)).toThrow("Cannot lock"); }
    finally { release(); }
    lockMacDesktop(root)();
  } finally { await rm(root, { recursive: true }); }
});

test.skipIf(!macOS)("one private frame pipe records H.264 and streams complete JPEGs without X11", async () => {
  const tools = captureTools();
  expect(tools.kind).toBe("mac");
  if (!tools.ffmpeg) throw new Error("Install FFmpeg for the recording test");
  const source = await macCapture();
  const live = new AgentVideo();
  const dir = await mkdtemp(join(tmpdir(), "frame-test-"));
  const file = join(dir, "test.mp4");
  const child = spawn(tools.ffmpeg, macRecorderArgs(source.framePipe, file), { stdio: ["ignore", "pipe", "ignore"] });
  const closed = once(child, "close");
  try {
    source.publish(child.stdout);
    const response = live.open({ ...source, ffmpeg: tools.ffmpeg, live: source.stillOwned },
      AbortSignal.timeout(8000), Date.now() + 8000, {});
    const first = response!.body!.getReader().read();
    const writer = await open(source.framePipe, "w");
    try {
      for (let i = 0; i < 24; i++) {
        await writer.writeFile(Buffer.alloc(1280 * 720 * 4, i * 10));
        await Bun.sleep(33);
      }
    } finally { await writer.close(); }
    await source.finish();
    expect((await closed)[0]).toBe(0);
    expect(Buffer.from((await first).value!).toString("ascii", 0, 14)).toBe("--agentframe\r\n");
    const probe = Bun.spawnSync(["ffprobe", "-v", "error", "-show_entries", "stream=codec_name,width,height,r_frame_rate", "-of", "json", file]);
    expect(JSON.parse(probe.stdout.toString()).streams).toMatchObject([
      { codec_name: "h264", width: 1280, height: 720, r_frame_rate: "30/1" },
    ]);
  } finally {
    if (child.exitCode === null) child.kill("SIGKILL");
    await live.close();
    await source.close();
    await rm(dir, { recursive: true });
  }
  expect(source.stillOwned()).toBe(false);
}, 15000);
