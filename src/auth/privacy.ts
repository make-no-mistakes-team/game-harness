import { shouldDumpRejectedRequest } from "@oh-my-pi/pi-ai/utils/http-inspector";
import { isRequestDebugEnabled } from "@oh-my-pi/pi-ai/utils/request-debug";

/** Recheck after environment loading and before SDK traffic, including discovery. */
export function assertPrivateTransport(): void {
  if (isRequestDebugEnabled())
    throw new Error("Disable PI_REQ_DEBUG before using GameHarness provider connections.");
  if (shouldDumpRejectedRequest({ status: 400 }) || shouldDumpRejectedRequest({ status: 413 }))
    throw new Error("The GameHarness SDK privacy patch is missing. Run bun install --frozen-lockfile.");
}
