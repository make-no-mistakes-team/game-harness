import type { ReconnectRequest, SurvivalAgentSnapshot } from "../../src/shared/goals.ts";
import { modelStopNotice } from "../../src/shared/model-stop.ts";

type Recovery = Pick<SurvivalAgentSnapshot, "modelStop" | "retryReconnect" | "run" | "result" | "wikiEnabled"> & { status?: string };

/** The original saved run is the retry target until the child actually joins. */
export function recoveryNotice(source: Recovery): { title: string; detail: string; request?: ReconnectRequest } | null {
  if (source.retryReconnect) {
    const saved = source.retryReconnect.hasContext ? "The original world and model context are still saved."
      : "Only the original world is available. Model context could not be saved.";
    return { title: source.result === "interrupted" ? "Reconnect cancelled" : "Reconnect failed",
      detail: source.status ? `${source.status} ${saved}` : saved, request: source.retryReconnect };
  }
  const stop = source.modelStop;
  if (!stop) return null;
  const notice = modelStopNotice(stop);
  if (source.run && stop.kind === "network" && stop.stage === "saved" && stop.serverSaved && stop.reconnectable)
    return { ...notice, request: { run: source.run, hasContext: stop.hasContext, ...(source.wikiEnabled ? { wikiEnabled: true } : {}) } };
  return notice;
}

export type ReconnectControl = (request: ReconnectRequest) => HTMLElement;
