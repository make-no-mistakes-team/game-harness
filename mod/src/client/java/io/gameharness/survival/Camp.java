package io.gameharness.survival;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.Map;
import net.minecraft.block.BedBlock;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.ChestBlock;
import net.minecraft.block.enums.ChestType;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.FurnaceScreen;
import net.minecraft.client.gui.screen.ingame.GenericContainerScreen;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;

/** A single Overworld worksite. Remember our own placements across respawns, never surrounding terrain. */
final class Camp {
    enum Result {
        RUNNING, COMPLETED, PARTIAL, FAILED, RETIRED;

        String outcome() {
            return switch (this) {
                case COMPLETED -> "completed";
                case RETIRED, PARTIAL -> "partial";
                case FAILED -> "failed";
                case RUNNING -> throw new IllegalStateException("camp still active");
            };
        }
    }

    static Result loadResult(int requested, int loaded) {
        return loaded <= 0 ? Result.FAILED : loaded < requested ? Result.PARTIAL : Result.COMPLETED;
    }
    enum Operation { ESTABLISH, SMELT, RETURN, RESUPPLY, PACK, PORTABLE, ANCHOR }
    private enum Job { NONE, SWAP, CACHE, LOAD, COLLECT, UNLOAD }
    private final MinecraftClient client;
    private final Motor motor;
    private final Perception sight;
    private final GuiHands gui;
    private final GuiHands.Allowance allowance;
    private final BedRest rest;
    private BlockPos bed, chest, furnace;
    private Map<String, Integer> cache = Map.of();
    private int checkAt = -1;
    private boolean justRespawned;

    private Operation operation;
    private Job job = Job.NONE;
    private BlockPos destination, placement, opening, recovering;
    private Item recoveryItem;
    private int started, phaseTick, count, before, openTick;
    private boolean resting, unloaded, emptied, retired;
    private int moved;
    private Cut cut;
    private String receipt = "";

    /** This object is the permission carried by a single held attack.
     * A later pack cannot revive a previous tick's unconsumed swing. */
    static final class Cut {
        enum Step { STRIKE, COLLECT, RECEIVED, STOP, CHANGED }
        private boolean retired, issued, broken;
        private int before;

        Cut(int carried) { before = carried; }

        void retire() { retired = true; }

        boolean issue(int carried, boolean safe) {
            if (retired || broken || !safe) return false;
            before = carried;
            issued = true;
            return true;
        }

        Step observe(boolean intact, boolean gone, int carried) {
            if (gone && issued) {
                broken = true;
                return carried > before ? Step.RECEIVED : Step.COLLECT;
            }
            if (!intact || broken) return Step.CHANGED;
            return retired ? Step.STOP : Step.STRIKE;
        }
    }
    private int placementSent = -1;
    private String status = "";

    Camp(MinecraftClient client, Motor motor, Perception sight, GuiHands gui, GuiHands.Allowance allowance) {
        this.allowance = allowance;
        this.client = client;
        this.motor = motor;
        this.sight = sight;
        this.gui = gui;
        rest = new BedRest(client, motor, sight, gui);
    }

    static Operation parse(boolean sleep, String target) {
        return switch (target) {
            case "portable" -> sleep ? Operation.PORTABLE : null;
            case "anchor" -> sleep ? Operation.ANCHOR : null;
            case "establish" -> sleep ? null : Operation.ESTABLISH;
            case "smelt" -> sleep ? null : Operation.SMELT;
            case "return" -> sleep ? null : Operation.RETURN;
            case "resupply" -> sleep ? null : Operation.RESUPPLY;
            case "pack" -> sleep ? null : Operation.PACK;
            default -> null;
        };
    }

    private boolean overworld() { return client.world != null && World.OVERWORLD.equals(client.world.getRegistryKey()); }
    boolean active() { return operation != null; }
    boolean settling() { return active() && retired; }
    boolean owns(BlockPos pos) { return overworld() && (pos.equals(chest) || pos.equals(furnace) || pos.equals(bed)); }
    boolean reservesFurnace(BlockPos pos) { return pos.equals(furnace) && overworld(); }
    String status() { return status; }
    BlockPos destination() { return destination; }
    boolean pickupPending() { return recovering != null; }
    private BlockPos home() { return bed != null ? bed : chest != null ? chest : furnace; }

