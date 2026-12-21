import { afterEach, expect, test } from "bun:test";
import { mkdtemp, mkdir, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { readSavedPlayerStats, resourcePickupDeltas, savedDeathDelta, verifySurvival } from "../src/agent/verify.ts";

const goal = "nether_portal";
const player = "127d3ae0-4132-4aac-804e-54528afce41b.json";
const minedPortal = {
    requireMinedObsidian: true,
    campaign: { rootRun: "fresh-survival-root", playerFile: player, scope: "fresh-world" as const,
        baseline: { diamondOre: 0, deepslateDiamondOre: 0, diamondsPickedUp: 0,
            obsidianMined: 0, obsidianPickedUp: 0, obsidianPlaced: 0 } },
};
const minedPortalStats = {
    "minecraft:mined": {
        "minecraft:diamond_ore": 1, "minecraft:deepslate_diamond_ore": 2, "minecraft:obsidian": 10,
    },
    "minecraft:picked_up": { "minecraft:diamond": 3, "minecraft:obsidian": 10 },
    "minecraft:used": { "minecraft:obsidian": 10, "minecraft:flint_and_steel": 1 },
};
const livePortal = {
    goal, won: true, alive: true, ignited: true, dimension: "minecraft:the_nether",
    inventory: { "minecraft:water_bucket": 1 }, frame_blocks: 10,
};
const liveShore = {
    ...livePortal, cast_method: "shore", cast_frame_blocks: 10, cast_passive_blocks: 2, cast_lava_deposits: 8,
    cast_passive_cells: [[3, 64, 9], [0, 64, 9]],
    cast_poured_cells: [
        [1, 63, 9], [2, 63, 9], [0, 65, 9], [3, 65, 9],
        [0, 66, 9], [3, 66, 9], [1, 67, 9], [2, 67, 9],
    ],
};
const shoreUse = {
    "minecraft:lava_bucket": 8, "minecraft:water_bucket": 3,
    "minecraft:flint_and_steel": 1, "minecraft:cobblestone": 9,
};
const hybrid = {
    ...liveShore, cast_lava_deposits: 5, cast_poured_cells: liveShore.cast_poured_cells.slice(0, 5),
    cast_placed_cells: liveShore.cast_poured_cells.slice(5),
};
const hybridUse = { "minecraft:obsidian": 3, "minecraft:lava_bucket": 5,
    "minecraft:water_bucket": 1, "minecraft:flint_and_steel": 1 };
const netherAdvancement = { criteria: { entered_nether: "2026-11-19 12:00:00 +0000" }, done: true };
const worlds: string[] = [];

test("diamond pickaxe continuation credits prior diamonds but requires a new craft", async () => {
    const initial = {
        "minecraft:mined": { "minecraft:diamond_ore": 1, "minecraft:deepslate_diamond_ore": 2 },
        "minecraft:picked_up": { "minecraft:diamond": 3 },
    };
    const stats = await saveWorld(initial);
    const before = await readSavedPlayerStats(stats);
    const progress = { goal: "diamond_pickaxe", alive: true, won: true,
        inventory: { "minecraft:diamond_pickaxe": 1 } };
    expect((await verifySurvival(stats, "diamond_pickaxe", progress, false, before)).verified).toBe(false);
    await writeFile(join(stats, player), JSON.stringify({ stats: {
        ...initial, "minecraft:crafted": { "minecraft:diamond_pickaxe": 1 },
    } }));
    expect(await verifySurvival(stats, "diamond_pickaxe", progress, false, before)).toMatchObject({
        verified: true, mined: 0, crafted: 1,
    });
    const crafted = await readSavedPlayerStats(stats);
    expect((await verifySurvival(stats, "diamond_pickaxe", progress, false, crafted)).verified).toBe(false);
    const noMining = await saveWorld({ "minecraft:crafted": { "minecraft:diamond_pickaxe": 1 } });
    expect((await verifySurvival(noMining, "diamond_pickaxe", progress)).verified).toBe(false);
    expect((await verifySurvival(noMining, "diamond_pickaxe", progress, false, before)).verified).toBe(false);
});
afterEach(async () => {
    for (const world of worlds.splice(0)) await rm(world, { recursive: true, force: true });
});

async function saveWorld(stats: Record<string, Record<string, number>>,
    advancement: { criteria: Record<string, string>; done: boolean } = netherAdvancement) {
    const root = await mkdtemp(join(tmpdir(), "survival-agent-verify-"));
    worlds.push(root);
    const savedStats = join(root, "stats");
    const advancements = join(root, "advancements");
    await mkdir(savedStats);
    await mkdir(advancements);
    await writeFile(join(savedStats, player), JSON.stringify({ DataVersion: 4189, stats }));
    await writeFile(join(advancements, player), JSON.stringify({
        DataVersion: 4189,
        "minecraft:story/enter_the_nether": advancement,
    }));
    return savedStats;
}

const endAttempt = {
    scope: "fresh-attempt", playerFile: player, firstEndTick: 800,
    startedAtMs: Date.parse("2026-11-19T11:00:00Z"), creditsAtMs: Date.parse("2026-11-19T12:06:00Z"),
};
const liveCredits = {
    goal: "beat_game", alive: true, won: true, inventory: {}, dimension: "minecraft:the_end",
    tick: 900, life: 2, end_visited: true, credits_seen: true,
};
const endReceipts = {
    "minecraft:story/enter_the_end": { done: true, criteria: { entered_end: "2026-11-19 13:01:00 +0100" } },
    "minecraft:end/kill_dragon": { done: true, criteria: { killed_dragon: "2026-11-19 12:05:00 +0000" } },
};

async function endWorld(kills = 1) {
    const stats = await saveWorld({ "minecraft:killed": { "minecraft:ender_dragon": kills } });
    await writeFile(join(stats, "../advancements", player), JSON.stringify(endReceipts));
    return stats;
}

test("the campaign needs a live End visit followed by credits and the authenticated player's saved kill", async () => {
    const stats = await endWorld();
    const verify = (progress: unknown) => verifySurvival(stats, "beat_game", progress, false, null, { endAttempt });
    expect(await verify(liveCredits)).toMatchObject({ verified: true, dragonKills: 1, endEntered: true, dragonKilled: true });
    for (const change of [{ alive: false }, { won: false }, { end_visited: false }, { credits_seen: undefined },
        { credits_seen: "true" }, { dimension: "minecraft:the_nether" }, { tick: endAttempt.firstEndTick },
        { goal: "custom", custom_complete: true }]) {
        expect((await verify({ ...liveCredits, ...change })).verified).toBe(false);
    }
    expect((await verifySurvival(stats, "beat_game", liveCredits)).verified).toBe(false);
    expect((await verifySurvival(stats, "beat_game", liveCredits, true, null, { endAttempt })).verified).toBe(false);
    expect((await verifySurvival(stats, "beat_game", liveCredits, false, await readSavedPlayerStats(stats),
        { endAttempt })).verified).toBe(false);
    for (const change of [{ scope: "continuation-chain" }, { scope: "ore-assisted-diagnostic" }, { firstEndTick: null },
        { playerFile: "5627dd98-e6be-3c21-b8a8-e92344183641.json" }]) {
        expect((await verifySurvival(stats, "beat_game", liveCredits, false, null,
            { endAttempt: { ...endAttempt, ...change } })).verified).toBe(false);
    }
    expect((await verifySurvival(await endWorld(0), "beat_game", liveCredits, false, null, { endAttempt })).verified)
        .toBe(false);
});

test("a stale, late, malformed, missing or different player's advancement cannot corroborate credits", async () => {
    const stats = await endWorld();
    const file = join(stats, "../advancements", player);
    const verify = () => verifySurvival(stats, "beat_game", liveCredits, false, null, { endAttempt });
    for (const kill of [undefined, { done: false, criteria: endReceipts["minecraft:end/kill_dragon"].criteria },
        { done: true, criteria: { entered_end: "2026-11-19 12:02:00 +0000" } },
        ...["not a date", "2026-11-19 10:00:00 +0000", "2026-11-19 12:00:59 +0000",
            "2026-11-19 12:07:00 +0000"].map(killed_dragon => ({ done: true, criteria: { killed_dragon } }))]) {
        await writeFile(file, JSON.stringify({ ...endReceipts, "minecraft:end/kill_dragon": kill }));
        expect((await verify()).verified).toBe(false);
    }
    await writeFile(file, JSON.stringify({ "minecraft:end/kill_dragon": endReceipts["minecraft:end/kill_dragon"] }));
    expect((await verify()).verified).toBe(false);
    await writeFile(join(stats, "../advancements", "5627dd98-e6be-3c21-b8a8-e92344183641.json"), JSON.stringify(endReceipts));
    await rm(file);
    expect((await verify()).verified).toBe(false);
});

test("even real campaign receipts and a fabricated custom item cannot verify a model report", async () => {
    const stats = await endWorld();
    const claim = { ...liveCredits, goal: "custom", custom_complete: true, inventory: { "minecraft:custom": 1 } };
    expect((await verifySurvival(stats, "custom", claim, false, null, { endAttempt })).verified).toBe(false);
});

test("the supplied kit verifies ten compact frame cells with only eight saved lava bucket uses", async () => {
    const stats = await saveWorld({ "minecraft:used": shoreUse });
    expect(await verifySurvival(stats, goal, liveShore, true)).toMatchObject({
        verified: true, cast: true, lavaBuckets: 8, entered: true,
    });
});

test("a transported-lava mold requires ten distinct pours, and cannot satisfy either restricted route", async () => {
    const cells = [...liveShore.cast_poured_cells, ...liveShore.cast_passive_cells].reverse();
    const mold = { ...liveShore, cast_method: "mold", cast_passive_blocks: 0, cast_lava_deposits: 10,
        cast_passive_cells: [], cast_poured_cells: cells };
    const stats = await saveWorld({ ...minedPortalStats, "minecraft:used": {
        ...shoreUse, "minecraft:lava_bucket": 10, "minecraft:obsidian": 10,
    } });
    expect(await verifySurvival(stats, goal, mold)).toMatchObject({ verified: true, cast: true });
    expect((await verifySurvival(stats, goal, mold, false, null, minedPortal)).verified).toBe(false);
    const plain = await saveWorld({ "minecraft:used": { ...shoreUse, "minecraft:lava_bucket": 10 } });
    expect((await verifySurvival(plain, goal, mold, true)).verified).toBe(false);
    const short = await saveWorld({ "minecraft:used": { ...shoreUse, "minecraft:lava_bucket": 9 } });
    expect((await verifySurvival(short, goal, mold)).verified).toBe(false);
    expect((await verifySurvival(stats, goal, { ...mold, cast_poured_cells: [cells[1], ...cells.slice(1)] })).verified).toBe(false);
});

test("a shore cast can finish with carried obsidian without claiming a purely cast or mined frame", async () => {
    const stats = await saveWorld({ "minecraft:used": hybridUse });
    expect(await verifySurvival(stats, goal, hybrid)).toMatchObject({
        verified: true, cast: false, hybrid: true, framePayments: { passive: 2, poured: 5, placed: 3 },
    });
    // Even unrelated extra work cannot promote this frame to either restricted route.
    const mined = await saveWorld({ ...minedPortalStats, "minecraft:used": { ...shoreUse, "minecraft:obsidian": 10 } });
    expect((await verifySurvival(mined, goal, hybrid, false, null, minedPortal)).verified).toBe(false);
    const orphaned = { ...livePortal, cast_placed_cells: hybrid.cast_placed_cells };
    expect((await verifySurvival(mined, goal, orphaned, false, null, minedPortal)).verified).toBe(false);
    const diagnostic = await saveWorld({ "minecraft:used": shoreUse });
    expect((await verifySurvival(diagnostic, goal, hybrid, true)).verified).toBe(false);
    expect((await verifySurvival(diagnostic, goal, { ...liveShore, cast_placed_cells: [] }, true)).verified).toBe(true);
});

test("one passive foot and nine placements can complete a shore frame without a lava pour", async () => {
    const stats = await saveWorld({ "minecraft:used": { ...hybridUse, "minecraft:obsidian": 9, "minecraft:lava_bucket": 0 } });
    const foot = { ...liveShore, cast_passive_blocks: 1, cast_passive_cells: liveShore.cast_passive_cells.slice(0, 1),
        cast_lava_deposits: 0, cast_poured_cells: [],
        cast_placed_cells: [...liveShore.cast_poured_cells, liveShore.cast_passive_cells[1]] };
    expect(await verifySurvival(stats, goal, foot)).toMatchObject({
        verified: true, hybrid: true, framePayments: { passive: 1, poured: 0, placed: 9 },
    });
    const swapped = { ...foot, cast_passive_cells: [foot.cast_placed_cells[0]],
        cast_placed_cells: [foot.cast_passive_cells[0], ...foot.cast_placed_cells.slice(1)] };
    expect((await verifySurvival(stats, goal, swapped)).verified).toBe(false);
});

test("a rotated dry mold can mix poured and placed feet and thresholds", async () => {
    const cells = [...liveShore.cast_passive_cells, ...liveShore.cast_poured_cells].map(([x, y, z]) => [z, y, -x!]);
    const mold = { ...hybrid, cast_method: "mold", cast_passive_blocks: 0, cast_passive_cells: [],
        cast_poured_cells: cells.filter((_, i) => i % 2), cast_placed_cells: cells.filter((_, i) => !(i % 2)).reverse() };
    const stats = await saveWorld({ "minecraft:used": { ...hybridUse, "minecraft:obsidian": 10 } });
    expect(await verifySurvival(stats, goal, mold)).toMatchObject({
        verified: true, hybrid: true, framePayments: { passive: 0, poured: 5, placed: 5 },
    });
    expect((await verifySurvival(stats, goal, { ...mold, cast_method: "shore" })).verified).toBe(false);
    expect((await verifySurvival(stats, goal, { ...mold, cast_lava_deposits: 0, cast_poured_cells: [],
        cast_placed_cells: cells })).verified).toBe(false);
});

test.each([
    ["method omitted", { cast_method: undefined }],
    ["passive feet claimed in a mold", { cast_method: "mold" }],
    ["count inconsistent", { cast_lava_deposits: 6 }],
    ["passive count missing", { cast_passive_blocks: undefined }],
    ["wrong cast total", { cast_frame_blocks: 9 }],
    ["missing hand placements", { cast_placed_cells: undefined }],
    ["overpaid frame", { cast_placed_cells: [...hybrid.cast_placed_cells, [1, 66, 9]] }],
    ["duplicate placement", { cast_placed_cells: [[3, 66, 9], [1, 67, 9], [1, 67, 9]] }],
    ["placement overlaps a pour", { cast_placed_cells: [[3, 65, 9], [1, 67, 9], [2, 67, 9]] }],
    ["placement overlaps a passive foot", { cast_placed_cells: [[3, 64, 9], [1, 67, 9], [2, 67, 9]] }],
    ["out-of-plane placement", { cast_placed_cells: [[3, 66, 8], [1, 67, 9], [2, 67, 9]] }],
    ["fractional coordinate", { cast_placed_cells: [[3, 66.5, 9], [1, 67, 9], [2, 67, 9]] }],
    ["missing ignition", { ignited: false }],
    ["no transfer", { dimension: "minecraft:overworld" }],
] as const)("even full lifetime placement and bucket counts cannot rescue a malformed hybrid: %s", async (_, change) => {
    const stats = await saveWorld({ "minecraft:used": { ...shoreUse, "minecraft:obsidian": 10 } });
    expect((await verifySurvival(stats, goal, { ...hybrid, ...change })).verified).toBe(false);
});

test.each([
    ["minecraft:obsidian", 2], ["minecraft:lava_bucket", 4], ["minecraft:water_bucket", 0], ["minecraft:flint_and_steel", 0],
] as const)("a mixed frame requires saved %s uses", async (item, count) => {
    const stats = await saveWorld({ "minecraft:used": { ...hybridUse, [item]: count } });
    expect((await verifySurvival(stats, goal, hybrid)).verified).toBe(false);
});

test("mixed receipts cannot borrow construction from an older attempt or replace a missing advancement", async () => {
    const stats = await saveWorld({ "minecraft:used": hybridUse }, { criteria: {}, done: false });
    expect((await verifySurvival(stats, goal, hybrid)).verified).toBe(false);
    const before = await readSavedPlayerStats(stats);
    await writeFile(join(stats, "../advancements", player), JSON.stringify({
        "minecraft:story/enter_the_nether": netherAdvancement,
    }));
    expect((await verifySurvival(stats, goal, hybrid, false, before)).verified).toBe(false);
    const doubled = Object.fromEntries(Object.entries(hybridUse).map(([item, n]) => [item, 2 * n]));
    await writeFile(join(stats, player), JSON.stringify({ stats: { "minecraft:used": doubled } }));
    expect((await verifySurvival(stats, goal, hybrid, false, before)).verified).toBe(true);
});

test.each([
    ["no completed method", { cast_method: undefined }],
    ["nine observed frame blocks", { frame_blocks: 9 }],
    ["one passive receipt", { cast_passive_blocks: 1 }],
    ["one passive cell", { cast_passive_cells: [[3, 64, 9]] }],
    ["duplicate passive feet", { cast_passive_cells: [[3, 64, 9], [3, 64, 9]] }],
    ["seven pour receipts", { cast_lava_deposits: 7 }],
    ["seven poured cells", { cast_poured_cells: liveShore.cast_poured_cells.slice(1) }],
    ["duplicate pour", { cast_poured_cells: [...liveShore.cast_poured_cells.slice(1), [2, 63, 9]] }],
    ["one cell serving as both passive and poured", {
        cast_poured_cells: [...liveShore.cast_poured_cells.slice(1), [3, 64, 9]],
    }],
    ["a pour outside the frame", { cast_poured_cells: [...liveShore.cast_poured_cells.slice(1), [1, 63, 10]] }],
    ["no live ignition", { ignited: false }],
    ["no live Nether arrival", { dimension: "minecraft:overworld" }],
] as const)("saved stats do not replace live compact proof: %s", async (_description, changed) => {
    const stats = await saveWorld({ "minecraft:used": shoreUse });
    expect((await verifySurvival(stats, goal, { ...liveShore, ...changed }, true)).verified).toBe(false);
});

test.each([
    ["minecraft:lava_bucket", 7],
    ["minecraft:water_bucket", 0],
    ["minecraft:flint_and_steel", 0],
] as const)("live compact proof does not replace saved %s use", async (item, count) => {
    const stats = await saveWorld({ "minecraft:used": { ...shoreUse, [item]: count } });
    expect((await verifySurvival(stats, goal, liveShore, true)).verified).toBe(false);
});

test.each([
    ["no criterion", { criteria: {}, done: true }],
    ["not done", { ...netherAdvancement, done: false }],
] as const)("compact casting requires the saved Nether advancement: %s", async (_description, advancement) => {
    const stats = await saveWorld({ "minecraft:used": shoreUse }, advancement);
    expect(await verifySurvival(stats, goal, liveShore, true)).toMatchObject({ verified: false, entered: false });
});

test.each([
    ["minecraft:used", "minecraft:obsidian", 1],
    ["minecraft:mined", "minecraft:obsidian", 1],
    ["minecraft:used", "minecraft:diamond_pickaxe", 1],
    ["minecraft:broken", "minecraft:diamond_pickaxe", 1],
    ["minecraft:crafted", "minecraft:diamond_pickaxe", 1],
    ["minecraft:used", "minecraft:dirt", 2],
] as const)("the supplied kit rejects these extra saved actions: %s %s", async (category, item, count) => {
    const saved: Record<string, Record<string, number>> = { "minecraft:used": shoreUse };
    saved[category] = { ...saved[category], [item]: count };
    const stats = await saveWorld(saved);
    expect((await verifySurvival(stats, goal, liveShore, true)).verified).toBe(false);
});

test.each([8, 10])("ordinary verification cannot credit %s lava bucket uses alone", async lava => {
    const stats = await saveWorld({ "minecraft:used": { ...shoreUse, "minecraft:lava_bucket": lava } });
    expect((await verifySurvival(stats, goal, { ...liveShore, cast_method: undefined })).verified).toBe(false);
});

test("saved obsidian placement remains an ordinary-only path", async () => {
    const stats = await saveWorld({ "minecraft:used": { "minecraft:obsidian": 10, "minecraft:flint_and_steel": 1 } });
    expect(await verifySurvival(stats, goal, livePortal)).toMatchObject({ verified: true, cast: false });
    expect((await verifySurvival(stats, goal, livePortal, true)).verified).toBe(false);
});

test("strict portal verification rejects casting even when campaign mining counters are sufficient", async () => {
    const stats = await saveWorld({
        ...minedPortalStats, "minecraft:used": { ...minedPortalStats["minecraft:used"], ...shoreUse },
    });
    expect((await verifySurvival(stats, goal, liveShore)).verified).toBe(true);
    expect(await verifySurvival(stats, goal, liveShore, false, null, minedPortal)).toMatchObject({
        verified: false, reason: expect.stringContaining("shore-cast"),
    });
    expect((await verifySurvival(stats, goal, livePortal, true, null, minedPortal)).verified).toBe(false);
});

test("strict portal verification rejects placed-only obsidian without changing ordinary verification", async () => {
    const stats = await saveWorld({ "minecraft:used": minedPortalStats["minecraft:used"] });
    expect((await verifySurvival(stats, goal, livePortal)).verified).toBe(true);
    expect(await verifySurvival(stats, goal, livePortal, false, null, minedPortal)).toMatchObject({
        verified: false, obsidianMined: 0, obsidianPickedUp: 0, diamondsMined: 0, diamondsPickedUp: 0,
    });
});

test.each([
    ["minecraft:mined", "minecraft:obsidian", 9],
    ["minecraft:picked_up", "minecraft:obsidian", 9],
    ["minecraft:used", "minecraft:obsidian", 9],
    ["minecraft:used", "minecraft:flint_and_steel", 0],
] as const)("strict portal requires sufficient own-player %s %s", async (category, item, count) => {
    const stats = await saveWorld({
        ...minedPortalStats, [category]: { ...minedPortalStats[category], [item]: count },
    });
    expect((await verifySurvival(stats, goal, livePortal, false, null, minedPortal)).verified).toBe(false);
});

test("strict portal requires obsidian pickup, not breaks or final construction alone", async () => {
    const stats = await saveWorld({ ...minedPortalStats, "minecraft:picked_up": { "minecraft:diamond": 3 } });
    expect((await verifySurvival(stats, goal, livePortal, false, null, minedPortal)).verified).toBe(false);
});

test("strict obsidian proof permits traded picks and Fortune rather than requiring three diamond-ore breaks", async () => {
    for (const diamondOre of [0, 1]) {
        const stats = await saveWorld({
            "minecraft:mined": { "minecraft:diamond_ore": diamondOre, "minecraft:obsidian": 10 },
            "minecraft:picked_up": { "minecraft:obsidian": 10 },
            "minecraft:used": minedPortalStats["minecraft:used"],
        });
        expect(await verifySurvival(stats, goal, livePortal, false, null, minedPortal)).toMatchObject({
            verified: true, diamondsMined: diamondOre, diamondsPickedUp: 0,
            obsidianMined: 10, obsidianPickedUp: 10,
        });
    }
});

test("assisted obsidian sequence subtracts its actual anchor and never credits pre-anchor materials", async () => {
    const requirement = { requireMinedObsidian: true, campaign: {
        ...minedPortal.campaign, rootRun: "admitted-assisted-anchor", scope: "assisted-sequence" as const,
        baseline: { diamondOre: 4, deepslateDiamondOre: 2, diamondsPickedUp: 8,
            obsidianMined: 7, obsidianPickedUp: 7, obsidianPlaced: 5 },
    } };
    const stats = await saveWorld({
        "minecraft:mined": { "minecraft:diamond_ore": 4, "minecraft:deepslate_diamond_ore": 2, "minecraft:obsidian": 16 },
        "minecraft:picked_up": { "minecraft:diamond": 8, "minecraft:obsidian": 16 },
        "minecraft:used": { "minecraft:obsidian": 15, "minecraft:flint_and_steel": 1 },
    });
    expect(await verifySurvival(stats, goal, livePortal, false, null, requirement)).toMatchObject({
        verified: false, obsidianMined: 9, obsidianPickedUp: 9, obsidianPlaced: 10,
    });
    await writeFile(join(stats, player), JSON.stringify({ stats: {
        "minecraft:mined": { "minecraft:diamond_ore": 4, "minecraft:deepslate_diamond_ore": 2, "minecraft:obsidian": 17 },
        "minecraft:picked_up": { "minecraft:diamond": 8, "minecraft:obsidian": 17 },
        "minecraft:used": { "minecraft:obsidian": 15, "minecraft:flint_and_steel": 1 },
    } }));
    expect(await verifySurvival(stats, goal, livePortal, false, null, requirement)).toMatchObject({
        verified: true, diamondsMined: 0, diamondsPickedUp: 0,
        obsidianMined: 10, obsidianPickedUp: 10, obsidianPlaced: 10,
        campaign: { rootRun: "admitted-assisted-anchor", scope: "assisted-sequence" },
    });
});

test("strict continuation credits prior campaign diamonds after they were spent on the pickaxe", async () => {
    const initial = {
        "minecraft:mined": { "minecraft:diamond_ore": 1, "minecraft:deepslate_diamond_ore": 2 },
        "minecraft:picked_up": { "minecraft:diamond": 3 },
        "minecraft:crafted": { "minecraft:diamond_pickaxe": 1 },
    };
    const stats = await saveWorld(initial, { criteria: {}, done: false });
    const before = await readSavedPlayerStats(stats);
    await writeFile(join(stats, player), JSON.stringify({ stats: {
        ...minedPortalStats, "minecraft:crafted": initial["minecraft:crafted"],
    } }));
    await writeFile(join(stats, "..", "advancements", player), JSON.stringify({
        "minecraft:story/enter_the_nether": netherAdvancement,
    }));
    expect(await verifySurvival(stats, goal, livePortal, false, before, minedPortal)).toMatchObject({
        verified: true, mined: 0, diamondsMined: 3, diamondsPickedUp: 3,
        obsidianMined: 10, obsidianPickedUp: 10, placed: 10, cast: false, firstEntry: true,
        campaign: minedPortal.campaign,
    });
});

test("strict proof rejects missing campaign scope and another player's statistics", async () => {
    const stats = await saveWorld(minedPortalStats);
    expect((await verifySurvival(stats, goal, livePortal, false, null,
        { requireMinedObsidian: true })).verified).toBe(false);
    expect((await verifySurvival(stats, goal, livePortal, false, null, {
        ...minedPortal, campaign: { ...minedPortal.campaign, playerFile: "other-player.json" },
    })).verified).toBe(false);
});

test("strict campaign proof still requires live arrival, saved advancement and a new entry or ignition", async () => {
    const stats = await saveWorld(minedPortalStats);
    for (const changed of [{ dimension: "minecraft:overworld" }, { frame_blocks: 9 }, { ignited: false }]) {
        expect((await verifySurvival(stats, goal, { ...livePortal, ...changed }, false, null, minedPortal)).verified)
            .toBe(false);
    }
    const inherited = await readSavedPlayerStats(stats);
    expect((await verifySurvival(stats, goal, livePortal, false, inherited, minedPortal)).verified).toBe(false);
    const noEntry = await saveWorld(minedPortalStats, { criteria: {}, done: false });
    expect((await verifySurvival(noEntry, goal, livePortal, false, null, minedPortal)).verified).toBe(false);
});

test("strict proof rejects decreasing inherited material counters", async () => {
    const stats = await saveWorld({
        ...minedPortalStats, "minecraft:picked_up": { "minecraft:diamond": 4, "minecraft:obsidian": 11 },
    }, { criteria: {}, done: false });
    const before = await readSavedPlayerStats(stats);
    await writeFile(join(stats, player), JSON.stringify({ stats: minedPortalStats }));
    await writeFile(join(stats, "..", "advancements", player), JSON.stringify({
        "minecraft:story/enter_the_nether": netherAdvancement,
    }));
    expect((await verifySurvival(stats, goal, livePortal, false, before, minedPortal)).verified).toBe(false);
});

test("continuation credits new mining and pickup, not an inherited diamond or lifetime death count", async () => {
    const diamond = { goal: "diamond", won: true, alive: true, inventory: { "minecraft:diamond": 1 } };
    const initial = {
        "minecraft:mined": { "minecraft:diamond_ore": 2 },
        "minecraft:picked_up": { "minecraft:diamond": 2 },
        "minecraft:custom": { "minecraft:deaths": 4 },
    };
    const stats = await saveWorld(initial);
    const before = await readSavedPlayerStats(stats);
    expect((await verifySurvival(stats, "diamond", diamond, false, before)).verified).toBe(false);
    await writeFile(join(stats, player), JSON.stringify({ stats: {
        ...initial, "minecraft:picked_up": { "minecraft:diamond": 3 },
    } }));
    expect((await verifySurvival(stats, "diamond", diamond, false, before)).verified).toBe(false);
    await writeFile(join(stats, player), JSON.stringify({ stats: {
        "minecraft:mined": { "minecraft:diamond_ore": 3 },
        "minecraft:picked_up": { "minecraft:diamond": 3 },
        "minecraft:custom": { "minecraft:deaths": 5 },
    } }));
    expect(await verifySurvival(stats, "diamond", diamond, false, before)).toMatchObject({
        verified: true, mined: 1, pickedUp: 1,
    });
    expect(savedDeathDelta(before, await readSavedPlayerStats(stats))).toEqual({
        before: 4, after: 5, attempt: 1,
    });
});

test("resource audit keeps pickup shortfalls and surplus separate across saves", () => {
    const before = { file: player, netherCriterion: null, endEnteredMs: null, dragonKilledMs: null, stats: {
        "minecraft:mined": { "minecraft:iron_ore": 56, "minecraft:deepslate_iron_ore": 3 },
        "minecraft:picked_up": { "minecraft:raw_iron": 59 },
    } };
    const after = { ...before, stats: {
        "minecraft:mined": { "minecraft:iron_ore": 62, "minecraft:deepslate_iron_ore": 11, "minecraft:diamond_ore": 1 },
        "minecraft:picked_up": { "minecraft:raw_iron": 72, "minecraft:diamond": 3 },
    } };
    expect(resourcePickupDeltas(before, after)).toEqual({
        raw_iron: { blocksMined: 14, itemsPickedUp: 13 },
        diamond: { blocksMined: 1, itemsPickedUp: 3 },
    });
    expect(resourcePickupDeltas(before, null)).toBeNull();
    expect(resourcePickupDeltas(before, { ...after, file: "someone-else" })).toBeNull();
    expect(resourcePickupDeltas(after, before)).toBeNull();
});

test("a continuation may enter the Nether for the first time through its earlier build, but lifetime proof alone is not enough",
    async () => {
        const use = { "minecraft:used": { "minecraft:obsidian": 10, "minecraft:flint_and_steel": 1 } };
        const stats = await saveWorld(use, { criteria: {}, done: false });
        const notYetEntered = await readSavedPlayerStats(stats);
        await writeFile(join(stats, "..", "advancements", player), JSON.stringify({
            "minecraft:story/enter_the_nether": netherAdvancement,
        }));
        expect((await verifySurvival(stats, goal, livePortal, false, notYetEntered)).verified).toBe(true);
        const inherited = await readSavedPlayerStats(stats);
        expect((await verifySurvival(stats, goal, livePortal, false, inherited)).verified).toBe(false);
    });
