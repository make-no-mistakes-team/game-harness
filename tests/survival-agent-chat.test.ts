import { expect, test } from "bun:test";
import { playerMessage, readChatAnswer } from "../src/strategist/player-chat.ts";

test("chat accepts a bounded in-game task or a plain reply", () => {
  const request = { action: "assign", job: "logs", count: 2, after: "resume", reply: "" } as const;
  expect(readChatAnswer(JSON.stringify(request))).toEqual(request);
  for (const changes of [{ job: "command" }, { count: 0 }, { count: 100 }, { job: "nether_portal" }, { after: "unknown" }])
    expect(readChatAnswer(JSON.stringify({ ...request, ...changes }))).toBeUndefined();
  const say = { action: "say", job: "none", count: 1, after: "resume", reply: "Привет!" } as const;
  expect(readChatAnswer(JSON.stringify(say))).toEqual(say);
  for (const reply of ["/stop", "\u202e/stop", "", "a".repeat(241)])
    expect(readChatAnswer(JSON.stringify({ ...say, reply }))).toBeUndefined();
  expect(playerMessage.safeParse({ id: 1, text: "а что потом?" }).success).toBe(true);
  expect(playerMessage.safeParse({ id: -1, text: "hi" }).success).toBe(false);
  expect(playerMessage.safeParse({ id: 2, text: " ".repeat(128) }).success).toBe(false);
});
