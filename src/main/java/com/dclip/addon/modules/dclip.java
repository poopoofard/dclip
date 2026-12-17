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
    // Up to this distance a single jump works on both vanilla and CraftBukkit-family servers.
    // Vanilla allows at most 5 move packets per tick, which gives 10 * sqrt(5) = ~22.3 blocks.
    private static final double MAX_UNIVERSAL_JUMP = 22.0;
    // Each step of a multi-tick clip uses 5 move packets and stays inside the vanilla limit (10 * sqrt(5) blocks)
    private static final int STEP_PACKETS = 5;
    private static final double STEP_DISTANCE = 22.0;
    // 20 move packets per tick on CraftBukkit-family servers = 200 blocks
    private static final int MAX_PACKETS = 20;

    private static final int RESULT_TIMEOUT_TICKS = 20;
    private static final int RETRY_DELAY_TICKS = 2;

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

    private final BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();

    // Main thread state
    private boolean pending;
    private boolean pendingUp;
    private int pendingDelay;
    private int resultTicks;
    private int retriesLeft;
    private boolean suppressOwnPositionPackets;
    private boolean lastUp;
    private boolean lastUsedStepping;
    private Boolean forceStepping;
    private Boolean craftBukkitServer;

    // Multi-tick stepping state
    private boolean stepping;
    private double stepTargetY;
    private double stepX;
    private double stepZ;
    private double stepTotalDistance;

    // Shared with the network thread
    private volatile boolean awaitingResult;
    private volatile boolean setbackDetected;

    private final Scheduler scheduler = new Scheduler();

    public dclip() {
        super(Categories.Movement, "dclip", "vclips you down through the floor to the next cave or open space below. commands: .dclip (down), .uclip (up).");

        // Stays subscribed even while the module is disabled so the commands can queue a clip
        MeteorClient.EVENT_BUS.subscribe(scheduler);
    }

    @Override
    public void onActivate() {
        queue(false);
    }

    /**
     * Queues a clip for the start of the next client tick.
     *
     * @param up true to clip up, false to clip down
     */
    public void queue(boolean up) {
        pending = true;
        pendingUp = up;
        pendingDelay = 0;
        awaitingResult = false;
        setbackDetected = false;
        retriesLeft = retries.get();
        forceStepping = null;
    }

    private final class Scheduler {
        @EventHandler
        private void onTick(TickEvent.Pre event) {
            // Safety net in case the previous tick's ClientTickEnd was never sent (e.g. singleplayer pause)
            suppressOwnPositionPackets = false;

            // Handle a rejection the server sent in response to the clip
            if (setbackDetected) {
                setbackDetected = false;

                if (awaitingResult) {
                    awaitingResult = false;
                    stepping = false;

                    if (retriesLeft > 0) {
                        retriesLeft--;
                        warning("Server rejected the clip, retrying...");
                        pending = true;
                        pendingUp = lastUp;
                        pendingDelay = RETRY_DELAY_TICKS;
                        forceStepping = !lastUsedStepping;
                    } else {
                        error("Server rejected the clip and set you back. Your server may not allow clipping this far.");
                    }
                }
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

            // 26.3+ servers kick if a second packet with a position arrives before ClientTickEnd.
            // Our own clip packet was already sent before this flag was set, so cancel the client's own position packets for the rest of this tick.
            if (event.packet instanceof ServerboundMovePlayerPacket packet && packet.hasPosition()) {
                event.cancel();
            }
        }

        @EventHandler
        private void onReceive(PacketEvent.Receive event) {
            if (!awaitingResult) return;
            if (!(event.packet instanceof ClientboundPlayerPositionPacket)) return;

            // The server teleported us back, so the clip was rejected
            setbackDetected = true;
        }

        @EventHandler
        private void onGameLeft(GameLeftEvent event) {
            pending = false;
            stepping = false;
            awaitingResult = false;
            setbackDetected = false;
            suppressOwnPositionPackets = false;
            craftBukkitServer = null;
        }
    }

    // Performs the scan and starts the clip. Returns true if a clip was started.
    private boolean performClip(boolean up) {
        if (mc.player == null || mc.level == null) return false;

        int x = Mth.floor(mc.player.getX());
        int z = Mth.floor(mc.player.getZ());

        if (!mc.level.getChunkSource().hasChunk(x >> 4, z >> 4)) {
            error("You are in an unloaded chunk.");
            return false;
        }

        double landingY = findLandingSpace(x, z, up);

        if (Double.isNaN(landingY)) {
            error("No cave or open space found within %d blocks %s you.", maxDistance.get(), up ? "above" : "below");
            return false;
        }

        Entity vehicle = mc.player.isPassenger() ? mc.player.getVehicle() : null;
        double startX = vehicle != null ? vehicle.getX() : mc.player.getX();
        double startY = vehicle != null ? vehicle.getY() : mc.player.getY();
        double startZ = vehicle != null ? vehicle.getZ() : mc.player.getZ();
        double targetX = center.get() ? x + 0.5 : startX;
        double targetZ = center.get() ? z + 0.5 : startZ;
        double distance = Math.sqrt(Mth.square(targetX - startX) + Mth.square(landingY - startY) + Mth.square(targetZ - startZ));

        lastUp = up;
        lastUsedStepping = false;

        // Pure vertical clips can be split into multiple ticks of at most 22 blocks, which every server allows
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

    // Performs one tick of a multi-tick clip. Each step uses the vanilla limit of 5 move packets per tick (~22 blocks).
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

    private void vclipTo(double targetX, double targetY, double targetZ, Entity vehicle) {
        if (vehicle != null) {
            // Vehicle version
            int packetsRequired = packetsRequired(targetX - vehicle.getX(), targetY - vehicle.getY(), targetZ - vehicle.getZ());

            for (int packetNumber = 0; packetNumber < (packetsRequired - 1); packetNumber++) {
                mc.player.connection.send(ServerboundMoveVehiclePacket.fromEntity(vehicle));
            }

            vehicle.setPos(targetX, targetY, targetZ);
            mc.player.connection.send(ServerboundMoveVehiclePacket.fromEntity(vehicle));
        } else {
            // Player version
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

    // Picks the number of move packets that the distance needs on vanilla and CraftBukkit-family (Paper, Spigot, Purpur, ...) servers.
    // CraftBukkit-family allows 10 blocks per move packet sent in a tick (up to 20 packets = 200 blocks).
    // Vanilla allows at most 5 move packets per tick and 10 * sqrt(packets) blocks (so a single jump is limited to ~22.3 blocks).
    private static int packetsRequired(double dx, double dy, double dz) {
        double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);

        if (distance <= 10.0) return 1;

        if (distance <= MAX_UNIVERSAL_JUMP) {
            // Satisfies vanilla (100 * packets) and CraftBukkit-family ((10 * packets)^2)
            return Math.min(5, (int) Math.ceil(distance * distance / 100.0));
        }

        int packets = (int) Math.ceil(distance / 10.0);

        // Above 200 blocks this wouldn't work on CraftBukkit-family servers anyway, so just send a single packet
        return packets > MAX_PACKETS ? 1 : packets;
    }

    // Scans for the closest open space with a solid floor below (or above) the player.
    // Block states are fetched once per y level and reused for the clearance checks of neighboring floors.
    private double findLandingSpace(int x, int z, boolean up) {
        int feetBlockY = Mth.floor(mc.player.getY());
        int minH = minHeight.get();
        int maxD = maxDistance.get();
        int startFloorY;
        int endFloorY;
        int direction;
        int startY = feetBlockY + 2; // First block above the player's body

        if (up) {
            startFloorY = feetBlockY + 1;
            endFloorY = Math.min(mc.level.getMaxY(), startY + maxD) - minH;
            direction = 1;
        } else {
            startFloorY = feetBlockY - 1 - minH;
            endFloorY = Math.max(mc.level.getMinY(), feetBlockY - 2 - maxD);
            direction = -1;
        }

        if (direction > 0 ? startFloorY > endFloorY : startFloorY < endFloorY) return Double.NaN;

        LandingArea area = createLandingArea(x, z);
        BlockState above1 = stateAt(x, startFloorY + 1, z);
        BlockState above2 = stateAt(x, startFloorY + 2, z);

        for (int floorY = startFloorY; ; floorY += direction) {
            BlockState floorState = stateAt(x, floorY, z);

            // A full block in the clearance space can never fit us, skip early
            if (!isFullCollision(above1, x, floorY + 1, z) && !isFullCollision(above2, x, floorY + 2, z)) {
                double landingY = landingYAt(x, floorY, z, floorState, area);
                if (!Double.isNaN(landingY) && (!up || landingY >= startY) && isValidLanding(landingY, area)) {
                    return landingY;
                }
            }

            if (floorY == endFloorY) break;

            if (up) {
                above1 = above2;
                above2 = stateAt(x, floorY + 3, z);
            } else {
                above2 = above1;
                above1 = floorState;
            }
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

    private BlockState stateAt(int x, int y, int z) {
        if (y < mc.level.getMinY() || y > mc.level.getMaxY()) return null;

        mutablePos.set(x, y, z);
        return mc.level.getBlockState(mutablePos);
    }

    // Fast check for a full cube that would definitely block the landing clearance
    private boolean isFullCollision(BlockState state, int x, int y, int z) {
        if (state == null) return false;

        mutablePos.set(x, y, z);
        return state.isCollisionShapeFullBlock(mc.level, mutablePos);
    }

    // Returns the height of the top of a landable floor that supports our footprint, or NaN if the block is not landable
    private double landingYAt(int x, int floorY, int z, BlockState floorState, LandingArea area) {
        if (floorState == null) return Double.NaN;
        if (floorState.isAir()) return Double.NaN;

        mutablePos.set(x, floorY, z);
        VoxelShape floorShape = floorState.getCollisionShape(mc.level, mutablePos);
        if (floorShape.isEmpty()) return Double.NaN;

        // Fences, walls and anything taller than a full block can't be landed on
        double floorTop = floorShape.max(Direction.Axis.Y);
        if (floorTop <= 0.0 || floorTop > 1.0) return Double.NaN;

        // The floor has to actually be under our footprint (a ladder on a wall is not a floor)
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

    // Checks if the spot we would land in is free of collisions, entities, and hazards.
    // Passable blocks like vines, signs, water, ladders, and open doors only block us if they touch our bounding box.
    private boolean isValidLanding(double landingY, LandingArea area) {
        AABB landingBox = new AABB(
            area.x() - area.halfWidth(), landingY, area.z() - area.halfWidth(),
            area.x() + area.halfWidth(), landingY + area.height(), area.z() + area.halfWidth()
        );

        if (!mc.level.noCollision(area.self(), landingBox)) return false;
        if (avoidHazards.get() && hasHazard(landingBox)) return false;

        // Skip if an entity is in the way (the server rejects moving into entities)
        return mc.level.getEntities(area.self(), landingBox.deflate(1.0E-6), e -> e.isPushable() && e.canBeCollidedWith(area.self())).isEmpty();
    }

    // Checks the blocks the player would occupy plus the floor block for lava and blocks that damage the player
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
                    BlockState state = mc.level.getBlockState(mutablePos);
                    if (state.isAir()) continue;
                    if (isHazardous(state)) return true;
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

    // CraftBukkit-family servers (Paper, Spigot, Purpur, ...) allow the 10-blocks-per-packet trick, vanilla servers don't
    private boolean isCraftBukkitServer() {
        Boolean cached = craftBukkitServer;
        if (cached != null) return cached;
        if (mc.getConnection() == null) return false;

        String brand = mc.getConnection().serverBrand();
        if (brand == null || brand.isEmpty()) return false;

        brand = brand.toLowerCase(Locale.ROOT);
        boolean result = brand.contains("paper") || brand.contains("purpur") || brand.contains("spigot") || brand.contains("bukkit")
            || brand.contains("pufferfish") || brand.contains("tuinity") || brand.contains("folia") || brand.contains("mohist")
            || brand.contains("arclight") || brand.contains("banner") || brand.contains("leaves") || brand.contains("gale");
        craftBukkitServer = result;
        return result;
    }
}
