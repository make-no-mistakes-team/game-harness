import { expect, test } from "bun:test";

const { allowPresentation } = require("../desktop/presentation.cjs");
const origin = "http://127.0.0.1:4317";
const sender = { getURL: () => origin + "/" };
const window = { webContents: sender, isDestroyed: () => false };
const request = { requestingUrl: sender.getURL(), isMainFrame: true };

test("the verified main window may present and cannot request automatic or unrelated permissions", () => {
  expect(allowPresentation(window, origin, sender, "fullscreen", request)).toBe(true);
  for (const permission of ["automatic-fullscreen", "media", "pointerLock", "display-capture", "notifications"])
    expect(allowPresentation(window, origin, sender, permission, request)).toBe(false);
});

test("presentation refuses startup pages, nested documents and other windows", () => {
  for (const details of [undefined, { ...request, isMainFrame: false }, { isMainFrame: true },
    { ...request, requestingUrl: "http://127.0.0.1:4318/" }, { ...request, requestingUrl: origin + "/other" }])
    expect(allowPresentation(window, origin, sender, "fullscreen", details)).toBe(false);
  expect(allowPresentation(window, null, sender, "fullscreen", request)).toBe(false);
  expect(allowPresentation(window, origin, { ...sender }, "fullscreen", request)).toBe(false);
  expect(allowPresentation(window, origin, null, "fullscreen", request)).toBe(false);
  expect(allowPresentation({ ...window, isDestroyed: () => true }, origin, sender, "fullscreen", request)).toBe(false);
});
