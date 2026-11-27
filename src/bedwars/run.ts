import { resolve } from "node:path";
import { parseArgs } from "node:util";
import { z } from "zod";
import { waitFor } from "./processes.ts";
import { profileNameSchema } from "./protocol.ts";
import { startBedWarsView } from "./view.ts";

const usage = `Run a local four-player Minecraft BedWars match:
  bun run play:bedwars --player RED --player BLUE --player GREEN --player YELLOW

Each --player names a distinct signed-in official Minecraft Launcher profile.
Install Minecraft 1.21.4 on Linux and build the mod before launching. Sign in
to the model account and accept the Minecraft EULA using the desktop launcher.
The command opens a private local viewer where you choose each player's model.

  --minecraft-dir PATH       installed Minecraft directory (default ~/.minecraft)
  --seconds N                match duration, 30–300 (default 300)
  --requests-per-player N    model requests per player, 1–8 (default 8)
  --port N                   viewer loopback port (default any free port)
`;

async function main() {
  const { values } = parseArgs({ args: process.argv.slice(2), options: {
    help: { type: "boolean" }, player: { type: "string", multiple: true },
    "minecraft-dir": { type: "string" }, seconds: { type: "string" },
    "requests-per-player": { type: "string" }, port: { type: "string" },
  } });
  if (values.help) { console.log(usage); return; }
  if (process.platform !== "linux" || process.arch !== "x64") throw new Error("BedWars runs on Linux x64.");
  for (const dependency of ["java", "Xvfb", "xauth", "ffmpeg"])
    if (!Bun.which(dependency)) throw new Error(`BedWars requires ${dependency} on PATH.`);
  const profiles = z.array(profileNameSchema).length(4).parse(values.player);
  if (new Set(profiles.map(name => name.toLowerCase())).size !== 4) throw new Error("Select four distinct Minecraft profiles.");
  const durationSeconds = z.coerce.number().int().min(30).max(300).parse(values.seconds ?? 300);
  const maxRequests = z.coerce.number().int().min(1).max(8).parse(values["requests-per-player"] ?? 8);
  const port = values.port === undefined ? undefined : z.coerce.number().int().min(1024).max(65535).parse(values.port);
  const [{ DATA_DIR, PROJECT_ROOT }, { AuthManager }, { BedWarsMatch }] = await Promise.all([
    import("../agent/paths.ts"), import("../auth/manager.ts"), import("./match.ts"),
  ]);
  const finished = Promise.withResolvers<void>();
  const stop = () => finished.resolve();
  process.once("SIGINT", stop);
  process.once("SIGTERM", stop);
  process.umask(0o077);
  const auth = await AuthManager.create(DATA_DIR, () => {});
  try {
    const catalog = await waitFor(() => {
      const state = auth.snapshot();
      if (state.status === "ready") return state.models;
      if (state.status !== "discovering") throw new Error("Sign in to a model account through GameHarness first.");
    }, AbortSignal.timeout(30_000));
    const models = catalog.filter(model => model.input_modalities?.includes("image"))
      .map(model => ({ id: `${model.provider}/${model.id}`, name: model.name }));
    if (!models.length) throw new Error("No image-capable models are available for BedWars.");
    const match = new BedWarsMatch({ projectRoot: PROJECT_ROOT, dataDir: DATA_DIR, profiles,
      sourceMinecraft: values["minecraft-dir"] ? resolve(values["minecraft-dir"]) : undefined,
      durationSeconds, maxRequests, auth });
    const viewer = startBedWarsView({ models, snapshot: () => match.snapshot(), frame: id => match.frame(id),
      start: selections => match.start(selections), stop: () => match.stop(), port });
    try {
      console.log("Open the private local BedWars viewer:");
      console.log(viewer.url);
      await finished.promise;
    } finally {
      await viewer.close();
    }
  } finally {
    process.removeListener("SIGINT", stop);
    process.removeListener("SIGTERM", stop);
    await auth.close();
  }
}

await main().catch(error => {
  console.error(error instanceof Error ? error.message : "BedWars could not start.");
  process.exitCode = 1;
});
