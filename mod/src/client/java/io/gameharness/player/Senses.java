package io.gameharness.player;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.DoorBlock;
import net.minecraft.block.enums.CameraSubmersionType;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityPose;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.mob.BlazeEntity;
import net.minecraft.entity.mob.CreeperEntity;
import net.minecraft.entity.mob.EndermanEntity;
import net.minecraft.entity.mob.GhastEntity;
import net.minecraft.entity.mob.MobEntity;
import net.minecraft.entity.mob.Monster;
import net.minecraft.entity.mob.PiglinActivity;
import net.minecraft.entity.mob.PiglinEntity;
import net.minecraft.entity.mob.ZombifiedPiglinEntity;
import net.minecraft.entity.projectile.ProjectileEntity;
import net.minecraft.registry.Registries;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;

import static io.gameharness.player.Scene.Surface.*;

/** Only used on the game thread. No game object escapes into the scene. */
public final class Senses {
    private static final Scene.Voxel AIR_CELL = new Scene.Voxel("air", AIR, 0);
    private static final Scene.Voxel BODY = new Scene.Voxel("contact_air", PASSABLE, 0);
    private final Map<BlockState, Scene.Voxel> palette = new HashMap<>();

    private Cell question;
    void examine(Cell at) { question=at; }
    public void reset() { palette.clear();question=null; }

    public Scene sample(MinecraftClient client, int tick, int life, int visit) {
        ClientPlayerEntity player = client.player;
        ClientWorld world = client.world;
        var pos = point(player.getPos());
        var eye = point(player.getEyePos());
        boolean menu = client.currentScreen != null || client.getOverlay() != null;
        var feet = feet(pos, player.isOnGround());
        if (player.isOnGround()) {
            feet = supportingTread(pos, feet, cell ->
                player.isSupportedBy(new BlockPos(cell.x(),cell.y()-1,cell.z())));
        }
        var inventory = new HashMap<String,Integer>();
        var pack = player.getInventory();
        for (int i = 0; i < pack.size(); ++i) {
            var stack = pack.getStack(i);
            if (!stack.isEmpty()) inventory.merge(Registries.ITEM.getId(stack.getItem()).getPath(), stack.getCount(), Integer::sum);
        }
        var seen = new LinkedHashMap<Cell, Scene.Seen>();
        if (player.isOnGround() && !player.isTouchingWater() && !player.isInLava() && !player.hasVehicle()
                && player.isSupportedBy(new BlockPos(feet.x(),feet.y()-1,feet.z()))) {
            double height = pos.y() - (feet.y()-1);
            if (height > 0 && height <= 1) {
                var contact = new Scene.Voxel("contact_support", height == 1 ? SOLID : PARTIAL, height);
                seen.put(feet.down(), new Scene.Seen(feet.down(), contact));
            }
            if (player.isInSneakingPose() || player.getPose() == EntityPose.STANDING) {
                seen.put(feet, new Scene.Seen(feet, BODY));
                if (pos.y() + player.getHeight() > feet.y()+1)
                    seen.put(feet.up(), new Scene.Seen(feet.up(), BODY));
            }
        }

        Cell hit = null;
        int target = -1;
        var contacts = new ArrayList<Scene.Contact>();
        var camera = client.gameRenderer.getCamera();
        if (!menu && camera.isReady() && camera.getFocusedEntity() == player && !camera.isThirdPerson()
                && !player.isUsingSpyglass() && player.isAlive() && !player.isSleeping()
                && camera.getSubmersionType() == CameraSubmersionType.NONE) {
            var window = client.getWindow();
            double aspect = (double)window.getFramebufferWidth() / Math.max(1,window.getFramebufferHeight());
            // Use an inset viewport. Never widen the field for sprinting.
            double fov = client.options.getFov().getValue()
                * Math.min(.86, player.getFovMultiplier(true, 1f) * .9);
            double distance = Math.min(144, client.options.getClampedViewDistance() * 16);
            var view = new View(world, camera.getPos(), camera.getYaw(), camera.getPitch(), fov, aspect, distance, seen);
            view.scan(tick);
            if (client.crosshairTarget instanceof BlockHitResult h && h.getType() == HitResult.Type.BLOCK)
                hit = view.blockHit(h);
            for (var entity : world.getEntities()) {
                if (entity == player || !entity.isAlive() || entity.isSpectator() || entity.isInvisibleTo(player)
                        || !(entity instanceof LivingEntity || entity instanceof ItemEntity || entity instanceof ProjectileEntity)
                        || !entity.shouldRender(view.origin.x,view.origin.y,view.origin.z)
                        || !view.visible(entity)) continue;
                contacts.add(contact(entity,eye));
                if (client.crosshairTarget instanceof EntityHitResult h && h.getEntity() == entity)
                    target = entity.getId();
            }
        }
        return new Scene(tick, life, visit, world.getRegistryKey().getValue().toString(),
            pos, eye, feet, player.getYaw(), player.getPitch(), player.isOnGround(), player.horizontalCollision,
            player.isTouchingWater(), player.isOnFire() || player.isInLava(), player.hurtTime > 0, menu, player.isUsingItem(),
            player.getHealth(), player.getHungerManager().getFoodLevel(), Map.copyOf(inventory), List.copyOf(contacts),
            hit, target, List.copyOf(seen.values()));
    }

