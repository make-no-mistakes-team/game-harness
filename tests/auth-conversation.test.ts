import { expect, test } from "bun:test";
import { mkdtemp, readdir, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { getBundledModel } from "@oh-my-pi/pi-catalog/models";
import { extendedAccountModel } from "../src/auth/catalog.ts";
import { normalizeUsage } from "../src/auth/usage.ts";

test("SDK maxima cannot expand an unknown, standard-only or contradictory account budget", () => {
  const model = { ...getBundledModel("openai-codex", "gpt-6.3-astra"),
    contextWindow: 500_000, maxContextWindow: 922_000, maxTokens: 128_000 };
  const missing = extendedAccountModel(model, {}).limits;
  expect(missing.source).toBe("unknown");
  expect(missing.inputCeiling).toBe(0);
  const standard = extendedAccountModel(model, { accountStandard: 500_000 }).limits;
  expect(standard).toMatchObject({ descriptor: 922_000, inputCeiling: 356_000, source: "account_standard" });
  expect(standard.accountMaximum).toBeUndefined();
  expect(standard.effectivePercent).toBeUndefined();
  const malformed = extendedAccountModel(model, { accountStandard: 500_000, accountMaximum: 100_000 }).limits;
  expect(malformed).toMatchObject({ accountMaximum: 100_000, inputCeiling: 356_000, conflict: true });
  const badPercentage = extendedAccountModel(model, { accountStandard: 500_000, effectivePercent: 130 }).limits;
  expect(badPercentage).toMatchObject({ effectivePercent: 130, inputCeiling: 0, conflict: true });
});

for (const debug of ["off", "environment", "dotenv"]) {
  test(debug === "off" ? "ordinary process protects successful native replay and rejected requests"
    : "raw request debugging via " + debug + " refuses SDK startup without access", async () => {
    const root = await mkdtemp(join(tmpdir(), "gameharness-native-"));
    const canary = crypto.randomUUID();
    if (debug === "dotenv") await writeFile(join(root, ".env"), "PI_REQ_DEBUG=1\n");
    const child = Bun.spawn([process.execPath, ...(debug === "dotenv" ? [] : ["--no-env-file"]),
      fileURLToPath(new URL("./helpers/auth-conversation.fixture.ts", import.meta.url))], {
      cwd: root, stdin: "ignore", stdout: "pipe", stderr: "pipe",
      env: {
        HOME: root, TMPDIR: root, NODE_ENV: "production", BUN_RUNTIME_TRANSPILER_CACHE_PATH: "0",
        XDG_CONFIG_HOME: join(root, "config"), XDG_CACHE_HOME: join(root, "cache"),
        XDG_DATA_HOME: join(root, "data"), XDG_STATE_HOME: join(root, "state"),
        SYNTHETIC_CANARY: canary, EXPECT_DEBUG: debug === "off" ? "0" : "1",
        ...(debug === "environment" ? { PI_REQ_DEBUG: "1" } : {}),
      },
    });
    const timeout = setTimeout(() => child.kill("SIGKILL"), 12_000);
    try {
      const [stdout, stderr, exit] = await Promise.all([
        new Response(child.stdout).text(), new Response(child.stderr).text(), child.exited,
      ]);
      expect({ exit, stdout, stderr }).toEqual({ exit: 0, stdout: "ok\n", stderr: "" });
      for (const file of await readdir(root, { recursive: true, withFileTypes: true })) {
        expect(file.name).not.toMatch(/rr-session-|http-400-requests/);
        if (file.isFile()) expect((await readFile(join(file.parentPath, file.name))).includes(canary)).toBe(false);
      }
    } finally {
      clearTimeout(timeout);
      if (child.exitCode === null) { child.kill("SIGKILL"); await child.exited; }
      await rm(root, { recursive: true, force: true });
    }
  }, 15_000);
}

test("usage preserves partial coverage and flags conflicting totals", () => {
  expect(normalizeUsage(undefined)).toEqual({ inconsistent: false });
  const partial = normalizeUsage({ input_tokens: 0, output_tokens: 11 });
  expect(partial.input).toBe(0);
  expect(partial.uncachedInput).toBeUndefined();
  expect(partial.total).toBeUndefined();
  expect(normalizeUsage({ input_tokens: 1, output_tokens: 2, total_tokens: 12 })).toMatchObject({
    inconsistent: true, total: 12,
  });
  const invalid = normalizeUsage({ input_tokens: -1, output_tokens: 2, output_tokens_details: { reasoning_tokens: 3 } });
  expect(invalid.inconsistent).toBe(true);
  expect(invalid.input).toBeUndefined();
});

test("orchestration counts separately whether the provider total includes it or lists it alongside", () => {
  for (const included of [true, false]) {
    const usage = normalizeUsage({
      input_tokens: included ? 180 : 150, output_tokens: included ? 46 : 40, total_tokens: 226,
      input_tokens_details: { cached_tokens: included ? 65 : 60, orchestration_input_tokens: 30,
        orchestration_input_cached_tokens: 5 }, output_tokens_details: { orchestration_output_tokens: 6, reasoning_tokens: 20 },
    });
    expect(usage).toMatchObject({ input: 150, output: 40, uncachedInput: 90, cacheRead: 60, total: 226,
      reasoning: 20, orchestrationInput: 30, orchestrationCacheRead: 5, orchestrationOutput: 6, inconsistent: false });
  }
});
