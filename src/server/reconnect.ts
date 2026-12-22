import { z } from "zod";
import * as runner from "../agent/run.ts";
import { MODEL_STOP_KINDS, type ModelStop, type ReconnectRequest, type SurvivalAgentStart } from "../shared/goals.ts";

/** Only the local supervisor reconstructs this information from an eligible parent. */
export type DesktopLaunch = SurvivalAgentStart & {
  reconnect?: ReconnectRequest & { task?: string };
};

const stopRecord = z.object({
  v: z.literal(1), kind: z.enum(MODEL_STOP_KINDS), stage: z.enum(["saving", "saved", "failed"]),
  serverSaved: z.boolean(), reconnectable: z.boolean(), hasContext: z.boolean(),
});

/** A marker can explain why the game is stopping. It cannot authorize a launch. */
export function savingModelStop(value: unknown): ModelStop | undefined {
  const parsed = stopRecord.safeParse(value);
  if (!parsed.success) return;
  return { kind: parsed.data.kind, stage: "saving", serverSaved: false, reconnectable: false, hasContext: false };
}

export async function closedModelStop(runs: string, run: string, value: unknown): Promise<ModelStop | undefined> {
  const parsed = stopRecord.safeParse(value);
  if (!parsed.success) return;
  const { kind, stage, serverSaved, reconnectable, hasContext } = parsed.data;
  const saved = stage === "saved" && serverSaved;
  const source = saved && kind === "network" && reconnectable
    ? await runner.reconnectSource(run, [runs], false).catch(() => null) : null;
  const eligible = !!source && source.hasContext === hasContext;
  return { kind, stage: saved ? "saved" : "failed", serverSaved, reconnectable: eligible,
    hasContext: eligible && hasContext };
}

/** Recheck the exact save on the operator's click. Never downgrade a context retry silently. */
export async function reconnectLaunch(runs: string, request: ReconnectRequest): Promise<DesktopLaunch | null> {
  const source = await runner.reconnectSource(request.run, [runs]).catch(() => null);
  if (!source || source.hasContext !== request.hasContext || source.wikiEnabled !== (request.wikiEnabled ?? false)) return null;
  const { goal, model, task, rememberWorld } = source;
  return { goal, strategy: "model", model, rememberWorld, wiki: source.wikiEnabled,
    ...(goal === "custom" ? { objective: task } : {}),
    reconnect: { ...request, task } };
}

/** Before the player joins, retry the same parent rather than a partial child copy. */
export async function retryParent(runs: string, attempt: DesktopLaunch): Promise<ReconnectRequest | undefined> {
  const { reconnect, goal, model, rememberWorld, wiki } = attempt;
  if (!reconnect) return;
  const source = await runner.reconnectSource(reconnect.run, [runs], false).catch(() => null);
  if (source && source.goal === goal && source.task === reconnect.task && source.hasContext === reconnect.hasContext &&
      source.model.provider === model.provider && source.model.modelId === model.modelId &&
      source.model.reasoning === model.reasoning && source.rememberWorld === rememberWorld &&
      source.wikiEnabled === (wiki ?? false))
    return { run: reconnect.run, hasContext: reconnect.hasContext, ...(source.wikiEnabled ? { wikiEnabled: true } : {}) };
}
