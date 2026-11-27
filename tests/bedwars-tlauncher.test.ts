import { expect, test } from "bun:test";
import { localBedWarsProfile, localLibraryApplies } from "../src/bedwars/tlauncher.ts";

test("local BedWars identities use the standard offline UUID and distinct player names", () => {
  expect(localBedWarsProfile("Notch")).toEqual({ name: "Notch", id: "b50ad385829d3141a2167e7d7539ba7f" });
  const profiles = ["RedPlayer", "BluePlayer", "GreenPlayer", "YellowPlayer"].map(localBedWarsProfile);
  expect(new Set(profiles.map(profile => profile.id)).size).toBe(4);
  expect(() => localBedWarsProfile("bad player")).toThrow();
});

test("canonical vanilla libraries choose the host architecture and preserve universal Mac natives", () => {
  const library = (name: string, os: string) => ({ name, rules: [{ action: "allow", os: { name: os } }] });
  expect(localLibraryApplies(library("org.lwjgl:lwjgl:3.3.3:natives-macos", "osx"), "darwin", "arm64")).toBe(false);
  expect(localLibraryApplies(library("org.lwjgl:lwjgl:3.3.3:natives-macos-arm64", "osx"), "darwin", "arm64")).toBe(true);
  expect(localLibraryApplies(library("org.lwjgl:lwjgl-freetype:3.3.3:natives-macos-patch", "osx"), "darwin", "x64")).toBe(true);
  expect(localLibraryApplies(library("com.mojang:jtracy:1.0.29:natives-macos", "osx"), "darwin", "arm64")).toBe(true);
  expect(localLibraryApplies(library("org.lwjgl:lwjgl:3.3.3:natives-linux", "linux"), "darwin", "arm64")).toBe(false);
  expect(localLibraryApplies(library("org.lwjgl:lwjgl:3.3.3:natives-linux", "linux"), "linux", "x64")).toBe(true);
});
