import { lstat } from "node:fs/promises";
import { homedir } from "node:os";
import { isAbsolute, join } from "node:path";
import { createInterface } from "node:readline";
import type { Context, Tool } from "@oh-my-pi/pi-ai";
import { z } from "zod";
import { AuthManager } from "../src/auth/manager.ts";
import type { SelectedAccountInferenceSession } from "../src/auth/session.ts";

// Only the partner's observations cross this pipe. No player name, chat, seed or raw keystrokes.
const item = z.string().regex(/^[a-z0-9_]{1,80}$/);
class ModelFailure extends Error {
  constructor(readonly status: number | undefined, readonly quota: boolean) { super("Model unavailable"); }
}
const snapshot = z.strictObject({
  goal: item, held: item, health: z.number(), hunger: z.number(), depth: z.number(),
  inventory: z.record(item, z.int().nonnegative()),
  movement: z.enum(["forward", "back", "left", "right", "standing", "digging", "turning"]),
  heading: z.enum(["north", "south", "east", "west"]),
  nearby: z.record(item, z.number().nonnegative()),
  options: z.array(item).min(1).max(16), preferred: item,
});
type Snapshot = z.infer<typeof snapshot>;

const choice = z.strictObject({
  action: item,
  message: z.string().max(144).refine(text => !/[\x00-\x1f§]/.test(text)),
});
const prompt = `You share one Minecraft Survival character. The human captain owns movement, keys and route.
You operate only the mouse. Infer intent from movement, the held item, nearby visible resources and changes
since your last observation. Choose one useful action from options that advances the current goal.
Nearby values are distances in blocks. "wood" means harvest logs, "stone" means mine building stone,
"iron" and "coal" mean mine ore, "smelt" means use a furnace. "scout" turns to search for resources.
Other actions craft the named item.
A preferred action is a local feasibility estimate. You can choose a different option if the captain's
actions or the surroundings suggest a better detour. The client handles recipes, tool checks and prompts
for opening inventory or selecting a slot. Do not invent visible terrain, target positions or possessions.
Use message for a short actionable tip to the captain in Russian when it helps, otherwise leave it empty.
Do not ask for a chat response. Avoid repetition. No commands or explanations of your reasoning.`;

async function choose(session: SelectedAccountInferenceSession, state: Snapshot, previous: Snapshot | undefined) {
  const tool: Tool = {
    name: "assist", description: "Select one available mouse task and an optional tip.", strict: true,
    parameters: { type: "object", additionalProperties: false, required: ["action", "message"],
      properties: { action: { type: "string", enum: state.options }, message: { type: "string" } } },
  };
  const context: Context = {
    systemPrompt: [prompt],
    messages: [{ role: "user", content: JSON.stringify({ previous, now: state }), timestamp: Date.now() }],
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
  if (result.stopReason === "aborted" ||
      calls.length !== 1 || call?.name !== tool.name) throw new Error("Missing action");
  const parsed = choice.parse(typeof call.arguments === "string" ? JSON.parse(call.arguments) : call.arguments);
  if (!state.options.includes(parsed.action)) throw new Error("Unavailable action");
  return parsed;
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
    let previous: Snapshot | undefined;
    let failures = 0;
    for await (const line of input) {
      if (session.signal.aborted) break;
      try {
        const state = snapshot.parse(JSON.parse(line));
        const answer = await (active = choose(session, state, previous));
        previous = state;
        failures = 0;
        console.log(JSON.stringify(answer));
      } catch (error) {
        if (session.signal.aborted) break;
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

serve().catch(() => {
  console.log(JSON.stringify({ ready: false }));
  process.exitCode = 1;
});
