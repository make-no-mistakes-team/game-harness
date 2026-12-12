import { Database } from "bun:sqlite";
import { existsSync } from "node:fs";
import path from "node:path";
import { openDrainedWriters, type WriterLeaseReceipt } from "./writer-lease.ts";

type Lane = "survival" | "diagnostic";
type TrackedReservation = WriterLeaseReceipt & { lane: Lane; bytes: number };
function writerOwner(root: string, lane: Lane) {
    const owner = new Database(path.join(root, "local/survival-pilot", lane === "survival" ? "owner.sqlite" : "diagnostic-owner.sqlite"), { readwrite: true });
    try { owner.exec("PRAGMA busy_timeout=0; BEGIN IMMEDIATE"); return owner; }
    catch (error) {
        owner.close();
        if ((error as { code?: string }).code === "SQLITE_BUSY") return;
        throw error;
    }
}

export async function reclaimDrainedReservations(ledger: Database, root: string) {
    const leases = ledger.query<TrackedReservation, []>("SELECT lane, run, identity, bytes FROM reservation_writers").all();
    for (const lease of leases) {
        const lane = lease.lane;
        if (lane !== "survival" && lane !== "diagnostic") continue;
        let owner = writerOwner(root, lane);
        if (!owner) continue;
        try {
            const writers = await openDrainedWriters(path.join(root, "local/survival-agent/runs"), lease, AbortSignal.timeout(4_000))
                .catch(() => null);
            if (!writers) continue;
            try {
                ledger.transaction(() => {
                    const current = ledger.query<TrackedReservation, [Lane]>(
                        "SELECT lane, run, identity, bytes FROM reservation_writers WHERE lane = ?").get(lane);
                    if (current?.run !== lease.run || current.identity !== lease.identity || current.bytes !== lease.bytes) return;
                    const released = ledger.query(`UPDATE reservations SET ${lane} = 0, generation = generation + 1 ` +
                        `WHERE id = 1 AND ${lane} = ? AND ${lane} > 0`).run(lease.bytes);
                    if (released.changes) ledger.query("DELETE FROM reservation_writers WHERE lane = ?").run(lane);
                    owner!.close();
                    owner = undefined;
                }).immediate();
            } finally { await writers.close(); }
        } finally { owner?.close(); }
    }
}

/** Desktop probes use the same writer proof as admission before reporting a stale reservation. */
export async function reclaimDesktopReservations(root: string) {
    const file = path.join(root, "local/survival-pilot/admission.sqlite");
    if (!existsSync(file)) return;
    const ledger = new Database(file, { readwrite: true });
    try {
        ledger.exec("PRAGMA busy_timeout=0");
        if (ledger.query("SELECT name FROM sqlite_master WHERE name='reservation_writers'").get())
            await reclaimDrainedReservations(ledger, root);
    } finally { ledger.close(); }
}
