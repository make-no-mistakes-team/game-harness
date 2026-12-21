import { randomUUID } from "node:crypto";
import { spawn } from "node:child_process";
import { constants, readSync } from "node:fs";
import { osMonotonicNs } from "./paths.ts";
import { captureDirectory, listenOnCaptureSocket } from "./capture-directory.ts";
import { open, writeFile, type FileHandle } from "node:fs/promises";
import { createServer, type Socket } from "node:net";
import path from "node:path";
import type { Readable } from "node:stream";

export const macRecordingFps = 30;
export const macDisplay = "minecraft-framebuffer";
export const previewSocket = (authority: string) => path.join(path.dirname(authority), "preview.sock");

// Java writes raw, bottom-up RGBA into a private FIFO. The same encoder makes
// both outputs. No desktop capture API or additional process per viewer.
function macRecorderArgs(video: string, preview: boolean) {
  return [
    "-hide_banner", "-loglevel", "warning", "-nostats", "-nostdin", "-filter_threads", "2",
    "-f", "rawvideo", "-pixel_format", "rgba", "-video_size", "1280x720",
    "-stats_period", "0.25", "-progress", "pipe:3",
    "-framerate", String(macRecordingFps), "-i", "pipe:0",
    "-an", "-vf", "vflip", "-c:v", "libx264", "-threads", "4", "-preset", "veryfast", "-tune", "zerolatency",
    "-crf", "23", "-maxrate", "3500k", "-bufsize", "3500k", "-pix_fmt", "yuv420p", "-g", "60",
    "-movflags", "+frag_keyframe+empty_moov+default_base_moof", video,
    ...(preview ? ["-an", "-vf", "vflip,fps=15,scale=960:540", "-c:v", "mjpeg", "-pix_fmt", "yuvj420p", "-threads", "2",
      "-q:v", "5", "-f", "mpjpeg", "-boundary_tag", "agentframe", "pipe:1"] : []),
  ];
}