    void onRespawn() {
        cancel();
        justRespawned = true;
    }

    static boolean shouldResupply(boolean respawned, boolean stocked, double distanceSq) {
        return respawned && stocked && distanceSq <= 12 * 12;
    }

    boolean resupplyAfterRespawn(ClientPlayerEntity player) {
        if (chest == null || !overworld()) return false;
        boolean visit = shouldResupply(justRespawned, !cache.isEmpty(), chest.getSquaredDistance(player.getBlockPos()));
        justRespawned = false;
        return visit;
    }

    boolean canPlaceBed(ClientPlayerEntity p) {
        return bed == null && canRest(p) && rest.canPlace(p);
    }

    boolean canRest(ClientPlayerEntity p) {
        if (bed != null) return true;
        for (int i = 0; i < 36; i++) if (p.getInventory().getStack(i).isIn(ItemTags.BEDS)) return true;
        return false;
    }

    JsonObject describe(int tick) {
        var out = new JsonObject();
        out.addProperty("overworld", overworld());
        out.addProperty("active", active());
        if (bed != null) out.add("bed", coordinates(bed));
        if (chest != null) {
            out.add("chest", coordinates(chest));
            var contents = new JsonObject();
            cache.forEach(contents::addProperty);
            out.add("lastSeenSupplies", contents);
        }
        if (furnace != null) {
            out.add("furnace", coordinates(furnace));
            if (checkAt >= 0) out.addProperty("checkOutputInTicks", Math.max(0, checkAt - tick));
        }
        return out;
    }

    JsonObject effects() {
        var out = new JsonObject();
        out.addProperty("phase", !active() ? checkAt >= 0 ? "recheck" : "idle" : job != Job.NONE ? job.name().toLowerCase(java.util.Locale.ROOT)
            : cut != null ? cut.broken ? "pickup" : "cut" : placementSent >= 0 ? "placement"
            : resting ? "sleep" : retired ? "retiring" : "approach");
        if (operation != null) out.addProperty("operation", operation.name().toLowerCase(java.util.Locale.ROOT));
        var site = recovering != null ? recovering : placement != null ? placement : opening != null ? opening
            : job == Job.CACHE ? chest : checkAt >= 0 || job == Job.UNLOAD || job == Job.LOAD || job == Job.COLLECT ? furnace : null;
        if (site != null) out.add("site", coordinates(site));
        if (recovering != null) out.addProperty("item", net.minecraft.registry.Registries.ITEM.getId(recoveryItem).getPath());
        if (bed != null) out.add("bed", coordinates(bed));
        out.addProperty("moved", moved);
        out.addProperty("retired", retired);
        return out;
    }

    static JsonArray coordinates(BlockPos p) {
        var result = new JsonArray(3);
        result.add(p.getX()); result.add(p.getY()); result.add(p.getZ());
        return result;
    }

    void begin(TaskRunner.Task task, int tick) {
        operation = parse(task.kind() == TaskRunner.TaskKind.SLEEP, task.target());
        count = Math.clamp(task.count(), 1, 64);
        started = phaseTick = tick;
        moved = 0;
        receipt = "";
        retired = false;
        if (gui.state() != GuiHands.State.IDLE) gui.abort();
    }

    /** Freeze the transfer before its menu disappears. An issued placement
     * or confirmed break can still be reconciled, without starting another. */
    void retire(int tick) {
        if (!active() || retired) return;
        retired = true;
        if (cut != null) cut.retire();
        if (resting) rest.retire();
        if (job == Job.CACHE || job == Job.UNLOAD) {
            var result = gui.stopTransfer();
            if (result != null) {
                moved += result.moved();
                if (job == Job.CACHE) cache = result.contents();
            }
        }
        if (job == Job.LOAD || job == Job.COLLECT || job == Job.UNLOAD) checkAt = tick;
        job = Job.NONE;
    }

