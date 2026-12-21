import { constants } from "node:fs";
import { lstat, readdir, readFile } from "node:fs/promises";
import path from "node:path";
import { z } from "zod";

const FRAME_BLOCKS = 10;
// Allow one extra placement beyond the compact plan's nine support blocks.
const MAX_DIAGNOSTIC_SUPPORTS = 10;
const blockPosition = z.tuple([z.int(), z.int(), z.int()]);
const progressSchema = z.object({
    goal: z.string(), won: z.boolean(), alive: z.literal(true),
    tick: z.int().nonnegative().optional(), life: z.int().positive().optional(),
    inventory: z.record(z.string(), z.number().int().nonnegative()),
    dimension: z.string().optional(), frame_blocks: z.int().optional(), ignited: z.boolean().optional(),
    end_visited: z.boolean().optional(), credits_seen: z.boolean().optional(),
    cast_method: z.enum(["shore", "mold"]).optional(),
    cast_frame_blocks: z.int().optional(),
    cast_passive_blocks: z.int().optional(),
    cast_lava_deposits: z.int().optional(),
    cast_passive_cells: z.array(blockPosition).optional(),
    cast_poured_cells: z.array(blockPosition).optional(),
    cast_placed_cells: z.array(blockPosition).optional(),
});
const statsSchema = z.object({ stats: z.record(z.string(), z.record(z.string(), z.number().int().nonnegative())) });
type SavedPlayerStats = z.infer<typeof statsSchema> & {
    file: string; netherCriterion: string | null; endEnteredMs: number | null; dragonKilledMs: number | null;
};

/** Host observations only; never take identity, scope or the time window from the client. */
type EndAttempt = {
    scope: string; playerFile: string; firstEndTick: number | null; startedAtMs: number; creditsAtMs: number;
};

export type MinedObsidianBaseline = {
    diamondOre: number; deepslateDiamondOre: number; diamondsPickedUp: number;
    obsidianMined: number; obsidianPickedUp: number; obsidianPlaced: number;
};
/** Host-validated material sequence: fresh-world zero, or the admitted assisted anchor's saved counters.
 * An assisted sequence never becomes an unassisted campaign/benchmark claim. */
export type MinedObsidianCampaign = {
    rootRun: string; playerFile: string; scope: "fresh-world" | "assisted-sequence";
    baseline: MinedObsidianBaseline;
};
export type PortalRequirements = {
    requireMinedObsidian?: boolean;
    campaign?: MinedObsidianCampaign;
};

function absent(error: unknown) {
    return (error as NodeJS.ErrnoException).code === "ENOENT";
}

// AdvancementProgress uses "yyyy-MM-dd HH:mm:ss Z" at whole-second precision.
const second = z.iso.datetime({ offset: true, precision: 0 });
function criterionTime(advancement: { done?: unknown; criteria?: Record<string, unknown> } | undefined, key: string) {
    const value = advancement?.criteria?.[key];
    if (advancement?.done !== true || typeof value !== "string") return null;
    const match = /^(\d{4}-\d\d-\d\d) (\d\d:\d\d:\d\d) ([+-]\d\d)(\d\d)$/.exec(value);
    if (!match) return null;
    const iso = `${match[1]}T${match[2]}${match[3]}:${match[4]}`;
    return second.safeParse(iso).success ? Date.parse(iso) : null;
}

async function requireSaveDirectory(directory: string) {
    const entry = await lstat(directory);
    if (!entry.isDirectory() || entry.uid !== process.getuid?.()) throw new Error("Expected an owned vanilla save directory.");
}

async function readSavedJson(file: string) {
    const entry = await lstat(file);
    if (!entry.isFile() || entry.nlink !== 1 || entry.uid !== process.getuid?.() || entry.size > 4_000_000) {
        throw new Error("Expected an owned vanilla player receipt.");
    }
    return JSON.parse(await readFile(file, { encoding: "utf8", flag: constants.O_RDONLY | constants.O_NOFOLLOW }));
}

