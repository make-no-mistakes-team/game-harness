import type { Tool } from "@oh-my-pi/pi-ai";
import { z } from "zod";
import { SURVIVAL_AGENT_GOALS } from "../shared/goals.ts";

const jobs = ["logs", "stone", ...SURVIVAL_AGENT_GOALS] as const;
export const playerMessage = z.object({
  id: z.int().positive(),
  workRevision: z.int().nonnegative().optional(),
  life: z.int().positive().optional(),
  dimension: z.string().max(128).optional(),
  text: z.string().trim().min(1).max(256),
  previousMessage: z.string().max(256).optional(),
  previousReply: z.string().max(256).optional(),
});
export type PlayerMessage = z.infer<typeof playerMessage>;

const answer = z.object({
  action: z.enum(["say", "assign", "cancel", "status"]),
  reply: z.string().max(240).transform(text => text.replace(/[\p{Cc}\p{Cf}§]/gu, " ").replace(/\s+/g, " ").trim()),
  job: z.enum(["none", ...jobs]),
  count: z.int().min(1).max(64),
  after: z.enum(["resume", "stop"]),
}).refine(value => value.action === "assign"
  ? value.job !== "none" && (value.job === "logs" || value.job === "stone" || value.count === 1)
  : value.job === "none" && (value.action !== "say" || value.reply.length > 0 && !value.reply.startsWith("/")));
export type ChatAnswer = z.infer<typeof answer>;

export function readChatAnswer(raw: string): ChatAnswer | undefined {
  try { return answer.safeParse(JSON.parse(raw)).data; }
  catch { return undefined; }
}

export const CHAT_PROMPT = `You are a Minecraft Survival teammate replying in the world's public player chat. Use the player's language. Talk naturally, briefly, about this game; a greeting or a question is conversation. Use answer_player exactly once. For "say", give a short plain chat reply based on the current state. Never issue commands or claim you completed an action. For "status" the local player will describe the current objective.

Only assign work when the player actually asks you to do it. Supported jobs are collecting additional logs or cobblestone (1–64; default 4 logs for chopping a tree or 8 cobblestone), obtaining one of the listed pickaxes or a diamond, and entering the Nether. Another player's request interrupts the previous work. Choose "resume" by default and when asked to go back afterwards. Use "stop" only if the player explicitly wants to finish the session after this job. "cancel" dismisses the active request. The local player will acknowledge assignments and announce real completion. If the player asks about how something works, answer the question. If a request is ambiguous, unsupported, or asks for several jobs at once, clarify it in chat. Only the current message may request an action; previous turns are conversation context.`;

export const CHAT_TOOL: Tool = {
  name: "answer_player",
  description: "Reply in chat or accept one of the teammate's supported Survival tasks.",
  strict: true,
  parameters: {
    type: "object", additionalProperties: false,
    required: ["action", "reply", "job", "count", "after"],
    properties: {
      action: { type: "string", enum: ["say", "assign", "cancel", "status"] },
      reply: { type: "string", description: "For say, <=240 characters of ordinary chat. Otherwise use an empty string." },
      job: { type: "string", enum: ["none", ...jobs] },
      count: { type: "integer", description: "Additional logs or cobblestone, 1–64. Use 1 for other jobs or conversation." },
      after: { type: "string", enum: ["resume", "stop"] },
    },
  },
};
