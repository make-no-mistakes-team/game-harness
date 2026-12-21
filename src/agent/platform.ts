import { homedir } from "node:os";
import path from "node:path";

export const macOS = process.platform === "darwin";
export const toolPath = macOS ? "/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin" : "/usr/bin:/bin";
export const minecraftHome = path.join(homedir(), macOS ? "Library/Application Support/minecraft" : ".minecraft");
export const minecraftVersion = path.join(minecraftHome, "versions/1.21.4/1.21.4");

export function captureTools() {
  const which = (name: string) => Bun.which(name, { PATH: toolPath });
  const ffmpeg = which("ffmpeg");
  return macOS ? { kind: "mac" as const, ffmpeg, du: which("gdu") } :
    { kind: "x11" as const, ffmpeg, wrapper: which("xvfb-run"), xvfb: which("Xvfb"), xauth: which("xauth") };
}
