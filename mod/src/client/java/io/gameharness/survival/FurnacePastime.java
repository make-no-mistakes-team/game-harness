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
    enum Gesture { GLANCE, INSPECT, DOUBLE_DIP, NOD, ADMIRE, SIDESTEP }
    private static final Gesture[] OPTIONS = Gesture.values();
    private static final Gesture[] IN_PLACE = {Gesture.GLANCE, Gesture.INSPECT, Gesture.DOUBLE_DIP, Gesture.NOD};
    private static final int COLLECT_MARGIN = 15;

    record Beat(Gesture gesture, int start, int end, int side, int flourish) {
        static Beat choose(RandomGenerator random, Gesture last, int tick, int ready, boolean again, String style) {
            if ("still".equals(style) || ready - tick < 45 || !again && random.nextInt(8) == 0) return null;
            // Some whole waits are quiet. On longer ones, leave irregular stretches of doing nothing.
            int pause = !again ? random.nextInt(13, 43)
                : random.nextInt(5) == 0 ? random.nextInt(320, 510) : random.nextInt(112, 300);
            Gesture pick = switch (style) {
                case "admire" -> Gesture.ADMIRE;
                case "inspect" -> Gesture.INSPECT;
                case "playful" -> switch (random.nextInt(3)) {
                    case 0 -> Gesture.DOUBLE_DIP;
                    case 1 -> Gesture.NOD;
                    default -> Gesture.SIDESTEP;
                };
                default -> null;
            };
            if (pick == null || pick == last || random.nextBoolean()) {
                int index = random.nextInt(OPTIONS.length - (last == null ? 0 : 1));
                pick = OPTIONS[last != null && index >= last.ordinal() ? index + 1 : index];
            }
            return schedule(random, pick, tick + pause, ready);
        }

        Beat fallback(RandomGenerator random, Gesture last, int tick, int ready) {
            // A blocked runout or view can give way to a little head movement. If even
            // that isn't safe, give conditions time to change before checking again.
            int pause = gesture == Gesture.SIDESTEP || gesture == Gesture.ADMIRE
                ? random.nextInt(9, 30) : random.nextInt(65, 171);
            int index = random.nextInt(IN_PLACE.length);
            while (IN_PLACE[index] == gesture || IN_PLACE[index] == last) index = (index + 1) % IN_PLACE.length;
            return schedule(random, IN_PLACE[index], tick + pause, ready);
        }

        private static Beat schedule(RandomGenerator random, Gesture pick, int start, int ready) {
            int flourish = random.nextInt(5);
            int duration = switch (pick) {
                case DOUBLE_DIP -> 16 + flourish;
                case SIDESTEP -> 21 + flourish;
                case NOD -> random.nextInt(34, 45);
                case GLANCE, INSPECT -> random.nextInt(32, 54);
                case ADMIRE -> random.nextInt(44, 64);
            };
            if (start + duration > ready - COLLECT_MARGIN) return null;
            return new Beat(pick, start, start + duration, random.nextBoolean() ? 1 : -1, flourish);
        }

        boolean front(int tick) {
            return gesture == Gesture.ADMIRE && tick >= start + 5 + flourish && tick < end - 13;
        }

        boolean crouch(int tick) {
            int t = tick - start;
            if (gesture == Gesture.ADMIRE) return flourish >= 3 && t >= 14 && t < 18 + flourish;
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
    private BehaviorTracer tracer;
    private String style = "auto";
    private String preference = "auto";
    private BlockPos station;
    private int deadline;
    private Gesture last;
    private Beat beat;
    private Vec3d origin;
    private float yaw;
    private boolean ownsView;
    private long gestureAim = -1;
    private long aimAtTickStart;

    FurnacePastime(MinecraftClient client, Motor motor, Perception sight) {
        this.client = client;
        this.motor = motor;
        this.sight = sight;
    }

    void attachTracer(BehaviorTracer tracer) { this.tracer = tracer; }

    private void trace(String result, String reason) {
        if (tracer != null) tracer.event("furnace_pastime", "gesture", beat == null ? "still" : beat.gesture(),
            "result", result, "reason", reason, "style", style);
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
        aimAtTickStart = motor.aimRevision();
        restoreView();
    }

    private void restoreView() {
        if (ownsView) {
            // A render-only perspective, not a simulated F5 key or a terrain rebuild.
            if (client.options.getPerspective() == Perspective.THIRD_PERSON_FRONT) {
                client.options.setPerspective(Perspective.FIRST_PERSON);
            }
            ownsView = false;
        }
    }

    void cancel() {
        if (beat == null) return;
        if (active()) trace("interrupted", "foreground");
        // A new idle window after chores or a reflex must not replay a half-finished pose.
        station = null;
        release();
        beat = null;
    }

    private void release() {
        restoreView();
        // A foreground controller may already have taken over aim this tick.
        if (gestureAim == motor.aimRevision()) motor.clearAim();
        gestureAim = -1;
        origin = null;
    }

    void tick(int tick, BlockPos furnace, int readyTick) {
        if (furnace == null || readyTick - tick < COLLECT_MARGIN) {
            cancel();
            return;
        }
        if (deadline != readyTick || !furnace.equals(station)) {
            cancel();
            station = furnace.toImmutable();
            deadline = readyTick;
            style = preference;
            beat = Beat.choose(ThreadLocalRandom.current(), last, tick, deadline, false, style);
            if (beat == null) trace("quiet", "still".equals(style) ? "preference" : "rest");
            preference = "auto";
        }
        if (beat == null || tick < beat.start()) return;
        if (tick >= beat.end()) {
            if (active()) trace("performed", null);
            release();
            beat = Beat.choose(ThreadLocalRandom.current(), last, tick, deadline, true, "auto");
            return;
        }
        var player = client.player;
        boolean walking = beat.gesture() == Gesture.SIDESTEP;
        if (!active()) trace("attempted", null);
        String rejection = rejection(player, tick, walking);
        if (rejection != null) {
            trace("rejected", rejection);
            release();
            beat = beat.fallback(ThreadLocalRandom.current(), last, tick, deadline);
            return;
        }
        if (!active()) {
            last = beat.gesture();
            origin = player.getPos();
            yaw = player.getYaw();
        }
        if (walking) {
            int step = beat.strafe(tick);
            if (step != 0) {
                double heading = Math.toRadians(yaw);
                motor.moveRelativeToYaw(-step * Math.cos(heading), -step * Math.sin(heading), false, false);
            }
        } else {
            if (beat.crouch(tick)) motor.requestSneak();
            if (beat.gesture() == Gesture.DOUBLE_DIP) return;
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
            case NOD -> {
                // Look up, bob the head, then linger on the way back to the stove.
                int age = tick - beat.start();
                float pitch = age < 6 ? -8 - flair : age < 12 + flair ? 26 + flair : 1 - flair;
                motor.lookAtAngles(bearing + side * (second ? -5 : 6 + flair), pitch, Motor.LookMode.NORMAL);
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

    private String rejection(ClientPlayerEntity p, int tick, boolean walking) {
        var world = client.world;
        if (p == null || world == null || world.getRegistryKey() != World.OVERWORLD || client.currentScreen != null
                || !client.options.getPerspective().isFirstPerson() || client.getCameraEntity() != p
                || motor.aimRevision() != aimAtTickStart) return "camera";
        if (p.isSleeping() || p.hasVehicle() || p.isUsingItem() || motor.anyMovementKey() || motor.isMining())
            return "busy";
        if (!p.isOnGround() || p.isSprinting() || p.horizontalCollision || p.isTouchingWater() || p.isInLava()
                || p.isOnFire() || !p.getStatusEffects().isEmpty()) return "exposed";
        if (tick - sight.lastHurtTick() < 120 || sight.isCombatFlowActive() || sight.hasIncomingArrow()
                || !sight.visibleHostiles().isEmpty() || !sight.occludedHostiles().isEmpty()) return "threat";
        BlockPos feet = p.getBlockPos();
        int light = Math.max(world.getLightLevel(LightType.SKY, feet) - world.getAmbientDarkness(),
            world.getLightLevel(LightType.BLOCK, feet));
        int food = p.getHungerManager().getFoodLevel();
        String reserve = reserveRejection(p.getHealth(), p.getMaxHealth(), food, light, walking);
        if (reserve != null) return reserve;
        if (sight.recentLavaAudioBearing(tick) != null || sight.nearestObserved(sight.observedLava(), feet, 5, null) != null
                || sight.nearestObserved(sight.observedWater(), feet, 3, null) != null) return "fluid";
        for (var mob : sight.visibleLiving()) {
            if (mob instanceof EndermanEntity || mob.squaredDistanceTo(p) < 16) return "nearby_mob";
        }
        if ((!walking || !active()) && p.getVelocity().horizontalLengthSquared() > .0004) return "moving";
        if (walking && (!canStep(food, active() ? origin : p.getPos(), p.getPos(), station)
                || !sight.visibleDrops().isEmpty() || p.isSneaking()
                || active() && Math.abs(MathHelper.wrapDegrees(yaw - p.getYaw())) > 4)) return "step";
        if (!secure(sight::getObserved, feet, walking)) return walking ? "runout" : "footing";
        if (beat.gesture() == Gesture.ADMIRE) {
            BlockState view = sight.getObserved(feet.add(Integer.signum(station.getX() - feet.getX()), 1,
                Integer.signum(station.getZ() - feet.getZ())));
            if (view == null || !view.isAir()) return "blocked_view";
        }
        return null;
    }

    static String reserveRejection(float health, float maxHealth, int food, int light, boolean walking) {
        if (health < (walking ? maxHealth : 14)) return "health";
        if (food < (walking ? 20 : 12)) return "hunger";
        if (light < (walking ? 10 : 4)) return "dark";
        return null;
    }

    static boolean canStep(int food, Vec3d start, Vec3d pos, BlockPos furnace) {
        return food == 20 && start.y == pos.y && pos.y == furnace.getY()
            && start.squaredDistanceTo(pos) < .55 * .55
            && Vec3d.ofBottomCenter(furnace).squaredDistanceTo(start) <= 2.45 * 2.45;
    }

    /** A full runout for walking; a grounded, motionless pose needs only its own dry tread. */
    static boolean secure(Function<BlockPos, BlockState> seen, BlockPos feet, boolean walking) {
        int radius = walking ? 1 : 0;
        for (BlockPos cell : BlockPos.iterate(feet.add(-radius, 0, -radius), feet.add(radius, 0, radius))) {
            BlockState ground = seen.apply(cell.down());
            if (!Perception.isSolidSupport(ground) || !ground.isFullCube(EmptyBlockView.INSTANCE, cell)
                    || ground.getBlock() instanceof FallingBlock || ground.getBlock().getSlipperiness() > .61f
                    || ground.isOf(Blocks.HONEY_BLOCK) || ground.isOf(Blocks.SCULK_SHRIEKER)) return false;
            BlockState body = seen.apply(cell), head = seen.apply(cell.up());
            if (body == null || head == null || !body.isAir() || !head.isAir()) return false;
        }
        return true;
    }
}