    void cancel() {
        if (cut != null) cut.retire();
        cut = null;
        if (resting) {
            bed = rest.retainedBed();
            rest.reset();
        }
        operation = null;
        job = Job.NONE;
        resting = unloaded = emptied = false;
        destination = placement = opening = recovering = null;
        placementSent = -1;
    }

    private Result finish(boolean success, String detail) {
        return finish(success ? Result.COMPLETED : Result.FAILED, detail);
    }

    private Result finish(Result result, String detail) {
        status = retired ? "camp action retired, " + moved + " items transferred" + receipt
            + (detail.isEmpty() ? "" : ", " + detail) + (bed == null ? "" : ", bed retained") : detail;
        if (!retired) gui.abort();
        cancel();
        return retired ? Result.RETIRED : result;
    }

    private Result walk(BlockPos p, String detail) {
        destination = p;
        status = detail;
        return Result.RUNNING;
    }

    Result tick(ClientPlayerEntity p, int tick) {
        destination = null;
        if (operation == null) return finish(false, "unknown camp action");
        if (!overworld()) return finish(false, "camp and sleep require the Overworld");
        if (!p.isSleeping() && !retired && tick - started > 2400) return finish(false, "camp out of reach");
        if (resting) return sleep(tick);
        if (job != Job.NONE) return confirmJob(p, tick);
        if (recovering != null) return recover(p, tick);
        if (retired && placementSent < 0 && operation != Operation.PACK) return finish(false, "");
        if (operation == Operation.PORTABLE || operation == Operation.ANCHOR) {
            if (!BedRest.night(client.world.getTimeOfDay())) return finish(false, "not night");
            if (operation == Operation.PORTABLE && bed != null) return finish(false, "pack the spawn bed before replacing it");
            if (operation == Operation.ANCHOR && home() != null && home().getSquaredDistance(p.getBlockPos()) > 9)
                return walk(home(), "returning to camp to sleep");
            rest.begin(operation == Operation.PORTABLE, bed);
            resting = true;
            return sleep(tick);
        }
        if (home() == null && operation != Operation.ESTABLISH) return finish(false, "no remembered camp");
        if (operation == Operation.ESTABLISH && chest == null) return place(p, tick, Blocks.CHEST);
        if (operation == Operation.SMELT && furnace == null) return place(p, tick, Blocks.FURNACE);
        if (operation == Operation.PACK) {
            return switch (packStep(retired, furnace != null, unloaded, chest != null, emptied, bed != null)) {
                case UNLOAD -> open(p, tick, furnace);
                case EMPTY -> open(p, tick, chest);
                case FURNACE -> dismantle(p, tick, furnace);
                case CHEST -> dismantle(p, tick, chest);
                case BED -> dismantle(p, tick, bed);
                case STOP -> finish(false, "");
            };
        }
        if (operation == Operation.ESTABLISH) return open(p, tick, chest);
        if (operation == Operation.SMELT) return open(p, tick, furnace);
        if (operation == Operation.RESUPPLY && !emptied && chest != null) return open(p, tick, chest);
        if (furnace != null && (operation == Operation.RETURN || checkAt >= 0 && tick >= checkAt))
            return open(p, tick, furnace);
        if (home().getSquaredDistance(p.getBlockPos()) > 16) return walk(home(), "returning to camp");
        return finish(true, "back at camp");
    }

    enum PackStep { UNLOAD, FURNACE, EMPTY, CHEST, BED, STOP }

    static PackStep packStep(boolean retired, boolean furnace, boolean unloaded,
                             boolean chest, boolean emptied, boolean bed) {
        if (retired) return PackStep.STOP;
        if (furnace) return unloaded ? PackStep.FURNACE : PackStep.UNLOAD;
        if (chest) return emptied ? PackStep.CHEST : PackStep.EMPTY;
        return bed ? PackStep.BED : PackStep.STOP;
    }

    private Result sleep(int tick) {
        var result = rest.tick(tick);
        status = rest.status();
        bed = rest.retainedBed();
        return result == BedRest.Result.RUNNING ? Result.RUNNING : finish(result == BedRest.Result.COMPLETED, status);
    }

