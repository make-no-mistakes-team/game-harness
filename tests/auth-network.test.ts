import { expect, spyOn, test } from "bun:test";
import { existsSync, mkdirSync, mkdtempSync, readFileSync, renameSync, writeFileSync, readdirSync, rmSync, statSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { createServer } from "node:http";
import type { Socket } from "node:net";
import { fileURLToPath } from "node:url";
import { authWorkerEnvironment } from "../src/auth/network.ts";
import { AuthManager } from "../src/auth/manager.ts";

test("browser login exposes the provider HTTPS URL rather than the SDK loopback launch shortcut", async () => {
  const directory = mkdtempSync(join(tmpdir(), "gameharness-browser-auth-"));
  const spawn = Bun.spawn;
  const intercepted = spyOn(Bun, "spawn").mockImplementation(((command: string[], options: object) => {
    if (!command.some(part => part.endsWith("/worker.ts")))
      throw new Error("Only the isolated OAuth worker may start in this fixture");
    // Substitute only the child/provider seam, keeping real IPC decoding,
    // parent URL validation, state publication and owned cancellation.
    return spawn([command[0]!, "--no-env-file", "-e", `
process.stdout.write(JSON.stringify({type:"auth",
  url:"https://auth.openai.com/oauth/authorize?state=synthetic&code_challenge=synthetic",
  launch_url:"http://localhost:1455/launch",instructions:"Synthetic, no provider connection"})+"\\n");
setInterval(()=>{},1000);
`], options);
  }) as typeof Bun.spawn);
  let auth: AuthManager | undefined;
  const published = Promise.withResolvers<string>();
  const deadline = setTimeout(() => published.reject(new Error("No authorization URL published")), 5000);
  try {
    auth = await AuthManager.create(directory, () => {
      const snapshot = auth?.snapshot();
      if (snapshot?.login?.url) published.resolve(snapshot.login.url);
      if (snapshot?.error) published.reject(new Error(snapshot.error));
    });
    await auth.startLogin("browser");
    expect(await published.promise).toBe("https://auth.openai.com/oauth/authorize?state=synthetic&code_challenge=synthetic");
    expect(auth.snapshot().authenticated).toBe(false);
  } finally {
    clearTimeout(deadline);
    await auth?.close();
    intercepted.mockRestore();
    rmSync(directory, { recursive: true, force: true });
  }
}, 10000);

test("OAuth initiation reaches the configured proxy before account sign-in", async () => {
  const connected = Promise.withResolvers<string>();
  const listening = Promise.withResolvers<void>();
  const sockets = new Set<Socket>();
  const proxy = createServer();
  proxy.on("connection", (socket) => {
    sockets.add(socket);
    socket.once("close", () => sockets.delete(socket));
  });
  proxy.on("connect", (request, socket) => {
    connected.resolve(request.url ?? "");
    // Refuse the tunnel locally: no provider request, user code or credential exchange.
    socket.end(
      "HTTP/1.1 502 Fixture Tunnel Refused\r\nConnection: close\r\nContent-Length: 0\r\n\r\n",
    );
  });
  proxy.once("error", listening.reject);
  proxy.listen(0, "127.0.0.1", listening.resolve);
  await listening.promise;
  const address = proxy.address();
  if (!address || typeof address === "string")
    throw new Error("Proxy fixture did not bind");
  const home = mkdtempSync(join(tmpdir(), "gameharness-device-auth-"));
  const network = authWorkerEnvironment({
    HTTPS_PROXY: `http://127.0.0.1:${address.port}`,
    OPENAI_API_KEY: "fixture-secret-must-not-be-inherited",
    NODE_OPTIONS: "--require=/nonexistent/ambient-preload.js",
  }, home);
  expect(network).not.toHaveProperty("OPENAI_API_KEY");
  expect(network).not.toHaveProperty("NODE_OPTIONS");
  const worker = Bun.spawn(
    [
      process.execPath,
      "--no-env-file",
      fileURLToPath(new URL("../src/auth/worker.ts", import.meta.url)),
      "device",
    ],
    { env: network, cwd: home, stdin: "pipe", stdout: "ignore", stderr: "ignore" },
  );
  // A real Bun subprocess cannot share fake timers. This only bounds failure
  // cleanup; successful readiness awaits the proxy's actual CONNECT event.
  const deadline = setTimeout(
    () =>
      connected.reject(
        new Error("OAuth bypassed the configured proxy or never initiated"),
      ),
    7000,
  );
  try {
    expect(await connected.promise).toBe("auth.openai.com:443");
  } finally {
    clearTimeout(deadline);
    worker.kill("SIGKILL");
    await worker.exited;
    rmSync(home, { recursive: true, force: true });
    for (const socket of sockets) socket.destroy();
    const closed = Promise.withResolvers<void>();
    proxy.close(() => closed.resolve());
    await closed.promise;
  }
}, 10000);

test("OAuth helper gets an empty home without importing ambient configuration", () => {
  const home = resolve("isolated-oauth-home");
  const environment = authWorkerEnvironment({
    HOME: "/ambient-home",
    PI_CODING_AGENT_DIR: "/ambient-profile",
    XDG_CONFIG_HOME: "/ambient-config",
    OPENAI_API_KEY: "fixture-key",
    BUN_OPTIONS: "--preload=/ambient-loader.ts",
    HTTPS_PROXY: "http://127.0.0.1:8080",
    NODE_EXTRA_CA_CERTS: "certificates/root.pem",
    SSL_CERT_DIR: "certificates:/etc/ssl/certs",
  }, home);
  expect(environment).toEqual({
    HOME: home, LANG: "C.UTF-8", NODE_ENV: "production",
    HTTPS_PROXY: "http://127.0.0.1:8080",
    NODE_EXTRA_CA_CERTS: resolve("certificates/root.pem"),
    SSL_CERT_DIR: `${resolve("certificates")}:/etc/ssl/certs`,
  });
});

test("real browser worker publishes authorization and removes its private home on cancellation", async () => {
  const directory = mkdtempSync(join(tmpdir(), "gameharness-browser-worker-"));
  let auth: AuthManager | undefined;
  const published = Promise.withResolvers<string>();
  const deadline = setTimeout(() => published.reject(new Error("No authorization URL published")), 5000);
  try {
    auth = await AuthManager.create(directory, () => {
      const state = auth?.snapshot();
      if (state?.login?.url) published.resolve(state.login.url);
      if (state?.error) published.reject(new Error(state.error));
    });
    const started = await auth.startLogin("browser");
    await expect(auth.startLogin("device")).rejects.toThrow("A login is already active");
    const homes = readdirSync(join(directory, "auth")).filter(name => name.startsWith("oauth-"));
    expect(homes).toHaveLength(1);
    const home = join(directory, "auth", homes[0]!);
    expect(statSync(home).mode & 0o777).toBe(0o700);
    const url = new URL(await published.promise);
    expect(url.origin + url.pathname).toBe("https://auth.openai.com/oauth/authorize");
    expect(auth.snapshot().authenticated).toBe(false);
    await auth.cancelLogin(started.login!.id);
    expect(existsSync(home)).toBe(false);
    expect(auth.snapshot().status).toBe("signed_out");
    expect(auth.snapshot().error).toBeNull();
  } finally {
    clearTimeout(deadline);
    await auth?.close();
    rmSync(directory, { recursive: true, force: true });
  }
}, 10000);

test("failed helper spawn releases the temporary home and permits another attempt", async () => {
  const directory = mkdtempSync(join(tmpdir(), "gameharness-spawn-failure-"));
  const auth = await AuthManager.create(directory, () => {});
  const intercepted = spyOn(Bun, "spawn").mockImplementation(() => { throw new Error("fixture spawn failure"); });
  try {
    for (const mode of ["browser", "device"] as const) {
      await expect(auth.startLogin(mode)).rejects.toThrow("The OpenAI authorization helper could not start");
      expect(readdirSync(join(directory, "auth")).some(name => name.startsWith("oauth-"))).toBe(false);
    }
  } finally {
    intercepted.mockRestore();
    await auth.close();
    rmSync(directory, { recursive: true, force: true });
  }
});

for (const mode of ["cancel", "spawn-failure", "unexpected-file"] as const) {
  test(`OAuth home cleanup preserves unrelated files on ${mode}`, async () => {
    const directory = mkdtempSync(join(tmpdir(), "login-ownership-"));
    const auth = await AuthManager.create(directory, () => {});
    const spawn = Bun.spawn;
    let home = "";
    const replace = () => {
      if (mode !== "unexpected-file") {
        renameSync(home, home + "-original");
        mkdirSync(home, { mode: 0o700 });
      }
      writeFileSync(join(home, "sentinel"), "unrelated");
    };
    const intercepted = spyOn(Bun, "spawn").mockImplementation(((command: string[], options: { cwd: string }) => {
      home = options.cwd;
      if (mode === "spawn-failure") {
        replace();
        throw new Error("test worker failed");
      }
      return spawn([command[0]!, "--no-env-file", "-e", "setInterval(() => {}, 1000)"], options);
    }) as typeof Bun.spawn);
    try {
      if (mode === "spawn-failure") await expect(auth.startLogin("device")).rejects.toThrow("could not start");
      else {
        const job = await auth.startLogin("browser");
        replace();
        await auth.cancelLogin(job.login!.id);
      }
      expect(readFileSync(join(home, "sentinel"), "utf8")).toBe("unrelated");
      if (mode !== "unexpected-file") expect(existsSync(home + "-original")).toBe(true);
      expect(auth.snapshot().login).toBeNull();
    } finally {
      intercepted.mockRestore();
      await auth.close();
      rmSync(directory, { recursive: true, force: true });
    }
  });
}
