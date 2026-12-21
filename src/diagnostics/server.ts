import type { ChildProcess } from "node:child_process";
import { createServer } from "node:net";
import { setTimeout as delay } from "node:timers/promises";

export async function allocateLoopbackPort(): Promise<number> {
  const srv = createServer();
  return new Promise((resolve, reject) => {
    srv.once("error", reject);
    srv.listen({ host: "127.0.0.1", port: 0 }, () => {
      const addr = srv.address();
      srv.close((err) => {
        if (err) reject(err);
        else if (addr && typeof addr !== "string") resolve(addr.port);
        else reject(new Error("Failed to allocate loopback port."));
      });
    });
  });
}

export function sendServerCommand(server: ChildProcess, cmd: string): void {
  if (server.stdin?.writable) {
    server.stdin.write(`${cmd}\n`);
  }
}

export async function stopProcessGroup(child: ChildProcess | undefined, gracefulCmd?: string, graceMs = 4000) {
  if (!child || child.exitCode !== null || child.signalCode !== null) return;
  const closed = new Promise<void>((resolve) => child.once("close", () => resolve()));
  if (gracefulCmd && child.stdin?.writable) {
    child.stdin.write(gracefulCmd);
    const done = await Promise.race([closed.then(() => true), delay(graceMs).then(() => false)]);
    if (done) return;
  }
  const pid = child.pid;
  if (pid) {
    try { process.kill(-pid, "SIGTERM"); } catch {}
    const done = await Promise.race([closed.then(() => true), delay(3000).then(() => false)]);
    if (done) return;
    try { process.kill(-pid, "SIGKILL"); } catch {}
  }
  await Promise.race([closed, delay(1500)]);
}
