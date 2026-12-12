package io.gameharness.survival;

import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;
import java.util.random.RandomGenerator;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.FallingBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.Perspective;
import net.minecraft.entity.mob.EndermanEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.EmptyBlockView;
import net.minecraft.world.LightType;
import net.minecraft.world.World;

/** A short, interruptible gesture inside time the furnace already owns. Never schedules a wait. */
final class FurnacePastime {
    enum Gesture { GLANCE, INSPECT, DOUBLE_DIP, ADMIRE, SIDESTEP }
    private static final Gesture[] OPTIONS = Gesture.values();
    private static final int COLLECT_MARGIN = 15;

    record Beat(Gesture gesture, int start, int end, int side, int flourish) {
        static Beat choose(RandomGenerator random, Gesture last, int tick, int ready, boolean again, String style) {
            if ("still".equals(style) || ready - tick < 40 || random.nextInt(4) == 0) return null;
            int start = tick + (again ? random.nextInt(140, 320) : random.nextInt(13, 43));
            Gesture pick = switch (style) {
                case "admire" -> Gesture.ADMIRE;
                case "inspect" -> Gesture.INSPECT;
                case "playful" -> random.nextBoolean() ? Gesture.DOUBLE_DIP : Gesture.SIDESTEP;
                default -> null;
            };
            if (pick == null || pick == last || random.nextBoolean()) {
                int index = random.nextInt(OPTIONS.length - (last == null ? 0 : 1));
                pick = OPTIONS[last != null && index >= last.ordinal() ? index + 1 : index];
            }
            int flourish = random.nextInt(5);
            int duration = switch (pick) {
                case DOUBLE_DIP -> 16 + flourish;
                case SIDESTEP -> 21 + flourish;
                case GLANCE, INSPECT -> random.nextInt(32, 54);
                case ADMIRE -> random.nextInt(44, 64);
            };
            if (start + duration > ready - COLLECT_MARGIN) return null;
            return new Beat(pick, start, start + duration, random.nextBoolean() ? 1 : -1, flourish);
        }

        boolean front(int tick) {
            return gesture == Gesture.ADMIRE && tick >= start + 7 && tick < end - 13;
        }

        boolean crouch(int tick) {
            int t = tick - start;
            return gesture == Gesture.DOUBLE_DIP && (t >= 0 && t < 3 + flourish / 2
                || t >= 7 + flourish && t < 11 + flourish);
        }

        int strafe(int tick) {
            if (gesture != Gesture.SIDESTEP) return 0;
            int t = tick - start;
            if (t >= 0 && t < 2) return side;
            return t >= 7 + flourish && t < 9 + flourish ? -side : 0;
        }
    }

    private final MinecraftClient client;
    private final Motor motor;
    private final Perception sight;
    private String preference = "auto";
    private BlockPos station;
    private int deadline;
    private Gesture last;
    private Beat beat;
    private Vec3d origin;
    private float yaw;
    private boolean ownsView;
    private long gestureAim = -1;

    FurnacePastime(MinecraftClient client, Motor motor, Perception sight) {
        this.client = client;
        this.motor = motor;
        this.sight = sight;
    }

    void prefer(String style) {
        preference = switch (style) {
            case "still", "admire", "inspect", "playful" -> style;
            case null, default -> "auto";
        };
    }

    boolean active() { return origin != null; }

    /** Return control before perception or any reflex. Motor.beginTick clears the one-tick key intents. */
    void beforeTick() {
        if (ownsView) {
            // A render-only perspective, not a simulated F5 key or a terrain rebuild.
            client.options.setPerspective(Perspective.FIRST_PERSON);
            ownsView = false;
        }
        // Keep the turn's velocity between frames. If another controller asks
        // for aim this tick, cancel() must not erase its new target.
    }

    void cancel() {
        beforeTick();
        if (gestureAim == motor.aimRevision()) motor.clearAim();
        gestureAim = -1;
        // Keep the batch identity: interruptions must not reroll or resume an old gesture.
        beat = null;
        origin = null;
    }

    void tick(int tick, BlockPos furnace, int readyTick) {
        if (furnace == null || readyTick - tick <= COLLECT_MARGIN) {
            cancel();
            return;
        }
        if (deadline != readyTick || !furnace.equals(station)) {
            cancel();
            station = furnace.toImmutable();
            deadline = readyTick;
            beat = Beat.choose(ThreadLocalRandom.current(), last, tick, deadline, false, preference);
            preference = "auto";
        }
        if (beat == null || tick < beat.start()) return;
        if (tick >= beat.end()) {
            cancel();
            beat = Beat.choose(ThreadLocalRandom.current(), last, tick, deadline, true, "auto");
            return;
        }
        var player = client.player;
        boolean walking = beat.gesture() == Gesture.SIDESTEP;
        if (!safe(player, tick, walking)) {
            cancel();
            return;
        }
        if (!active()) {
            last = beat.gesture();
            origin = player.getPos();
            yaw = player.getYaw();
            motor.clearAim();
        }
        if (walking) {
            int step = beat.strafe(tick);
            if (step != 0) {
                double heading = Math.toRadians(yaw);
                motor.moveRelativeToYaw(-step * Math.cos(heading), -step * Math.sin(heading), false, false);
            }
        } else if (beat.gesture() == Gesture.DOUBLE_DIP) {
            if (beat.crouch(tick)) motor.requestSneak();
        } else {
            pose(tick);
            gestureAim = motor.aimRevision();
        }
    }