/** Read only in a copied world before launch or after the owned server has saved and closed. */
export async function readSavedPlayerStats(directory: string): Promise<SavedPlayerStats | null> {
    const entries = await requireSaveDirectory(directory).then(() => readdir(directory, { withFileTypes: true }))
        .catch(error => {
            if (absent(error)) return [];
            throw error;
        });
    const files = entries.filter(entry => /^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}\.json$/i.test(entry.name));
    if (!files.length) return null;
    if (files.length !== 1 || !files[0]!.isFile()) throw new Error("Expected one saved vanilla player.");
    const file = files[0]!.name;
    const saved = statsSchema.parse(await readSavedJson(path.join(directory, file)));
    const directoryOfAdvancements = path.join(directory, "../advancements");
    const advancements = await requireSaveDirectory(directoryOfAdvancements)
        .then(() => readSavedJson(path.join(directoryOfAdvancements, file))).catch(error => {
            if (absent(error)) return null;
            throw error;
        });
    const nether = advancements?.["minecraft:story/enter_the_nether"];
    const criterion = nether?.criteria?.entered_nether;
    const netherCriterion = nether?.done === true && typeof criterion === "string" && criterion.length > 0
        ? criterion : null;
    return { ...saved, file, netherCriterion,
        endEnteredMs: criterionTime(advancements?.["minecraft:story/enter_the_end"], "entered_end"),
        dragonKilledMs: criterionTime(advancements?.["minecraft:end/kill_dragon"], "killed_dragon") };
}

function count(saved: SavedPlayerStats | null, key: string, item: string) {
    return saved?.stats[`minecraft:${key}`]?.[`minecraft:${item}`] ?? 0;
}

export function savedDeathDelta(before: SavedPlayerStats | null, after: SavedPlayerStats | null) {
    if (!after || before && before.file !== after.file) return null;
    const initial = count(before, "custom", "deaths");
    const final = count(after, "custom", "deaths");
    return final < initial ? null : { before: initial, after: final, attempt: final - initial };
}

/** Post-save comparison, not drop provenance: Fortune, lost tools, loose loot and
 * re-pickups can all change the relation between these independent counters. */
export function resourcePickupDeltas(before: SavedPlayerStats | null, after: SavedPlayerStats | null) {
    if (!after || (before && before.file !== after.file)) return null;
    const sources = {
        raw_iron: ["iron_ore", "deepslate_iron_ore"],
        raw_gold: ["gold_ore", "deepslate_gold_ore"],
        coal: ["coal_ore", "deepslate_coal_ore"],
        diamond: ["diamond_ore", "deepslate_diamond_ore"],
        obsidian: ["obsidian"],
    };
    const deltas: Record<string, { blocksMined: number; itemsPickedUp: number }> = {};
    for (const [item, blocks] of Object.entries(sources)) {
        const itemsPickedUp = count(after, "picked_up", item) - count(before, "picked_up", item);
        if (itemsPickedUp < 0) return null;
        let blocksMined = 0;
        for (const block of blocks) {
            const mined = count(after, "mined", block) - count(before, "mined", block);
            if (mined < 0) return null;
            blocksMined += mined;
        }
        if (blocksMined || itemsPickedUp) deltas[item] = { blocksMined, itemsPickedUp };
    }
    return deltas;
}

