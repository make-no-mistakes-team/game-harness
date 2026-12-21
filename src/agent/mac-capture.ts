import { randomUUID } from "node:crypto";
import { constants, lstatSync } from "node:fs";
import { mkdtemp, open, readFile, rm, writeFile } from "node:fs/promises";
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
    "-framerate", "30", "-use_wallclock_as_timestamps", "1", "-i", framePipe,
    "-an", "-vf", "vflip,fps=30", "-c:v", "libx264", "-threads", "4", "-preset", "veryfast", "-tune", "zerolatency",
    "-crf", "23", "-maxrate", "3500k", "-bufsize", "3500k", "-pix_fmt", "yuv420p", "-g", "60",
    "-movflags", "+frag_keyframe+empty_moov+default_base_moof", video,
    ...(preview ? ["-an", "-vf", "vflip,fps=15,scale=960:540", "-c:v", "mjpeg", "-pix_fmt", "yuvj420p", "-threads", "2",
    "-q:v", "5", "-f", "mpjpeg", "-boundary_tag", "agentframe", "pipe:1"] : []),
  ];
}

export async function macCapture() {
  const dir = await mkdtemp("/tmp/gameharness-frames-");
  const framePipe = path.join(dir, "rgba");
  const authority = path.join(dir, "owner");
  const viewers = new Set<Socket>();
  const server = createServer(socket => {
    if (viewers.size >= 4) return socket.destroy();
    viewers.add(socket);
    socket.on("error", () => socket.destroy());
    socket.on("close", () => viewers.delete(socket));
  });
  let keeper;
  try {
    await writeFile(authority, randomUUID(), { flag: "wx", mode: 0o600 });
    const owner = lstatSync(authority);
    const parent = process.ppid;
    const stillOwned = () => {
      try {
        const check = lstatSync(authority);
        return parent === process.ppid && check.dev === owner.dev && check.ino === owner.ino &&
          check.uid === process.getuid?.() && check.isFile() && !(check.mode & 0o077);
      } catch { return false; }
    };
    if (Bun.spawnSync(["/usr/bin/mkfifo", "-m", "600", framePipe]).exitCode !== 0)
      throw new Error("Cannot create the private Minecraft recording pipe.");
    await new Promise<void>((resolve, reject) => {
      server.once("error", reject);
      server.listen(previewSocket(authority), resolve);
    });
    // Avoid blocking FFmpeg's open before Java starts. Closing this last
    // writer after the client exits also delivers EOF if launch failed.
    keeper = await open(framePipe, constants.O_RDWR | constants.O_NONBLOCK | constants.O_NOFOLLOW);
    const finish = () => keeper!.close();
    return {
      display: macDisplay, authority, framePipe, stillOwned, finish,
      async startTime() {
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
      async close() {
        for (const viewer of viewers) viewer.destroy();
        server.close();
        await finish();
        await rm(dir, { recursive: true, force: true });
      },
    };
  } catch (error) {
    server.close();
    await keeper?.close();
    await rm(dir, { recursive: true, force: true });
    throw error;
  }
}