export async function macCapture() {
  const directory = await captureDirectory();
  const { dir } = directory;
  const framePipe = path.join(dir, "rgba");
  const authority = path.join(dir, "owner");
  const viewers = new Set<Socket>();
  const server = createServer(socket => {
    if (viewers.size >= 4) return socket.destroy();
    viewers.add(socket);
    socket.on("error", () => socket.destroy());
    socket.on("close", () => viewers.delete(socket));
  });
  const handles: FileHandle[] = [];
  const finish = async () => { await Promise.all(handles.map(handle => handle.close())); };
  const close = async () => {
    for (const viewer of viewers) viewer.destroy();
    if (server.listening) server.close();
    try { await finish(); }
    finally { await directory.close(); }
  };
  try {
    await writeFile(authority, randomUUID(), { flag: "wx", mode: 0o600 });
    directory.remember("owner");
    const start = await open(path.join(dir, "start"), "wx+", 0o600);
    handles.push(start);
    directory.remember("start");
    directory.verify("start", start.fd, "file");
    const parent = process.ppid;
    const stillOwned = () => parent === process.ppid && directory.owned();
    if (Bun.spawnSync(["/usr/bin/mkfifo", "-m", "600", framePipe]).exitCode !== 0)
      throw new Error("Cannot create the private Minecraft recording pipe.");
    directory.remember("rgba");
    await listenOnCaptureSocket(server, directory);
    // Pin both ends before either child starts. The temporary nonblocking
    // opener permits opening the blocking endpoints in either order.
    const keeper = await open(framePipe, constants.O_RDWR | constants.O_NONBLOCK | constants.O_NOFOLLOW);
    handles.push(keeper);
    directory.verify("rgba", keeper.fd, "fifo");
    const writer = await open(framePipe, constants.O_WRONLY | constants.O_NOFOLLOW);
    handles.push(writer);
    directory.verify("rgba", writer.fd, "fifo");
    const reader = await open(framePipe, constants.O_RDONLY | constants.O_NOFOLLOW);
    handles.push(reader);
    directory.verify("rgba", reader.fd, "fifo");
    await keeper.close();

    const stamp = Buffer.alloc(20);
    let firstFrame: bigint | null = null;
    const startTime = () => {
      if (firstFrame !== null) return firstFrame;
      const count = readSync(start.fd, stamp, 0, stamp.length, 0);
      if (!count) return null;
      const text = stamp.toString("utf8", 0, count);
      if (!/^\d{1,20}$/.test(text)) throw new Error("Invalid frame timestamp");
      firstFrame = BigInt(text);
      return firstFrame;
    };
    let lastFrame = 0, lastProgress: bigint | null = null;
    let finalFrames: number | null = null;
    return {
      display: macDisplay, authority, stillOwned, finish,
      frameDescriptors: [writer.fd, start.fd] as const,
      finalFrameCount: () => finalFrames,
      startTime() {
        const first = startTime();
        if (first === null) throw new Error("Missing frame timestamp");
        return first;
      },
      problem() {
        if (!stillOwned()) return "The run lost ownership of its private capture.";
        // The JVM writer itself can be asleep inside write(2). Watch the
        // encoder's advancing output count even when there are no viewers.
        const since = lastProgress ?? startTime();
        if (since !== null && osMonotonicNs() - since > 2_000_000_000n)
          return "Minecraft recording stopped advancing.";
        return null;
      },
      startRecorder(ffmpeg: string, video: string, cwd: string, env: NodeJS.ProcessEnv, log: number | "ignore", preview = true) {
        if (!stillOwned()) throw new Error("Lost ownership of the capture directory.");
        const child = spawn(ffmpeg, macRecorderArgs(video, preview), {
          cwd, env, detached: true, stdio: [reader.fd, preview ? "pipe" : "ignore", log, "pipe"],
        });
        let pending = "";
        let reportFrames: number | null = null;
        const progress = child.stdio[3] as Readable | null;
        if (!progress) return child; // The owner handles spawn errors and premature exits.
        progress.on("error", () => { /* Missing updates are handled by problem(). */ });
        progress.on("data", (chunk: Buffer) => {
          const lines = (pending + chunk.toString("ascii")).split("\n");
          pending = lines.pop()!.slice(-80);
          for (const line of lines) {
            // Only the final report proves the encoded length. The previous
            // watchdog sample may predate a catch-up during recorder drain.
            if (line.startsWith("progress=")) {
              if (line === "progress=end" && reportFrames === lastFrame) finalFrames = reportFrames;
              reportFrames = null;
              continue;
            }
            const frame = Number(/^frame=\s*(\d+)$/.exec(line)?.[1]);
            if (!Number.isSafeInteger(frame)) continue;
            reportFrames = frame;
            if (frame > lastFrame) {
              lastFrame = frame;
              lastProgress = osMonotonicNs();
            }
          }
        });
        if (preview) this.publish(child.stdout!);
        return child;
      },
      publish(output: Readable) {
        // Wait for a complete MIME boundary before admitting each new viewer.
        const boundary = Buffer.from("--agentframe\r\n");
        let pending: Buffer = Buffer.alloc(0);
        output.on("data", (chunk: Buffer) => {
          if (!viewers.size) { pending = Buffer.alloc(0); return; }
          pending = Buffer.concat([pending, chunk]);
          for (;;) {
            const start = pending.indexOf(boundary);
            if (start < 0) { pending = pending.subarray(-boundary.length); break; }
            pending = pending.subarray(start);
            const end = pending.indexOf(boundary, boundary.length);
            if (end < 0) {
              if (pending.length > 2_000_000) pending = Buffer.alloc(0);
              break;
            }
            for (const viewer of viewers) {
              if (viewer.writableLength > 2_000_000) viewer.destroy();
              else viewer.write(pending.subarray(0, end));
            }
            pending = pending.subarray(end);
          }
        });
      },
      close,
    };
  } catch (error) {
    await close();
    throw error;
  }
}