function castPayments(progress: z.infer<typeof progressSchema>) {
    const { cast_method: method, cast_passive_cells: passive, cast_poured_cells: poured,
        cast_placed_cells: placed = [] } = progress;
    if (!method || !passive || !poured || progress.cast_frame_blocks !== FRAME_BLOCKS ||
        progress.cast_passive_blocks !== passive.length || progress.cast_lava_deposits !== poured.length ||
        passive.length + poured.length + placed.length !== FRAME_BLOCKS) return null;
    if (method === "mold" ? passive.length !== 0 || !poured.length : !passive.length) return null;

    // Infer the feet from the threshold, regardless of which cells were placed by hand.
    // Only the two feet can form passively on a shore. A dry mold can pour them too.
    const cells = [...passive, ...poured, ...placed];
    const footY = 1 + Math.min(...cells.map(cell => cell[1]));
    const feet = cells.filter(cell => cell[1] === footY);
    if (feet.length !== 2 || passive.some(cell => cell[1] !== footY) ||
        method === "shore" && poured.some(cell => cell[1] === footY)) return null;
    const [x, y, z] = feet[0]!;
    const [otherX, , otherZ] = feet[1]!;
    const dx = (otherX - x) / 3, dz = (otherZ - z) / 3;
    if (!Number.isInteger(dx) || !Number.isInteger(dz) || Math.abs(dx) + Math.abs(dz) !== 1) return null;

    const observed = new Set(cells.map(cell => cell.join(",")));
    const has = (across: number, up: number) => observed.has(`${x + across * dx},${y + up},${z + across * dz}`);
    if (observed.size !== FRAME_BLOCKS || !has(1, -1) || !has(2, -1) || !has(0, 1) || !has(3, 1) ||
        !has(0, 2) || !has(3, 2) || !has(1, 3) || !has(2, 3)) return null;
    return { passive: passive.length, poured: poured.length, placed: placed.length };
}

/** Use only after the server has saved and closed the world. Never supply this
 * data to the actor. A client-predicted craft and a timed-out pickup are not wins. */
