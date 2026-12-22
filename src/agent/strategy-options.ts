import { isCustomObjective, isReasoningLevel, SURVIVAL_AGENT_GOALS, survivalModelIdentity, type ReasoningLevel,
  type SurvivalAgentGoal, type SurvivalModelSelection } from "../shared/goals.ts";

export interface StrategyOptions {
  strategy: "model";
  model: SurvivalModelSelection;
  task?: string;
}
function namedGoal(task: string): SurvivalAgentGoal | undefined {
  const text = task.trim().toLowerCase().replace(/\s+/g, " ").replace(/\.$/, "");
  const phrase = text.replace(/ in survival$/, "");
  return SURVIVAL_AGENT_GOALS.find(goal => {
    if (goal === "custom") return false;
    const label = goal.replaceAll("_", " ");
    if (text === goal || text === label) return true;
    if (goal === "beat_game") return phrase === "beat minecraft" || phrase === "beat the game";
    if (goal === "nether_portal") return phrase === "enter the nether";
    const item = `${goal === "iron_pickaxe" ? "an" : "a"} ${label}`;
    return phrase === `obtain ${item}` || phrase === `${goal === "diamond" ? "mine" : "craft"} ${item}`;
  });
}
export function readModelSelection(value: string | undefined): SurvivalModelSelection {
  const slash = value?.indexOf("/") ?? -1;
  if (!value || slash < 1) throw new Error("Select an explicit model with --model PROVIDER/MODEL.");
  const selection = { provider: value.slice(0, slash), modelId: value.slice(slash + 1) };
  survivalModelIdentity(selection);
  return selection;
}
export function reasoningStartupFailure(model: string, reasoning?: ReasoningLevel) {
  return reasoning ? `Cannot start ${model}. Check account access and support for ${reasoning} reasoning.`
    : `Cannot start ${model}. Check account access and refresh the model list.`;
}
/** Parsing never opens credentials, contacts a provider, or substitutes a model. */
export function readStrategy(args: string[]): { game: string[]; model?: StrategyOptions } {
  if (args[0] !== "--strategy" || args[1] !== "model") {
    // The runner validates diagnostic orders and save names separately.
    const [goal, flag, run] = args;
    if (goal === "--diagnostic-pool" && args.length === 1) return { game: args };
    if (args.length === 3 && flag === "--replay-incident" && run && !run.startsWith("--") &&
        SURVIVAL_AGENT_GOALS.some(item => item === goal && item !== "custom" && item !== "beat_game"))
      return { game: args };
    if (args.includes("--reasoning")) throw new Error("--reasoning requires --strategy model.");
    if (args.includes("--task")) throw new Error("--task requires --strategy model.");
    throw new Error("Player only has been retired. Survival runs send gameplay to the selected model. " +
      "You can still watch recordings in History.\nUsage: bun run play:agent --strategy model --model PROVIDER/MODEL GOAL");
  }
  let i = 2, task: string | undefined, model: SurvivalModelSelection | undefined;
  let reasoning: ReasoningLevel | "auto" | undefined;
  while (["--task", "--model", "--reasoning"].includes(args[i] ?? "")) {
    const option = args[i++], value = args[i++];
    if (option === "--model" && model === undefined) model = readModelSelection(value);
    else if (option === "--reasoning" && reasoning === undefined && (value === "auto" || isReasoningLevel(value)))
      reasoning = value;
    else if (option === "--task" && task === undefined && value?.trim() && value.length <= 2048 &&
        !/[\u0000-\u0008\u000b\u000c\u000e-\u001f\u007f]/.test(value)) task = value;
    else throw new Error(`Invalid or repeated ${option}.`);
  }
  if (!model) throw new Error("--strategy model requires --model PROVIDER/MODEL.");
  if (reasoning && reasoning !== "auto") model.reasoning = reasoning;
  const rawGoal = args[i];
  if (!rawGoal || rawGoal.startsWith("--")) throw new Error("Select a Survival goal after the supported strategy options.");
  const goal = SURVIVAL_AGENT_GOALS.find(item => item === rawGoal);
  if (!goal) throw new Error(`Unknown Survival goal ${JSON.stringify(rawGoal)}. Choose ${SURVIVAL_AGENT_GOALS.join(", ")}.`);
  const game = args.slice(i);
  if (game.includes("--reasoning")) throw new Error("Specify --reasoning once, before the Survival goal.");
  if (game.includes("--replay-incident")) throw new Error("Strategic play uses the ordinary lane, not an incident replay.");
  if (goal === "custom") {
    if (!isCustomObjective(task)) throw new Error("custom requires --task with one nonblank line of up to 500 characters.");
  } else if (task) {
    const taskGoal = namedGoal(task);
    if (!taskGoal) throw new Error("Use --task with custom for a free-form objective.");
    if (taskGoal !== goal) throw new Error(`--task names ${taskGoal}, but the selected goal is ${goal}.`);
  }
  return { game, model: { strategy: "model", model, ...(task ? { task } : {}) } };
}
