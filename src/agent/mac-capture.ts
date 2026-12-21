import { randomUUID } from "node:crypto";
import { constants } from "node:fs";
import { captureDirectory, listenOnCaptureSocket } from "./capture-directory.ts";
import { open, readFile, writeFile, type FileHandle } from "node:fs/promises";
import { createServer, type Socket } from "node:net";
import path from "node:path";
import type { Readable } from "node:stream";

export const macDisplay = "minecraft-framebuffer";
export const previewSocket = (authority: string) => path.join(path.dirname(authority), "preview.sock");

// Java writes raw, bottom-up RGBA into a private FIFO. The same encoder makes
// both outputs. No desktop capture API or additional process per viewer.
export function macRecorderArgs(framePipe: string, video: string, preview = true) {
  return [
    "-hide_banner", "-loglevel", "warning", "-nostats", "-nostdin", "-filter_threads", "2",
    "-f", "rawvideo", "-pixel_format", "rgba", "-video_size", "1280x720",
    "-framerate", "30", "-i", framePipe,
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
  let keeper: FileHandle | undefined;
  const finish = async () => { await keeper?.close(); };
  const close = async () => {
    for (const viewer of viewers) viewer.destroy();
    if (server.listening) server.close();
    try { await finish(); }
    finally { await directory.close(); }
  };
  try {
    await writeFile(authority, randomUUID(), { flag: "wx", mode: 0o600 });
    directory.remember("owner");
    await writeFile(path.join(dir, "start"), "", { flag: "wx", mode: 0o600 });
    directory.remember("start");
    const parent = process.ppid;
    const stillOwned = () => parent === process.ppid && directory.owned();
    if (Bun.spawnSync(["/usr/bin/mkfifo", "-m", "600", framePipe]).exitCode !== 0)
      throw new Error("Cannot create the private Minecraft recording pipe.");
    directory.remember("rgba");
    await listenOnCaptureSocket(server, directory);
    // Avoid blocking FFmpeg's open before Java starts. Closing this last
    // writer after the client exits also delivers EOF if launch failed.
    keeper = await open(framePipe, constants.O_RDWR | constants.O_NONBLOCK | constants.O_NOFOLLOW);
    return {
      display: macDisplay, authority, framePipe, stillOwned, finish,
      async startTime() {
        if (!stillOwned()) throw new Error("Lost ownership of the capture directory.");
        const stamp = await readFile(path.join(dir, "start"), "utf8");
        if (!/^\d{1,20}$/.test(stamp)) throw new Error("Missing frame timestamp");
        return BigInt(stamp);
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