export async function verifySurvival(statsDirectory: string, goal: string, progress: unknown, requireCast = false,
        before: SavedPlayerStats | null = null,
        { requireMinedObsidian = false, campaign, endAttempt }: PortalRequirements & { endAttempt?: EndAttempt } = {}) {
    let mined = 0, crafted = 0, pickedUp = 0;
    let framePayments: ReturnType<typeof castPayments> = null;
    const result = (verified: boolean, reason: string) => ({ verified, reason, mined, crafted, pickedUp });
    if (goal === "custom") return result(false, "A model report cannot verify a custom objective");
    if (requireMinedObsidian && (goal !== "nether_portal" || requireCast))
        return result(false, "Mined obsidian requires the ordinary nether_portal goal, not a casting diagnostic");
    if (requireMinedObsidian && (!campaign?.rootRun || !campaign.playerFile || !campaign.baseline ||
        !["fresh-world", "assisted-sequence"].includes(campaign.scope) ||
        !["diamondOre", "deepslateDiamondOre", "diamondsPickedUp", "obsidianMined", "obsidianPickedUp", "obsidianPlaced"]
            .every(key => Number.isSafeInteger(campaign.baseline[key as keyof MinedObsidianBaseline]) &&
                campaign.baseline[key as keyof MinedObsidianBaseline] >= 0)))
        return result(false, "Missing host-validated mining-sequence baseline and own-player identity");
    const p = progressSchema.safeParse(progress);
    if (!p.success || p.data.goal !== goal ||
        !p.data.won)
        return result(false, "Missing live player victory");
    if (goal === "beat_game") {
        if (before || requireCast || endAttempt?.scope !== "fresh-attempt")
            return result(false, "Only a fresh, unaided Survival attempt can verify the campaign. Continued or assisted play is practice.");
        if (!p.data.end_visited || !p.data.credits_seen || p.data.dimension !== "minecraft:the_end" ||
            !p.data.tick || !endAttempt.firstEndTick || !Number.isSafeInteger(endAttempt.firstEndTick) ||
            endAttempt.firstEndTick < 1 || endAttempt.firstEndTick >= p.data.tick ||
            !Number.isSafeInteger(endAttempt.startedAtMs) || !Number.isSafeInteger(endAttempt.creditsAtMs) ||
            endAttempt.creditsAtMs < endAttempt.startedAtMs)
            return result(false, "Missing an observed End visit followed by the credits");
    } else if (goal === "nether_portal") {
        if (p.data.dimension !== "minecraft:the_nether" || p.data.frame_blocks !== FRAME_BLOCKS || !p.data.ignited)
            return result(false, "No observed construction, ignition and Nether arrival");
        if (requireMinedObsidian && p.data.cast_method)
            return result(false, `Mined-obsidian construction cannot use a ${p.data.cast_method}-cast frame`);
        if (requireCast && (p.data.cast_method !== "shore" || p.data.cast_placed_cells?.length))
            return result(false, "The compact shore diagnostic requires two passive feet and eight pours");
        // Partial cast evidence must never fall back to a placement-only claim.
        if (Object.keys(p.data).some(key => key.startsWith("cast_"))) {
            framePayments = castPayments(p.data);
            if (!framePayments) return result(false, "Missing or inconsistent cast frame cells");
        }
    } else if (!(p.data.inventory[`minecraft:${goal}`]! > 0))
        return result(false, "Live player did not retain the declared item");
    if (!["wooden_pickaxe", "stone_pickaxe", "iron_pickaxe", "diamond", "diamond_pickaxe", "nether_portal", "beat_game"].includes(goal))
        return result(false, "Unsupported proof");
    try {
        const saved = await readSavedPlayerStats(statsDirectory);
        if (!saved) return result(false, "Expected one saved player in this world");
        if (before && saved.file !== before.file) return result(false, "Saved player changed during the continuation");
        if (requireMinedObsidian && saved.file !== campaign!.playerFile)
            return result(false, "Saved statistics do not belong to the campaign's authenticated player");
        const total = (key: string, item: string) => count(saved, key, item);
        const delta = (key: string, item: string) => {
            const change = total(key, item) - count(before, key, item);
            if (change < 0) throw new Error("Saved player statistics decreased.");
            return change;
        };
        mined = delta("mined", "diamond_ore") + delta("mined", "deepslate_diamond_ore");
        if (goal === "beat_game" && endAttempt) {
            if (saved.file !== endAttempt.playerFile)
                return result(false, "Saved End evidence does not belong to the authenticated player");
            const { endEnteredMs, dragonKilledMs } = saved;
            const dragonKills = total("killed", "ender_dragon");
            const endEntered = endEnteredMs !== null && endEnteredMs >= Math.floor(endAttempt.startedAtMs / 1000) * 1000;
            const dragonKilled = endEntered && dragonKilledMs !== null && dragonKilledMs >= endEnteredMs &&
                dragonKilledMs <= endAttempt.creditsAtMs && dragonKills > 0;
            return { ...result(dragonKilled, dragonKilled
                ? "The player's saved End entry and Ender Dragon kill corroborate the observed credits"
                : "Missing a saved End entry and Ender Dragon kill in this attempt before the credits"),
                dragonKills, endEntered, dragonKilled, firstEndTick: endAttempt.firstEndTick, creditsTick: p.data.tick };
        }
        if (goal === "nether_portal") {
            const placed = total("used", "obsidian"), fires = total("used", "flint_and_steel");
            const lavaBuckets = total("used", "lava_bucket"), waterBuckets = total("used", "water_bucket");
            const cast = !!framePayments && !framePayments.placed && lavaBuckets >= framePayments.poured && waterBuckets > 0;
            // Mixed receipts describe a single worksite in this attempt. Count placements,
            // not how the player acquired those carried blocks.
            const hybrid = !!framePayments && framePayments.placed > 0 &&
                delta("used", "obsidian") >= framePayments.placed &&
                delta("used", "lava_bucket") >= framePayments.poured && delta("used", "water_bucket") > 0;
            const entered = saved.netherCriterion !== null;
            const newIgnition = delta("used", "flint_and_steel") > 0;
            const firstEntry = entered && (before?.netherCriterion ?? null) === null;
            const supports = total("used", "cobblestone") + total("used", "cobbled_deepslate") + total("used", "dirt");
            const diamondPickaxeActions = total("used", "diamond_pickaxe") +
                total("broken", "diamond_pickaxe") + total("crafted", "diamond_pickaxe");
            const diagnosticBuild = placed === 0 && total("mined", "obsidian") === 0 &&
                diamondPickaxeActions === 0 && supports <= MAX_DIAGNOSTIC_SUPPORTS;
            const frame = requireCast ? cast && diagnosticBuild : framePayments ? cast || hybrid : placed >= FRAME_BLOCKS;
            if (requireMinedObsidian) {
                // The sequence baseline is NOT the current portal attempt's baseline:
                // diamonds earned by earlier in-scope diamond runs still count after crafting.
                const baseline = campaign!.baseline;
                const sequenceDelta = (key: string, item: string, initial: number) => {
                    const change = total(key, item) - initial;
                    if (change < 0) throw new Error("Mining-sequence statistics decreased below its baseline.");
                    return change;
                };
                const diamondsMined = sequenceDelta("mined", "diamond_ore", baseline.diamondOre) +
                    sequenceDelta("mined", "deepslate_diamond_ore", baseline.deepslateDiamondOre);
                const diamondsPickedUp = sequenceDelta("picked_up", "diamond", baseline.diamondsPickedUp);
                const obsidianMined = sequenceDelta("mined", "obsidian", baseline.obsidianMined);
                const obsidianPickedUp = sequenceDelta("picked_up", "obsidian", baseline.obsidianPickedUp);
                const obsidianPlaced = sequenceDelta("used", "obsidian", baseline.obsidianPlaced);
                for (const [key, item] of [
                    ["mined", "diamond_ore"], ["mined", "deepslate_diamond_ore"], ["picked_up", "diamond"],
                    ["mined", "obsidian"], ["picked_up", "obsidian"], ["used", "obsidian"],
                ] as const) delta(key, item);
                const materials = obsidianMined >= FRAME_BLOCKS && obsidianPickedUp >= FRAME_BLOCKS;
                const verified = materials && obsidianPlaced >= FRAME_BLOCKS && frame &&
                    fires > 0 && entered && (newIgnition || firstEntry);
                return { ...result(verified, verified
                    ? "Own-player sequence mining and pickup of ten obsidian, placed frame, ignition and Nether arrival corroborate entry"
                    : "Missing sequence mining and pickup of ten obsidian, placed frame, or new Nether entry"),
                    requireMinedObsidian, campaign, diamondsMined, diamondsPickedUp, obsidianMined, obsidianPickedUp, obsidianPlaced,
                    placed, lavaBuckets, waterBuckets, cast, fires, entered, supports, newIgnition, firstEntry };
            }
            const verified = frame && fires > 0 && entered && (newIgnition || firstEntry);
            const method = hybrid ? "casting and obsidian placement" : cast ? "bucket casting" : "obsidian use";
            return { ...result(verified, verified
                ? `Vanilla ${method}, ignition and Nether advancement corroborate entry`
                : "Saved statistics do not corroborate portal construction and new ignition or Nether entry"),
                ...(framePayments?.placed ? { hybrid, framePayments } : {}),
                placed, lavaBuckets, waterBuckets, cast, fires, entered, supports, newIgnition, firstEntry };
        }
        crafted = delta("crafted", goal);
        pickedUp = delta("picked_up", goal);
        const diamondsPicked = delta("picked_up", "diamond");
        const diamondSupply = before
            ? total("mined", "diamond_ore") + total("mined", "deepslate_diamond_ore") >= 3 &&
                total("picked_up", "diamond") >= 3
            : mined >= 3 && diamondsPicked >= 3;
        const verified = goal === "diamond" ? mined > 0 && pickedUp > 0
            : goal === "diamond_pickaxe" ? crafted > 0 && diamondSupply
            : crafted > 0;
        return result(verified, verified ? "This attempt's vanilla player statistics corroborate the live inventory" :
            "Saved player statistics do not corroborate a newly achieved goal");
    } catch { return result(false, "Saved player statistics unavailable or unreadable"); }
}
