package com.dclip.addon.modules;

import com.dclip.addon.clip.ClipPlanner;
import meteordevelopment.meteorclient.MeteorClient;
import meteordevelopment.meteorclient.events.game.GameLeftEvent;
import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.mixininterface.IServerboundMovePlayerPacket;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Categories;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.player.PlayerUtils;
import meteordevelopment.meteorclient.utils.world.TickRate;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundMoveVehiclePacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ServerboundClientTickEndPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.level.Level;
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
import java.util.function.DoublePredicate;

public class dclip extends Module {
    private static final int OWN_PACKET_TAG = 1337;
    private static final int VERIFY_BASE_TICKS = 20;
    private static final int VERIFY_MAX_TICKS = 60;
    private static final int RETRY_DELAY_TICKS = 2;
    private static final double NUDGE_UP = 0.05;
    // Paper lets several vehicle hops share one server tick. Three hops after 13 fillers stay inside both its
    // distance limit (20 blocks per packet) and its packet allowance (20, minus one per moving packet).
    private static final int VEHICLE_BURST_HOPS = 3;
    private static final int VEHICLE_BURST_FILLERS = 13;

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
        .description("Centers you in the block before clipping when the horizontal move is collision free at your current height.")
        .defaultValue(false)
        .build()
    );

    private final Setting<Integer> retries = sgGeneral.add(new IntSetting.Builder()
        .name("retries")
        .description("How many times to retry after the server rejects a clip and sets you back. Default 3, range 0 to 10.")
        .defaultValue(3)
        .range(0, 10)
        .sliderRange(0, 10)
        .build()
    );

    private final BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();

    private enum State {
        IDLE,
        SETTLE,
        HOLD,
        RETRY_WAIT,
        VERIFY
    }

    private record RoutePlan(ClipPlanner.Profile profile, double[] route, double landingY,
                             double targetX, double targetZ, double directDistance) {}

    private State state = State.IDLE;
    private boolean queued;
    private boolean queuedUp;

    private ResourceKey<Level> dimensionKey;
    private Entity activeVehicle;
    private volatile boolean vehicleMode;
    private boolean lastUp;

    private boolean hasLanding;
    private double landingY;
    private int landingBlockX;
    private int landingBlockZ;
    private ClipPlanner.Profile attemptProfile;
    private double[] route;
    private int routeIndex;
    private double targetX;
    private double targetZ;
    private double clipDistance;
    private int retriesLeft;
    private int consecutiveCraftBukkitFailures;
    // Not cleared by resetState: stays latched for the rest of this server session
    private boolean legacyRejected;

    private boolean holding;
    private boolean suppressRestOfTick;
    private boolean sendingOwnPacket;
    private double holdX;
    private double holdY;
    private double holdZ;
    private int gapRemaining;
    private int retryDelay;
    private int verifyTicks;

    // Shared with the network thread
    private volatile boolean setbackArmed;
    private volatile boolean setbackDetected;

    // Landing scan state
    private boolean searchFoundLanding;
    private double searchNearestDistance;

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

    @Override
    public void onDeactivate() {
        if (state != State.IDLE || queued) resetState();
    }

    /**
     * Queues a clip for the start of the next client tick.
     *
     * @param up true to clip up, false to clip down
     */
    public void queue(boolean up) {
        resetState();
        queued = true;
        queuedUp = up;
    }

    private void resetState() {
        queued = false;
        state = State.IDLE;
        dimensionKey = null;
        activeVehicle = null;
        vehicleMode = false;
        hasLanding = false;
        landingY = 0;
        landingBlockX = 0;
        landingBlockZ = 0;
        attemptProfile = null;
        route = null;
        routeIndex = 0;
        targetX = 0;
        targetZ = 0;
        clipDistance = 0;
        retriesLeft = 0;
        consecutiveCraftBukkitFailures = 0;
        holding = false;
        suppressRestOfTick = false;
        sendingOwnPacket = false;
        holdX = 0;
        holdY = 0;
        holdZ = 0;
        gapRemaining = 0;
        retryDelay = 0;
        verifyTicks = 0;
        setbackArmed = false;
        setbackDetected = false;
        searchFoundLanding = false;
        searchNearestDistance = 0;
    }

    private final class Scheduler {
        @EventHandler
        private void onTick(TickEvent.Pre event) {
            // Safety net in case the previous tick's ClientTickEnd was never sent
            suppressRestOfTick = false;

            if (mc.player == null || mc.level == null) {
                if (state != State.IDLE || queued) resetState();
                return;
            }

            if (state == State.IDLE && queued) {
                queued = false;
                startOperation(queuedUp);
            }

            if (state == State.IDLE) return;

            String abortReason = abortReason();
            if (abortReason != null) {
                abortOperation(abortReason);
                return;
            }

            if (setbackDetected) {
                setbackDetected = false;
                if (setbackArmed) {
                    handleSetback();
                    return;
                }
            }

            switch (state) {
                case SETTLE -> tickSettle();
                case HOLD -> tickHold();
                case RETRY_WAIT -> tickRetryWait();
                case VERIFY -> tickVerify();
                default -> {}
            }
        }

        @EventHandler
        private void onSend(PacketEvent.Send event) {
            if (sendingOwnPacket) return;

            if (event.packet instanceof ServerboundClientTickEndPacket) {
                suppressRestOfTick = false;
                return;
            }

            if (suppressRestOfTick && event.packet instanceof ServerboundMovePlayerPacket packet && packet.hasPosition()) {
                event.cancel();
                return;
            }

            if (holding && (event.packet instanceof ServerboundMovePlayerPacket || event.packet instanceof ServerboundMoveVehiclePacket)) {
                event.cancel();
            }
        }

        @EventHandler
        private void onReceive(PacketEvent.Receive event) {
            if (!setbackArmed) return;

            if (vehicleMode) {
                if (event.packet instanceof ClientboundMoveVehiclePacket) setbackDetected = true;
            } else if (event.packet instanceof ClientboundPlayerPositionPacket) {
                setbackDetected = true;
            }
        }

        @EventHandler
        private void onGameLeft(GameLeftEvent event) {
            legacyRejected = false;
            resetState();
        }
    }

    private void startOperation(boolean up) {
        lastUp = up;
        dimensionKey = mc.level.dimension();
        activeVehicle = currentVehicle();
        vehicleMode = activeVehicle != null;
        retriesLeft = retries.get();
        consecutiveCraftBukkitFailures = 0;
        hasLanding = false;
        attemptProfile = null;
        route = null;
        routeIndex = 0;
        clipDistance = 0;
        setbackArmed = false;
        setbackDetected = false;
        suppressRestOfTick = false;
        enterSettle();
    }

    private void enterSettle() {
        Entity self = selfEntity();
        if (self == null) return;

        holdX = self.getX();
        holdY = self.getY();
        holdZ = self.getZ();
        state = State.SETTLE;
        holding = true;
        gapRemaining = settleGapTicks();
        holdEntity(holdX, holdY, holdZ);
    }

    private int settleGapTicks() {
        float tps = TickRate.INSTANCE.getTickRate();
        if (!(tps > 0.0F)) tps = 20.0F;

        int ticks = (int) Math.ceil(20.0 / tps) + 1;
        return Math.max(2, Math.min(10, ticks));
    }

    private void tickSettle() {
        Entity self = selfEntity();
        if (self == null) {
            resetState();
            return;
        }

        holdEntity(holdX, holdY, holdZ);
        if (gapRemaining > 0) {
            gapRemaining--;
            return;
        }

        boolean planned = hasLanding ? replanToOriginal() : findLandingAndPlan();
        if (!planned) return;

        if (route == null || routeIndex >= route.length) {
            fail("No clip route found.");
            return;
        }

        if (sendHop(route[routeIndex])) routeIndex++;
    }

    private void tickHold() {
        Entity self = selfEntity();
        if (self == null) {
            resetState();
            return;
        }

        holdEntity(holdX, holdY, holdZ);
        if (gapRemaining > 0) {
            gapRemaining--;
            return;
        }

        if (route == null) {
            fail("No clip route found.");
            return;
        }

        if (routeIndex < route.length) {
            if (sendHop(route[routeIndex])) routeIndex++;
            return;
        }

        if (vehicleMode) {
            beginVerify();
        } else {
            nudgeAndBeginVerify();
        }
    }

    private void tickRetryWait() {
        if (--retryDelay <= 0) {
            enterSettle();
            if (state == State.SETTLE) tickSettle();
        }
    }

    private void tickVerify() {
        if (verifyTicks > 0) {
            verifyTicks--;
            if (verifyTicks > 0) return;
        }

        succeed();
    }

    private void handleSetback() {
        holding = false;
        suppressRestOfTick = false;

        if (attemptProfile == ClipPlanner.Profile.CRAFTBUKKIT_LEGACY) {
            legacyRejected = true;
            fail("This server allows about 50 blocks per hop on foot. Sit in a boat to clip any distance.");
            return;
        }

        boolean resync = state == State.RETRY_WAIT || (state == State.SETTLE && hasLanding);
        if (resync) {
            state = State.RETRY_WAIT;
            retryDelay = RETRY_DELAY_TICKS;
            return;
        }

        if (attemptProfile != ClipPlanner.Profile.UNIVERSAL) {
            consecutiveCraftBukkitFailures++;
        } else {
            consecutiveCraftBukkitFailures = 0;
        }

        if (retriesLeft > 0) {
            retriesLeft--;
            warning("Server rejected the clip, retrying...");
            state = State.RETRY_WAIT;
            retryDelay = RETRY_DELAY_TICKS;
        } else {
            fail("Server rejected the clip and set you back. Your server may not allow clipping this far.");
        }
    }

    private void abortOperation(String reason) {
        resetState();
        if (!"disconnected".equals(reason)) warning("Clip aborted: %s.", reason);
        if (isActive()) disable();
    }

    private String abortReason() {
        if (mc.player == null || mc.level == null || mc.getConnection() == null || mc.getConnection().getConnection() == null) {
            return "disconnected";
        }
        if (mc.player.isDeadOrDying() || !mc.player.isAlive()) return "you died";
        if (mc.player.isSleeping()) return "you are sleeping";
        if (dimensionKey != null && !dimensionKey.equals(mc.level.dimension())) return "dimension changed";

        Entity current = currentVehicle();
        if (vehicleMode) {
            if (current != activeVehicle || activeVehicle == null || activeVehicle.isRemoved()) return "vehicle changed";
        } else if (current != null) {
            return "vehicle changed";
        }

        return null;
    }

    private void fail(String message, Object... args) {
        error(message, args);
        resetState();
        if (isActive()) disable();
    }

    private void succeed() {
        info("Clipped (highlight)%.1f(default) blocks %s to Y (highlight)%d(default).", clipDistance, lastUp ? "up" : "down", Mth.floor(landingY));
        resetState();
        if (isActive()) disable();
    }

    private Entity selfEntity() {
        if (mc.player == null) return null;
        return activeVehicle != null ? activeVehicle : mc.player;
    }

    private Entity currentVehicle() {
        if (mc.player == null || !mc.player.isPassenger()) return null;
        Entity root = mc.player.getRootVehicle();
        if (root != null && root != mc.player) return root;
        return mc.player.getVehicle();
    }

    private void holdEntity(double x, double y, double z) {
        Entity self = selfEntity();
        if (self == null) return;

        self.setPos(x, y, z);
        self.setDeltaMovement(Vec3.ZERO);
    }

    private Connection connection() {
        return mc.getConnection() == null ? null : mc.getConnection().getConnection();
    }

    private void sendOwn(Connection connection, Packet<?> packet, boolean flush) {
        boolean previous = sendingOwnPacket;
        sendingOwnPacket = true;
        try {
            connection.send(packet, null, flush);
        } finally {
            sendingOwnPacket = previous;
        }
    }

    private static void tagOwn(ServerboundMovePlayerPacket packet) {
        ((IServerboundMovePlayerPacket) packet).meteor$setTag(OWN_PACKET_TAG);
    }

    private boolean sendHop(double hopY) {
        Entity self = selfEntity();
        Connection connection = connection();
        if (self == null || mc.player == null || connection == null) {
            resetState();
            return false;
        }

        double distance = directDistance(self.getX(), self.getY(), self.getZ(), targetX, hopY, targetZ);
        setbackArmed = true;

        if (!vehicleMode) {
            int packets = Math.max(1, ClipPlanner.packetsFor(attemptProfile, false, distance));

            for (int i = 0; i < packets - 1; i++) {
                ServerboundMovePlayerPacket.StatusOnly filler =
                    new ServerboundMovePlayerPacket.StatusOnly(false, mc.player.horizontalCollision);
                tagOwn(filler);
                sendOwn(connection, filler, false);
            }

            mc.player.setPos(targetX, hopY, targetZ);
            mc.player.setDeltaMovement(Vec3.ZERO);
            mc.player.resetFallDistance();

            ServerboundMovePlayerPacket.Pos position =
                new ServerboundMovePlayerPacket.Pos(targetX, hopY, targetZ, false, mc.player.horizontalCollision);
            tagOwn(position);
            sendOwn(connection, position, true);
        } else {
            if (activeVehicle == null || activeVehicle.isRemoved()) {
                resetState();
                return false;
            }

            int lastHop = attemptProfile == ClipPlanner.Profile.UNIVERSAL
                ? routeIndex : Math.min(route.length, routeIndex + VEHICLE_BURST_HOPS) - 1;
            int packets = lastHop > routeIndex
                ? VEHICLE_BURST_FILLERS + 1 : Math.max(1, ClipPlanner.packetsFor(attemptProfile, true, distance));

            for (int i = 0; i < packets - 1; i++) {
                sendOwn(connection, ServerboundMoveVehiclePacket.fromEntity(activeVehicle), false);
            }

            activeVehicle.setPos(targetX, hopY, targetZ);
            activeVehicle.setDeltaMovement(Vec3.ZERO);
            sendOwn(connection, ServerboundMoveVehiclePacket.fromEntity(activeVehicle), routeIndex == lastHop);

            while (routeIndex < lastHop) {
                hopY = route[++routeIndex];
                activeVehicle.setPos(targetX, hopY, targetZ);
                sendOwn(connection, ServerboundMoveVehiclePacket.fromEntity(activeVehicle), routeIndex == lastHop);
            }
        }

        holdX = targetX;
        holdY = hopY;
        holdZ = targetZ;
        state = State.HOLD;
        holding = true;
        gapRemaining = settleGapTicks();
        return true;
    }

    private void nudgeAndBeginVerify() {
        if (mc.player == null) {
            resetState();
            return;
        }

        Connection connection = connection();
        if (connection == null) {
            resetState();
            return;
        }

        double nudgeY = holdY + NUDGE_UP;
        ServerboundMovePlayerPacket.PosRot nudge = new ServerboundMovePlayerPacket.PosRot(
            holdX, nudgeY, holdZ,
            mc.player.getYRot(), mc.player.getXRot(),
            false, mc.player.horizontalCollision
        );
        tagOwn(nudge);
        sendOwn(connection, nudge, true);

        mc.player.setPos(holdX, nudgeY, holdZ);
        mc.player.setDeltaMovement(Vec3.ZERO);
        mc.player.resetFallDistance();

        holding = false;
        suppressRestOfTick = true;
        state = State.VERIFY;
        verifyTicks = verifyTimeoutTicks();
    }

    private void beginVerify() {
        holding = false;
        suppressRestOfTick = false;
        state = State.VERIFY;
        verifyTicks = verifyTimeoutTicks();
    }

    private int verifyTimeoutTicks() {
        int pingTicks = (int) Math.ceil(Math.max(0, PlayerUtils.getPing()) / 50.0);
        return Math.min(VERIFY_MAX_TICKS, VERIFY_BASE_TICKS + pingTicks);
    }

    private String boatHint() {
        return isCraftBukkitServer() && !vehicleMode ? " Sit in a boat to clip any distance." : "";
    }

    private double hopLimit() {
        ClipPlanner.Profile profile;
        if (!isCraftBukkitServer()) {
            profile = ClipPlanner.Profile.UNIVERSAL;
        } else if (legacyRejected) {
            profile = ClipPlanner.Profile.CRAFTBUKKIT;
        } else {
            profile = ClipPlanner.Profile.CRAFTBUKKIT_LEGACY;
        }
        return ClipPlanner.maxHop(profile, vehicleMode);
    }

    private boolean findLandingAndPlan() {
        Entity self = selfEntity();
        if (self == null) return false;

        double startX = self.getX();
        double startY = self.getY();
        double startZ = self.getZ();
        int blockX = Mth.floor(startX);
        int blockZ = Mth.floor(startZ);

        if (!mc.level.getChunkSource().hasChunk(blockX >> 4, blockZ >> 4)) {
            fail("You are in an unloaded chunk.");
            return false;
        }

        double tx = startX;
        double tz = startZ;
        if (center.get() && isHorizontalMoveFree(self, blockX + 0.5, blockZ + 0.5)) {
            tx = blockX + 0.5;
            tz = blockZ + 0.5;
        }

        DoublePredicate fits = fitsPredicate(self, tx, tz);
        LandingArea area = createLandingArea(self, blockX, blockZ, tx, tz);
        searchFoundLanding = false;
        searchNearestDistance = Double.MAX_VALUE;

        RoutePlan plan = lastUp
            ? findSpaceAbove(blockX, blockZ, startX, startY, startZ, tx, tz, fits, area)
            : findSpaceBelow(blockX, blockZ, startX, startY, startZ, tx, tz, fits, area);

        if (plan == null) {
            if (searchFoundLanding) {
                fail("No clip route found: nearest landing is (highlight)%.1f(default) blocks away (this server allows about %.0f per hop and there are no gaps to stop in).%s", searchNearestDistance, hopLimit(), boatHint());
            } else {
                fail("No cave or open space found within %d blocks %s you.", maxDistance.get(), lastUp ? "above" : "below");
            }
            return false;
        }

        // Living mounts pass their fall damage on to the rider, boats take none
        if (activeVehicle instanceof LivingEntity && !lastUp) {
            double damage = startY - plan.landingY() - mc.player.getAttributeValue(Attributes.SAFE_FALL_DISTANCE);
            if (damage >= mc.player.getHealth() - 1.0F) {
                fail("Clipping (highlight)%.1f(default) blocks down on this mount would kill you. Use a boat or dismount.", plan.directDistance());
                return false;
            }
        }

        hasLanding = true;
        landingY = plan.landingY();
        landingBlockX = blockX;
        landingBlockZ = blockZ;
        attemptProfile = plan.profile();
        route = plan.route();
        routeIndex = 0;
        targetX = plan.targetX();
        targetZ = plan.targetZ();
        clipDistance = plan.directDistance();
        return true;
    }

    private boolean replanToOriginal() {
        Entity self = selfEntity();
        if (self == null) return false;

        double startX = self.getX();
        double startY = self.getY();
        double startZ = self.getZ();
        double tx = startX;
        double tz = startZ;

        if (center.get() && isHorizontalMoveFree(self, landingBlockX + 0.5, landingBlockZ + 0.5)) {
            tx = landingBlockX + 0.5;
            tz = landingBlockZ + 0.5;
        }

        DoublePredicate fits = fitsPredicate(self, tx, tz);
        if (!fits.test(landingY)) {
            fail("The landing spot is blocked now.");
            return false;
        }

        boolean forceUniversal = consecutiveCraftBukkitFailures >= 2;
        RoutePlan plan = tryPlanLanding(startX, startY, startZ, tx, tz, landingY, fits, forceUniversal);
        if (plan == null) {
            double distance = directDistance(startX, startY, startZ, tx, landingY, tz);
            fail("No clip route found: landing is (highlight)%.1f(default) blocks away (this server allows about %.0f per hop and there are no gaps to stop in).%s", distance, hopLimit(), boatHint());
            return false;
        }

        attemptProfile = plan.profile();
        route = plan.route();
        routeIndex = 0;
        targetX = plan.targetX();
        targetZ = plan.targetZ();
        return true;
    }

    private RoutePlan findSpaceBelow(int x, int z, double startX, double startY, double startZ,
                                     double targetX, double targetZ, DoublePredicate fits, LandingArea area) {
        int feetBlockY = Mth.floor(startY);
        int highestFloorY = feetBlockY - 1 - minHeight.get();
        int lowestFloorY = Math.max(mc.level.getMinY(), feetBlockY - 2 - maxDistance.get());

        for (int floorY = highestFloorY; floorY >= lowestFloorY; floorY--) {
            if (startY - (floorY + 1.0) > maxDistance.get()) break;
            if (hasFullCollision(x, floorY + 1, z) || hasFullCollision(x, floorY + 2, z)) continue;

            double landingY = landingYAt(x, floorY, z, area);
            if (Double.isNaN(landingY)) continue;
            if (!isValidLanding(landingY, area)) continue;
            if (!fits.test(landingY)) continue;

            RoutePlan plan = tryCandidateLanding(startX, startY, startZ, targetX, targetZ, landingY, fits);
            if (plan != null) return plan;
        }

        return null;
    }

    private RoutePlan findSpaceAbove(int x, int z, double startX, double startY, double startZ,
                                     double targetX, double targetZ, DoublePredicate fits, LandingArea area) {
        int feetBlockY = Mth.floor(startY);
        int minimumLandingY = feetBlockY + 2;
        int highestY = Math.min(mc.level.getMaxY(), Mth.floor(startY + maxDistance.get()));
        int lowestFloorY = feetBlockY + 1;
        int highestFloorY = highestY - minHeight.get();

        for (int floorY = lowestFloorY; floorY <= highestFloorY; floorY++) {
            if (floorY + 1.0 - startY > maxDistance.get()) break;
            if (hasFullCollision(x, floorY + 1, z) || hasFullCollision(x, floorY + 2, z)) continue;

            double landingY = landingYAt(x, floorY, z, area);
            if (Double.isNaN(landingY)) continue;
            if (landingY < minimumLandingY) continue;
            if (!isValidLanding(landingY, area)) continue;
            if (!fits.test(landingY)) continue;

            RoutePlan plan = tryCandidateLanding(startX, startY, startZ, targetX, targetZ, landingY, fits);
            if (plan != null) return plan;
        }

        return null;
    }

    private RoutePlan tryCandidateLanding(double startX, double startY, double startZ,
                                          double targetX, double targetZ, double landingY, DoublePredicate fits) {
        double distance = directDistance(startX, startY, startZ, targetX, landingY, targetZ);
        if (!searchFoundLanding || distance < searchNearestDistance) {
            searchFoundLanding = true;
            searchNearestDistance = distance;
        }
        return tryPlanLanding(startX, startY, startZ, targetX, targetZ, landingY, fits, false);
    }

    private RoutePlan tryPlanLanding(double startX, double startY, double startZ,
                                     double targetX, double targetZ, double landingY,
                                     DoublePredicate fits, boolean forceUniversal) {
        double direct = directDistance(startX, startY, startZ, targetX, landingY, targetZ);

        if (!isCraftBukkitServer()) {
            return makeRoutePlan(ClipPlanner.Profile.UNIVERSAL, startX, startY, startZ, targetX, targetZ, landingY, fits, direct);
        }

        boolean tryUniversal = forceUniversal
            || direct <= ClipPlanner.maxHop(ClipPlanner.Profile.UNIVERSAL, vehicleMode);
        if (tryUniversal) {
            RoutePlan plan = makeRoutePlan(ClipPlanner.Profile.UNIVERSAL, startX, startY, startZ, targetX, targetZ, landingY, fits, direct);
            if (plan != null) return plan;
        }

        RoutePlan plan = makeRoutePlan(ClipPlanner.Profile.CRAFTBUKKIT, startX, startY, startZ, targetX, targetZ, landingY, fits, direct);
        if (plan != null || legacyRejected) return plan;

        return makeRoutePlan(ClipPlanner.Profile.CRAFTBUKKIT_LEGACY, startX, startY, startZ, targetX, targetZ, landingY, fits, direct);
    }

    private RoutePlan makeRoutePlan(ClipPlanner.Profile profile,
                                    double startX, double startY, double startZ,
                                    double targetX, double targetZ, double landingY,
                                    DoublePredicate fits, double directDistance) {
        double maxHop = ClipPlanner.maxHop(profile, vehicleMode);
        if (!(maxHop > 0.0)) return null;

        double hx = targetX - startX;
        double hz = targetZ - startZ;
        double horizontal = Math.sqrt(hx * hx + hz * hz);
        if (horizontal >= maxHop) return null;

        double maxVerticalHop = Math.sqrt(Math.max(0.0, maxHop * maxHop - horizontal * horizontal));
        // Paper checks where a vehicle got stopped instead of where it is going, so it may pass through solid stops
        boolean solidStops = vehicleMode && profile != ClipPlanner.Profile.UNIVERSAL;
        double[] route = ClipPlanner.planRoute(startY, landingY, maxVerticalHop, solidStops ? y -> true : fits);
        if (route == null || route.length == 0) return null;

        return new RoutePlan(profile, route, landingY, targetX, targetZ, directDistance);
    }

    private DoublePredicate fitsPredicate(Entity self, double targetX, double targetZ) {
        return y -> fitsAt(self, targetX, y, targetZ);
    }

    private boolean fitsAt(Entity self, double x, double y, double z) {
        if (!Double.isFinite(y)) return false;

        AABB box = self.getBoundingBox().move(x - self.getX(), y - self.getY(), z - self.getZ());
        if (box.minY < mc.level.getMinY() || box.maxY > mc.level.getMaxY() + 1.0) return false;
        if (!mc.level.noCollision(self, box)) return false;

        return !avoidHazards.get() || !hasHazard(box);
    }

    private boolean isHorizontalMoveFree(Entity self, double targetX, double targetZ) {
        double dx = targetX - self.getX();
        double dz = targetZ - self.getZ();
        if (dx == 0.0 && dz == 0.0) return true;

        AABB swept = self.getBoundingBox().expandTowards(dx, 0.0, dz);
        return mc.level.noCollision(self, swept);
    }

    private static double directDistance(double x1, double y1, double z1, double x2, double y2, double z2) {
        double dx = x2 - x1;
        double dy = y2 - y1;
        double dz = z2 - z1;
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    private record LandingArea(Entity self, double x, double z, double halfWidth, double height,
                               double localMinX, double localMaxX, double localMinZ, double localMaxZ) {}

    private LandingArea createLandingArea(Entity self, int blockX, int blockZ, double targetX, double targetZ) {
        AABB box = self.getBoundingBox();
        double halfWidth = box.getXsize() / 2.0;

        return new LandingArea(
            self,
            targetX,
            targetZ,
            halfWidth,
            Math.max(box.getYsize(), minHeight.get()),
            targetX - halfWidth - blockX,
            targetX + halfWidth - blockX,
            targetZ - halfWidth - blockZ,
            targetZ + halfWidth - blockZ
        );
    }

    // Fast check for a full cube that would definitely block the landing clearance
    private boolean hasFullCollision(int x, int y, int z) {
        if (y < mc.level.getMinY() || y > mc.level.getMaxY()) return false;

        mutablePos.set(x, y, z);
        BlockState state = mc.level.getBlockState(mutablePos);
        return state.isCollisionShapeFullBlock(mc.level, mutablePos);
    }

    // Returns the height of the top of a landable floor that supports our footprint, or NaN if the block is not landable
    private double landingYAt(int x, int floorY, int z, LandingArea area) {
        if (floorY < mc.level.getMinY() || floorY > mc.level.getMaxY()) return Double.NaN;

        mutablePos.set(x, floorY, z);
        BlockState floorState = mc.level.getBlockState(mutablePos);
        if (floorState.isAir()) return Double.NaN;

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

        // Skip if an entity is in the way (the server rejects moving into entities)
        if (!mc.level.getEntities(area.self(), landingBox.deflate(1.0E-6), e -> e.isPushable() && e.canBeCollidedWith(area.self())).isEmpty()) {
            return false;
        }

        return !avoidHazards.get() || !hasHazard(landingBox);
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

    // CraftBukkit-family servers (Paper, Spigot, Purpur, ...) allow the 10-blocks-per-packet trick, vanilla servers don't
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
