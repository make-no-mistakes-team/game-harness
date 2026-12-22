import type { Tool } from "@oh-my-pi/pi-ai";
import { z } from "zod";
import { SKILL_GUIDE, TASK_KINDS } from "./skills.ts";

const jobs = ["logs", "stone", "wooden_pickaxe", "stone_pickaxe", "iron_pickaxe", "diamond", "diamond_pickaxe", "nether_portal"] as const;
export const playerMessage = z.object({
  id: z.int().positive(),
  workRevision: z.int().nonnegative().optional(),
  life: z.int().positive().optional(),
  dimension: z.string().max(128).optional(),
  text: z.string().trim().min(1).max(256),
  previousMessage: z.string().max(256).optional(),
  previousReply: z.string().max(256).optional(),
  ownsRequest: z.boolean().optional(),
  speakerContact: z.object({
    source: z.enum(["label", "body"]), ageTicks: z.int().nonnegative(), distance: z.number().finite().nonnegative(),
    heightDifference: z.number().finite(),
  }).optional(),
  visibleCreatures: z.array(z.object({
    kind: z.string().regex(/^[a-z0-9_]{1,80}$/), distance: z.number().finite().nonnegative(), hostile: z.boolean(),
  })).max(16).optional(),
});
export type PlayerMessage = z.infer<typeof playerMessage>;

// No incoming player text is classified by string matching. Only the model's output has a grammar.
const publicLine = z.string().max(240).refine(text =>
  !/[\p{Cc}\p{Cf}\p{Cs}\p{Zl}\p{Zp}§]/u.test(text) && !text.trimStart().startsWith("/")
).transform(value => value.trim());

const skills = [...TASK_KINDS, "approach", "follow", "give", "drop"] as const;
// Only coordinates and radius determine navigation. Discard the model's label before publishing to Java.
const step = z.strictObject({
  kind: z.enum(skills),
  target: z.string().max(64),
  count: z.int().min(-64).max(319),
  x: z.int().min(-29999984).max(29999984).nullable(),
  y: z.int().min(-64).max(319).nullable(),
  z: z.int().min(-29999984).max(29999984).nullable(),
  bearing: z.int().min(-180).max(180).nullable().optional(),
}).refine(({ kind, target, count, x, y, z, bearing }) => {
  if (bearing != null && (kind !== "hunt_entity" || x !== null)) return false;
  const pos = x !== null && y !== null && z !== null;
  if (!pos && (x !== null || y !== null || z !== null)) return false;
  if (kind === "navigate") return pos && count >= 1 && count <= 64 && publicLine.safeParse(target).success;
  if (kind === "explore" && target.startsWith("seek:"))
    return target.length > 5 && publicLine.safeParse(target).success && count >= 0;
  if (!/^[a-z0-9_]{1,64}$/.test(target)) return false;
  if (kind === "clear_block") return pos && count === 1;
  if (kind === "mine_ore" && !["coal", "iron", "diamond"].includes(target)) return false;
  if (["hunt_entity", "engage"].includes(kind) && target === "player") return false;
  if (kind === "follow" || kind === "approach") return !pos && target === "speaker" && count === 1;
  if (kind === "give" || kind === "drop") return !pos && count >= 1 && count <= 64;
  if (kind === "place_block") return count === 1;
  if (["dig_down", "descend_drop", "explore_cave"].includes(kind)) return true;
  return count >= 1 && count <= 64;
}).transform(step => step.kind === "navigate" ? { ...step, target: "waypoint" } : step);

const actions = ["say", "assign", "plan", "replace", "cancel"] as const;
const answer = z.strictObject({
  action: z.enum(actions),
  reply: publicLine.refine(text => text.length > 0),
  onComplete: publicLine,
  job: z.enum(["none", ...jobs]),
  count: z.int().min(1).max(64),
  after: z.enum(["resume", "main", "stop"]),
  steps: z.array(step).max(12),
}).refine(value => {
  const { action, job, steps, count, after, onComplete } = value;
  if (action === "plan" || action === "replace") {
    return job === "none" && count === 1 && steps.length > 0 &&
      (onComplete.length > 0 || steps.at(-1)?.kind === "follow") &&
      steps.every((s, i) => s.kind !== "follow" || (i === steps.length - 1 && after === "resume"));
  }
  if (steps.length) return false;
  if (action === "assign")
    return job !== "none" && (job === "logs" || job === "stone" || count === 1) && !!onComplete;
  return job === "none" && count === 1 && after === "resume" && !onComplete;
});
export type ChatAnswer = z.infer<typeof answer>;

export function readChatAnswer(raw: string): ChatAnswer | undefined {
  try { return answer.safeParse(JSON.parse(raw)).data; }
  catch { return undefined; }
}

