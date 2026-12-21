import { dlopen } from "bun:ffi";
import { closeSync, constants, fstatSync, lstatSync, type BigIntStats } from "node:fs";
import { mkdtemp, open, readdir, rmdir } from "node:fs/promises";
import type { Server } from "node:net";
import path from "node:path";
import { unlinkEntry } from "./directory.ts";

function matches(file: string | number, expected: BigIntStats) {
  try {
    const current = typeof file === "number" ? fstatSync(file, { bigint: true }) : lstatSync(file, { bigint: true });
    return current.dev === expected.dev && current.ino === expected.ino &&
      current.birthtimeNs === expected.birthtimeNs && current.uid === expected.uid &&
      current.mode === expected.mode && (expected.isDirectory() || current.nlink === expected.nlink);
  } catch { return false; }
}

export async function captureDirectory() {
  const dir = await mkdtemp("/tmp/gameharness-frames-");
  const handle = await open(dir, constants.O_RDONLY | constants.O_DIRECTORY | constants.O_NOFOLLOW);
  const identity = await handle.stat({ bigint: true });
  const entries = new Map<string, BigIntStats>();
  const displaced = () => new Error("The private capture directory changed. Preserving its contents.");
  const ownsDirectory = () => matches(dir, identity);
  const ownsEntry = (name: string) => matches(path.join(dir, name), entries.get(name)!);
  return {
    dir,
    remember(name: string) {
      if (!ownsDirectory()) throw displaced();
      const entry = lstatSync(path.join(dir, name), { bigint: true });
      if (entry.isSymbolicLink() || entry.uid !== identity.uid || entry.nlink !== 1n) throw displaced();
      entries.set(name, entry);
    },
    verify(name: string, fd: number, type: "file" | "fifo") {
      const expected = entries.get(name);
      if (!expected || !(type === "fifo" ? expected.isFIFO() : expected.isFile()) ||
          !matches(fd, expected) || !ownsDirectory() || !ownsEntry(name)) throw displaced();
    },
    owned: () => ownsDirectory() && [...entries.keys()].every(ownsEntry),
    async close() {
      try {
        if (!ownsDirectory()) throw displaced();
        const actual = await readdir(dir);
        if (actual.length !== entries.size || !actual.every(name => entries.has(name) && ownsEntry(name)))
          throw displaced();
        for (const name of actual) {
          if (!ownsDirectory() || !ownsEntry(name)) throw displaced();
          await unlinkEntry(handle.fd, name);
        }
        if (!ownsDirectory()) throw displaced();
        await rmdir(dir);
      } finally { await handle.close(); }
    },
  };
}

// A path-based net.Server unlinks its socket by name at close, even after
// the parent has been displaced. Give Bun a bound fd so only the pinned
// directory owner can unlink preview.sock. Darwin sockaddr_un has a 104-byte path.
export async function listenOnCaptureSocket(server: Server, directory: Awaited<ReturnType<typeof captureDirectory>>) {
  const file = path.join(directory.dir, "preview.sock");
  const address = Buffer.alloc(106);
  if (Buffer.byteLength(file) >= 104) throw new Error("Capture socket path is too long");
  address[0] = address.length;
  address[1] = 1; // AF_UNIX
  address.write(file, 2);
  const lib = dlopen("/usr/lib/libSystem.B.dylib", {
    socket: { args: ["i32", "i32", "i32"], returns: "i32" },
    bind: { args: ["i32", "ptr", "u32"], returns: "i32" },
    listen: { args: ["i32", "i32"], returns: "i32" },
  });
  const fd = lib.symbols.socket(1, 1, 0); // SOCK_STREAM
  try {
    if (fd < 0 || lib.symbols.bind(fd, address, address.length) !== 0) throw new Error("Cannot bind capture socket");
    directory.remember("preview.sock");
    if (lib.symbols.listen(fd, 4) !== 0) throw new Error("Cannot listen on capture socket");
  } catch (error) {
    if (fd >= 0) closeSync(fd);
    throw error;
  } finally { lib.close(); }
  await new Promise<void>((resolve, reject) => {
    server.once("error", reject);
    server.listen({ fd }, () => { server.off("error", reject); resolve(); });
  });
}
