import { spawn } from "node:child_process";
import { expect, spyOn, test } from "bun:test";
import { once } from "node:events";
import { constants, mkdirSync, renameSync, writeFileSync } from "node:fs";
import { access, mkdir, mkdtemp, open, readFile, rename, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { macCapture } from "../src/agent/mac-capture.ts";
import { osMonotonicNs } from "../src/agent/paths.ts";
import { finalRunEvidence } from "../src/agent/run.ts";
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
  const child = source.startRecorder(tools.ffmpeg, file, dir, process.env, "ignore");
  const closed = once(child, "close");
  try {
    const response = live.open({ ...source, ffmpeg: tools.ffmpeg, live: source.stillOwned },
      AbortSignal.timeout(8000), Date.now() + 8000, {});
    const first = firstPreview(response!.body!);
    const writer = await open(`/dev/fd/${source.frameDescriptors[0]}`, constants.O_WRONLY);
    try {
      for (let i = 0; i < 24; i++) {
        await writer.writeFile(Buffer.alloc(1280 * 720 * 4, i * 10));
        await Bun.sleep(33);
      }
    } finally { await writer.close(); }
    await source.finish();
    expect((await closed)[0]).toBe(0);
    const jpeg = await first;
    const decoded = Bun.spawnSync([tools.ffmpeg, "-v", "error", "-f", "mjpeg", "-i", "pipe:0",
      "-frames:v", "1", "-f", "image2pipe", "-vcodec", "ppm", "pipe:1"], { stdin: jpeg });
    expect(decoded.exitCode).toBe(0);
    expect(decoded.stdout.toString("ascii", 0, 15)).toStartWith("P6\n960 540\n255\n");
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

test.skipIf(!macOS)("closing a displaced capture preserves even a replacement preview socket pathname", async () => {
  const capture = await macCapture();
  const dir = dirname(capture.authority), moved = dir + "-moved";
  await rename(dir, moved);
  try {
    await mkdir(dir, { mode: 0o700 });
    for (const name of ["sentinel", "preview.sock", "rgba", "start", "owner"])
      await writeFile(join(dir, name), "replacement");
    expect(capture.stillOwned()).toBe(false);
    await expect(capture.close()).rejects.toThrow("Preserving");
    for (const name of ["sentinel", "preview.sock", "rgba", "start", "owner"])
      expect(await readFile(join(dir, name), "utf8")).toBe("replacement");
    await access(join(moved, "owner"));
  } finally {
    await rm(dir, { recursive: true, force: true });
    await rm(moved, { recursive: true, force: true });
  }
});

test.skipIf(!macOS)("capture cleanup refuses unexpected contents and removes an intact private directory", async () => {
  const capture = await macCapture();
  const dir = dirname(capture.authority);
  try {
    await writeFile(join(dir, "unexpected"), "preserve");
    await expect(capture.close()).rejects.toThrow("Preserving");
    expect(await readFile(join(dir, "unexpected"), "utf8")).toBe("preserve");
    await access(capture.authority);
  } finally { await rm(dir, { recursive: true, force: true }); }
  const clean = await macCapture();
  expect(clean.stillOwned()).toBe(true);
  await clean.close();
  await expect(access(dirname(clean.authority))).rejects.toMatchObject({ code: "ENOENT" });
});

async function firstPreview(stream: ReadableStream<Uint8Array>) {
  const reader = stream.getReader();
  let bytes: Buffer = Buffer.alloc(0);
  try {
    while (bytes.length <= 2_000_512) {
      const part = await reader.read();
      if (part.done) throw new Error("Truncated preview");
      bytes = Buffer.concat([bytes, part.value]);
      const end = bytes.indexOf("\r\n\r\n");
      if (end < 0) continue;
      const header = bytes.toString("ascii", 0, end);
      expect(header.startsWith("--agentframe\r\n")).toBe(true);
      expect(header).toMatch(/\r\nContent-Type:\s*image\/jpeg/i);
      const size = Number(/\r\nContent-length:\s*(\d+)/i.exec(header)?.[1]);
      if (!(size > 0 && size <= 2_000_000)) throw new Error("Invalid preview size");
      if (bytes.length >= end + 4 + size) return bytes.subarray(end + 4, end + 4 + size);
    }
    throw new Error("Oversized preview");
  } finally { await reader.cancel(); }
}

test("preview framing survives split boundaries and refuses a truncated payload", async () => {
  const stream = (last: string) => new ReadableStream<Uint8Array>({
    start(controller) {
      for (const part of ["--age", "ntframe\r\nContent-Type: image/jpeg\r\nContent-len", "gth: 4\r\n\r", "\nab", last])
        controller.enqueue(Buffer.from(part));
      controller.close();
    },
  });
  expect((await firstPreview(stream("cd\r\n--agentframe"))).toString()).toBe("abcd");
  await expect(firstPreview(stream("c"))).rejects.toThrow("Truncated");
});

test.skipIf(!macOS)("setup failure never removes a replacement directory", async () => {
  let dir = "";
  const mocked = spyOn(Bun, "spawnSync").mockImplementation((args: any) => {
    dir = dirname(args.at(-1));
    renameSync(dir, dir + "-moved");
    mkdirSync(dir, { mode: 0o700 });
    writeFileSync(join(dir, "sentinel"), "unrelated");
    throw new Error("setup failed");
  });
  try {
    await expect(macCapture()).rejects.toThrow("Preserving");
    expect(await readFile(join(dir, "sentinel"), "utf8")).toBe("unrelated");
  } finally {
    mocked.mockRestore();
    if (dir.startsWith("/tmp/gameharness-frames-")) {
      await rm(dir, { recursive: true, force: true });
      await rm(dir + "-moved", { recursive: true, force: true });
    }
  }
});

for (const scenario of ["displaced paths", "short encoder pause", "stall through shutdown", "ordinary claim"] as const) {
  test.skipIf(!macOS)(`native frame writer handles ${scenario}`, async () => {
    const dir = await mkdtemp(join(tmpdir(), "writer-probe-"));
    const packageDir = join(import.meta.dir, "../mod/src/client/java/io/gameharness/survival");
    const source = await macCapture();
    const original = dirname(source.authority), moved = original + "-moved";
    let encoder, writer, displaced = false;
    try {
      const compile = Bun.spawnSync(["javac", "-d", dir, join(packageDir, "FrameWriter.java"),
        join(packageDir, "RecordingClock.java"), join(import.meta.dir, "helpers/FrameWriterProbe.java")]);
      expect(compile.exitCode).toBe(0);
      const video = join(dir, "recording.mp4");
      encoder = source.startRecorder("ffmpeg", video, dir, process.env, "ignore", false);
      const closed = once(encoder, "close");
      writer = spawn("java", ["-XstartOnFirstThread", "-cp", dir, "io.gameharness.survival.FrameWriterProbe"], {
        stdio: ["pipe", "pipe", "inherit", ...source.frameDescriptors],
      });
      const written = once(writer, "close");
      await once(writer.stdout!, "data");
      const stalled = scenario === "stall through shutdown";
      if (scenario === "displaced paths") {
        await rename(original, moved);
        displaced = true;
        await mkdir(original, { mode: 0o700 });
        for (const name of ["start", "rgba"]) await writeFile(join(original, name), "unchanged");
        writer.stdin!.write("1");
        await Bun.sleep(500);
        expect(source.stillOwned()).toBe(false);
      } else if (scenario === "short encoder pause") {
        encoder.kill("SIGSTOP");
        writer.stdin!.write("1");
        await Bun.sleep(400);
        encoder.kill("SIGCONT");
        // Advancing counts must keep the recorder healthy past the watchdog interval.
        await Bun.sleep(2600);
        expect(source.problem()).toBeNull();
      } else {
        writer.stdin!.write("1");
        await Bun.sleep(500);
        if (stalled) encoder.kill("SIGSTOP");
        await Bun.sleep(900);
        expect(source.problem()).toBeNull();
      }
      const claimNs = osMonotonicNs();
      writer.stdin!.end();
      expect((await written)[0]).toBe(0);
      const firstFrameNs = source.startTime();
      expect(firstFrameNs).toBeGreaterThan(0n);
      await source.finish();
      if (stalled) encoder.kill("SIGCONT");
      expect((await closed)[0]).toBe(0);
      const frames = source.finalFrameCount();
      const probe = Bun.spawnSync(["ffprobe", "-v", "error", "-count_frames", "-select_streams", "v:0",
        "-show_entries", "stream=nb_read_frames", "-of", "csv=p=0", video]);
      expect(probe.exitCode).toBe(0);
      expect(frames).toBeGreaterThan(0);
      expect(frames).toBe(Number(probe.stdout.toString().trim()));
      const evidence = await finalRunEvidence(dir, video, 0, async () => ({
        verified: true, reason: "fixture save", mined: 0, crafted: 1, pickedUp: 0,
      }), undefined, { firstFrameNs, claimNs, frames });
      expect(evidence.verification?.verified).toBe(true);
      if (stalled) expect(evidence.rejection?.status).toBe("recorder_exit");
      else expect(evidence.rejection).toBeNull();
      if (displaced) {
        for (const name of ["start", "rgba"]) expect(await readFile(join(original, name), "utf8")).toBe("unchanged");
      }
    } finally {
      if (writer?.exitCode === null) writer.kill("SIGKILL");
      if (encoder?.exitCode === null) encoder.kill("SIGKILL");
      if (displaced) {
        await expect(source.close()).rejects.toThrow("Preserving");
        await rm(original, { recursive: true, force: true });
        await rm(moved, { recursive: true, force: true });
      } else await source.close();
      await rm(dir, { recursive: true, force: true });
    }
  }, 15000);
}
