package com.dclip.addon.modules;

import meteordevelopment.meteorclient.MeteorClient;
import meteordevelopment.meteorclient.events.game.GameLeftEvent;
import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Categories;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ServerboundClientTickEndPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.BaseFireBlock;
import net.minecraft.world.level.block.CactusBlock;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.LavaCauldronBlock;
import net.minecraft.world.level.block.MagmaBlock;
import net.minecraft.world.level.block.PowderSnowBlock;
import net.minecraft.world.level.block.SpeleothemBlock;
import net.minecraft.world.level.block.SweetBerryBushBlock;
import net.minecraft.world.level.block.WitherRoseBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.Locale;

public class dclip extends Module {
    // up to this distance a single jump works on both vanilla and craftbukkit-family servers.
    // vanilla allows at most 5 move packets per tick, which gives 10 * sqrt(5) = ~22.3 blocks.
    private static final double MAX_UNIVERSAL_JUMP = 22.0;
    // each step of a multi-tick clip uses 5 move packets and stays inside the vanilla limit (10 * sqrt(5) blocks)
    private static final int STEP_PACKETS = 5;
    private static final double STEP_DISTANCE = 22.0;
    // 20 move packets per tick on craftbukkit-family servers = 200 blocks
    private static final int MAX_PACKETS = 20;

    private static final int RESULT_TIMEOUT_TICKS = 20;
    private static final int RETRY_DELAY_TICKS = 2;
    private static final int GROUND_CLIP_TIMEOUT_TICKS = 100;

    private final SettingGroup sgGeneral = settings.getDefaultGroup();

    private final Setting<Integer> maxDistance = sgGeneral.add(new IntSetting.Builder()
        .name("max-distance")
        .description("How many blocks to look for a cave or open space. The default covers the full world height.")
        .defaultValue(384)
        .range(1, 4096)
        .sliderRange(64, 384)
        .build()
    );

    private final Setting<Integer> minHeight = sgGeneral.add(new IntSetting.Builder()
        .name("min-height")
        .description("The minimum height (in blocks) of the space to clip into.")
        .defaultValue(2)
        .range(2, 16)
        .sliderRange(2, 6)
        .build()
    );

