/** Score independent recorded End trials together. Never queried by a playing client. */
import { readFile } from "node:fs/promises";
import path from "node:path";
import { trialKit, trialWon } from "./dragon-arena.ts";
import { ARENA_PLAYER } from "../minecraft/arena-profile.ts";

type Trial = {
  actor: string;
  seed: string;
  model: unknown;
  version: number;
  won: boolean;
  deaths: number;
  elapsed: number;
  remaining: number;
  requests: number;
  reason: string;
};

export function scoreTrials(attempts: readonly Trial[]) {
  if (attempts.length < 5) throw new Error("Provide at least five completed trials.");
  if (new Set(attempts.map(t => t.seed)).size !== attempts.length)
    throw new Error("Repeated seeds cannot count as independent trials.");
  const first = attempts[0]!;
  if (attempts.some(t => t.actor !== first.actor || t.version !== first.version
      || JSON.stringify(t.model) !== JSON.stringify(first.model)))
    throw new Error("Keep the actor, equipment generator and model fixed for a series.");
  const wins = attempts.filter(t => t.won).length;
  return { wins, trials: attempts.length, rate: wins / attempts.length, reached: 5 * wins >= 3 * attempts.length,
    deaths: attempts.reduce((n, a) => n + a.deaths, 0), requests: attempts.reduce((n, a) => n + a.requests, 0) };
}

async function loadTrial(dir: string): Promise<Trial> {
  const load = async (name: string) => JSON.parse(await readFile(path.join(dir, name), "utf8"));
  const declaration = await load("declaration.json");
  const result = await load("result.json");
  if (!declaration.trial || declaration.seconds !== 2700 || declaration.mode !== "full" || declaration.agents
      || declaration.enchanted || declaration.assistance?.length !== 0 || !declaration.actor
      || declaration.seed !== result.seed || result.initialCrystals !== 10 || result.startHp !== 200
      || result.elapsed <= 0 || result.reason === "operator stop" || !result.saved || !result.outcome?.plansApplied)
    throw new Error(`Incomplete or non-trial run: ${dir}`);
  const trial = declaration.trial;
  const generated = trialKit(declaration.seed, ARENA_PLAYER);
  if (trial.version !== generated.version || JSON.stringify(declaration.kit) !== JSON.stringify(generated.commands))
    throw new Error(`Unexpected kit or trial version: ${dir}`);
  const won = result.passed === true && result.crystals === 0
    && trialWon(result.firstClearMs, result.killMs, result.gearLost, result.credited);
  return { actor: declaration.actor, version: trial.version, seed: result.seed, model: declaration.model,
    won, deaths: result.deaths, remaining: result.crystals, elapsed: result.elapsed,
    requests: result.outcome.requests, reason: result.reason };
}

if (import.meta.main) {
  const attempts = await Promise.all(process.argv.slice(2).map(loadTrial));
  const summary = scoreTrials(attempts);
  console.table(attempts.map(({ actor, model, version, ...row }) => row));
  console.log(JSON.stringify(summary));
  process.exitCode = summary.reached ? 0 : 1;
}
