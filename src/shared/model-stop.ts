import type { ModelStop } from "./goals.ts";

const reasons = {
  network: "Model connection lost",
  authorization: "Model access denied",
  quota: "Model quota exhausted",
  provider: "Model service unavailable",
  evidence: "Model observations unavailable",
  memory: "System memory safeguard",
};

/** Render only known reasons. Provider responses and private context stay out of the UI. */
export function modelStopNotice(stop: ModelStop) {
  const reason = stop.kind === "network" ? "Network retries failed. " : "";
  let detail: string;
  if (stop.stage === "saving") detail = "Saving the world and closing Minecraft…";
  else if (!stop.serverSaved) detail = "Could not confirm a clean world save. Reconnect is unavailable.";
  else if (stop.kind === "memory") detail = "World saved. Free memory before continuing this world.";
  else if (!stop.reconnectable) detail = "World saved. Model recovery is unavailable.";
  else if (!stop.hasContext) detail = "World saved without model context. Earlier observations and plans are unavailable.";
  else detail = "World and model context saved.";
  return { title: reasons[stop.kind], detail: reason + detail };
}
