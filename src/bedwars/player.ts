import { createHash } from "node:crypto";
import { appendFile, mkdir, rename, writeFile } from "node:fs/promises";
import path from "node:path";
import { streamSimple, type Context, type Tool } from "@oh-my-pi/pi-ai";
import { z } from "zod";
import type { AuthManager } from "../auth/manager.ts";
import { waitFor } from "./processes.ts";
import { frameSchema, observationSchema, planSchema, readBounded, type BedWarsAction, type BedWarsObservation } from "./protocol.ts";

const MAX_PNG_BYTES = 8 * 1024 ** 2;
const tool = {
  name: "play_bedwars",
  description: "Choose actions from the live BedWars observation, including scouting, combat and bed raids.",
  parameters: z.toJSONSchema(planSchema, { target: "draft-7" }),
} as unknown as Tool;
const prompt = [
  "Play an original Minecraft BedWars match with four solo teams. Win by being the last active player.",
  "Destroy enemy beds to prevent their teams from respawning, and defeat their players. Passing through the center alone does not win the match.",
  "Your only sensors are your avatar's screenshot and the supplied local observation. Choose your own tactics.",
  "Generators marked with iron blocks drop iron. Using a gold shop block exchanges 4 iron for 16 team wool. get_wool looks for those landmarks, walks to them and buys one stack.",
  "bridge builds at your current floor level, in your chosen compass direction, with up to the chosen number of wool blocks from your hotbar. Use the screenshot and visible_distant_ground ray hits to choose a heading. A bridge can stop at a solid landing, obstruction or its block limit.",
  "Compass bearings are south +Z at yaw 0, west -X at 90, north -Z at 180, and east +X at -90.",
  "fight takes a name from visible_opponents and engages that opponent in melee. break_bed takes coordinates from seen_enemy_beds and follows existing walkable terrain or bridges to reach and break the chosen bed. survey turns around to look for targets and remembers enemy beds seen along the way.",
  "Choose your own tactics. Send a skill as a single action and check the next observation.",
  "Keep to solid footing. Movement near the void automatically crouches and stops sprinting. Sprinting cannot cross the gap to center.",
  "Normal Minecraft placement, breaking, movement and combat apply. Lose your bed and you cannot earn a future respawn.",
  "When dead and eligible, if the Respawn button has become active, use the respawn action.",
  "Use play_bedwars to give camera deltas in degrees, movement keys, attack or use, and an optional hotbar slot 0–8.",
  "Input lasts for the chosen number of ticks (20 ticks per second when the game runs on time). Inputs are released between intervals.",
  "An applied command confirms input delivery. Check subsequent observations for actual purchases, movement or changes to blocks.",
];

export async function readSlotObservation(directory: string, matchId: string, slotId: string) {
  const entry = await readBounded(path.join(directory, "observation.json"), 32 * 1024);
  if (!entry) return undefined;
  let value: unknown;
  try { value = JSON.parse(entry.bytes.toString("utf8")); }
  catch { return undefined; }
  const result = observationSchema.safeParse(value);
  if (!result.success || result.data.match_id !== matchId || result.data.slot_id !== slotId) return undefined;
  return result.data;
}

export async function readSlotFrame(directory: string) {
  const frame = await readBounded(path.join(directory, "frame.png"), MAX_PNG_BYTES);
  if (!frame || frame.bytes.length < 8 || frame.bytes.readBigUInt64BE() !== 0x89504e470d0a1a0an) return null;
  return { bytes: frame.bytes, contentType: "image/png" as const, capturedAt: frame.modifiedAt };
}

export async function readObservedFrame(directory: string, observation: BedWarsObservation) {
  const result = frameSchema.safeParse(observation.frame);
  if (!result.success) return null;
  const identity = result.data;
  if (identity.match_id !== observation.match_id || identity.slot_id !== observation.slot_id ||
      identity.client_boot_id !== observation.client_boot_id || identity.life_id !== observation.life_id ||
      identity.screen !== observation.screen || Date.now() - identity.captured_at > 2500) return null;
  const image = await readSlotFrame(directory);
  return image && createHash("sha256").update(image.bytes).digest("hex") === identity.sha256 ? image : null;
}

function parsePlan(argumentsValue: unknown) {
  let value = argumentsValue;
  if (typeof value === "string") {
    if (value.length > 4096) return null;
    try { value = JSON.parse(value); }
    catch { return null; }
  }
  const parsed = planSchema.safeParse(value);
  return parsed.success ? parsed.data.actions : null;
}

export interface SlotUsage {
  requests: number;
  input: number;
  cacheRead: number;
  cacheWrite: number;
  output: number;
}

interface PlayerOptions {
  directory: string;
  matchId: string;
  slotId: string;
  modelId: string;
  maxRequests: number;
  auth: AuthManager;
  signal: AbortSignal;
  usage: SlotUsage;
  status(message: string): void;
}

