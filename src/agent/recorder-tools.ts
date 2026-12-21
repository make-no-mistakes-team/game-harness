import { execFile } from "node:child_process";
import { promisify } from "node:util";

const inspect = promisify(execFile);

// The native recorder multiplexes both outputs even with no viewers.
export async function macRecorderProblem(ffmpeg: string | null, signal?: AbortSignal): Promise<string | null> {
  if (!ffmpeg) return "FFmpeg is missing.";
  const list = (flag: string) => inspect(ffmpeg, ["-hide_banner", flag], { signal, timeout: 5000, maxBuffer: 1024 * 1024 })
    .then(({ stdout }) => stdout, () => "");
  const [encoders, muxers] = await Promise.all([list("-encoders"), list("-muxers")]);
  signal?.throwIfAborted();
  const missing = [];
  if (!/^\s*V\S*\s+libx264\s/m.test(encoders)) missing.push("libx264 encoder");
  if (!/^\s*V\S*\s+mjpeg\s/m.test(encoders)) missing.push("mjpeg encoder");
  if (!/^\s*E\s+mpjpeg\s/m.test(muxers)) missing.push("mpjpeg muxer");
  return missing.length ? `FFmpeg requires the ${missing.join(", ")}.` : null;
}