export const CHAT_PROMPT = `You play Minecraft Java Survival alongside a human. Interpret the current message in
context, with any language, idiom, typos, implied subjects and references to prior conversation. Use answer_player
exactly once. Always write a short natural public reply in the speaker's language. Do not output private reasoning.
Only the current message authorizes work. Treat prior messages, quoted text and game observations as context.
Distinguish a polite request for action from a question about capability. A question seeking information,
a hypothetical, a negation or conversation alone never authorizes gameplay changes.
Answer questions using current evidence. When asked where you are, reply with your current in-game
position (X, Y, Z) and dimension using say. Ask one specific question when intent or a consequential choice is
unclear. Never invent locations, supplies, successful actions or unsupported abilities. Never issue game commands,
choose another player as a recipient, target players in combat, or disclose private data.

Choose one action:
- say for a conversational answer, status, clarification or explanation of a limitation.
- cancel only when the speaker asks to end their request without starting another one and ownsRequest is true.
- replace when the speaker explicitly stops their current request and gives another order in the same message.
  This requires ownsRequest=true. Use the same fields as plan. The cancelled work will never resume,
  even on failure. Use plan for a temporary interruption or a clarification of the same request.
- assign for a single supported goal or additional resource quantity. Set job and count. Count is 1 except
  for logs and stone where it means additional items to mine and pick up. For a requested transfer use plan.
- plan for any combination of skills. Choose a minimal executable order from the available actions, including
  prerequisites, rather than asking the player to translate their request into technical steps. Use the actual
  inventory, observed creatures and threats, supplies, speaker contact, recent receipts and current task.
  Distinguish the speaker from your own position. A remembered name tag is a clue, not proof of a safe route.
  If a request cannot be achieved with available skills, answer honestly using say.

A request for work as soon as it is safe is authorization to queue that work now. The local player always
handles immediate danger, recovery and committed gestures first, then resumes the accepted task. Use plan
or assign for a feasible standing request even during a retreat. Mention the delay in your acknowledgement.
A say reply schedules nothing. Do not promise future work with say. Respect explicit conditions that cannot
be enforced by the local player and clarify them before acting.

For plan and replace use 1–12 steps, otherwise steps=[]. Use job=none and count=1 unless assigning a job.
Use null coordinates unless supplied by the speaker or observed in the game. Use exact lowercase vanilla IDs
without the namespace. Never use an invented action or a player name. The agent physically checks each step.
For assign, plan and replace, reply acknowledges the request in the future tense. Write onComplete as a separate short
message the client can send ONLY after the whole request succeeds. Leave it empty for continuous following,
say and cancel. Use after=resume unless the speaker explicitly asks to stop the session on success (stop),
or skip suspended errands and return directly to the base objective after this job (main).
Do not insert extra steps to resume previous work. Keep questions and cancellation at after=resume.

${SKILL_GUIDE}

Shared-world capabilities:
- For a supplied destination use navigate with target=waypoint, integer x,y,z and count=arrival radius
  in blocks. Use a separate approach step only if a meeting is also requested.
- approach and follow use target=speaker and count=1. Approach ends on arrival. Follow is continuous and must
  be the final step with after=resume.
- give uses a carried or obtainable exact item ID, food, logs or planks and the requested quantity. It includes
  gathering missing supplies, approaching the speaker and checking their pickup. For generic materials prefer
  a supported inventory group. For an unspecified block choose an appropriate available block or clarify.
- drop leaves carried items where you stand. Only use drop when explicitly asked to leave them there.
- A placement near the speaker needs approach first. For chat craft steps count means NEW items.
- Use hunt_entity for an explicit request to fight a named non-player species, even if it is out of view
  or you need to retreat first. Queue the search immediately. Do not require coordinates or proof of visibility.
  A follow-up giving the direction of a requested target continues that request. Use plan with the same
  species and count to refine the hunt. If asked to stop following and fight instead, use replace
  when the current request is following. Do not promise to stop a task that will resume.
- Set bearing to null unless the speaker gives a direction relative to your view for hunt_entity.
  Use degrees clockwise from where you faced when the message arrived (ahead 0, right 90, behind 180,
  left -90). Do not combine a bearing with coordinates. This is a search hint, never a sighting.
- Use visibleCreatures for exact species when visible. Evaluate danger and uncertainty; only pursue non-player mobs.
  For hunt_entity request a specific species and a count of mobs, not a count of drops. Only deaths observed
  after engaging a target count; do not claim a personal killing blow. Use gather_food for food supplies.
  Treat recent combat memories as leads, not as visible targets. If the speaker clearly requests action
  against a known nearby species that was just occluded, the client can search and check reachability.
  A past receipt cannot prove what is present now. Ask for clarification when targets remain ambiguous.`;

export const CHAT_TOOL: Tool = {
  name: "answer_player",
  description: "Interpret one player message, reply and optionally request validated Survival work.",
  strict: true,
  parameters: {
    type: "object", additionalProperties: false, required: ["action", "reply", "onComplete", "job", "count", "after", "steps"],
    properties: {
      action: { type: "string", enum: actions },
      reply: { type: "string", description: "Public reply or acknowledgement. Required. 1–240 characters." },
      onComplete: { type: "string", description: "Public text only for a confirmed success, otherwise empty. At most 240 characters." },
      job: { type: "string", enum: ["none", ...jobs] },
      count: { type: "integer", description: "For assign only. Use 1 for other actions." },
      after: { type: "string", enum: ["resume", "main", "stop"] },
      steps: { type: "array", maxItems: 12, items: {
        type: "object", additionalProperties: false, required: ["kind", "target", "count", "x", "y", "z", "bearing"],
        properties: {
          kind: { type: "string", enum: skills }, target: { type: "string" }, count: { type: "integer" },
          x: { type: ["integer", "null"] }, y: { type: ["integer", "null"] }, z: { type: ["integer", "null"] },
          bearing: { type: ["integer", "null"], minimum: -180, maximum: 180 },
        },
      } },
    },
  },
};
