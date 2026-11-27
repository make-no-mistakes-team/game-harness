import { expect, test } from "bun:test";
import { startBedWarsView, type BedWarsViewSelection, type BedWarsViewSnapshot } from "../src/bedwars/view.ts";

function fixture() {
  const snapshot: BedWarsViewSnapshot = {
    matchId: "match-1", phase: "setup", status: "Choose models", configurable: true,
    slots: Array.from({ length: 4 }, (_, index) => ({ id: `slot-${index}`, name: `Player ${index + 1}`,
      team: `Team ${index + 1}`, color: "#ffaa88", modelId: "provider/luna", status: "Ready" })),
  };
  const starts: BedWarsViewSelection[][] = [];
  const reads: string[] = [];
  let stops = 0;
  const view = startBedWarsView({
    models: [{ id: "provider/luna", name: "Luna" }, { id: "provider/sol", name: "Sol" }],
    snapshot: () => snapshot,
    frame: async id => { reads.push(id); return { bytes: new Uint8Array([137, 80, 78, 71]), contentType: "image/png", capturedAt: 123456 }; },
    start: async selections => { starts.push(selections); snapshot.configurable = false; snapshot.phase = "preparing"; },
    stop: async () => { stops++; snapshot.phase = "stopped"; },
  });
  const request = (path: string, options?: RequestInit) => fetch(`${view.origin}${path}`, options);
  return { view, request, starts, reads, snapshot, stops: () => stops };
}

test("the match viewer protects state, frame access and mutations with its own session", async () => {
  const f = fixture();
  try {
    expect((await f.request("/api/state")).status).toBe(401);
    expect((await f.request("/api/frame/slot-0")).status).toBe(401);
    expect((await f.request("/api/session", { method: "POST" })).status).toBe(401);
    const token = new URLSearchParams(new URL(f.view.url).hash.slice(1)).get("token");
    expect((await f.request("/api/session", { method: "POST", headers: { authorization: `Bearer ${token}`, origin: "https://other.test" } })).status).toBe(403);
    const session = await f.request("/api/session", { method: "POST", headers: { authorization: `Bearer ${token}` } });
    expect(session.status).toBe(200);
    const cookie = session.headers.get("set-cookie")!.split(";")[0]!;
    expect(session.headers.get("set-cookie")).toContain("HttpOnly; SameSite=Strict");
    const { csrf, models } = await session.json();
    expect(models).toHaveLength(2);
    expect((await f.request("/api/state", { headers: { cookie } })).status).toBe(200);
    const image = await f.request("/api/frame/slot-2", { headers: { cookie } });
    expect(image.headers.get("x-frame-at")).toBe("123456");
    expect(f.reads).toEqual(["slot-2"]);
    expect((await f.request("/api/frame/foreign", { headers: { cookie } })).status).toBe(404);
    expect((await f.request("/api/stop", { method: "POST", headers: { cookie }, body: "{}" })).status).toBe(403);
    const headers = { cookie, "x-csrf-token": csrf, "content-type": "application/json" };
    expect((await f.request("/api/stop", { method: "POST", headers: { ...headers, origin: "https://other.test" }, body: "{}" })).status).toBe(403);
    expect(f.stops()).toBe(0);
    expect((await f.request("/api/stop", { method: "POST", headers, body: "{}" })).status).toBe(200);
    expect(f.stops()).toBe(1);
  } finally { await f.view.close(); }
});

test("model assignments require exactly the four slots but may repeat the same available model", async () => {
  const f = fixture();
  try {
    const token = new URLSearchParams(new URL(f.view.url).hash.slice(1)).get("token");
    const session = await f.request("/api/session", { method: "POST", headers: { authorization: `Bearer ${token}` } });
    const cookie = session.headers.get("set-cookie")!.split(";")[0]!;
    const { csrf } = await session.json();
    const headers = { cookie, "x-csrf-token": csrf, "content-type": "application/json" };
    const selections = f.snapshot.slots.map(slot => ({ slotId: slot.id, modelId: "provider/luna" }));
    const post = (value: unknown) => f.request("/api/start", { method: "POST", headers, body: JSON.stringify(value) });
    expect((await post({ selections: selections.slice(0, 3) })).status).toBe(400);
    expect((await post({ selections: selections.map(() => selections[0]) })).status).toBe(400);
    expect((await post({ selections: selections.map(slot => ({ ...slot, modelId: "unknown/model" })) })).status).toBe(400);
    expect(f.starts).toHaveLength(0);
    expect((await post({ selections })).status).toBe(200);
    expect(f.starts).toEqual([selections]);
    expect((await post({ selections })).status).toBe(409);
    expect(f.starts).toHaveLength(1);
  } finally { await f.view.close(); }
});
