import arena from "../../mod/src/main/resources/gameharness-dragon.json";
import { readNativeArtifactContract } from "./mod-artifact.ts";

export const DRAGON_ACTOR_REBUILD =
  "The Survival Agent mod does not support these End trials. Run `bun run build:agent`, then try again.";

/** Validate the copied arena actor before opening a provider session or world. */
export async function requireDragonArenaActor(stagedJar: string, stagedHash: string): Promise<string> {
  const { resource, artifact_sha256 } = await readNativeArtifactContract(stagedJar, "gameharness-dragon.json")
    .catch(() => { throw new Error(DRAGON_ACTOR_REBUILD); });
  if (artifact_sha256 === stagedHash && resource && typeof resource === "object" && !Array.isArray(resource)
      && resource.version === arena.version) return artifact_sha256;
  throw new Error(DRAGON_ACTOR_REBUILD);
}