    private static Point point(Vec3d v) { return new Point(v.x,v.y,v.z); }

    // On descent the body center can cross a lip while the heel still
    // touches the upper tread. Identify actual contact only, never sample
    // neighboring block types to infer the player's support.
    static Cell supportingTread(Point pos,Cell center,java.util.function.Predicate<Cell> supported) {
        if (supported.test(center))return center;
        for(int x=-1;x<=1;x++)for(int z=-1;z<=1;z++) {
            var candidate=center.plus(x,0,z);
            if (Math.abs(pos.x()-candidate.x()-.5)<.80001 && Math.abs(pos.z()-candidate.z()-.5)<.80001
                    && supported.test(candidate))return candidate;
        }
        return center;
    }

    static Cell feet(Point pos, boolean grounded) {
        return grounded ? new Cell((int)Math.floor(pos.x()),(int)Math.ceil(pos.y()-1e-5),(int)Math.floor(pos.z()))
            : pos.cell();
    }

    private static Scene.Contact contact(Entity e, Point eye) {
        String kind = Registries.ENTITY_TYPE.getId(e.getType()).getPath();
        String drop = e instanceof ItemEntity i ? Registries.ITEM.getId(i.getStack().getItem()).getPath() : null;
        boolean hostile = e instanceof Monster;
        boolean attack = e instanceof MobEntity m && (m.isAttacking() || hostile && m.isUsingItem());
        if (e instanceof BlazeEntity b) attack = b.isOnFire();
        if (e instanceof GhastEntity g) attack = g.isShooting();
        if (e instanceof CreeperEntity c) attack = c.getFuseSpeed() > 0;
        if (e instanceof EndermanEntity end) hostile = attack = end.isAngry();
        if (e instanceof PiglinEntity p) {
            var pose = p.getActivity();
            // A visible child or busy trader cannot accept a barter offer.
            if (p.isBaby()) kind = "piglin_baby";
            else if (pose == PiglinActivity.ADMIRING_ITEM) kind = "piglin_admiring";
            hostile = attack = p.isAttacking() || pose == PiglinActivity.CROSSBOW_CHARGE
                || pose == PiglinActivity.ATTACKING_WITH_MELEE_WEAPON;
        }
        if (e instanceof ZombifiedPiglinEntity p) hostile = attack = p.isAttacking();
        if (e instanceof ProjectileEntity) {
            var v = e.getVelocity();
            attack = (eye.x()-e.getX())*v.x + (eye.y()-e.getY())*v.y + (eye.z()-e.getZ())*v.z > .01;
        }
        return new Scene.Contact(e.getId(),kind,point(e.getPos()),hostile,attack,drop);
    }

    static Scene.Voxel classify(BlockState state, ClientWorld world, BlockPos p) {
        if (state.isAir()) return AIR_CELL;
        var id = Registries.BLOCK.getId(state.getBlock()).getPath();
        var fluid = state.getFluidState();
        if (state.isOf(Blocks.WATER)) return new Scene.Voxel(id,WATER,0);
        if (!fluid.isEmpty() || state.isOf(Blocks.FIRE) || state.isOf(Blocks.SOUL_FIRE)
                || state.isOf(Blocks.CAMPFIRE) || state.isOf(Blocks.SOUL_CAMPFIRE)
                || state.isOf(Blocks.MAGMA_BLOCK) || state.isOf(Blocks.CACTUS)
                || state.isOf(Blocks.POWDER_SNOW) || state.isOf(Blocks.COBWEB)
                || state.isOf(Blocks.SWEET_BERRY_BUSH) || state.isOf(Blocks.NETHER_PORTAL)
                || state.isOf(Blocks.END_PORTAL) || state.isOf(Blocks.WITHER_ROSE))
            return new Scene.Voxel(id,DANGER,0);
        if (state.getBlock() instanceof DoorBlock)
            return new Scene.Voxel(id,state.get(DoorBlock.OPEN) ? PASSABLE : DOOR,0);
        var shape = state.getCollisionShape(world,p);
        if (shape.isEmpty()) return new Scene.Voxel(id,PASSABLE,0);
        if (state.isFullCube(world,p)) return new Scene.Voxel(id,SOLID,1);
        double height = shape.getMax(Direction.Axis.Y);
        // Thin walls and narrow posts obstruct passage but do not provide
        // a reliable landing. Their ID still describes the visible obstacle.
        boolean wide = shape.getMin(Direction.Axis.X) == 0 && shape.getMax(Direction.Axis.X) == 1
            && shape.getMin(Direction.Axis.Z) == 0 && shape.getMax(Direction.Axis.Z) == 1;
        return wide && height > 0 && height <= 1 ? new Scene.Voxel(id,PARTIAL,height)
            : new Scene.Voxel(id,DANGER,0);
    }