    private Result place(ClientPlayerEntity p, int tick, Block block) {
        Item item = block.asItem();
        if (placementSent >= 0) {
            if (tick - placementSent > 30) return finish(false, "camp placement not confirmed");
            if (tick - placementSent < 3 || GuiHands.countItem(p, item) >= before
                    || !client.world.getBlockState(placement).isOf(block)) return Result.RUNNING;
            if (block == Blocks.CHEST) chest = placement; else furnace = placement;
            sight.recordObserved(placement, client.world.getBlockState(placement), false);
            placement = null;
            placementSent = -1;
            if (retired) return finish(false, "placement confirmed");
            phaseTick = tick;
            return Result.RUNNING;
        }
        if (home() != null && home().getSquaredDistance(p.getBlockPos()) > 9) {
            phaseTick = tick;
            return walk(home(), "returning to add camp equipment");
        }
        if (!p.isOnGround() || p.isTouchingWater() || sight.isCombatFlowActive() || !sight.visibleHostiles().isEmpty())
            return finish(false, "need a safe dry campsite");
        if (tick - phaseTick > 100) return finish(false, "no clear camp footprint");
        before = GuiHands.countItem(p, item);
        if (before == 0) return finish(false, block == Blocks.CHEST ? "craft a chest first" : "craft a furnace first");
        int slot = motor.findHotbarItem(item);
        if (slot < 0) {
            if (!gui.startHotbarSwap(stack -> stack.isOf(item))) return finish(false, "cannot ready camp equipment");
            job = Job.SWAP;
            status = "readying camp equipment";
            return Result.RUNNING;
        }
        if (placement == null) placement = site(p.getBlockPos());
        if (placement == null) {
            motor.lookAtAngles(p.getYaw() + 28, 38, Motor.LookMode.SCAN);
            status = "checking the camp floor";
        } else {
            status = "placing camp equipment";
            if (client.world.getBlockState(placement).isAir() && motor.placeBlockAt(placement, slot)) placementSent = tick;
        }
        return Result.RUNNING;
    }

    private BlockPos site(BlockPos feet) {
        for (int distance = 2; distance >= 1; distance--) {
            for (Direction side : Direction.Type.HORIZONTAL) {
                BlockPos pos = feet.offset(side, distance);
                BlockState floor = sight.getObserved(pos.down());
                if (!Perception.isSolidSupport(floor) || floor.isIn(net.minecraft.registry.tag.BlockTags.LEAVES)
                        || !Perception.isPassable(sight.getObserved(pos)) || sight.isNearKnownLava(pos.getX(), pos.getY(), pos.getZ())
                        || !client.world.getBlockState(pos).isAir() || !client.world.getBlockState(pos.up()).isAir()
                        || motor.findPlacementHit(pos) == null) continue;
                if (bed != null && pos.getSquaredDistance(bed) < 4) continue;
                boolean merge = false;
                for (Direction d : Direction.Type.HORIZONTAL) if (sight.observedContainers().contains(pos.offset(d))) merge = true;
                if (!merge) return pos;
            }
        }
        return null;
    }

