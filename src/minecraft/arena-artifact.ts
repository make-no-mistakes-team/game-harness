import actorManifest from "../../mod/src/main/resources/fabric.mod.json";
import { readNativeArtifactContract } from "./mod-artifact.ts";

const ARENA_WIRE = "gameharness:dragon_arena_wire";
export const DRAGON_ACTOR_REBUILD =
  "The Survival Agent mod does not support these End trials. Run `bun run build:agent`, then try again.";

/** Validate the copied arena actor before opening a provider session or world. */
export async function requireDragonArenaActor(stagedJar: string, stagedHash: string): Promise<string> {
  const { resource, artifact_sha256 } = await readNativeArtifactContract(stagedJar, "fabric.mod.json")
    .catch(() => { throw new Error(DRAGON_ACTOR_REBUILD); });
  if (artifact_sha256 === stagedHash && resource && typeof resource === "object" && !Array.isArray(resource)
      && resource.id === actorManifest.id) {
    const { custom } = resource;
    if (custom && typeof custom === "object" && !Array.isArray(custom)
        && custom[ARENA_WIRE] === actorManifest.custom[ARENA_WIRE]) return artifact_sha256;
  }
  throw new Error(DRAGON_ACTOR_REBUILD);
}