    private final Setting<Boolean> avoidHazards = sgGeneral.add(new BoolSetting.Builder()
        .name("avoid-hazards")
        .description("Skips landing spots with lava, fire, magma, cacti, or other blocks that hurt you. Water, vines, ladders, doors, and signs are fine.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> center = sgGeneral.add(new BoolSetting.Builder()
        .name("center")
        .description("Centers you in the block before clipping. Adds horizontal movement, which servers reject as 'moved wrongly'.")
        .defaultValue(false)
        .build()
    );

    private final Setting<Integer> retries = sgGeneral.add(new IntSetting.Builder()
        .name("retries")
        .description("How many times to retry when the server rejects the clip and sets you back.")
        .defaultValue(1)
        .range(0, 3)
        .sliderRange(0, 3)
        .build()
    );

    private final Setting<Boolean> groundFallback = sgGeneral.add(new BoolSetting.Builder()
        .name("ground-fallback")
        .description("If the server refuses a downward clip, keeps forcing you down through the ground in smaller teleports until you reach the target. You may take some damage.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Integer> groundStep = sgGeneral.add(new IntSetting.Builder()
        .name("ground-step")
        .description("How many blocks each ground fallback teleport moves down.")
        .defaultValue(30)
        .range(1, 100)
        .sliderRange(5, 60)
        .build()
    );

    private final BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();

    // main thread state
    private boolean pending;
    private boolean pendingUp;
    private int pendingDelay;
    private int resultTicks;
    private int retriesLeft;
    private boolean suppressOwnPositionPackets;
    private boolean lastUp;
    private boolean lastUsedStepping;
    private Boolean forceStepping;
    private double lastLandingY = Double.NaN;

    // multi-tick stepping state
    private boolean stepping;
    private double stepTargetY;
    private double stepX;
    private double stepZ;
    private double stepTotalDistance;

    // ground fallback state
    private double groundTargetY;
    private double groundX;
    private double groundY;
    private double groundZ;
    private int groundTicks;
    private int groundDelayTicks;

    // shared with the network thread
    private volatile boolean awaitingResult;
    private volatile boolean setbackDetected;
    private volatile boolean groundClipping;
    private volatile double setbackX;
    private volatile double setbackY;
    private volatile double setbackZ;
    private volatile boolean hasSetbackPosition;

    private final Scheduler scheduler = new Scheduler();

    public dclip() {
        super(Categories.Movement, "dclip", "vclips you down through the floor to the next cave or open space below. commands: .dclip (down), .uclip (up).");

        // stays subscribed even while the module is disabled so the commands can queue a clip
        MeteorClient.EVENT_BUS.subscribe(scheduler);
    }

    @Override
    public void onActivate() {
        queue(false);
    }

    /**
     * queues a clip for the start of the next client tick.
     *
     * @param up true to clip up, false to clip down
     */
    public void queue(boolean up) {
        pending = true;
        pendingUp = up;
        pendingDelay = 0;
        awaitingResult = false;
        setbackDetected = false;
        groundClipping = false;
        hasSetbackPosition = false;
        retriesLeft = retries.get();
        forceStepping = null;
    }

    private final class Scheduler {
        @EventHandler
        private void onTick(TickEvent.Pre event) {
            // safety net in case the previous tick's clienttickend was never sent (e.g. singleplayer pause)
            suppressOwnPositionPackets = false;

            // handle a rejection the server sent in response to the clip
            if (setbackDetected) {
                setbackDetected = false;

                if (groundClipping) {
                    // server set us back; wait for the client to apply the teleport, then keep forcing down
                    awaitingResult = false;
                    if (hasSetbackPosition) {
                        groundX = setbackX;
                        groundY = setbackY;
                        groundZ = setbackZ;
                    }
                    groundDelayTicks = RETRY_DELAY_TICKS;
                } else if (awaitingResult) {
                    awaitingResult = false;
                    stepping = false;

                    if (retriesLeft > 0) {
                        retriesLeft--;
                        warning("Server rejected the clip, retrying...");
                        pending = true;
                        pendingUp = lastUp;
                        pendingDelay = RETRY_DELAY_TICKS;
                        forceStepping = !lastUsedStepping;
                    } else if (groundFallback.get() && !lastUp) {
                        startGroundClipping();
                    } else {
                        error("Server rejected the clip and set you back. Your server may not allow clipping this far.");
                    }
                }
            }

            if (groundClipping) {
                if (mc.player == null || mc.level == null) {
                    groundClipping = false;
                    awaitingResult = false;
                    return;
                }

                groundTick();
                return;
            }

            if (awaitingResult && !stepping && --resultTicks <= 0) {
                awaitingResult = false;
            }

            if (pending) {
                if (mc.player == null || mc.level == null) return;

                if (pendingDelay > 0) {
                    pendingDelay--;
                    return;
                }

                pending = false;
                stepping = false;

                if (performClip(pendingUp)) {
                    awaitingResult = true;
                    resultTicks = RESULT_TIMEOUT_TICKS;
                } else {
                    awaitingResult = false;
                }

                if (isActive()) disable();
                return;
            }

            if (stepping) {
                if (mc.player == null || mc.level == null) {
                    stepping = false;
                    awaitingResult = false;
                    return;
                }

                step();
            }
        }

        @EventHandler
        private void onSend(PacketEvent.Send event) {
            if (!suppressOwnPositionPackets) return;

            if (event.packet instanceof ServerboundClientTickEndPacket) {
                suppressOwnPositionPackets = false;
                return;
            }

            // 26.3+ servers kick if a second packet with a position arrives before clienttickend.
            // our own clip packet was already sent before this flag was set, so cancel the client's own position packets for the rest of this tick.
            if (event.packet instanceof ServerboundMovePlayerPacket packet && packet.hasPosition()) {
                event.cancel();
            }
        }

        @EventHandler
        private void onReceive(PacketEvent.Receive event) {
            if (!awaitingResult && !groundClipping) return;
            if (!(event.packet instanceof ClientboundPlayerPositionPacket packet)) return;

            // the server teleported us back, so the clip was rejected
            Vec3 position = packet.change().position();
            setbackX = position.x;
            setbackY = position.y;
            setbackZ = position.z;
            hasSetbackPosition = true;
            setbackDetected = true;
        }

        @EventHandler
        private void onGameLeft(GameLeftEvent event) {
            pending = false;
            stepping = false;
            awaitingResult = false;
            setbackDetected = false;
            groundClipping = false;
            groundDelayTicks = 0;
            hasSetbackPosition = false;
            suppressOwnPositionPackets = false;
        }
    }

    // performs the scan and starts the clip. returns true if a clip was started.
    private boolean performClip(boolean up) {
        if (mc.player == null || mc.level == null) return false;

        int x = Mth.floor(mc.player.getX());
        int z = Mth.floor(mc.player.getZ());

        if (!mc.level.getChunkSource().hasChunk(x >> 4, z >> 4)) {
            error("You are in an unloaded chunk.");
            return false;
        }

        double landingY = up ? findSpaceAbove(x, z) : findSpaceBelow(x, z);

        if (Double.isNaN(landingY)) {
            error("No cave or open space found within %d blocks %s you.", maxDistance.get(), up ? "above" : "below");
            return false;
        }

        lastLandingY = landingY;

        Entity vehicle = mc.player.isPassenger() ? mc.player.getVehicle() : null;
        double startX = vehicle != null ? vehicle.getX() : mc.player.getX();
        double startY = vehicle != null ? vehicle.getY() : mc.player.getY();
        double startZ = vehicle != null ? vehicle.getZ() : mc.player.getZ();
        double targetX = center.get() ? x + 0.5 : startX;
        double targetZ = center.get() ? z + 0.5 : startZ;
        double distance = Math.sqrt(Mth.square(targetX - startX) + Mth.square(landingY - startY) + Mth.square(targetZ - startZ));

        lastUp = up;
        lastUsedStepping = false;

        // pure vertical clips can be split into multiple ticks of at most 22 blocks, which every server allows
        boolean canStep = vehicle == null && targetX == startX && targetZ == startZ && distance > MAX_UNIVERSAL_JUMP;
        boolean useStepping = canStep && (forceStepping != null ? forceStepping : !isCraftBukkitServer());
        forceStepping = null;

        if (useStepping) {
            stepping = true;
            lastUsedStepping = true;
            stepTargetY = landingY;
            stepX = targetX;
            stepZ = targetZ;
            stepTotalDistance = distance;
            step();
            return true;
        }

        vclipTo(targetX, landingY, targetZ, vehicle);
        suppressOwnPositionPackets = true;

        info("Clipped (highlight)%.1f(default) blocks %s to Y (highlight)%d(default).", distance, up ? "up" : "down", Mth.floor(landingY));
        return true;
    }

    // performs one tick of a multi-tick clip. each step uses the vanilla limit of 5 move packets per tick (~22 blocks).
    private void step() {
        if (mc.player == null || mc.level == null) {
            stepping = false;
            awaitingResult = false;
            return;
        }

        double remaining = stepTargetY - mc.player.getY();
        double stepY = Math.abs(remaining) <= STEP_DISTANCE ? stepTargetY : mc.player.getY() + Math.signum(remaining) * STEP_DISTANCE;

        for (int packetNumber = 0; packetNumber < STEP_PACKETS - 1; packetNumber++) {
            mc.player.connection.send(new ServerboundMovePlayerPacket.StatusOnly(true, mc.player.horizontalCollision));
        }

        mc.player.connection.send(new ServerboundMovePlayerPacket.Pos(stepX, stepY, stepZ, true, mc.player.horizontalCollision));
        mc.player.setPos(stepX, stepY, stepZ);
        mc.player.setDeltaMovement(Vec3.ZERO);
        mc.player.resetFallDistance();

        suppressOwnPositionPackets = true;
        awaitingResult = true;
        resultTicks = RESULT_TIMEOUT_TICKS;

        if (stepY == stepTargetY) {
            stepping = false;
            info("Clipped (highlight)%.1f(default) blocks %s to Y (highlight)%d(default).", stepTotalDistance, lastUp ? "up" : "down", Mth.floor(stepTargetY));
        }
    }

    // called when the server refuses a downward clip: forces the player down through the ground in smaller teleports until the target is reached
    private void startGroundClipping() {
        if (Double.isNaN(lastLandingY)) {
            error("Server rejected the clip and set you back. Your server may not allow clipping this far.");
            return;
        }

        Entity vehicle = mc.player != null && mc.player.isPassenger() ? mc.player.getVehicle() : null;
        Entity self = vehicle != null ? vehicle : mc.player;

        groundClipping = true;
        groundTargetY = lastLandingY;
        if (vehicle == null && hasSetbackPosition) {
            groundX = setbackX;
            groundY = setbackY;
            groundZ = setbackZ;
        } else if (self != null) {
            groundX = self.getX();
            groundY = self.getY();
            groundZ = self.getZ();
        }
        groundTicks = 0;
        groundDelayTicks = RETRY_DELAY_TICKS;
        awaitingResult = false;
        pending = false;
        stepping = false;
        warning("Server rejected the clip, forcing through the ground in %d block steps...", groundStep.get());
    }

    // one tick of the ground fallback. setbacks do not stop it; it keeps pushing down from wherever the server puts us.
    private void groundTick() {
        if (mc.player == null || mc.level == null) {
            groundClipping = false;
            awaitingResult = false;
            return;
        }

        if (groundTicks++ >= GROUND_CLIP_TIMEOUT_TICKS) {
            groundClipping = false;
            awaitingResult = false;
            error("Server kept rejecting the ground clip. Giving up.");
            return;
        }

        if (groundDelayTicks > 0) {
            groundDelayTicks--;
            return;
        }

        if (!mc.player.isAlive()) {
            groundClipping = false;
            awaitingResult = false;
            error("You died while forcing through the ground.");
            return;
        }

        // wait a bit after the final step so a rejection can still be detected
        if (awaitingResult) {
            if (--resultTicks <= 0) {
                awaitingResult = false;
                groundClipping = false;
                info("Forced through the ground to Y (highlight)%d(default).", Mth.floor(groundTargetY));
            }
            return;
        }

        Entity vehicle = mc.player.isPassenger() ? mc.player.getVehicle() : null;

        if (groundY <= groundTargetY + 1.0E-3) {
            awaitingResult = true;
            resultTicks = RESULT_TIMEOUT_TICKS;
            return;
        }

        double stepY = Math.max(groundTargetY, groundY - groundStep.get());
        vclipTo(groundX, stepY, groundZ, vehicle);
        suppressOwnPositionPackets = true;
        groundY = stepY;

        if (stepY <= groundTargetY + 1.0E-3) {
            awaitingResult = true;
            resultTicks = RESULT_TIMEOUT_TICKS;
        }
    }

    private void vclipTo(double targetX, double targetY, double targetZ, Entity vehicle) {
        if (vehicle != null) {
            // vehicle version
            int packetsRequired = packetsRequired(targetX - vehicle.getX(), targetY - vehicle.getY(), targetZ - vehicle.getZ());

            for (int packetNumber = 0; packetNumber < (packetsRequired - 1); packetNumber++) {
                mc.player.connection.send(ServerboundMoveVehiclePacket.fromEntity(vehicle));
            }

            vehicle.setPos(targetX, targetY, targetZ);
            mc.player.connection.send(ServerboundMoveVehiclePacket.fromEntity(vehicle));
        } else {
            // player version
            int packetsRequired = packetsRequired(targetX - mc.player.getX(), targetY - mc.player.getY(), targetZ - mc.player.getZ());

            for (int packetNumber = 0; packetNumber < (packetsRequired - 1); packetNumber++) {
                mc.player.connection.send(new ServerboundMovePlayerPacket.StatusOnly(true, mc.player.horizontalCollision));
            }

            mc.player.connection.send(new ServerboundMovePlayerPacket.Pos(targetX, targetY, targetZ, true, mc.player.horizontalCollision));
            mc.player.setPos(targetX, targetY, targetZ);
            mc.player.setDeltaMovement(Vec3.ZERO);
            mc.player.resetFallDistance();
        }
    }

    // picks the number of move packets that the distance needs on vanilla and craftbukkit-family (paper, spigot, purpur, ...) servers.
    // craftbukkit-family allows 10 blocks per move packet sent in a tick (up to 20 packets = 200 blocks).
    // vanilla allows at most 5 move packets per tick and 10 * sqrt(packets) blocks (so a single jump is limited to ~22.3 blocks).
    private static int packetsRequired(double dx, double dy, double dz) {
        double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);

        if (distance <= 10.0) return 1;

        if (distance <= MAX_UNIVERSAL_JUMP) {
            // satisfies vanilla (100 * packets) and craftbukkit-family ((10 * packets)^2)
            return Math.min(5, (int) Math.ceil(distance * distance / 100.0));
        }

        int packets = (int) Math.ceil(distance / 10.0);

        // above 200 blocks this wouldn't work on craftbukkit-family servers anyway, so just send a single packet
        return packets > MAX_PACKETS ? 1 : packets;
    }

    // looks for the lowest open space below the player that has a solid floor
    private double findSpaceBelow(int x, int z) {
        int feetBlockY = Mth.floor(mc.player.getY());
        int highestFloorY = feetBlockY - 1 - minHeight.get();
        int lowestFloorY = Math.max(mc.level.getMinY(), feetBlockY - 2 - maxDistance.get());
        LandingArea area = createLandingArea(x, z);

        for (int floorY = highestFloorY; floorY >= lowestFloorY; floorY--) {
            // a full block in the clearance space can never fit us, skip early
            if (hasFullCollision(x, floorY + 1, z) || hasFullCollision(x, floorY + 2, z)) continue;

            double landingY = landingYAt(x, floorY, z, area);
            if (Double.isNaN(landingY)) continue;
            if (isValidLanding(landingY, area)) return landingY;
        }

        return Double.NaN;
    }

    // looks for the lowest open space above the player that has a solid block below it to stand on
    private double findSpaceAbove(int x, int z) {
        int feetBlockY = Mth.floor(mc.player.getY());
        int startY = feetBlockY + 2; // first block above the player's body
        int highestY = Math.min(mc.level.getMaxY(), startY + maxDistance.get());
        int lowestFloorY = feetBlockY + 1;
        int highestFloorY = highestY - minHeight.get();
        LandingArea area = createLandingArea(x, z);

        for (int floorY = lowestFloorY; floorY <= highestFloorY; floorY++) {
            // a full block in the clearance space can never fit us, skip early
            if (hasFullCollision(x, floorY + 1, z) || hasFullCollision(x, floorY + 2, z)) continue;

            double landingY = landingYAt(x, floorY, z, area);
            if (Double.isNaN(landingY)) continue;
            if (landingY < startY) continue;
            if (isValidLanding(landingY, area)) return landingY;
        }

        return Double.NaN;
    }

    private record LandingArea(Entity self, double x, double z, double halfWidth, double height,
                               double localMinX, double localMaxX, double localMinZ, double localMaxZ) {}

    private LandingArea createLandingArea(int blockX, int blockZ) {
        Entity vehicle = mc.player.isPassenger() ? mc.player.getVehicle() : null;
        Entity self = vehicle != null ? vehicle : mc.player;
        AABB box = self.getBoundingBox();
        double halfWidth = box.getXsize() / 2.0;
        double px = center.get() ? blockX + 0.5 : self.getX();
        double pz = center.get() ? blockZ + 0.5 : self.getZ();

        return new LandingArea(
            self,
            px,
            pz,
            halfWidth,
            Math.max(box.getYsize(), minHeight.get()),
            px - halfWidth - blockX,
            px + halfWidth - blockX,
            pz - halfWidth - blockZ,
            pz + halfWidth - blockZ
        );
    }

    // fast check for a full cube that would definitely block the landing clearance
    private boolean hasFullCollision(int x, int y, int z) {
        if (y < mc.level.getMinY() || y > mc.level.getMaxY()) return false;

        mutablePos.set(x, y, z);
        BlockState state = mc.level.getBlockState(mutablePos);
        return state.isCollisionShapeFullBlock(mc.level, mutablePos);
    }

    // returns the height of the top of a landable floor that supports our footprint, or nan if the block is not landable
    private double landingYAt(int x, int floorY, int z, LandingArea area) {
        if (floorY < mc.level.getMinY() || floorY > mc.level.getMaxY()) return Double.NaN;

        mutablePos.set(x, floorY, z);
        BlockState floorState = mc.level.getBlockState(mutablePos);
        if (floorState.isAir()) return Double.NaN;

        VoxelShape floorShape = floorState.getCollisionShape(mc.level, mutablePos);
        if (floorShape.isEmpty()) return Double.NaN;

        // fences, walls and anything taller than a full block can't be landed on
        double floorTop = floorShape.max(Direction.Axis.Y);
        if (floorTop <= 0.0 || floorTop > 1.0) return Double.NaN;

        // the floor has to actually be under our footprint (a ladder on a wall is not a floor)
        AABB bounds = floorShape.bounds();
        if (area.localMaxX() <= bounds.minX || area.localMinX() >= bounds.maxX
            || area.localMaxZ() <= bounds.minZ || area.localMinZ() >= bounds.maxZ) return Double.NaN;

        AABB supportSlice = new AABB(
            area.localMinX(), floorTop - 1.0E-4, area.localMinZ(),
            area.localMaxX(), floorTop, area.localMaxZ()
        );
        if (!Shapes.joinIsNotEmpty(floorShape, Shapes.create(supportSlice), BooleanOp.AND)) return Double.NaN;

        return floorY + floorTop;
    }

    // checks if the spot we would land in is free of collisions, entities, and hazards.
    // passable blocks like vines, signs, water, ladders, and open doors only block us if they touch our bounding box.
    private boolean isValidLanding(double landingY, LandingArea area) {
        AABB landingBox = new AABB(
            area.x() - area.halfWidth(), landingY, area.z() - area.halfWidth(),
            area.x() + area.halfWidth(), landingY + area.height(), area.z() + area.halfWidth()
        );

        if (!mc.level.noCollision(area.self(), landingBox)) return false;

        // skip if an entity is in the way (the server rejects moving into entities)
        if (!mc.level.getEntities(area.self(), landingBox.deflate(1.0E-6), e -> e.isPushable() && e.canBeCollidedWith(area.self())).isEmpty()) {
            return false;
        }

        return !avoidHazards.get() || !hasHazard(landingBox);
    }

    // checks the blocks the player would occupy plus the floor block for lava and blocks that damage the player
    private boolean hasHazard(AABB box) {
        int minX = Mth.floor(box.minX);
        int maxX = Math.max(minX, Mth.floor(box.maxX - 1.0E-4));
        int minZ = Mth.floor(box.minZ);
        int maxZ = Math.max(minZ, Mth.floor(box.maxZ - 1.0E-4));
        int minY = Math.max(mc.level.getMinY(), Mth.floor(box.minY - 1.0E-4));
        int maxY = Math.min(mc.level.getMaxY(), Math.max(minY, Mth.floor(box.maxY - 1.0E-4)));

        for (int y = minY; y <= maxY; y++) {
            for (int z = minZ; z <= maxZ; z++) {
                for (int x = minX; x <= maxX; x++) {
                    mutablePos.set(x, y, z);
                    if (isHazardous(mc.level.getBlockState(mutablePos))) return true;
                }
            }
        }

        return false;
    }

    private boolean isHazardous(BlockState state) {
        if (state.getFluidState().is(FluidTags.LAVA)) return true;

        var block = state.getBlock();
        if (block instanceof BaseFireBlock) return true;
        if (block instanceof CampfireBlock) return state.getValue(CampfireBlock.LIT);
        if (block instanceof LavaCauldronBlock) return true;
        if (block instanceof MagmaBlock) return true;
        if (block instanceof CactusBlock) return true;
        if (block instanceof SweetBerryBushBlock) return true;
        if (block instanceof WitherRoseBlock) return true;
        if (block instanceof SpeleothemBlock) return true;
        if (block instanceof PowderSnowBlock) return true;

        return false;
    }

    // craftbukkit-family servers (paper, spigot, purpur, ...) allow the 10-blocks-per-packet trick, vanilla servers don't
    private boolean isCraftBukkitServer() {
        if (mc.getConnection() == null) return false;

        String brand = mc.getConnection().serverBrand();
        if (brand == null || brand.isEmpty()) return false;

        brand = brand.toLowerCase(Locale.ROOT);
        return brand.contains("paper") || brand.contains("purpur") || brand.contains("spigot") || brand.contains("bukkit")
            || brand.contains("pufferfish") || brand.contains("tuinity") || brand.contains("folia") || brand.contains("mohist")
            || brand.contains("arclight") || brand.contains("banner") || brand.contains("leaves") || brand.contains("gale");
    }
}
