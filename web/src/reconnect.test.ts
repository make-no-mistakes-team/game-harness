import { expect, test } from "bun:test";
import { recoveryNotice } from "./reconnect.ts";

const modelStop = { kind: "network", stage: "saved", serverSaved: true, hasContext: true, reconnectable: true } as const;
const stopped = { run: "parent", result: "interrupted", modelStop };

test("network shutdown, lost context and failed saves have distinct messages and actions", () => {
  expect(recoveryNotice({ run: "parent", result: "interrupted" })).toBeNull();
  const saving = recoveryNotice({ ...stopped, modelStop: { ...modelStop, stage: "saving", serverSaved: false } });
  expect(saving?.detail).toContain("Network retries failed. Saving");
  expect(saving?.request).toBeUndefined();
  const saved = recoveryNotice(stopped);
  expect(saved?.detail).toContain("World and model context saved");
  expect(saved?.request).toEqual({ run: "parent", hasContext: true });
  expect(recoveryNotice({ ...stopped, wikiEnabled: true })?.request).toEqual({ run: "parent", hasContext: true, wikiEnabled: true });
  const world = recoveryNotice({ ...stopped, modelStop: { ...modelStop, hasContext: false } });
  expect(world?.detail).toContain("without model context");
  expect(world?.request).toEqual({ run: "parent", hasContext: false });
  const failed = recoveryNotice({ ...stopped, modelStop: { ...modelStop, stage: "failed", serverSaved: false } });
  expect(failed?.detail).toContain("Could not confirm a clean world save");
  expect(failed?.request).toBeUndefined();
  for (const kind of ["authorization", "quota", "evidence", "provider"] as const)
    expect(recoveryNotice({ ...stopped, modelStop: { ...modelStop, kind } })?.request).toBeUndefined();
});

test("retry uses the original saved world after a failed or cancelled connection check", () => {
  const retryReconnect = { run: "parent", hasContext: true };
  for (const run of [null, "child"]) {
    const notice = recoveryNotice({ run, retryReconnect, status: "Check model access.", result: "failed" });
    expect(notice?.title).toBe("Reconnect failed");
    expect(notice?.detail).toContain("Check model access.");
    expect(notice?.request).toEqual(retryReconnect);
    expect(recoveryNotice({ run, retryReconnect, result: "interrupted" })?.title).toBe("Reconnect cancelled");
  }
});
