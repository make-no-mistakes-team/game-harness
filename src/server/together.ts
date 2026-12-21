import { mkdir, mkdtemp, readFile, writeFile } from "node:fs/promises";
import path from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import { MinecraftClient } from "../minecraft/client.ts";
import { nativeLaunchFailure } from "../minecraft/launch-fault.ts";

export class TogetherFault extends Error {}

/** A private listing exists only for this launch, never from chat, multicast or a previous world. */
export async function awaitSelectedWorld(directory: string, exited: () => boolean, signal: AbortSignal) {
  const listing = path.join(directory, "world");
  const read = () => readFile(listing, "utf8").catch((error: NodeJS.ErrnoException) => {
    if (error.code === "ENOENT") return "";
    throw error;
  });
  for (;;) {
    signal.throwIfAborted();
    if (exited()) throw new TogetherFault("Minecraft closed before the agent could join.");
    const status = await read();
    if (status === "unavailable") throw new TogetherFault("Check multiplayer access for your Minecraft account.");
    if (status === "left") throw new TogetherFault("You left the world before the agent could join.");
    if (status) {
      const port = Number(status);
      if (!/^[1-9]\d{0,4}$/.test(status) || port > 65535)
        throw new TogetherFault("Minecraft could not open this world for a local player.");
      return { port, listing, watch: async () => exited() || await read() !== status };
    }
    await delay(250, undefined, { signal });
  }
}

export async function openTogether(root: string, runtime: string, java: string, directory: string,
    signal: AbortSignal, update: (status: string) => void) {
  update("Checking your official Minecraft profile.");
  const hosts = path.join(runtime, "together");
  await mkdir(hosts, { recursive: true, mode: 0o700 });
  const client = new MinecraftClient(root, { dataDir: await mkdtemp(path.join(hosts, "host-")), java });
  await writeFile(path.join(directory, "waiting"), "", { flag: "wx", mode: 0o600 });
  const host = await client.launchTogetherHost(directory, path.join(root, "local/runtime"), signal).catch(error => {
    signal.throwIfAborted();
    if (nativeLaunchFailure(error))
      throw new TogetherFault("Sign in and launch Minecraft 1.21.4 in the official Launcher, then try again.");
    throw new TogetherFault("Could not start Minecraft. Check the installation and use a profile distinct from HarnessAgent.");
  });
  update("In Minecraft, choose Singleplayer and open or create a world. The agent will join automatically.");
  return awaitSelectedWorld(directory, host.exited, signal);
}
