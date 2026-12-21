import { dlopen } from "bun:ffi";
import { closeSync, constants, fstatSync, openSync } from "node:fs";
import path from "node:path";

// Darwin provides flock(2) without a flock executable. Keep the descriptor
// in the owning Bun process until exit, including during server shutdown.
export function lockMacDesktop(directory: string) {
  const libc = dlopen("/usr/lib/libSystem.B.dylib", {
    flock: { args: ["i32", "i32"], returns: "i32" },
  });
  const fd = openSync(path.join(directory, "app.lock"),
    constants.O_CREAT | constants.O_RDWR | constants.O_NOFOLLOW | constants.O_NONBLOCK, 0o600);
  try {
    const info = fstatSync(fd);
    if (!info.isFile() || info.uid !== process.getuid?.() || info.nlink !== 1 ||
        libc.symbols.flock(fd, 2 | 4) !== 0) // LOCK_EX | LOCK_NB
      throw new Error("Cannot lock the GameHarness data directory.");
  } catch (error) {
    closeSync(fd);
    throw error;
  } finally { libc.close(); }
  return () => closeSync(fd);
}