    private Result open(ClientPlayerEntity p, int tick, BlockPos pos) {
        boolean isChest = pos.equals(chest);
        status = isChest ? "checking camp supplies" : "checking camp furnace";
        if (client.currentScreen != null) {
            if (!pos.equals(opening) || tick - openTick > 60) return finish(false, "unexpected camp screen");
            if (isChest && client.currentScreen instanceof GenericContainerScreen container
                    && container.getScreenHandler().getRows() == 3) {
                var mode = switch (operation) {
                    case PACK -> GuiHands.CacheMode.PACK_ALL;
                    case ESTABLISH -> GuiHands.CacheMode.DEPOSIT;
                    default -> GuiHands.CacheMode.WITHDRAW;
                };
                if (!gui.startCacheTransfer(mode, allowance)) return finish(false, "cannot access camp chest");
                job = Job.CACHE;
            } else if (!isChest && client.currentScreen instanceof FurnaceScreen screen) {
                var handler = screen.getScreenHandler();
                if (!((AgentFurnaceSync) handler).agent$furnaceContentsSynced()) return Result.RUNNING;
                boolean hasInput = handler.getSlot(0).hasStack();
                boolean hasOutput = handler.getSlot(2).hasStack();
                if (operation == Operation.PACK) {
                    gui.startFurnaceUnload();
                    job = Job.UNLOAD;
                } else if (operation == Operation.SMELT) {
                    if (hasInput || hasOutput) return finish(false, "collect the previous camp batch first");
                    before = GuiHands.countItem(p, Items.RAW_IRON);
                    int batch = Math.min(count, Math.min(before, GuiHands.countFuelUnits(p)));
                    if (batch == 0) return finish(false, "need raw iron and fuel");
                    if (!gui.startFurnaceLoad(Items.RAW_IRON, batch, false, allowance))
                        return finish(false, "camp furnace load unavailable");
                    job = Job.LOAD;
                } else {
                    // Time away from loaded chunks is not proof of furnace progress.
                    checkAt = hasInput ? tick + 200 : -1;
                    if (!hasOutput) return finish(!hasInput, hasInput ? "camp batch unfinished; check fuel" : "camp furnace empty");
                    before = GuiHands.countItem(p, Items.IRON_INGOT);
                    gui.startFurnaceCollect();
                    job = Job.COLLECT;
                }
            } else return finish(false, "unexpected camp container");
            opening = null;
            return Result.RUNNING;
        }
        if (!reachable(p, pos)) return approach(p, pos, tick);
        if (tick - phaseTick > 100) return finish(false, "unable to open camp equipment");
        BlockState state = client.world.getBlockState(pos);
        if (isChest ? !state.isOf(Blocks.CHEST) || state.get(ChestBlock.CHEST_TYPE) != ChestType.SINGLE : !state.isOf(Blocks.FURNACE))
            return finish(false, "camp equipment changed");
        if (opening == null || tick - openTick >= 12) {
            if (motor.interactBlock(pos)) { opening = pos; openTick = tick; }
        }
        return Result.RUNNING;
    }

    private boolean reachable(ClientPlayerEntity p, BlockPos pos) {
        return p.getEyePos().squaredDistanceTo(Vec3d.ofCenter(pos)) <= Motor.REACH_SQ && motor.findAimPoint(pos) != null;
    }

    private Result approach(ClientPlayerEntity p, BlockPos pos, int tick) {
        if (pos.getSquaredDistance(p.getBlockPos()) > 3) {
            phaseTick = tick;
            return walk(pos, "approaching camp equipment");
        }
        motor.lookAtPoint(Vec3d.ofCenter(pos), Motor.LookMode.NORMAL);
        return tick - phaseTick > 50 ? finish(false, "camp equipment missing or obstructed") : Result.RUNNING;
    }

    private Result confirmJob(ClientPlayerEntity p, int tick) {
        Job done = job;
        job = Job.NONE;
        if (gui.state() != GuiHands.State.DONE) return finish(false, "camp transfer interrupted; verify contents");
        var receipt = gui.cacheResult();
        int remaining = gui.campItemsRemaining();
        if (receipt != null) moved += receipt.moved();
        gui.acknowledgeDone();
        phaseTick = tick;
        switch (done) {
            case CACHE -> {
                if (receipt == null) return finish(false, "camp chest contents unconfirmed");
                cache = receipt.contents();
                if (operation == Operation.PACK && !receipt.empty()) return finish(false, "make room before packing chest");
                if (operation == Operation.ESTABLISH) return finish(!receipt.empty(), receipt.empty()
                    ? "chest placed; no spare supplies to cache" : "stocked camp chest");
                emptied = true;
                if (operation == Operation.RESUPPLY && receipt.moved() == 0) return finish(false, "no supplies retrieved");
            }
            case LOAD -> {
                int loaded = before - GuiHands.countItem(p, Items.RAW_IRON);
                if (loaded > 0) checkAt = tick + 200 * loaded;
                return finish(loadResult(count, loaded), "loaded " + Math.max(0, loaded)
                    + " of " + count + " requested raw iron in camp furnace");
            }
            case COLLECT -> {
                int gained = GuiHands.countItem(p, Items.IRON_INGOT) - before;
                if (gained <= 0) return finish(false, "make room for smelted iron");
                return finish(true, "collected " + gained + " camp ingots");
            }
            case UNLOAD -> {
                if (remaining != 0) return finish(false, "furnace not empty; leave it in place");
                unloaded = true;
                checkAt = -1;
            }
            case SWAP, NONE -> { }
        }
        return Result.RUNNING;
    }

