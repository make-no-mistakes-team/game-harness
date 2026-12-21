import { dlopen, read } from "bun:ffi";
import { closeSync, constants, fchmodSync } from "node:fs";
import { open, rename, unlink } from "node:fs/promises";
import path from "node:path";

// /dev/fd on Darwin duplicates an open descriptor but cannot traverse it.
// Resolve single components with *at so replacing a directory never redirects
// history, stop requests or checkpoint reads into a different run.
const mac = process.platform === "darwin" ? dlopen("/usr/lib/libSystem.B.dylib", {
  openat: { args: ["i32", "cstring", "i32", "i32", "i32", "i32", "i32", "i32", "i32"], returns: "i32" },
  renameat: { args: ["i32", "cstring", "i32", "cstring"], returns: "i32" },
  unlinkat: { args: ["i32", "cstring", "i32"], returns: "i32" },
  __error: { args: [], returns: "ptr" },
}).symbols : null;

const readFlags = constants.O_RDONLY | constants.O_NONBLOCK | constants.O_NOFOLLOW;
function component(name: string) {
  if (!name || name === "." || name === ".." || /[\/\0]/.test(name)) throw new Error("Invalid directory entry");
  return Buffer.from(name + "\0");
}

export async function openEntry(directory: number | string, name: string, mode: "read" | "directory" | "create" = "read") {
  const part = component(name);
  const flags = mode === "create" ? constants.O_WRONLY | constants.O_CREAT | constants.O_EXCL :
    mode === "directory" ? constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_DIRECTORY : readFlags;
  if (typeof directory === "string") return open(path.join(directory, name), flags, 0o600);
  if (!mac) return open(`/proc/self/fd/${directory}/${name}`, flags, 0o600);
  // openat's optional mode is passed on the stack on Apple arm64 and in
  // the fourth register on x86_64. Set both, then verify private permissions.
  const fd = mac.openat(directory, part, flags | 0x1000000 /* O_CLOEXEC */, 0o600, 0, 0, 0, 0, 0o600);
  if (fd < 0) {
    const absent = read.i32(mac.__error()!) === 2;
    throw Object.assign(new Error("Cannot open directory entry"), { code: absent ? "ENOENT" : "EIO" });
  }
  try {
    if (mode === "create") fchmodSync(fd, 0o600);
    return await open(`/dev/fd/${fd}`, mode === "create" ? constants.O_WRONLY : constants.O_RDONLY);
  } finally { closeSync(fd); }
}

export async function unlinkEntry(directory: number, name: string) {
  const part = component(name);
  if (!mac) return unlink(`/proc/self/fd/${directory}/${name}`);
  if (mac.unlinkat(directory, part, 0)) throw new Error("Cannot unlink directory entry");
}

export async function renameEntry(directory: number, from: string, to: string) {
  const source = component(from), target = component(to);
  if (!mac) return rename(`/proc/self/fd/${directory}/${from}`, `/proc/self/fd/${directory}/${to}`);
  if (mac.renameat(directory, source, directory, target)) throw new Error("Cannot rename directory entry");
}