    private final class View implements OpticalSweep.Beam {
        private final ClientWorld world;
        private final Vec3d origin;
        private final OpticalSweep projection;
        private final Map<Cell,Scene.Seen> observations;
        private final BlockPos.Mutable cursor = new BlockPos.Mutable();
        private Vec3d end;
        private boolean record;
        private final BlockPos.Mutable before = new BlockPos.Mutable();
        private Cell terminal;

        View(ClientWorld world, Vec3d origin, float yaw, float pitch, double fov, double aspect,
             double distance, Map<Cell,Scene.Seen> observations) {
            this.world = world;
            this.origin = origin;
            this.observations = observations;
            projection = new OpticalSweep(point(origin), yaw, pitch, fov, aspect, distance);
        }

        void scan(int tick) {
            record = true;
            projection.scan(tick,this::cast);
            projection.examine(question,this::cast);
            // Once a ray finds bare rock, resolve the surrounding
            // projected surface more densely. Each new ray starts at
            // the eye and still ends at its first occluder.
            var rock=new ArrayList<Cell>();
            for(var seen:observations.values())if(Outcrops.rock(seen.block().id()))rock.add(seen.cell());
            if(!rock.isEmpty())for(int i=0;i<Math.min(5,rock.size());i++) {
                var cell=rock.get(Math.floorMod(tick*7+i,rock.size()));
                projection.detail(cell,tick,this::cast);
            }
        }

        private void cast(Point p) {
            end = new Vec3d(p.x(),p.y(),p.z());
            before.set(origin.x,origin.y,origin.z);
            projection.trace(p,this);
        }

        private boolean visiblePoint(Vec3d target) {
            var p = point(target);
            if (!projection.contains(p)) return false;
            end = target;
            record = false;
            return projection.trace(p,this) && illuminated(BlockPos.ofFloored(target), target, false);
        }

        boolean visible(Entity entity) {
            return visiblePoint(entity.getBoundingBox().getCenter())
                || entity instanceof LivingEntity && visiblePoint(entity.getEyePos());
        }

        Cell blockHit(BlockHitResult hit) {
            var at = hit.getBlockPos();
            Vec3d face = hit.getPos();
            var point = point(face);
            if (!projection.contains(point)) return null;
            end = face.add(face.subtract(origin).normalize().multiply(.0001));
            record = true;
            terminal = null;
            before.set(origin.x,origin.y,origin.z);
            projection.trace(point(end),this);
            var cell = new Cell(at.getX(),at.getY(),at.getZ());
            return cell.equals(terminal) ? cell : null;
        }

        // Approximate low-light contrast using the visible side of the
        // face. Never identify distant materials in unlit caves.
        private boolean illuminated(BlockPos visible, Vec3d at, boolean emits) {
            return emits || origin.squaredDistanceTo(at) <= 36 || world.getRegistryKey() == World.NETHER
                || world.getLightLevel(visible) > 0;
        }

        public boolean through(int x, int y, int z) {
            if (!world.isChunkLoaded(x>>4,z>>4) || world.isOutOfHeightLimit(y)) return false;
            cursor.set(x,y,z);
            var state = world.getBlockState(cursor);
            if (state.isAir()) {
                if (record) {
                    before.set(x,y,z);
                    see(x,y,z,AIR_CELL);
                }
                return true;
            }
            // Never disclose a partial block merely because the beam
            // traverses its empty upper half. Glass and leaves are
            // conservatively opaque until optical masks are available.
            if (state.getFluidState().isEmpty() && !state.isOpaqueFullCube()) {
                var shape = state.getOutlineShape(world,cursor);
                if (shape.isEmpty()) {
                    if (!state.isOf(Blocks.FIRE) && !state.isOf(Blocks.SOUL_FIRE)) return true;
                } else if (shape.raycast(origin,end,cursor) == null) return true;
            }
            if (record && illuminated(before,Vec3d.ofCenter(cursor),state.getLuminance() > 0)) {
                terminal = new Cell(x,y,z);
                var voxel = palette.get(state);
                if (voxel == null) {
                    voxel = classify(state,world,cursor);
                    palette.put(state,voxel);
                }
                see(x,y,z,voxel);
            }
            return false;
        }

        private void see(int x,int y,int z, Scene.Voxel voxel) {
            var p = new Cell(x,y,z);
            var prior = observations.get(p);
            if (prior == null || prior.block().id().startsWith("contact_"))
                observations.put(p,new Scene.Seen(p,voxel));
        }
    }
}
