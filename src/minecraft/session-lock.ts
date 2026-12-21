import { spawn } from "node:child_process";
import { readFileSync, type BigIntStats } from "node:fs";

const takeOFDLock = `
import ctypes
import fcntl
import os

if ctypes.sizeof(ctypes.c_void_p) != 8:
    raise OSError("unsupported Linux fcntl ABI")

class Flock(ctypes.Structure):
    _fields_ = [("type", ctypes.c_short), ("whence", ctypes.c_short),
                ("start", ctypes.c_int64), ("length", ctypes.c_int64), ("pid", ctypes.c_int)]

fcntl.fcntl(3, fcntl.F_OFD_SETLK, bytes(Flock(fcntl.F_WRLCK, os.SEEK_SET, 0, 0, 0)))
`;

/** Linux's open-file-description lock conflicts with vanilla Java FileChannel locks.
 * The inherited descriptor lets the caller retain the lock after Python exits. */
export async function takeSessionLock(fd: number, signal: AbortSignal): Promise<boolean> {
  signal.throwIfAborted();
  const status = await new Promise<number | null>((resolve, reject) => {
    const child = spawn("/usr/bin/python3", ["-I", "-S", "-c", takeOFDLock], {
      stdio: ["ignore", "ignore", "ignore", fd], signal, env: { PATH: "/usr/bin:/bin" },
    });
    child.once("error", reject);
    child.once("close", resolve);
  });
  signal.throwIfAborted();
  return status === 0;
}

export function holdsSessionLock(fd: number, file: BigIntStats) {
  const record = /^lock:[ \t]+\d+:[ \t]+OFDLCK[ \t]+ADVISORY[ \t]+WRITE[ \t]+-1[ \t]+([0-9a-f]+):([0-9a-f]+):(\d+)[ \t]+0[ \t]+EOF$/m
    .exec(readFileSync(`/proc/self/fdinfo/${fd}`, "utf8"));
  if (!record) return false;
  const major = ((file.dev >> 8n) & 0xfffn) | ((file.dev >> 32n) & ~0xfffn);
  const minor = (file.dev & 0xffn) | ((file.dev >> 12n) & 0xffffff00n);
  return BigInt(`0x${record[1]}`) === major && BigInt(`0x${record[2]}`) === minor && BigInt(record[3]!) === file.ino;
}
