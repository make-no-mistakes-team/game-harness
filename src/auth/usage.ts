import type { AssistantMessage } from "@oh-my-pi/pi-ai";
import { isRecord } from "@oh-my-pi/pi-catalog/utils";

/** Optional counters are absent when the provider did not report them. */
export interface InferenceUsage {
  input?: number;
  uncachedInput?: number;
  cacheRead?: number;
  cacheWrite?: number;
  output?: number;
  reasoning?: number;
  total?: number;
  orchestrationInput?: number;
  orchestrationCacheRead?: number;
  orchestrationOutput?: number;
  inconsistent: boolean;
}

/** The SDK seeds missing usage with zeros. Only the original event establishes coverage. */
export function normalizeUsage(raw: unknown, sdk?: AssistantMessage["usage"]): InferenceUsage {
  const usage: InferenceUsage = { inconsistent: false };
  if (!isRecord(raw)) return usage;
  const input = isRecord(raw.input_tokens_details) ? raw.input_tokens_details : {};
  const output = isRecord(raw.output_tokens_details) ? raw.output_tokens_details : {};
  function read(value: unknown): number | undefined {
    if (value == null) return;
    if (typeof value === "number" && Number.isSafeInteger(value) && value >= 0) return value;
    usage.inconsistent = true;
  }
  const reportedInput = read(raw.input_tokens);
  const reportedOutput = read(raw.output_tokens);
  const cached = read(input.cached_tokens ?? raw.prompt_cache_hit_tokens);
  usage.cacheWrite = read(input.cache_write_tokens);
  usage.reasoning = read(output.reasoning_tokens);
  usage.total = read(raw.total_tokens);
  usage.orchestrationInput = read(input.orchestration_input_tokens);
  usage.orchestrationCacheRead = read(input.orchestration_input_cached_tokens);
  usage.orchestrationOutput = read(output.orchestration_output_tokens);

  // Some totals include orchestration in the primary buckets. Others report
  // it alongside them. Reasoning always belongs to output.
  const extraInput = usage.orchestrationInput ?? 0;
  const extraOutput = usage.orchestrationOutput ?? 0;
  const extraCached = usage.orchestrationCacheRead ?? 0;
  const primary = reportedInput !== undefined && reportedOutput !== undefined ? reportedInput + reportedOutput : undefined;
  const included = primary !== undefined && primary === usage.total && extraInput + extraOutput > 0;
  if (primary !== undefined && usage.total !== undefined && !included &&
      primary + extraInput + extraOutput !== usage.total) usage.inconsistent = true;
  function split(value: number | undefined, subset: number) {
    if (value === undefined) return;
    if (subset > value) { usage.inconsistent = true; return; }
    return value - subset;
  }
  usage.input = split(reportedInput, included ? extraInput : 0);
  usage.output = split(reportedOutput, included ? extraOutput : 0);
  usage.cacheRead = split(cached, included ? extraCached : 0);
  if (usage.cacheRead !== undefined) usage.uncachedInput = split(usage.input, usage.cacheRead + (usage.cacheWrite ?? 0));
  if (extraCached > extraInput || (usage.output !== undefined && (usage.reasoning ?? 0) > usage.output)
      || (usage.input !== undefined && (usage.cacheWrite ?? 0) > usage.input)) usage.inconsistent = true;
  if (sdk && ((usage.input !== undefined && sdk.input + sdk.cacheRead + sdk.cacheWrite !== usage.input)
      || (usage.output !== undefined && sdk.output !== usage.output)
      || (usage.reasoning !== undefined && (sdk.reasoningTokens ?? 0) !== usage.reasoning)
      || (usage.cacheRead !== undefined && sdk.cacheRead !== usage.cacheRead)
      || (usage.cacheWrite !== undefined && sdk.cacheWrite !== usage.cacheWrite))) usage.inconsistent = true;
  return usage;
}
