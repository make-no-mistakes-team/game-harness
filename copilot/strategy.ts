import { lstat } from "node:fs/promises";
import { homedir } from "node:os";
import { isAbsolute, join } from "node:path";
import { createInterface } from "node:readline";
import type { Context, Tool } from "@oh-my-pi/pi-ai";
import { AuthManager } from "../src/auth/manager.ts";
import type { SelectedAccountInferenceSession } from "../src/auth/session.ts";
import { ACTIONS, PlanMemory, PROMPT, presentPlan, readObservation, readProposal, type Observation } from "./planning.ts";

class InvalidPlan extends Error {}

class ModelFailure extends Error {
  constructor(readonly status: number | undefined, readonly quota: boolean) { super("Model unavailable"); }
}

const tool: Tool = {
  name: "assist", description: "Choose a grounded plan for the shared character and optional guidance for the human.",
  strict: true,
  parameters: {
    type: "object", additionalProperties: false, required: ["intent", "steps", "message"],
    properties: {
      intent: { type: "string", description: "Short Russian caption for the human. State your immediate task and what the human should do now." },
      message: { type: "string", description: "Russian chat for handoffs, changes or warnings. Empty during unchanged work. At most 240 characters." },
      steps: { type: "array", minItems: 1, maxItems: 4, items: {
        type: "object", additionalProperties: false, required: ["action", "target", "ref", "count"],
        properties: {
          action: { type: "string", enum: ACTIONS }, target: { type: "string", description: "Machine ID only, lowercase ASCII (e.g. logs, crafting_table), or empty for camera work. Never a sentence." },
          ref: { type: "string", description: "Exact current landmark ID, or empty for nonspatial or unresolved future work." },
          count: { type: "integer", minimum: 1, maximum: 64 },
        },
      } },
    },
  },
};

export async function choose(session: SelectedAccountInferenceSession, state: Observation, memory: PlanMemory) {
  const context: Context = {
    systemPrompt: [PROMPT],
    messages: [{ role: "user", content: JSON.stringify(memory.input(state)), timestamp: Date.now() }],
    tools: [tool],
  };
  const signal = AbortSignal.any([session.signal, AbortSignal.timeout(25_000)]);
  const stream = await session.streamFn!(session.model, context, {
    apiKey: session.getApiKey(session.model), sessionId: session.sessionId, signal,
    reasoning: session.thinkingLevel, hideThinkingSummary: true, toolChoice: "required", cacheRetention: "none",
  });
  const result = await stream.result();
  signal.throwIfAborted();
  if (result.stopReason === "error") {
    const quota = /usage[_ ]limit|quota|out of credits/i.test(result.errorMessage ?? "");
    throw new ModelFailure(result.errorStatus, quota);
  }
  const calls = result.content.filter(part => part.type === "toolCall");
  const call = calls[0];
  if (result.stopReason === "aborted") throw new Error("Model interrupted");
  if (calls.length !== 1 || call?.name !== tool.name) throw new InvalidPlan();
  try {
    const answer = presentPlan(readProposal(call.arguments, state), state);
    memory.remember(state, answer);
    return answer;
  } catch {
    throw new InvalidPlan();
  }
}

async function serve() {
  const modelId = process.argv[2];
  const store = process.env.GAMEHARNESS_DATA_DIR ??
    (process.platform === "darwin" ? join(homedir(), "Library/Application Support/GameHarness/runtime") :
      join(import.meta.dir, "../local/runtime"));
  if (!modelId || !isAbsolute(store) || !(await lstat(join(store, "auth/gameharness.sqlite"))).isFile())
    throw new Error("Missing model or GameHarness account");
  const input = createInterface({ input: process.stdin });
  let active: Promise<unknown> | undefined;
  let session: SelectedAccountInferenceSession | undefined;
  const shutdown = () => { input.close(); session?.cancel(); };
  process.once("SIGTERM", shutdown);
  process.once("SIGINT", shutdown);
  let closed = false;
  input.once("close", () => { closed = true; session?.cancel(); });
  const auth = await AuthManager.create(store, () => {}, { singleInferenceDispatch: true, reasoning: "low" });
  try {
    const deadline = Date.now() + 30_000;
    while (auth.snapshot().status === "discovering" && Date.now() < deadline && !closed) await Bun.sleep(150);
    if (closed) return;
    if (!auth.snapshot().models.some(m => m.provider === "openai-codex" && m.id === modelId))
      throw new Error("Model unavailable");
    session = auth.createInferenceSession({ modelId, consumer: {
      revoke: () => input.close(), drain: async () => { await active?.catch(() => {}); },
    } });
    console.log(JSON.stringify({ ready: true }));
    const memory = new PlanMemory();
    let failures = 0;
    for await (const line of input) {
      if (session.signal.aborted) break;
      try {
        const state = readObservation(line);
        const answer = await (active = choose(session, state, memory));
        failures = 0;
        console.log(JSON.stringify(answer));
      } catch (error) {
        if (session.signal.aborted) break;
        if (error instanceof InvalidPlan) {
          console.log(JSON.stringify({ rejected: true }));
          continue;
        }
        const status = error instanceof ModelFailure ? error.status : undefined;
        const quota = error instanceof ModelFailure && error.quota;
        console.log(JSON.stringify({ status, quota, retry: quota ? 300 : Math.min(120, 10 * 2 ** ++failures) }));
      } finally {
        active = undefined;
      }
    }
  } finally {
    input.close();
    await auth.close();
  }
}

if (import.meta.main) serve().catch(() => {
  console.log(JSON.stringify({ ready: false }));
  process.exitCode = 1;
});
