import { createHash } from "node:crypto";

export function offlineUuid(profileName: string) {
  // Vanilla derives a local player UUID from this exact UTF-8 name.
  if (!/^[A-Za-z0-9_]{1,16}$/.test(profileName)) throw new Error("Invalid offline Survival profile name.");
  const bytes = createHash("md5").update(`OfflinePlayer:${profileName}`).digest();
  bytes[6] = (bytes[6]! & 0x0f) | 0x30;
  bytes[8] = (bytes[8]! & 0x3f) | 0x80;
  const hex = bytes.toString("hex");
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
}

export const LAN_GUEST_NAME = "HarnessAgent";