    private Result dismantle(ClientPlayerEntity p, int tick, BlockPos pos) {
        if (retired) return finish(false, "");
        if (InventoryTriage.freeSlots(p) < 1) return finish(false, "need a free slot to pack camp");
        if (!reachable(p, pos)) return approach(p, pos, tick);
        BlockState state = client.world.getBlockState(pos);
        if (pos.equals(furnace)) {
            if (!state.isOf(Blocks.FURNACE)) return finish(false, "furnace missing");
            if (!TaskRunner.hasAnyPickaxe(p)) return finish(false, "need pickaxe to pack furnace");
            boolean hotbar = false;
            for (int i = 0; i < 9; i++) if (p.getInventory().getStack(i).isIn(ItemTags.PICKAXES)) hotbar = true;
            if (!hotbar) {
                gui.startHotbarSwap(s -> s.isIn(ItemTags.PICKAXES));
                job = Job.SWAP;
                return Result.RUNNING;
            }
        } else if (pos.equals(chest) ? !state.isOf(Blocks.CHEST) || state.get(ChestBlock.CHEST_TYPE) != ChestType.SINGLE
                : !(state.getBlock() instanceof BedBlock)) {
            return finish(false, "camp block changed");
        }
        status = "packing camp";
        recoveryItem = state.getBlock().asItem();
        cut = new Cut(GuiHands.countItem(p, recoveryItem));
        recovering = pos;
        phaseTick = tick;
        return recover(p, tick);
    }

    private Result recover(ClientPlayerEntity p, int tick) {
        var token = cut;
        var site = recovering;
        var live = client.world.getBlockState(site);
        int carried = GuiHands.countItem(p, recoveryItem);
        boolean intact = live.getBlock().asItem() == recoveryItem
            && (!live.isOf(Blocks.CHEST) || live.get(ChestBlock.CHEST_TYPE) == ChestType.SINGLE);
        var step = token.observe(intact, live.isAir() || live.isReplaceable(), carried);
        if (step == Cut.Step.RECEIVED) {
            receipt += ", recovered " + net.minecraft.registry.Registries.ITEM.getId(recoveryItem).getPath();
            if (site.equals(furnace)) furnace = null;
            else if (site.equals(chest)) chest = null;
            else bed = null;
            recovering = null;
            cut = null;
            phaseTick = tick;
            if (retired) return finish(false, "");
            return home() == null ? finish(true, "camp packed") : Result.RUNNING;
        }
        if (step == Cut.Step.STOP) return finish(false, "cut stopped");
        if (step == Cut.Step.CHANGED) return finish(false, "camp block changed, recheck site");
        if (tick - phaseTick > 160) return finish(false, "camp block recovery unconfirmed");
        if (step == Cut.Step.STRIKE) {
            motor.minePassage(site, () -> token == cut && token.issue(GuiHands.countItem(p, recoveryItem),
                InventoryTriage.canAccept(p.getInventory(), recoveryItem.getDefaultStack(), false)
                    && (!live.isToolRequired() || p.getMainHandStack().isSuitableFor(live))));
            return Result.RUNNING;
        }
        var target = site;
        for (var drop : sight.visibleDrops()) {
            if (drop.getStack().isOf(recoveryItem) && drop.getBlockPos().getSquaredDistance(site) <= 9) {
                target = drop.getBlockPos();
                break;
            }
        }
        motor.lookAtPoint(Vec3d.ofCenter(target), Motor.LookMode.NORMAL);
        return walk(target, "picking up camp equipment");
    }
}