export async function playSlot(options: PlayerOptions) {
  const { directory, matchId, slotId, modelId, auth, usage } = options;
  const images = path.join(directory, "model-images");
  const journal = path.join(directory, "agent-events.jsonl");
  const log = (event: object) => appendFile(journal, JSON.stringify({ at: Date.now(), ...event }) + "\n", { mode: 0o600 });
  await mkdir(images, { mode: 0o700 });
  const cancelled = new AbortController();
  let activeRequest: Promise<unknown> = Promise.resolve();
  const session = auth.createInferenceSession({ modelId, consumer: {
    revoke: () => cancelled.abort(),
    drain: async () => { await activeRequest.catch(() => {}); },
  } });
  const signal = AbortSignal.any([options.signal, cancelled.signal, session.signal]);
  let sequence = 0;
  let lastCommand: BedWarsObservation["command"];
  let lastAction: BedWarsAction | undefined;
  try {
    while (!signal.aborted && usage.requests < options.maxRequests) {
      const input = await waitFor(async () => {
        const observation = await readSlotObservation(directory, matchId, slotId);
        if (!observation?.connected || Date.now() - observation.observed_at > 2500) return undefined;
        if (observation.life === "eliminated") return { observation, frame: null };
        if (observation.life === "loading" ||
          (observation.life === "dead" ? !observation.can_respawn : observation.screen !== "none")) return undefined;
        const frame = await readObservedFrame(directory, observation);
        if (frame) return { observation, frame };
      }, signal);
      if (!input.frame) { options.status("Eliminated"); return; }
      const observation = input.observation;
      const basisLife = observation.life_id;
      const context: Context = { systemPrompt: prompt, tools: [tool], messages: [{
        role: "user", timestamp: Date.now(), content: [
          { type: "text", text: JSON.stringify({ observation, lastAction, lastCommand }) },
          { type: "image", mimeType: "image/png", data: input.frame.bytes.toString("base64") },
        ],
      }] };
      await writeFile(path.join(images, `${usage.requests + 1}.png`), input.frame.bytes, { mode: 0o600, flag: "wx" });
      signal.throwIfAborted();
      usage.requests++;
      await log({ type: "request", request: usage.requests, modelId, lifeId: basisLife, observation });
      signal.throwIfAborted();
      options.status("Choosing actions");
      const pending = (async () => {
        const stream = await (session.streamFn ?? streamSimple)(session.model, context, {
          apiKey: session.getApiKey(session.model), sessionId: session.sessionId,
          signal: AbortSignal.any([signal, AbortSignal.timeout(35_000)]),
          cacheRetention: "none", toolChoice: "required", maxTokens: 768,
        });
        for await (const _event of stream) { /* Drain the provider transport. */ }
        return await stream.result();
      })();
      activeRequest = pending;
      const response = await pending;
      usage.input += response.usage.input;
      usage.cacheRead += response.usage.cacheRead;
      usage.cacheWrite += response.usage.cacheWrite;
      usage.output += response.usage.output;
      const failed = signal.aborted || response.stopReason === "error" || response.stopReason === "aborted";
      const calls = response.content.filter(entry => entry.type === "toolCall");
      const actions = !failed && calls.length === 1 && calls[0]?.name === tool.name ? parsePlan(calls[0].arguments) : null;
      await log({ type: "response", request: usage.requests, actions, usage: response.usage, stopReason: response.stopReason });
      if (failed) {
        if (!signal.aborted) options.status("Model request failed");
        return;
      }
      if (!actions) { options.status("Model returned an invalid plan"); continue; }
      options.status("Executing actions");
      for (const action of actions) {
        signal.throwIfAborted();
        const current = await readSlotObservation(directory, matchId, slotId);
        if (!current?.connected || current.life_id !== basisLife || current.client_boot_id !== observation.client_boot_id || Date.now() - current.observed_at > 2500 ||
          (action.kind === "respawn" ? current.life !== "dead" || !current.can_respawn
            : current.life !== "alive" || current.screen !== "none")) break;
        sequence++;
        const expiresIn = action.kind === "fight" ? 16_000 :
          action.kind === "bridge" || action.kind === "get_wool" || action.kind === "break_bed" ? 85_000 : 7000;
        const command = { ...action, match_id: matchId, slot_id: slotId, life_id: basisLife,
          client_boot_id: observation.client_boot_id, sequence, expires_at: Date.now() + expiresIn };
        const tmp = path.join(directory, "command.tmp");
        await writeFile(tmp, JSON.stringify(command), { mode: 0o600 });
        signal.throwIfAborted();
        await rename(tmp, path.join(directory, "command.json"));
        lastCommand = await waitFor(async () => {
          const current = await readSlotObservation(directory, matchId, slotId);
          const receipt = current?.command;
          return receipt?.sequence === sequence && ["applied", "rejected"].includes(receipt.status) ? receipt : undefined;
        }, AbortSignal.any([signal, AbortSignal.timeout(expiresIn + 900)]));
        lastAction = action;
        await log({ type: "input_receipt", request: usage.requests, command, receipt: lastCommand });
        if (lastCommand.status === "rejected" || action.kind !== "input") break;
      }
    }
    if (!signal.aborted) options.status("Request limit reached");
  } catch {
    if (!signal.aborted) options.status("Player control failed");
  } finally {
    await session.close();
  }
}
