import { spawn } from "node:child_process";
import { randomBytes, timingSafeEqual } from "node:crypto";
import { createServer, type Socket } from "node:net";
import { open, writeFile } from "node:fs/promises";
import path from "node:path";
import { performance } from "node:perf_hooks";
import { ownProcess, stopProcess } from "./processes.ts";

const WIDTH = 640;
const HEIGHT = 360;
const FRAME_BYTES = WIDTH * HEIGHT * 4;
const HEADER_BYTES = 24;
const RECORDING_BYTES = 256 * 1024 ** 2;
const FRAME_INTERVAL_MS = 1000 / 30;

export interface NativeRecordingSnapshot {
  started: boolean;
  closed: boolean;
  receivedFrames: number;
  writtenFrames: number;
  repeatedFrames: number;
  replacedFrames: number;
  skippedOutputSlots: number;
  firstCaptureAt: number | null;
  lastCaptureAt: number | null;
  error: string | null;
}

/** A private capture listener for one client; no system-screen permissions. */
export async function openNativeRecording(directory: string, seconds: number) {
  if (!Number.isSafeInteger(seconds) || seconds < 1 || seconds > 3600)
    throw new Error("Native recording needs a finite duration between 1 and 3600 seconds.");
  const ffmpeg = Bun.which("ffmpeg");
  if (!ffmpeg) throw new Error("FFmpeg is required for native recording.");
  const token = randomBytes(32).toString("hex");
  const ready = Promise.withResolvers<void>();
  void ready.promise.catch(() => {});
  const log = await open(path.join(directory, "recording.log"), "wx", 0o600);
  const child = spawn(ffmpeg, ["-nostdin", "-hide_banner", "-loglevel", "warning",
    "-f", "rawvideo", "-pixel_format", "rgba", "-video_size", `${WIDTH}x${HEIGHT}`,
    "-framerate", "30", "-i", "pipe:0", "-an", "-vf", "vflip",
    "-c:v", "libx264", "-threads", "1", "-preset", "veryfast", "-pix_fmt", "yuv420p",
    "-t", String(seconds), "-fs", String(RECORDING_BYTES), "-movflags", "+faststart",
    path.join(directory, "screen.mp4")], {
    env: { PATH: "/usr/bin:/bin", HOME: directory, LANG: "C.UTF-8" },
    stdio: ["pipe", "ignore", log.fd],
  });
  await log.close();
  const input = child.stdin!;
  const encoder = ownProcess(child);
  const state: NativeRecordingSnapshot = {
    started: false, closed: false, receivedFrames: 0, writtenFrames: 0,
    repeatedFrames: 0, replacedFrames: 0, skippedOutputSlots: 0,
    firstCaptureAt: null, lastCaptureAt: null, error: null,
  };
  let authenticated: Socket | null = null;
  let latest: { bytes: Buffer; sequence: number } | null = null;
  let lastWrittenSequence = 0;
  let lastWritten: Buffer | null = null;
  let stopping: Promise<void> | null = null;
  let outputTimer: ReturnType<typeof setTimeout> | null = null;
  let origin = 0;
  let nextSlot = 0;
  const sockets = new Set<Socket>();
  const fail = (reason: string) => {
    state.error ??= reason;
    ready.reject(new Error(reason));
    if (outputTimer) clearTimeout(outputTimer);
    outputTimer = null;
    input.end();
  };
  input.on("error", () => { if (!stopping) fail("Native video encoder input closed."); });
  child.on("error", () => fail("Native video encoder could not start."));
  void encoder.closed.then(() => {
    if (!stopping && state.writtenFrames < seconds * 30)
      fail("Native video encoder ended before its declared duration.");
  });

  const server = createServer(socket => {
    if (stopping || sockets.size >= 4) { socket.destroy(); return; }
    sockets.add(socket);
    socket.setNoDelay(true);
    socket.setTimeout(3000, () => socket.destroy());
    const bytes = Buffer.allocUnsafe(2 * (FRAME_BYTES + HEADER_BYTES));
    let buffered = 0;
    let admitted = false;
    let sequence = 0;
    let capturedAt = 0;
    socket.on("data", raw => {
      const chunk = Buffer.isBuffer(raw) ? raw : Buffer.from(raw);
      if (stopping || state.error) { socket.destroy(); return; }
      if (buffered + chunk.length > bytes.length) {
        if (admitted) fail("Native recording receive bound exceeded.");
        socket.destroy();
        return;
      }
      chunk.copy(bytes, buffered);
      buffered += chunk.length;
      if (!admitted) {
        const newline = bytes.subarray(0, buffered).indexOf(10);
        if (newline < 0) {
          if (buffered > 64) socket.destroy();
          return;
        }
        if (authenticated || newline !== 64 || !timingSafeEqual(bytes.subarray(0, 64), Buffer.from(token))) {
          socket.destroy();
          return;
        }
        admitted = true;
        authenticated = socket;
        // Minecraft can authenticate before its resources and world finish
        // loading. The match owner bounds startup until the first frame.
        socket.setTimeout(0);
        bytes.copyWithin(0, 65, buffered);
        buffered -= 65;
      }
      while (buffered >= HEADER_BYTES) {
        const nextSequence = bytes.readUInt32BE(4);
        const nextCaptureAt = Number(bytes.readBigUInt64BE(8));
        if (bytes.readUInt32BE(0) !== 0x47484252 || nextSequence <= sequence ||
          !Number.isSafeInteger(nextCaptureAt) || nextCaptureAt < capturedAt ||
          Math.abs(Date.now() - nextCaptureAt) > 5000 ||
          bytes.readUInt16BE(16) !== WIDTH || bytes.readUInt16BE(18) !== HEIGHT ||
          bytes.readUInt32BE(20) !== FRAME_BYTES) {
          fail("Native recording frame identity or dimensions are invalid.");
          socket.destroy();
          return;
        }
        if (buffered < HEADER_BYTES + FRAME_BYTES) break;
        if (latest && latest.sequence !== lastWrittenSequence) state.replacedFrames++;
        latest = { bytes: Buffer.from(bytes.subarray(HEADER_BYTES, HEADER_BYTES + FRAME_BYTES)), sequence: nextSequence };
        bytes.copyWithin(0, HEADER_BYTES + FRAME_BYTES, buffered);
        buffered -= HEADER_BYTES + FRAME_BYTES;
        sequence = nextSequence;
        capturedAt = nextCaptureAt;
        state.firstCaptureAt ??= capturedAt;
        state.lastCaptureAt = capturedAt;
        state.receivedFrames++;
        socket.setTimeout(5000);
        ready.resolve();
      }
    });
    socket.on("error", () => {});
    socket.on("close", () => {
      sockets.delete(socket);
      if (admitted && !stopping && state.writtenFrames < seconds * 30) fail("Native recording source disconnected.");
    });
  });
  server.on("error", () => fail("Native recording listener failed."));
  try {
    await new Promise<void>((resolve, reject) => {
      server.once("error", reject);
      server.listen({ host: "127.0.0.1", port: 0 }, () => {
        server.off("error", reject);
        resolve();
      });
    });
  } catch (error) {
    await stopProcess(encoder, "SIGTERM");
    throw error;
  }
  const address = server.address();
  if (!address || typeof address === "string") throw new Error("Native recording listener has no loopback port.");

  const output = () => {
    if (stopping || state.error) return;
    const elapsed = performance.now() - origin;
    const currentSlot = Math.floor(elapsed / FRAME_INTERVAL_MS);
    const missed = Math.max(0, currentSlot - nextSlot);
    if (missed > 3) {
      state.skippedOutputSlots += missed;
      fail("Native recording output exceeded its bounded timing tolerance.");
      return;
    }
    if (nextSlot >= seconds * 30) { input.end(); return; }
    const frame = latest;
    if (!frame || Date.now() - (state.lastCaptureAt ?? 0) > 2500) {
      fail("Native recording has no fresh owned frame.");
      return;
    }
    if (input.writableLength + (missed + 1) * FRAME_BYTES > FRAME_BYTES * 4) {
      fail("Native recording encoder exceeded its bounded input queue.");
      return;
    }
    // Fill delayed clock slots with the prior image to retain elapsed time.
    // The newest native sample enters only the current output slot.
    for (let slot = 0; slot <= missed && nextSlot < seconds * 30; slot++) {
      const repeatPrior = slot < missed && lastWritten !== null;
      const pixels = repeatPrior ? lastWritten! : frame.bytes;
      if (repeatPrior || frame.sequence === lastWrittenSequence) state.repeatedFrames++;
      input.write(pixels);
      state.writtenFrames++;
      nextSlot++;
    }
    state.skippedOutputSlots += missed;
    lastWritten = frame.bytes;
    lastWrittenSequence = frame.sequence;
    outputTimer = setTimeout(output, Math.max(0, origin + nextSlot * FRAME_INTERVAL_MS - performance.now()));
  };
  const stop = () => {
    if (stopping) return stopping;
    const done = Promise.withResolvers<void>();
    stopping = done.promise;
    if (outputTimer) clearTimeout(outputTimer);
    outputTimer = null;
    for (const socket of sockets) socket.destroy();
    input.end();
    void (async () => {
      await new Promise<void>(resolve => server.close(() => resolve()));
      const exited = await Promise.race([encoder.closed, Bun.sleep(5000).then(() => null)]);
      const final = exited ?? await stopProcess(encoder, "SIGTERM");
      if (state.started && final.code !== 0) state.error ??= "Native video encoder did not close cleanly.";
      state.closed = true;
      ready.reject(new Error("Native recorder closed before its first frame."));
      await writeFile(path.join(directory, "recording-summary.json"), JSON.stringify({
        width: WIDTH, height: HEIGHT, fps: 30, seconds, byteLimit: RECORDING_BYTES, ...state,
      }) + "\n", { mode: 0o600 });
    })().then(done.resolve, done.reject);
    return stopping;
  };
  return {
    port: address.port, token, ready: ready.promise, process: encoder,
    snapshot: (): NativeRecordingSnapshot => ({ ...state }),
    start() {
      if (state.started) return;
      if (stopping || state.error || !latest) throw new Error("Native recorder must receive an authenticated frame before starting.");
      state.started = true;
      origin = performance.now();
      output();
    },
    stop,
  };
}
export type NativeRecording = Awaited<ReturnType<typeof openNativeRecording>>;
