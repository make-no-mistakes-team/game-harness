import { spawn, type ChildProcess } from "node:child_process";
import { rm, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { createInterface } from "node:readline";
import { stopProcessGroup } from "./server.ts";

const colors = ["0x65E3C0", "0xFFD66E", "0x92BFFF", "0xFF9588"];

/** Use a separate X server per player so each window can keep keyboard and mouse focus. */
export async function teamScreens(dir: string, count: number) {
  const authority = join(dir, ".arena-xauthority");
  const children: ChildProcess[] = [];
  const displays: string[] = [];
  const close = async () => {
    for (const child of children) await stopProcessGroup(child, "\n", 1500);
    await rm(authority, { force: true });
  };
  await writeFile(authority, "", { mode: 0o600, flag: "wx" });
  try {
    for (let i = 0; i < count; i++) {
      const child = spawn("xvfb-run", ["-a", "-f", authority, "-s", "-screen 0 960x540x24 -nolisten tcp",
        "sh", "-c", 'echo "$DISPLAY"; read -r done'], { detached: true, stdio: ["pipe", "pipe", "ignore"] });
      children.push(child);
      child.stdin?.on("error", () => {});
      const display = await new Promise<string>((resolve, reject) => {
        const failed = () => reject(new Error("Could not start private arena display"));
        const timer = setTimeout(failed, 10_000);
        child.once("error", failed);
        child.once("exit", () => { clearTimeout(timer); failed(); });
        createInterface({ input: child.stdout! }).once("line", line => {
          clearTimeout(timer);
          if (/^:\d+$/.test(line) && !displays.includes(line)) resolve(line);
          else failed();
        });
      });
      displays.push(display);
    }
    return { displays, authority, close };
  } catch (error) {
    await close();
    throw error;
  }
}

/** Capture all views on the same clock. Label only the composite, leaving the game clients untouched. */
export function recordingArgs(displays: string[], names: string[], output: string): string[] {
  const count = displays.length;
  if (![1, 2, 4].includes(count) || count !== names.length || new Set(displays).size !== count ||
      new Set(names).size !== count ||
      names.some(name => !/^[A-Za-z0-9_]{1,16}$/.test(name))) throw new Error("Invalid arena views");
  const args = ["-hide_banner", "-loglevel", "error", "-filter_complex_threads", "2"];
  for (const display of displays) {
    args.push("-thread_queue_size", "4", "-probesize", "32", "-f", "x11grab", "-framerate", "30",
      "-video_size", count === 1 ? "1280x720" : "960x540", "-i", display);
  }
  if (count > 1) {
    const filters = names.map((name, i) =>
      `[${i}:v]drawbox=x=12:y=12:w=121:h=31:color=0x10141A@0.9:t=fill,` +
      `drawbox=x=12:y=12:w=4:h=31:color=${colors[i]}:t=fill,` +
      `drawtext=font='DejaVu Sans Mono':text='${name}':x=28:y=18:fontsize=19:fontcolor=white[p${i}]`);
    const inputs = names.map((_, i) => `[p${i}]`).join("");
    const layout = ["0_0", "w0_0", "0_h0", "w0_h0"].slice(0, count).join("|");
    filters.push(`${inputs}xstack=inputs=${count}:layout=${layout}:shortest=1,` +
      "drawbox=x=959:y=0:w=2:h=ih:color=0xB0BEC5@0.75:t=fill" +
      (count === 4 ? ",drawbox=x=0:y=539:w=iw:h=2:color=0xB0BEC5@0.75:t=fill" : "") + "[out]");
    args.push("-filter_complex", filters.join(";"), "-map", "[out]");
  }
  const rate = count === 1 ? "3000k" : "6400k";
  return [...args, "-an", "-c:v", "libx264", "-threads", count === 1 ? "2" : "3",
    "-preset", count === 1 ? "veryfast" : "superfast", "-crf", "24", "-maxrate", rate, "-bufsize", rate,
    "-pix_fmt", "yuv420p", "-g", "60", "-movflags", "+frag_keyframe+empty_moov+default_base_moof", output];
}