    private void pose(int tick) {
        Vec3d stove = Vec3d.ofCenter(station);
        if (tick >= beat.end() - 13) {
            motor.lookAtPoint(stove, Motor.LookMode.NORMAL);
            return;
        }
        float bearing = (float) Math.toDegrees(Math.atan2(origin.x - stove.x, stove.z - origin.z));
        int side = beat.side(), flair = beat.flourish();
        boolean second = tick >= (beat.start() + beat.end() - 10) / 2;
        switch (beat.gesture()) {
            case ADMIRE -> {
                if (beat.front(tick)) {
                    client.options.setPerspective(Perspective.THIRD_PERSON_FRONT);
                    ownsView = true;
                }
                motor.lookAtAngles(bearing + side * (second ? -14 - flair : 19 + flair),
                    second ? -9 - flair : 2, Motor.LookMode.NORMAL);
            }
            case GLANCE -> motor.lookAtAngles(bearing + side * (second ? 31 + flair : 53 + 4 * flair),
                second ? 23 : 5 - flair, Motor.LookMode.SCAN);
            case INSPECT -> {
                // Trace the near top edge, then peek down at the firebox.
                double angle = Math.toRadians(bearing);
                double offset = side * (second ? -.19 : .28 + .03 * flair);
                motor.lookAtPoint(stove.add(offset * Math.cos(angle), second ? -.31 : .49,
                    offset * Math.sin(angle)), Motor.LookMode.FINE);
            }
            default -> throw new IllegalStateException("Not a camera gesture");
        }
    }

    private boolean safe(ClientPlayerEntity p, int tick, boolean walking) {
        var world = client.world;
        if (p == null || world == null || world.getRegistryKey() != World.OVERWORLD || client.currentScreen != null
                || !client.options.getPerspective().isFirstPerson() || client.getCameraEntity() != p
                || p.isSleeping() || p.hasVehicle() || p.isUsingItem() || motor.anyMovementKey() || motor.isMining()
                || !p.isOnGround() || p.isSprinting() || p.horizontalCollision || p.isTouchingWater() || p.isInLava()
                || p.isOnFire() || p.getHealth() < p.getMaxHealth() || !p.getStatusEffects().isEmpty()
                || p.getHungerManager().getFoodLevel() < 18 || tick - sight.lastHurtTick() < 120
                || sight.isCombatFlowActive() || sight.hasIncomingArrow() || !sight.visibleHostiles().isEmpty()
                || !sight.occludedHostiles().isEmpty() || sight.recentLavaAudioBearing(tick) != null) return false;
        BlockPos feet = p.getBlockPos();
        if (world.getLightLevel(LightType.SKY, feet) - world.getAmbientDarkness() < 10
                && world.getLightLevel(LightType.BLOCK, feet) < 10) return false;
        if (sight.nearestObserved(sight.observedLava(), feet, 5, null) != null
                || sight.nearestObserved(sight.observedWater(), feet, 3, null) != null) return false;
        for (var mob : sight.visibleLiving()) if (mob instanceof EndermanEntity || mob.squaredDistanceTo(p) < 16) return false;
        if ((!walking || !active()) && p.getVelocity().horizontalLengthSquared() > .0004) return false;
        if (walking && (!canStep(p.getHungerManager().getFoodLevel(), active() ? origin : p.getPos(), p.getPos(), station)
                || !sight.visibleDrops().isEmpty() || p.isSneaking()
                || active() && Math.abs(MathHelper.wrapDegrees(yaw - p.getYaw())) > 4)) return false;
        return secure(sight::getObserved, feet, walking);
    }

    static boolean canStep(int food, Vec3d start, Vec3d pos, BlockPos furnace) {
        return food == 20 && start.y == pos.y && pos.y == furnace.getY()
            && start.squaredDistanceTo(pos) < .55 * .55
            && Vec3d.ofBottomCenter(furnace).squaredDistanceTo(start) <= 2.45 * 2.45;
    }

    /** Only the freshly observed physical neighborhood. Leave a full ring for drift and braking. */
    static boolean secure(Function<BlockPos, BlockState> seen, BlockPos feet, boolean walking) {
        for (BlockPos cell : BlockPos.iterate(feet.add(-1, 0, -1), feet.add(1, 0, 1))) {
            BlockState ground = seen.apply(cell.down());
            if (!Perception.isSolidSupport(ground) || !ground.isFullCube(EmptyBlockView.INSTANCE, cell)
                    || ground.getBlock() instanceof FallingBlock || ground.getBlock().getSlipperiness() > .61f
                    || ground.isOf(Blocks.HONEY_BLOCK) || ground.isOf(Blocks.SCULK_SHRIEKER)) return false;
            BlockState body = seen.apply(cell), head = seen.apply(cell.up());
            if (body == null || head == null || !head.isAir()) return false;
            if (!body.isAir() && (walking || cell.equals(feet)
                    || !body.isOf(Blocks.FURNACE) && !body.isOf(Blocks.CRAFTING_TABLE))) return false;
        }
        return true;
    }
}
