package org.mtr.render;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.player.RemotePlayer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.mtr.MTR;
import org.mtr.client.*;
import org.mtr.client.AiPassengerEntity;
import org.mtr.client.AiPassengerEntityManager;
import org.mtr.config.Config;
import org.mtr.core.data.Passenger;
import org.mtr.core.data.Vehicle;
import org.mtr.core.data.VehicleCar;
import org.mtr.core.tool.Utilities;
import org.mtr.core.tool.Vector;
import org.mtr.data.IGui;
import org.mtr.data.VehicleExtension;
import org.mtr.item.ItemDriverKey;
import org.mtr.libraries.it.unimi.dsi.fastutil.ints.IntObjectImmutablePair;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectBooleanImmutablePair;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectObjectImmutablePair;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import org.mtr.resource.VehicleResource;
import org.mtr.resource.VehicleResourceCache;
import org.mtr.servlet.ResourcePackCreatorOperationServlet;
import org.mtr.tool.CullingHelper;
import org.mtr.tool.Drawing;
import org.mtr.tool.GuiHelper;
import org.mtr.tool.Interpolation;
import org.mtr.tool.VehicleCollisions;

import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

public final class RenderVehicles {

        /**
         * Render-side interpolation state per riding player / AI passenger, keyed by UUID for
         * O(1) lookup: the previous linear list was scanned once per rendered rider per frame
         * (quadratic with a busy platform crowd) and never pruned — it is now a map, pruned
         * whenever the dynamic vehicle snapshot arrives (see PacketUpdateDynamicData).
         */
        public static final Object2ObjectOpenHashMap<UUID, RidingPlayerInterpolation> RIDING_PLAYER_INTERPOLATIONS = new Object2ObjectOpenHashMap<>();
        private static final ObjectOpenHashSet<String> LOGGED_VEHICLE_FAILURES = new ObjectOpenHashSet<>();
        private static long lastInterpolationPruneMillis;

        /**
         * Collision boxes are dimension-keyed, but a same-dimension rejoin would otherwise
         * resurrect the previous world's train walls — cleared whenever the level instance
         * changes, exactly like the passenger collision registry.
         */
        @org.jspecify.annotations.Nullable
        private static ClientLevel cachedCollisionLevel;

        public static void render(long millisElapsed, Vec3 cameraShakeOffset) {
                final Minecraft minecraftClient = Minecraft.getInstance();
                final ClientLevel clientWorld = minecraftClient.level;
                final LocalPlayer clientPlayerEntity = minecraftClient.player;
                if (clientWorld == null || clientPlayerEntity == null) {
                        return;
                }
                AiPassengerEntityManager.startFrame(clientWorld);

                final double renderDistance = minecraftClient.levelRenderer.getLastViewDistance() * 16;
                final Vec3 cameraPosition = minecraftClient.gameRenderer.getMainCamera().getPosition();
                final long nowMillis = System.currentTimeMillis();
                if (nowMillis - lastInterpolationPruneMillis >= 1000) {
                        lastInterpolationPruneMillis = nowMillis;
                        pruneRidingPlayerInterpolations(30_000);
                }

                // When riding a moving vehicle, the client movement is always out of sync with the vehicle rendering. This produces annoying shaking effects.
                // Offsets are used to render the vehicle with respect to the player position rather than the absolute world position, eliminating shaking.

                final boolean canRide = !clientPlayerEntity.isSpectator();

                // Set while the local player is riding any vehicle — the riding system owns the
                // player's movement, so train collision boxes and the knockback check are both
                // skipped. Resolved before the loop: deciding it per iterated vehicle used to let
                // the vehicles iterated before the ridden one register their boxes, which depended
                // on the map's iteration order. A key-boarding later in the loop still sets it.
                final boolean[] ridingAnyVehicle = {VehicleRidingMovement.isRidingAnything()};

                if (clientWorld != cachedCollisionLevel) {
                        clear();
                        cachedCollisionLevel = clientWorld;
                }

                // Iterate all vehicles that the client knows about. Each vehicle is isolated: a
                // throwing per-car callback used to abort the rest of the vehicle list (and skip
                // VehicleCollisions.endFrame, leaving stale invisible walls).
                MinecraftClientData.getInstance().vehicles.forEach(vehicle -> {
                try {
                        // Riding check first (cheap) — the vehicle the player is riding must never be
                        // distance-skipped below, and its collision boxes are removed so the rider walks
                        // freely inside the car.
                        final IntObjectImmutablePair<ObjectObjectImmutablePair<@Nullable Vec3, @Nullable Double>> ridingVehicleCarNumberAndOffset = VehicleRidingMovement.getRidingVehicleCarNumberAndOffset(vehicle.getId());
                        if (ridingVehicleCarNumberAndOffset != null) {
                                ridingAnyVehicle[0] = true;
                                VehicleCollisions.removeVehicle(vehicle.getId());
                        }

                        // Whole-vehicle distance early-out (docs/PERFORMANCE.md §3.7). The smoothed
                        // bogie build below is one path interpolation per bogie of the whole consist,
                        // and it used to run for every vehicle the client knows about — before any
                        // per-car distance check engaged. One head-position interpolation is enough
                        // to prove the entire consist is beyond the render distance: every car point
                        // is at most the consist length (along the path) from the head, so its
                        // Manhattan distance to the camera is within 2x the consist length of the
                        // head's (2 > sqrt(3), the axis-aligned worst case). Out-of-range vehicles
                        // contribute no drawing (already culled per car), no sounds (inaudible far
                        // beyond 16 blocks) and no collision boxes (registered within 128 blocks
                        // only) — skipping them is invisible.
                        final Vehicle.PositionAndTiltAngle headPosition = vehicle.getHeadPositionAndTiltAngle();
                        if (ridingVehicleCarNumberAndOffset == null && headPosition != null) {
                                final double headDistanceFromCamera = Math.abs(headPosition.position().x() - cameraPosition.x) + Math.abs(headPosition.position().y() - cameraPosition.y) + Math.abs(headPosition.position().z() - cameraPosition.z);
                                if (headDistanceFromCamera > renderDistance + vehicle.vehicleExtraData.getTotalVehicleLength() * 2) {
                                        return;
                                }
                        }

                        // Hoisted from the per-car loop: the held key and this vehicle's boarding
                        // permission do not change between cars, and querying the player's hands
                        // for every car of every vehicle in view ran once per car per frame.
                        final ItemDriverKey driverKey = canRide && !VehicleRidingMovement.isRiding(vehicle.getId()) ? VehicleRidingMovement.getValidHoldingKey(vehicle.vehicleExtraData.getDepotId()) : null;

                        // Used to store gangway or barrier connection positions of the previously iterated car
                        final ObjectArrayList<PreviousConnectionPositions> previousGangwayPositionsList = new ObjectArrayList<>();
                        final ObjectArrayList<PreviousConnectionPositions> previousBarrierPositionsList = new ObjectArrayList<>();
                        final PreviousGangwayMovementPositions previousGangwayMovementPositions = new PreviousGangwayMovementPositions();

                        // Calculating vehicle transformations in advance — plain loops, no streams: the
                        // two nested pipelines below ran once per vehicle per frame (an inner stream per
                        // car, two collectors, spliterators and wrapper objects — ~25 allocations for a
                        // 12-car train every frame, pure garbage-churn pressure on the render thread). The
                        // loop produces the identical list with a third of the allocations (see
                        // docs/PERFORMANCE.md §3.5, the upstream flag this finally fixes).
                        final ObjectArrayList<ObjectObjectImmutablePair<VehicleCar, ObjectObjectImmutablePair<ObjectArrayList<PositionAndRotation>, PositionAndRotation>>> vehiclePropertiesList = new ObjectArrayList<>();
                        final ObjectArrayList<ObjectObjectImmutablePair<VehicleCar, ObjectArrayList<Vehicle.BogiePosition>>> smoothedVehicleCarsAndPositions = vehicle.getSmoothedVehicleCarsAndPositions(millisElapsed);
                        final boolean hasPitch = vehicle.getTransportMode().hasPitchAscending || vehicle.getTransportMode().hasPitchDescending;
                        for (int carIndex = 0; carIndex < smoothedVehicleCarsAndPositions.size(); carIndex++) {
                                final ObjectObjectImmutablePair<VehicleCar, ObjectArrayList<Vehicle.BogiePosition>> vehicleCarAndPosition = smoothedVehicleCarsAndPositions.get(carIndex);
                                final ObjectArrayList<Vehicle.BogiePosition> rawBogiePositions = vehicleCarAndPosition.right();
                                final ObjectArrayList<PositionAndRotation> bogiePositions = new ObjectArrayList<>(rawBogiePositions.size());
                                for (int bogieIndex = 0; bogieIndex < rawBogiePositions.size(); bogieIndex++) {
                                        final Vehicle.BogiePosition bogiePosition = rawBogiePositions.get(bogieIndex);
                                        // The tilt multiplies by -1 when the vehicle is reversed, exactly like the stream version did.
                                        final double tiltMultiplier = vehicle.getReversed() ? -1 : 1;
                                        final Vehicle.PositionAndTiltAngle positionAndTiltAngle1 = bogiePosition.positionAndTiltAngle1();
                                        final Vehicle.PositionAndTiltAngle positionAndTiltAngle2 = bogiePosition.positionAndTiltAngle2();
                                        bogiePositions.add(new PositionAndRotation(positionAndTiltAngle1.position(), positionAndTiltAngle2.position(), positionAndTiltAngle1.tiltAngle() * tiltMultiplier, positionAndTiltAngle2.tiltAngle() * tiltMultiplier, true));
                                }
                                vehiclePropertiesList.add(new ObjectObjectImmutablePair<>(vehicleCarAndPosition.left(), new ObjectObjectImmutablePair<>(bogiePositions, new PositionAndRotation(bogiePositions, vehicleCarAndPosition.left(), hasPitch))));
                        }

                        // Riding offset (the riding lookup itself already ran above, before the
                        // distance early-out)
                        final int ridingCarNumber;
                        final PositionAndRotation ridingCarPositionAndRotation;
                        final Vec3 offsetVector;
                        final Double offsetRotation;
                        if (ridingVehicleCarNumberAndOffset == null) {
                                ridingCarNumber = -1;
                                ridingCarPositionAndRotation = null;
                                offsetVector = null;
                                offsetRotation = null;
                        } else {
                                final int ridingCarNumberRaw = ridingVehicleCarNumberAndOffset.leftInt();
                                if (ridingCarNumberRaw < 0 || ridingCarNumberRaw >= vehiclePropertiesList.size()) {
                                        // The riding car index no longer exists on this vehicle (the
                                        // consist shrank after a server update, or the player walked
                                        // through the last car's gangway). Indexing the list used to
                                        // throw IndexOutOfBoundsException on the render thread.
                                        return;
                                }
                                ridingCarNumber = ridingCarNumberRaw;
                                ridingCarPositionAndRotation = vehiclePropertiesList.get(ridingCarNumber).right().right();
                                offsetVector = ridingVehicleCarNumberAndOffset.right().left();
                                final Double tempOffsetRotation = ridingVehicleCarNumberAndOffset.right().right();
                                offsetRotation = tempOffsetRotation == null ? null : tempOffsetRotation + (Math.abs(Utilities.circularDifference(Math.round(clientPlayerEntity.getYRot()), Math.round(minecraftClient.gameRenderer.getMainCamera().getYRot()), 360)) > 90 ? Math.PI : 0);
                        }

                        // Iterate all cars of a vehicle
                        iterateWithIndex(vehiclePropertiesList, (carNumber, vehicleCarDetails) -> {
                                final PositionAndRotation absoluteVehicleCarPositionAndRotation = vehicleCarDetails.right().right();
                                final double distanceFromCamera = CullingHelper.getDistanceFromCamera(
                                        absoluteVehicleCarPositionAndRotation.position.x(),
                                        absoluteVehicleCarPositionAndRotation.position.y(),
                                        absoluteVehicleCarPositionAndRotation.position.z()
                                );
                                final boolean isWithinRenderDistance = distanceFromCamera <= renderDistance;
                                final boolean isWithinHalfRenderDistance = distanceFromCamera <= renderDistance / 2;

                                CustomResourceLoader.getVehicleById(vehicle.getTransportMode(), vehicleCarDetails.left().getVehicleId(), vehicleResourceDetails -> {
                                        final VehicleResource vehicleResource = vehicleResourceDetails.left();
                                        final boolean fromResourcePackCreator = vehicleResourceDetails.rightBoolean() && !vehicle.getIsOnRoute();
                                        final int[] scrollingDisplayIndexTracker = {0};

                                        // Riding offset
                                        final PositionAndRotation vehicleCarRenderingPositionAndRotation = getRenderPositionAndRotation(offsetVector, offsetRotation, ridingCarPositionAndRotation, absoluteVehicleCarPositionAndRotation, cameraShakeOffset);

                                        // Render each bogie of the car
                                        if (isWithinRenderDistance) {
                                                iterateWithIndex(vehicleCarDetails.right().left(), (bogieIndex, absoluteBogiePositionAndRotation) -> {
                                                        final PositionAndRotation bogieRenderingPositionAndRotation = getRenderPositionAndRotation(offsetVector, offsetRotation, ridingCarPositionAndRotation, absoluteBogiePositionAndRotation, cameraShakeOffset);
                                                        final StoredMatrixTransformations storedMatrixTransformations = getStoredMatrixTransformations(offsetVector == null, bogieRenderingPositionAndRotation, 0);
                                                        storedMatrixTransformations.add(matrixStack -> Drawing.rotateXDegrees(matrixStack, 180));
                                                        vehicleResource.queueBogie(bogieIndex, storedMatrixTransformations, vehicle, isWithinHalfRenderDistance, absoluteVehicleCarPositionAndRotation.light);
                                                });
                                        }

                                        // Player position relative to the car
                                        final Vec3 playerPosition = absoluteVehicleCarPositionAndRotation.transformBackwards(clientPlayerEntity.position(), Vec3::xRot, Vec3::yRot, Vec3::zRot, Vec3::add);
                                        // A temporary list to store all floors and doorways for player movement
                                        final ObjectArrayList<ObjectBooleanImmutablePair<AABB>> floorsAndDoorways = new ObjectArrayList<>();
                                        // Extra floors to be used to define where the gangways are
                                        final GangwayMovementPositions gangwayMovementPositions1 = new GangwayMovementPositions(absoluteVehicleCarPositionAndRotation, false);
                                        final GangwayMovementPositions gangwayMovementPositions2 = new GangwayMovementPositions(absoluteVehicleCarPositionAndRotation, true);
                                        // Vehicle resource cache
                                        final VehicleResourceCache vehicleResourceCache = vehicleResource.getCachedVehicleResource(carNumber, vehicle.vehicleExtraData.immutableVehicleCars.size());
                                        // Find open doorways (close to platform blocks, unlocked platform screen doors, or unlocked automatic platform gates)
                                        final ObjectArrayList<AABB> openDoorways;
                                        if (vehicleResourceCache != null && fromResourcePackCreator) {
                                                openDoorways = vehicle.persistentVehicleData.checkCanOpenDoors() ? new ObjectArrayList<>(vehicleResourceCache.doorways) : new ObjectArrayList<>();
                                                vehicle.persistentVehicleData.overrideDoorMultiplier(ResourcePackCreatorOperationServlet.getDoorMultiplier());
                                        } else if (vehicleResourceCache == null || !vehicle.getTransportMode().continuousMovement && vehicle.isMoving() || !vehicle.persistentVehicleData.checkCanOpenDoors()) {
                                                openDoorways = new ObjectArrayList<>();
                                        } else {
                                                openDoorways = vehicleResourceCache.doorways.stream().filter(doorway -> RenderVehicleHelper.checkAndOpenNearbyDoors(doorway, absoluteVehicleCarPositionAndRotation, vehicle.persistentVehicleData.getDoorValue())).collect(Collectors.toCollection(ObjectArrayList::new));
                                        }
                                        final double oscillationAmount = vehicle.persistentVehicleData.getOscillation(carNumber).getAmount() * Config.getClient().getVehicleOscillationMultiplier();

                                        // Register this car's collision box (为列车添加完整碰撞箱), fitted to the car
                                        // body geometry. Skipped for the vehicle the player is riding (the rider walks
                                        // freely inside the car) and for cars far from the camera (their boxes would
                                        // never be queried).
                                        final boolean canBoardWithKey = driverKey != null && (driverKey.canBoardAnyVehicle || vehicle.vehicleExtraData.getIsManualAllowed());
                                        if (!ridingAnyVehicle[0] && distanceFromCamera <= 128) {
                                                registerCarCollisionBoxes(vehicle.getId(), carNumber, clientWorld, absoluteVehicleCarPositionAndRotation, vehicleResourceCache, openDoorways);
                                                // Touching the solid hull with a key that may board this vehicle mounts the player
                                                // onto the nearest floor — the hull would otherwise seal a car with closed doors
                                                // even for its driver (持司机钥匙接触列车即可上车).
                                                if (canBoardWithKey && boardWithDriverKey(vehicle, carNumber, clientPlayerEntity, playerPosition, absoluteVehicleCarPositionAndRotation, vehicleResourceCache)) {
                                                        ridingAnyVehicle[0] = true;
                                                }
                                        }

                                        if (canRide) {
                                                final ObjectArrayList<AABB> openFloorsAndDoorways = new ObjectArrayList<>();

                                                if (vehicleResourceCache != null) {
                                                        vehicleResourceCache.floors.forEach(floor -> {
                                                                floorsAndDoorways.add(new ObjectBooleanImmutablePair<>(floor, true));
                                                                if (canBoardWithKey) {
                                                                        openFloorsAndDoorways.add(floor);
                                                                }
                                                                RenderVehicleHelper.renderFloorOrDoorway(floor, GuiHelper.WHITE_COLOR, playerPosition, vehicleCarRenderingPositionAndRotation, offsetVector == null);
                                                                // Find the floors with the lowest and highest Z values to be used to define where the gangways are
                                                                gangwayMovementPositions1.check(floor);
                                                                gangwayMovementPositions2.check(floor);
                                                        });
                                                        vehicleResourceCache.weatherCoverBoxes.forEach(weatherCoverBox -> RenderVehicleHelper.renderWeatherCover(weatherCoverBox, playerPosition, vehicleCarRenderingPositionAndRotation, offsetVector == null));
                                                }

                                                openDoorways.forEach(doorway -> {
                                                        floorsAndDoorways.add(new ObjectBooleanImmutablePair<>(doorway, false));
                                                        openFloorsAndDoorways.add(doorway);
                                                        RenderVehicleHelper.renderFloorOrDoorway(doorway, 0xFFFF0000, playerPosition, vehicleCarRenderingPositionAndRotation, offsetVector == null);
                                                });

                                                // Check and mount player
                                                VehicleRidingMovement.startRiding(openFloorsAndDoorways, vehicle.vehicleExtraData.getDepotId(), vehicle.vehicleExtraData.getSidingId(), vehicle.getId(), carNumber, playerPosition.x, playerPosition.y, playerPosition.z, absoluteVehicleCarPositionAndRotation.yaw);
                                        }

                                        // Play vehicle sounds (the absolute car yaw drives the flange-squeal yaw rate)
                                        vehicle.playVehicleSound(vehicleResource, carNumber, absoluteVehicleCarPositionAndRotation.position, (float) absoluteVehicleCarPositionAndRotation.yaw);

                                        // Play door sound
                                        if (!openDoorways.isEmpty()) {
                                                vehicle.playDoorSound(vehicleResource, carNumber, absoluteVehicleCarPositionAndRotation.position);
                                        }

                                        // Each car can have more than one model defined
                                        if (isWithinRenderDistance && vehicleResourceCache != null) {
                                                final StoredMatrixTransformations storedMatrixTransformations = getStoredMatrixTransformations(offsetVector == null, vehicleCarRenderingPositionAndRotation, oscillationAmount);
                                                storedMatrixTransformations.add(matrixStack -> Drawing.rotateXDegrees(matrixStack, 180));
                                                vehicleResourceCache.iterateModels((modelIndex, model) -> {
                                                        model.render(storedMatrixTransformations, vehicle, carNumber, isWithinHalfRenderDistance, scrollingDisplayIndexTracker, absoluteVehicleCarPositionAndRotation.light, openDoorways, fromResourcePackCreator);

                                                        while (modelIndex >= previousGangwayPositionsList.size()) {
                                                                previousGangwayPositionsList.add(new PreviousConnectionPositions());
                                                        }

                                                        while (modelIndex >= previousBarrierPositionsList.size()) {
                                                                previousBarrierPositionsList.add(new PreviousConnectionPositions());
                                                        }

                                                        if (isWithinRenderDistance) {
                                                                // Render gangway
                                                                renderConnection(
                                                                        vehicleResource.hasGangway1(),
                                                                        vehicleResource.hasGangway2(),
                                                                        true,
                                                                        previousGangwayPositionsList.get(modelIndex),
                                                                        model.modelProperties.gangwayInnerSideTexture,
                                                                        model.modelProperties.gangwayInnerTopTexture,
                                                                        model.modelProperties.gangwayInnerBottomTexture,
                                                                        model.modelProperties.gangwayOuterSideTexture,
                                                                        model.modelProperties.gangwayOuterTopTexture,
                                                                        model.modelProperties.gangwayOuterBottomTexture,
                                                                        vehicleCarRenderingPositionAndRotation,
                                                                        offsetVector == null,
                                                                        vehicleCarDetails.left().getLength(),
                                                                        model.modelProperties.getGangwayWidth(),
                                                                        model.modelProperties.getGangwayHeight(),
                                                                        model.modelProperties.getGangwayYOffset(),
                                                                        model.modelProperties.getGangwayZOffset(),
                                                                        oscillationAmount,
                                                                        vehicle.getIsOnRoute()
                                                                );

                                                                // Render barrier
                                                                renderConnection(
                                                                        vehicleResource.hasBarrier1(),
                                                                        vehicleResource.hasBarrier2(),
                                                                        false,
                                                                        previousBarrierPositionsList.get(modelIndex),
                                                                        model.modelProperties.barrierInnerSideTexture,
                                                                        model.modelProperties.barrierInnerTopTexture,
                                                                        model.modelProperties.barrierInnerBottomTexture,
                                                                        model.modelProperties.barrierOuterSideTexture,
                                                                        model.modelProperties.barrierOuterTopTexture,
                                                                        model.modelProperties.barrierOuterBottomTexture,
                                                                        vehicleCarRenderingPositionAndRotation,
                                                                        offsetVector == null,
                                                                        vehicleCarDetails.left().getLength(),
                                                                        model.modelProperties.getBarrierWidth(),
                                                                        model.modelProperties.getBarrierHeight(),
                                                                        model.modelProperties.getBarrierYOffset(),
                                                                        model.modelProperties.getBarrierZOffset(),
                                                                        oscillationAmount,
                                                                        vehicle.getIsOnRoute()
                                                                );
                                                        }
                                                });
                                        }

                                        // If the vehicle has gangways, add extra floors to define where the gangways are
                                        final AABB gangwayConnectionFloor1 = gangwayMovementPositions1.getBox();
                                        if (vehicleResource.hasGangway1()) {
                                                RenderVehicleHelper.renderFloorOrDoorway(gangwayConnectionFloor1, 0xFF0000FF, playerPosition, vehicleCarRenderingPositionAndRotation, offsetVector == null);
                                                floorsAndDoorways.add(new ObjectBooleanImmutablePair<>(gangwayConnectionFloor1, true));
                                        }
                                        final AABB gangwayConnectionFloor2 = gangwayMovementPositions2.getBox();
                                        if (vehicleResource.hasGangway2()) {
                                                RenderVehicleHelper.renderFloorOrDoorway(gangwayConnectionFloor2, 0xFF0000FF, playerPosition, vehicleCarRenderingPositionAndRotation, offsetVector == null);
                                                floorsAndDoorways.add(new ObjectBooleanImmutablePair<>(gangwayConnectionFloor2, true));
                                        }

                                        if (isWithinHalfRenderDistance) {
                                                // Render the current riding player
                                                if (ridingCarNumber == carNumber && offsetVector != null && minecraftClient.gameRenderer.getMainCamera().isDetached()) {
                                                        renderPlayer(clientPlayerEntity, -1, 0, 0, offsetVector, 0, oscillationAmount, offsetVector, offsetRotation, absoluteVehicleCarPositionAndRotation, absoluteVehicleCarPositionAndRotation, cameraShakeOffset);
                                                }

                                                // Render other players on this vehicle
                                                vehicle.vehicleExtraData.iterateRidingEntities(vehicleRidingEntity -> {
                                                        final boolean isOnBackGangway = vehicleRidingEntity.getIsOnGangway() && vehicleRidingEntity.getZ() < 0.5;

                                                        if (vehicleRidingEntity.getRidingCar() - (isOnBackGangway ? 1 : 0) == carNumber && !vehicleRidingEntity.uuid.equals(clientPlayerEntity.getUUID())) {
                                                                final Player ridingPlayer = clientWorld.getPlayerByUUID(vehicleRidingEntity.uuid);

                                                                if (ridingPlayer != null) {
                                                                        double playerRidingX;
                                                                        double playerRidingY;
                                                                        double playerRidingZ;

                                                                        if (vehicleRidingEntity.getIsOnGangway()) {
                                                                                if (isOnBackGangway) {
                                                                                        playerRidingX = getPositionFromPercentage(vehicleRidingEntity.getX(), gangwayConnectionFloor2.minX + RenderVehicleHelper.HALF_PLAYER_WIDTH, gangwayConnectionFloor2.maxX - RenderVehicleHelper.HALF_PLAYER_WIDTH);
                                                                                        playerRidingY = getPositionFromPercentage(vehicleRidingEntity.getY(), gangwayConnectionFloor2.minY, gangwayConnectionFloor2.maxY);
                                                                                        playerRidingZ = getPositionFromPercentage(vehicleRidingEntity.getZ(), gangwayConnectionFloor2.minZ + (gangwayConnectionFloor2.maxZ - gangwayConnectionFloor2.minZ) / 2, gangwayConnectionFloor2.maxZ);
                                                                                } else {
                                                                                        playerRidingX = getPositionFromPercentage(vehicleRidingEntity.getX(), gangwayConnectionFloor1.minX + RenderVehicleHelper.HALF_PLAYER_WIDTH, gangwayConnectionFloor1.maxX - RenderVehicleHelper.HALF_PLAYER_WIDTH);
                                                                                        playerRidingY = getPositionFromPercentage(vehicleRidingEntity.getY(), gangwayConnectionFloor1.minY, gangwayConnectionFloor1.maxY);
                                                                                        playerRidingZ = getPositionFromPercentage(vehicleRidingEntity.getZ(), gangwayConnectionFloor1.minZ, gangwayConnectionFloor1.maxZ - (gangwayConnectionFloor1.maxZ - gangwayConnectionFloor1.minZ) / 2);
                                                                                }
                                                                        } else {
                                                                                playerRidingX = vehicleRidingEntity.getX();
                                                                                playerRidingY = vehicleRidingEntity.getY();
                                                                                playerRidingZ = vehicleRidingEntity.getZ();
                                                                        }

                                                                        renderPlayer(ridingPlayer, carNumber, gangwayConnectionFloor1.minZ, gangwayConnectionFloor2.maxZ, new Vec3(playerRidingX, playerRidingY, playerRidingZ), 0, oscillationAmount, offsetVector, offsetRotation, absoluteVehicleCarPositionAndRotation, ridingCarPositionAndRotation, cameraShakeOffset);
                                                                }
                                                        }
                                                });

                                                // Render other passengers on this vehicle
                                                final ObjectArrayList<Passenger> passengers = MinecraftClientData.getInstance().vehicleIdToPassengers.get(vehicle.getId());
                                                if (passengers != null && vehicleResourceCache != null && !vehicleResourceCache.floorsWithNormalizedArea.isEmpty()) {
                                                        passengers.forEach(passenger -> {
                                                                if (carNumber == passenger.getVehicleCarNumber()) {
                                                                        // The standing position is deterministic per passenger and floor layout; cache it
                                                                        // so the random sequence, floor lookup and entity aren't redone every frame.
                                                                        final PassengerRenderCache.VehiclePosition vehiclePosition = PassengerRenderCache.getVehiclePosition(passenger.getId(), vehicleResourceCache.floorsWithNormalizedArea, random -> {
                                                                                final int floorIndex = Utilities.getIndexFromConditionalList(vehicleResourceCache.floorsWithNormalizedArea, random.nextDouble());
                                                                                if (floorIndex < 0) {
                                                                                        return null;
                                                                                }
                                                                                final AABB floor = vehicleResourceCache.floorsWithNormalizedArea.get(floorIndex).floor;
                                                                                return new PassengerRenderCache.VehiclePosition(
                                                                                        floor.minX + (floor.getXsize() == 0 ? 0 : random.nextDouble(floor.getXsize())),
                                                                                        // Feet belong on the floor's top surface; the random offset
                                                                                        // inside the AABB sank AI passengers into thick floors.
                                                                                        floor.maxY,
                                                                                        floor.minZ + (floor.getZsize() == 0 ? 0 : random.nextDouble(floor.getZsize())),
                                                                                        random.nextDouble(Math.PI * 2)
                                                                                );
                                                                        });
                                                                        if (vehiclePosition != null) {
                                                                                final AiPassengerEntity aiPassengerEntity = AiPassengerEntityManager.getOrCreate(clientWorld, passenger);
                                                                                if (aiPassengerEntity != null) {
                                                                                        // Real minecraft:player standee entity (added to the client level for mods), while MTR's
                                                                                        // model renderer keeps drawing the standing pose and skin.
                                                                                        renderPlayer(aiPassengerEntity, passenger, -1, gangwayConnectionFloor1.minZ, gangwayConnectionFloor2.maxZ, new Vec3(vehiclePosition.x(), vehiclePosition.y(), vehiclePosition.z()), vehiclePosition.yawOffset() + absoluteVehicleCarPositionAndRotation.yaw, oscillationAmount, offsetVector, offsetRotation, absoluteVehicleCarPositionAndRotation, ridingCarPositionAndRotation, cameraShakeOffset);
                                                                                }
                                                                        }
                                                                }
                                                        });
                                                }
                                        }

                                        if (canRide) {
                                                // Main logic for player movement inside the car
                                                VehicleRidingMovement.movePlayer(
                                                        millisElapsed, vehicle.getId(), carNumber,
                                                        floorsAndDoorways,
                                                        vehicleResource.hasGangway1() ? previousGangwayMovementPositions.gangwayMovementPositions : null,
                                                        vehicleResource.hasGangway1() ? gangwayMovementPositions1 : null,
                                                        vehicleResource.hasGangway2() ? gangwayMovementPositions2 : null,
                                                        absoluteVehicleCarPositionAndRotation
                                                );
                                        }

                                        previousGangwayMovementPositions.gangwayMovementPositions = gangwayMovementPositions2;
                                });
                        });
                } catch (Throwable t) {
                        logVehicleFailure(vehicle.getId(), t);
                }
                });

                AiPassengerEntityManager.endFrame();

                // Publish the car boxes gathered this frame (also prunes stale ones), then run the
                // "knocked flying by a passing train" impulse check (zhuang fei) — once per frame,
                // never while riding (the riding system owns the player's movement then).
                VehicleCollisions.endFrame();
                if (canRide && !ridingAnyVehicle[0]) {
                        VehicleCollisions.applyKnockback(clientWorld, clientPlayerEntity);
                }
        }

        /**
         * Drops interpolation state for riders/AI passengers that have not been rendered for
         * {@code maxIdleMillis}. Pruning by the live riding-entity list on every dynamic packet
         * used to evict on-board AI passengers that are not vehicle riding entities, forcing
         * their interpolation state to be re-allocated every update.
         */
        public static void pruneRidingPlayerInterpolations(long maxIdleMillis) {
                final long now = System.currentTimeMillis();
                RIDING_PLAYER_INTERPOLATIONS.values().removeIf(interpolation -> interpolation.lastUsedMillis > 0 && now - interpolation.lastUsedMillis > maxIdleMillis);
        }

        private static void logVehicleFailure(long vehicleId, Throwable t) {
                final String key = "vehicle-" + vehicleId;
                synchronized (LOGGED_VEHICLE_FAILURES) {
                        if (LOGGED_VEHICLE_FAILURES.size() > 512) {
                                LOGGED_VEHICLE_FAILURES.clear();
                        }
                        if (!LOGGED_VEHICLE_FAILURES.add(key)) {
                                return;
                        }
                }
                MTR.LOGGER.warn("[{}] Vehicle render failed; the vehicle is skipped until the error clears", key, t);
        }

        /** Releases session state when leaving a world, before rendering can stop. */
        public static void clear() {
                cachedCollisionLevel = null;
                AiPassengerEntityManager.clear();
                VehicleCollisions.clear();
                RIDING_PLAYER_INTERPOLATIONS.clear();
        }

        /**
         * Registers the world-space collision boxes of one car with {@link VehicleCollisions}.
         *
         * <p>The car-local hull is the bounds of the car body geometry the model reports
         * ({@link VehicleResourceCache#bodyBounds}, derived from every part's vertices at every
         * placement, in the same car frame as the floors) plus a hair of margin, so the collision
         * hugs the train's exterior instead of a padded walkable area; vertically it always spans
         * the floors. A model without any geometry falls back to the legacy hull — the union of
         * the resource's floor and doorway boxes, padded to an estimated body (walls, ends,
         * underframe, roof). When the car is standing at a platform with open doors, the open
         * doorway z-corridors are carved out of the hull — splitting it into up-to-several boxes
         * along the car length — so stepping through an open door to board is never blocked.
         * The resulting local boxes are rotated into world
         * space with the car's full yaw/pitch/roll (the bounding box of the eight rotated
         * corners, exact for flat track and a tight bound on gradients) and published per
         * car; {@link VehicleCollisions} derives the per-car velocity from consecutive frames
         * for the knockback impulse.</p>
         *
         * @param vehicleId     the vehicle (train) the car belongs to
         * @param carNumber     the car index within the vehicle
         * @param clientWorld   the client level (provides the dimension key)
         * @param carPositionAndRotation the car's absolute world position and rotation
         * @param vehicleResourceCache  the car's cached resource (floors and doorways); no-op when {@code null}
         * @param openDoorways  the currently-open doorway boxes (car-local), carved out of the hull
         */
        private static void registerCarCollisionBoxes(long vehicleId, int carNumber, ClientLevel clientWorld, PositionAndRotation carPositionAndRotation, @org.jspecify.annotations.Nullable VehicleResourceCache vehicleResourceCache, ObjectArrayList<AABB> openDoorways) {
                if (vehicleResourceCache == null) {
                        return;
                }

                // Skip the whole rebuild when nothing changed since the last frame. The build
                // below re-derives the hull, re-sorts the doorway corridors and re-rotates every
                // box into world space (a dozen-plus allocations per car), and the registry's own
                // equality early-out only engages AFTER that work. A car standing at a platform
                // (or a train parked in a depot) has bit-identical inputs every frame; a moving
                // car fails the check immediately and rebuilds exactly as before.
                if (!VehicleCollisions.shouldRebuildCar(
                                vehicleId, carNumber,
                                carPositionAndRotation.position.x(), carPositionAndRotation.position.y(), carPositionAndRotation.position.z(),
                                carPositionAndRotation.yaw, carPositionAndRotation.pitch, carPositionAndRotation.roll, openDoorways)) {
                        return;
                }

                double minX = Double.POSITIVE_INFINITY;
                double minY = Double.POSITIVE_INFINITY;
                double minZ = Double.POSITIVE_INFINITY;
                double maxX = Double.NEGATIVE_INFINITY;
                double maxY = Double.NEGATIVE_INFINITY;
                double maxZ = Double.NEGATIVE_INFINITY;
                double floorTopLocalY = Double.NEGATIVE_INFINITY;
                double floorBottomLocalY = Double.POSITIVE_INFINITY;
                for (final AABB floor : vehicleResourceCache.floors) {
                        minX = Math.min(minX, floor.minX);
                        minY = Math.min(minY, floor.minY);
                        minZ = Math.min(minZ, floor.minZ);
                        maxX = Math.max(maxX, floor.maxX);
                        maxY = Math.max(maxY, floor.maxY);
                        maxZ = Math.max(maxZ, floor.maxZ);
                        floorTopLocalY = Math.max(floorTopLocalY, floor.maxY);
                        floorBottomLocalY = Math.min(floorBottomLocalY, floor.minY);
                }
                for (final AABB doorway : vehicleResourceCache.doorways) {
                        minX = Math.min(minX, doorway.minX);
                        minY = Math.min(minY, doorway.minY);
                        minZ = Math.min(minZ, doorway.minZ);
                        maxX = Math.max(maxX, doorway.maxX);
                        maxY = Math.max(maxY, doorway.maxY);
                        maxZ = Math.max(maxZ, doorway.maxZ);
                }
                final double floorY;
                final AABB bodyBounds = vehicleResourceCache.bodyBounds;
                if (bodyBounds != null) {
                        // Hull fitted to the car body geometry (碰撞箱贴合列车外部结构): the same car frame
                        // as the floors, so the solid box ends exactly where the visible body ends.
                        // A hair of margin keeps a player standing flush against the body from being
                        // depenetrated by float noise; vertically the hull always spans the floors so
                        // the walkable level is inside it.
                        final double HULL_MARGIN = 0.02;
                        minX = bodyBounds.minX - HULL_MARGIN;
                        maxX = bodyBounds.maxX + HULL_MARGIN;
                        minZ = bodyBounds.minZ - HULL_MARGIN;
                        maxZ = bodyBounds.maxZ + HULL_MARGIN;
                        minY = Math.min(bodyBounds.minY, floorBottomLocalY) - HULL_MARGIN;
                        maxY = Math.max(bodyBounds.maxY, floorTopLocalY) + HULL_MARGIN;
                        floorY = carPositionAndRotation.position.y() + (floorTopLocalY == Double.NEGATIVE_INFINITY ? bodyBounds.maxY : floorTopLocalY);
                } else {
                        if (minX == Double.POSITIVE_INFINITY) {
                                // Neither floors nor doorways — nothing to anchor a body box on.
                                return;
                        }
                        if (floorTopLocalY == Double.NEGATIVE_INFINITY) {
                                // Doorway-only resource — fall back to the hull top so the platform guard
                                // still has a sane reference level.
                                floorTopLocalY = maxY;
                        }
                        floorY = carPositionAndRotation.position.y() + floorTopLocalY;

                        // Pad the walkable hull out to the physical car body: side walls, car ends,
                        // underframe/bogies below the floor, roof above it.
                        final double WALL_PADDING = 0.5;
                        final double END_PADDING = 0.5;
                        final double UNDER_PADDING = 0.75;
                        final double ROOF_PADDING = 1.25;
                        minX -= WALL_PADDING;
                        maxX += WALL_PADDING;
                        minZ -= END_PADDING;
                        maxZ += END_PADDING;
                        minY -= UNDER_PADDING;
                        maxY += ROOF_PADDING;
                }

                // Carve the open doorway corridors (z ranges, with a little slack) out of the hull;
                // the complementary z segments each become one full-width collision box.
                final ObjectArrayList<AABB> localBoxes = new ObjectArrayList<>();
                if (openDoorways.isEmpty()) {
                        localBoxes.add(new AABB(minX, minY, minZ, maxX, maxY, maxZ));
                } else {
                        final ObjectArrayList<double[]> intervals = new ObjectArrayList<>();
                        for (final AABB openDoorway : openDoorways) {
                                intervals.add(new double[]{openDoorway.minZ - 0.3, openDoorway.maxZ + 0.3});
                        }
                        intervals.sort((interval1, interval2) -> Double.compare(interval1[0], interval2[0]));

                        double segmentStart = minZ;
                        for (final double[] interval : intervals) {
                                final double segmentEnd = Math.min(interval[0], maxZ);
                                if (segmentEnd - segmentStart >= 0.1) {
                                        localBoxes.add(new AABB(minX, minY, segmentStart, maxX, maxY, segmentEnd));
                                }
                                segmentStart = Math.max(segmentStart, interval[1]);
                        }
                        if (maxZ - segmentStart >= 0.1) {
                                localBoxes.add(new AABB(minX, minY, segmentStart, maxX, maxY, maxZ));
                        }
                }

                final ObjectArrayList<AABB> worldBoxes = new ObjectArrayList<>(localBoxes.size());
                final CarBoxTransform transform = new CarBoxTransform(carPositionAndRotation.position, carPositionAndRotation.yaw, carPositionAndRotation.pitch, carPositionAndRotation.roll);
                for (final AABB localBox : localBoxes) {
                        worldBoxes.add(transform.apply(localBox));
                }
                VehicleCollisions.updateCar(vehicleId, carNumber, clientWorld.dimension(), worldBoxes, floorY);
        }

        /**
         * "Touching" distance for {@link #boardWithDriverKey}: the hull is solid, so the
         * closest a standing player gets is flush against it; a short reach turns that
         * contact into a board.
         */
        private static final double DRIVER_KEY_BOARD_REACH = 0.5;
        /**
         * Greatest height difference between the player's feet and a floor for
         * {@link #boardWithDriverKey} to mount onto it (a step down from a high platform, a
         * step up from the track).
         */
        private static final double DRIVER_KEY_BOARD_HEIGHT = 2.5;

        /**
         * Touch-to-board with a driver key (持司机钥匙接触列车即可上车): when the local player,
         * holding a key that may board the vehicle, touches the car's collision hull — the solid
         * box fitted to the car body — while the vehicle is standing still, the player is mounted
         * onto the floor of this car closest to the touch point. Without this the solid hull would
         * make a car with closed doors unreachable even for its driver: the floors the key
         * normally unlocks as mount points lie behind the hull.
         *
         * @param vehicle                            the vehicle (train) the car belongs to
         * @param carNumber                         the car index within the vehicle
         * @param clientPlayerEntity                the local player
         * @param playerPosition                    the player's position relative to the car
         * @param absoluteVehicleCarPositionAndRotation the car's absolute world position and rotation
         * @param vehicleResourceCache              the car's cached resource (floors); no-op when {@code null}
         * @return whether the player was mounted onto this car
         */
        private static boolean boardWithDriverKey(VehicleExtension vehicle, int carNumber, LocalPlayer clientPlayerEntity, Vec3 playerPosition, PositionAndRotation absoluteVehicleCarPositionAndRotation, @Nullable VehicleResourceCache vehicleResourceCache) {
                if (vehicleResourceCache == null || vehicleResourceCache.floors.isEmpty() || vehicle.isMoving() || !VehicleRidingMovement.canBoardByTouch()) {
                        return false;
                }

                final List<AABB> carBoxes = VehicleCollisions.getBoxes(vehicle.getId(), carNumber);
                if (carBoxes.isEmpty()) {
                        return false;
                }

                final AABB playerBox = clientPlayerEntity.getBoundingBox().inflate(DRIVER_KEY_BOARD_REACH);
                boolean touching = false;
                for (final AABB carBox : carBoxes) {
                        if (carBox.intersects(playerBox)) {
                                touching = true;
                                break;
                        }
                }
                if (!touching) {
                        return false;
                }

                // The floor of this car closest to the touch point, within a step or two of the player's feet
                AABB floor = null;
                double distance = Double.POSITIVE_INFINITY;
                for (final AABB checkFloor : vehicleResourceCache.floors) {
                        final double yDifference = Math.abs(checkFloor.maxY - playerPosition.y);
                        if (yDifference > DRIVER_KEY_BOARD_HEIGHT) {
                                continue;
                        }
                        final double xDifference = Math.max(0, Math.max(checkFloor.minX - playerPosition.x, playerPosition.x - checkFloor.maxX));
                        final double zDifference = Math.max(0, Math.max(checkFloor.minZ - playerPosition.z, playerPosition.z - checkFloor.maxZ));
                        final double checkDistance = xDifference * xDifference + zDifference * zDifference + yDifference * yDifference;
                        if (checkDistance < distance) {
                                distance = checkDistance;
                                floor = checkFloor;
                        }
                }
                if (floor == null) {
                        return false;
                }

                // Mount a player's width inside the floor edge, so the rider never starts inside the hull
                final double mountX = clampInsideFloor(playerPosition.x, floor.minX, floor.maxX);
                final double mountZ = clampInsideFloor(playerPosition.z, floor.minZ, floor.maxZ);
                final ObjectArrayList<AABB> mountPoint = new ObjectArrayList<>();
                mountPoint.add(new AABB(mountX - 0.1, floor.maxY - 0.1, mountZ - 0.1, mountX + 0.1, floor.maxY, mountZ + 0.1));
                VehicleRidingMovement.startRiding(mountPoint, vehicle.vehicleExtraData.getDepotId(), vehicle.vehicleExtraData.getSidingId(), vehicle.getId(), carNumber, mountX, floor.maxY, mountZ, absoluteVehicleCarPositionAndRotation.yaw);
                if (VehicleRidingMovement.isRiding(vehicle.getId())) {
                        // The hull must not catch the rider on the movement pass before the next
                        // frame's registration skip.
                        VehicleCollisions.removeVehicle(vehicle.getId());
                        return true;
                }
                return false;
        }

        /** Clamps a coordinate into {@code [min, max]}, keeping half a player width off both edges; the centre when the span is too narrow. */
        private static double clampInsideFloor(double value, double min, double max) {
                final double low = min + RenderVehicleHelper.HALF_PLAYER_WIDTH;
                final double high = max - RenderVehicleHelper.HALF_PLAYER_WIDTH;
                return low > high ? (min + max) / 2 : Math.clamp(value, low, high);
        }

        /** Rotation coefficients shared by every doorway segment of one car. */
        static final class CarBoxTransform {
                private final double xx, xy, xz, yx, yy, yz, zx, zy, zz;
                private final Vector position;

                CarBoxTransform(Vector position, double yaw, double pitch, double roll) {
                        this.position = position;
                        final double cr = Math.cos(roll), sr = Math.sin(roll);
                        final double cp = Math.cos(pitch), sp = Math.sin(pitch);
                        final double cy = Math.cos(yaw), sy = Math.sin(yaw);
                        // Same convention/order as Vector.rotateZ(...).rotateX(...).rotateY(...).
                        xx = cy * cr + sy * sp * sr;
                        xy = cy * sr - sy * sp * cr;
                        xz = sy * cp;
                        yx = -cp * sr;
                        yy = cp * cr;
                        yz = sp;
                        zx = -sy * cr + cy * sp * sr;
                        zy = -sy * sr - cy * sp * cr;
                        zz = cy * cp;
                }

                AABB apply(AABB box) {
                        final double centerX = (box.minX + box.maxX) * 0.5;
                        final double centerY = (box.minY + box.maxY) * 0.5;
                        final double centerZ = (box.minZ + box.maxZ) * 0.5;
                        final double halfX = (box.maxX - box.minX) * 0.5;
                        final double halfY = (box.maxY - box.minY) * 0.5;
                        final double halfZ = (box.maxZ - box.minZ) * 0.5;
                        final double x = xx * centerX + xy * centerY + xz * centerZ + position.x();
                        final double y = yx * centerX + yy * centerY + yz * centerZ + position.y();
                        final double z = zx * centerX + zy * centerY + zz * centerZ + position.z();
                        // abs(R) * halfExtents is the same enclosing AABB as transforming
                        // all eight corners, without allocating forty immutable Vectors.
                        final double extentX = Math.abs(xx) * halfX + Math.abs(xy) * halfY + Math.abs(xz) * halfZ;
                        final double extentY = Math.abs(yx) * halfX + Math.abs(yy) * halfY + Math.abs(yz) * halfZ;
                        final double extentZ = Math.abs(zx) * halfX + Math.abs(zy) * halfY + Math.abs(zz) * halfZ;
                        return new AABB(x - extentX, y - extentY, z - extentZ, x + extentX, y + extentY, z + extentZ);
                }
        }

        /**
         * Gets a new {@link PositionAndRotation} object, either of the absolute position or relative to the player, depending on if the player is currently riding the vehicle.
         *
         * @param offsetVector                 if riding, the riding position relative to the centre of the riding car
         * @param offsetRotation               if riding, the riding rotation relative to the angle of the riding car
         * @param ridingCarPositionAndRotation the {@link PositionAndRotation} of the car being ridden in
         * @param renderingPositionAndRotation the {@link PositionAndRotation} of the current object to be rendered
         * @param cameraShakeOffset            additional camera shake
         * @return the adjusted {@link PositionAndRotation} object
         */
        public static PositionAndRotation getRenderPositionAndRotation(@Nullable Vec3 offsetVector, @Nullable Double offsetRotation, @Nullable PositionAndRotation ridingCarPositionAndRotation, PositionAndRotation renderingPositionAndRotation, Vec3 cameraShakeOffset) {
                if (offsetVector == null || ridingCarPositionAndRotation == null) {
                        // Normal absolute rendering
                        return renderingPositionAndRotation;
                } else if (offsetRotation == null) {
                        // Offset rendering
                        return new PositionAndRotation(new Vector(-offsetVector.x, -offsetVector.y, -offsetVector.z).rotateZ(ridingCarPositionAndRotation.roll).rotateX(ridingCarPositionAndRotation.pitch).rotateY(ridingCarPositionAndRotation.yaw).add(
                                cameraShakeOffset.x + renderingPositionAndRotation.position.x() - ridingCarPositionAndRotation.position.x(),
                                cameraShakeOffset.y + renderingPositionAndRotation.position.y() - ridingCarPositionAndRotation.position.y(),
                                cameraShakeOffset.z + renderingPositionAndRotation.position.z() - ridingCarPositionAndRotation.position.z()
                        ), renderingPositionAndRotation.yaw, renderingPositionAndRotation.pitch, renderingPositionAndRotation.roll);
                } else {
                        // Offset rendering with rotation
                        final double ridingRotation = offsetRotation - ridingCarPositionAndRotation.yaw - Math.toRadians(Minecraft.getInstance().gameRenderer.getMainCamera().getYRot());
                        return new PositionAndRotation(new Vector(-offsetVector.x, -offsetVector.y, -offsetVector.z).rotateZ(ridingCarPositionAndRotation.roll).rotateX(ridingCarPositionAndRotation.pitch).rotateY(ridingCarPositionAndRotation.yaw).add(
                                renderingPositionAndRotation.position.x() - ridingCarPositionAndRotation.position.x(),
                                renderingPositionAndRotation.position.y() - ridingCarPositionAndRotation.position.y(),
                                renderingPositionAndRotation.position.z() - ridingCarPositionAndRotation.position.z()
                        ).rotateY(ridingRotation).add(
                                cameraShakeOffset.x,
                                cameraShakeOffset.y,
                                cameraShakeOffset.z
                        ), renderingPositionAndRotation.yaw + ridingRotation, renderingPositionAndRotation.pitch, renderingPositionAndRotation.roll);
                }
        }

        /**
         * Gets the {@link StoredMatrixTransformations} after any offsets are applied.
         *
         * @param useOffset                    {@code true} if the vehicle is not being ridden in
         * @param renderingPositionAndRotation the {@link PositionAndRotation} of the current object to be rendered
         * @param oscillationAmount            any oscillation to be applied
         * @return the adjusted {@link StoredMatrixTransformations} object
         */
        public static StoredMatrixTransformations getStoredMatrixTransformations(boolean useOffset, PositionAndRotation renderingPositionAndRotation, double oscillationAmount) {
                final StoredMatrixTransformations storedMatrixTransformations;

                if (useOffset) {
                        storedMatrixTransformations = new StoredMatrixTransformations(renderingPositionAndRotation.position.x(), renderingPositionAndRotation.position.y(), renderingPositionAndRotation.position.z());
                } else {
                        storedMatrixTransformations = new StoredMatrixTransformations();
                        storedMatrixTransformations.add(graphicsHolder -> graphicsHolder.translate(renderingPositionAndRotation.position.x(), renderingPositionAndRotation.position.y(), renderingPositionAndRotation.position.z()));
                }

                storedMatrixTransformations.add(matrixStack -> {
                        Drawing.rotateYRadians(matrixStack, (float) (renderingPositionAndRotation.yaw + Math.PI));
                        Drawing.rotateXRadians(matrixStack, (float) (renderingPositionAndRotation.pitch + Math.PI));
                        Drawing.rotateZRadians(matrixStack, (float) (-renderingPositionAndRotation.roll + Math.toRadians(oscillationAmount)));
                });

                return storedMatrixTransformations;
        }

        /**
         * Renders a player riding the vehicle.
         *
         * @param playerEntity                 the entity to be rendered
         * @param ridingCar                    the car the entity is riding in (don't interpolate if the riding car number has changed) or -1 to disable interpolation altogether
         * @param minZ                         the min Z value of the car, used for when the entity just came from a gangway
         * @param maxZ                         the max Z value of the car, used for when the entity just came from a gangway
         * @param playerOffsetVector           the player offset from the centre of the player's riding car
         * @param additionalRotation           extra rotation to apply to the player model
         * @param oscillationAmount            any oscillation to be applied
         * @param offsetVector                 if riding, the riding position relative to the centre of the riding car
         * @param offsetRotation               if riding, the riding rotation relative to the angle of the riding car
         * @param playerCarPositionAndRotation the {@link PositionAndRotation} of the car being ridden by the entity being rendered
         * @param ridingCarPositionAndRotation the {@link PositionAndRotation} of the car being ridden in
         * @param cameraShakeOffset            additional camera shake
         */
        public static void renderPlayer(Player playerEntity, int ridingCar, double minZ, double maxZ, Vec3 playerOffsetVector, double additionalRotation, double oscillationAmount, @Nullable Vec3 offsetVector, @Nullable Double offsetRotation, PositionAndRotation playerCarPositionAndRotation, @Nullable PositionAndRotation ridingCarPositionAndRotation, Vec3 cameraShakeOffset) {
                renderPlayer(playerEntity, null, ridingCar, minZ, maxZ, playerOffsetVector, additionalRotation, oscillationAmount, offsetVector, offsetRotation, playerCarPositionAndRotation, ridingCarPositionAndRotation, cameraShakeOffset);
        }

        /**
         * Renders a player or AI passenger standing inside a vehicle. Real players go through the
         * entity render dispatcher as before; AI passengers ({@code aiPassenger != null}) are
         * rendered through {@link PassengerModelRenderer} with the standing animation set (idle
         * head movement, phone pose for a deterministic subset, skin), with no walk cycle.
         */
        public static void renderPlayer(Player playerEntity, @Nullable Passenger aiPassenger, int ridingCar, double minZ, double maxZ, Vec3 playerOffsetVector, double additionalRotation, double oscillationAmount, @Nullable Vec3 offsetVector, @Nullable Double offsetRotation, PositionAndRotation playerCarPositionAndRotation, @Nullable PositionAndRotation ridingCarPositionAndRotation, Vec3 cameraShakeOffset) {
                Vector interpolatedPosition = null;

                RidingPlayerInterpolation ridingPlayerInterpolation = RIDING_PLAYER_INTERPOLATIONS.get(playerEntity.getUUID());
                final long interpolationNowMillis = System.currentTimeMillis();
                if (ridingPlayerInterpolation != null) {
                        ridingPlayerInterpolation.lastUsedMillis = interpolationNowMillis;
                }
                if (ridingPlayerInterpolation != null) {
                        // Interpolate movement
                        if (ridingCar >= 0 && ridingPlayerInterpolation.ridingCar == ridingCar) {
                                ridingPlayerInterpolation.interpolationX.setValue(playerOffsetVector.x, ridingPlayerInterpolation.previousX != playerOffsetVector.x);
                                ridingPlayerInterpolation.interpolationY.setValue(playerOffsetVector.y, ridingPlayerInterpolation.previousY != playerOffsetVector.y);
                                ridingPlayerInterpolation.interpolationZ.setValue(playerOffsetVector.z, ridingPlayerInterpolation.previousZ != playerOffsetVector.z);
                        } else {
                                ridingPlayerInterpolation.interpolationX.setValueDirect(playerOffsetVector.x);
                                ridingPlayerInterpolation.interpolationY.setValueDirect(playerOffsetVector.y);
                                if (ridingCar >= 0) {
                                        // Entity came from a gangway
                                        ridingPlayerInterpolation.interpolationZ.setValueDirect(ridingCar > ridingPlayerInterpolation.ridingCar ? minZ : maxZ);
                                        ridingPlayerInterpolation.interpolationZ.setValue(playerOffsetVector.z, true);
                                } else {
                                        ridingPlayerInterpolation.interpolationZ.setValueDirect(playerOffsetVector.z);
                                }
                        }
                        ridingPlayerInterpolation.ridingCar = ridingCar;
                        ridingPlayerInterpolation.lastUsedMillis = interpolationNowMillis;
                        ridingPlayerInterpolation.previousX = playerOffsetVector.x;
                        ridingPlayerInterpolation.previousY = playerOffsetVector.y;
                        ridingPlayerInterpolation.previousZ = playerOffsetVector.z;
                        interpolatedPosition = new Vector(ridingPlayerInterpolation.interpolationX.getValue(), ridingPlayerInterpolation.interpolationY.getValue(), ridingPlayerInterpolation.interpolationZ.getValue());
                }

                if (interpolatedPosition == null) {
                        // If the player is not found in RIDING_PLAYER_INTERPOLATIONS
                        interpolatedPosition = new Vector(playerOffsetVector.x, playerOffsetVector.y, playerOffsetVector.z);
                        ridingPlayerInterpolation = new RidingPlayerInterpolation(playerEntity.getUUID());
                        RIDING_PLAYER_INTERPOLATIONS.put(playerEntity.getUUID(), ridingPlayerInterpolation);
                        ridingPlayerInterpolation.interpolationX.setValueDirect(playerOffsetVector.x);
                        ridingPlayerInterpolation.interpolationY.setValueDirect(playerOffsetVector.y);
                        ridingPlayerInterpolation.interpolationZ.setValueDirect(playerOffsetVector.z);
                        ridingPlayerInterpolation.ridingCar = ridingCar;
                        ridingPlayerInterpolation.lastUsedMillis = interpolationNowMillis;
                        ridingPlayerInterpolation.previousX = playerOffsetVector.x;
                        ridingPlayerInterpolation.previousY = playerOffsetVector.y;
                        ridingPlayerInterpolation.previousZ = playerOffsetVector.z;
                }

                // Transform position
                final Vector rotatedPassengerOffset = interpolatedPosition.rotateZ(playerCarPositionAndRotation.roll).rotateX(playerCarPositionAndRotation.pitch).rotateY(playerCarPositionAndRotation.yaw);
                final Vector passengerWorldPosition = playerCarPositionAndRotation.position.add(rotatedPassengerOffset);
                final PositionAndRotation playerRenderingPositionAndRotation = getRenderPositionAndRotation(
                        offsetVector, offsetRotation,
                        ridingCarPositionAndRotation,
                        new PositionAndRotation(passengerWorldPosition, 0, 0, 0),
                        cameraShakeOffset
                );

                final Minecraft minecraftClient = Minecraft.getInstance();
                if (offsetVector != null || CullingHelper.getDistanceFromCamera(playerRenderingPositionAndRotation.position.x(), playerRenderingPositionAndRotation.position.y(), playerRenderingPositionAndRotation.position.z()) <= minecraftClient.levelRenderer.getLastViewDistance() * 16) {
                        if (aiPassenger != null && playerEntity instanceof AiPassengerEntity aiEntity) {
                                final float entityYaw = (float) (Math.toDegrees(additionalRotation) - 90.0D);
                                aiEntity.syncState(passengerWorldPosition.x(), passengerWorldPosition.y(), passengerWorldPosition.z(), entityYaw, 0.0F, 0.0D);
                                AiPassengerEntityManager.touch(aiEntity);
                        }
                        final StoredMatrixTransformations storedMatrixTransformations = getStoredMatrixTransformations(offsetVector == null, playerRenderingPositionAndRotation, -oscillationAmount / 2);

                        // Sample the packed world light at the rider's actual position.
                        // The previous full-bright DEFAULT_LIGHT fed every on-board rider
                        // (AI passengers and real players alike) a constant-max lightmap
                        // coordinate: vanilla renders that as flat lighting, but shader
                        // pipelines (Beryl) read max lightmap coordinates as emissive —
                        // passengers visibly glowed in tunnels and at night while the car
                        // body around them dimmed correctly. The platform path
                        // (RenderPassengers) already samples the real light, so this also
                        // makes on-board and platform passengers render consistently.
                        //
                        // Beryl goes further: its entity shader turns the block-light
                        // coordinate itself into squared warm emission, and MTR platforms
                        // sit at light level 15 — so a truthful light STILL glows at lit
                        // stations. capBlockLightForBeryl clamps the block component while
                        // Beryl drives the frame (a passthrough everywhere else).
                        final ClientLevel clientLevel = minecraftClient.level;
                        // While the local player rides, the rendering position is camera-relative (the
                        // anti-shake offset); the world-coordinate light is the ridden car's own sample.
                        final int riderLightRaw = offsetVector != null && ridingCarPositionAndRotation != null
                                        ? ridingCarPositionAndRotation.light
                                        : PositionAndRotation.getLight(playerRenderingPositionAndRotation.position.x(), playerRenderingPositionAndRotation.position.y() + 1, playerRenderingPositionAndRotation.position.z());
                        final int riderLight = org.mtr.client.VulkanCompat.capBlockLightForBeryl(riderLightRaw);

                        // Render player
                        MainRenderer.scheduleRender(QueuedRenderLayer.INTERIOR, (matrixStack, vertexConsumer, offset) -> {
                                storedMatrixTransformations.transform(matrixStack, offset);
                                try {
                                        Drawing.rotateXDegrees(matrixStack, 180);
                                        Drawing.rotateYRadians(matrixStack, (float) (Math.PI + additionalRotation));
                                        if (aiPassenger == null) {
//? if >= 1.21.4 {
                                                minecraftClient.getEntityRenderDispatcher().render(playerEntity, 0, 0, 0, 0, matrixStack, minecraftClient.renderBuffers().bufferSource(), riderLight);
//? } else {
                                                /*minecraftClient.getEntityRenderDispatcher().render(playerEntity, 0, 0, 0, 0, 0, matrixStack, minecraftClient.renderBuffers().bufferSource(), riderLight);
//
*///? }
                                        } else {
                                                // AI standee: same expected matrix state, rendered through the model
                                                // renderer with the phone-possible standing pose.
                                                PassengerModelRenderer.renderPassenger(clientLevel, aiPassenger, 0, matrixStack, minecraftClient.renderBuffers().bufferSource(), riderLight);
                                        }
                                } finally {
                                        // The entity dispatcher may throw (broken player model, missing skin part);
                                        // the pose pushed by transform() must still be popped or every later draw
                                        // of the frame inherits this rider's transform.
                                        matrixStack.popPose();
                                }
                        });
                }
        }

        private static void renderConnection(
                boolean shouldRender1, boolean shouldRender2, boolean canHaveLight, PreviousConnectionPositions previousConnectionPositions,
                @Nullable ResourceLocation innerSideTexture,
                @Nullable ResourceLocation innerTopTexture,
                @Nullable ResourceLocation innerBottomTexture,
                @Nullable ResourceLocation outerSideTexture,
                @Nullable ResourceLocation outerTopTexture,
                @Nullable ResourceLocation outerBottomTexture,
                PositionAndRotation positionAndRotation, boolean useOffset,
                double vehicleLength, double width, double height, double yOffset, double zOffset, double oscillationAmount, boolean isOnRoute
        ) {
                final ClientLevel clientWorld = Minecraft.getInstance().level;
                if (clientWorld == null) {
                        return;
                }

                final double halfLength = vehicleLength / 2;
                final double newOscillationAmount = -Math.toRadians(oscillationAmount);

                if (shouldRender1 && previousConnectionPositions.isValid()) {
                        final Vector position1 = positionAndRotation.transformForwards(new Vector(-width / 2, yOffset + IGui.SMALL_OFFSET, zOffset - halfLength).rotateZ(newOscillationAmount), Vector::rotateX, Vector::rotateY, Vector::rotateZ, Vector::add);
                        final Vector position2 = positionAndRotation.transformForwards(new Vector(-width / 2, height + yOffset + IGui.SMALL_OFFSET, zOffset - halfLength).rotateZ(newOscillationAmount), Vector::rotateX, Vector::rotateY, Vector::rotateZ, Vector::add);
                        final Vector position3 = positionAndRotation.transformForwards(new Vector(width / 2, height + yOffset + IGui.SMALL_OFFSET, zOffset - halfLength).rotateZ(newOscillationAmount), Vector::rotateX, Vector::rotateY, Vector::rotateZ, Vector::add);
                        final Vector position4 = positionAndRotation.transformForwards(new Vector(width / 2, yOffset + IGui.SMALL_OFFSET, zOffset - halfLength).rotateZ(newOscillationAmount), Vector::rotateX, Vector::rotateY, Vector::rotateZ, Vector::add);

                        final Vector position5 = previousConnectionPositions.position1;
                        final Vector position6 = previousConnectionPositions.position2;
                        final Vector position7 = previousConnectionPositions.position3;
                        final Vector position8 = previousConnectionPositions.position4;

                        final BlockPos blockPosConnection = BlockPos.containing(position1.x(), position1.y() + 1, position1.z());
                        final int lightConnectionRaw = LightTexture.pack(clientWorld.getBrightness(LightLayer.BLOCK, blockPosConnection), clientWorld.getBrightness(LightLayer.SKY, blockPosConnection));
                        // Gangway light (车厢连接处发光): the connection quads draw through the
                        // entityCutout family, so under Beryl the packed light feeds the same
                        // three shader terms as every other entity geometry (see
                        // VulkanCompat#overlayLightForBeryl). The outer bellows used the raw
                        // world light — MTR platforms sit at block light 15, so the squared warm
                        // emission lit the bellows up like a lamp (the "outer glow"). The inner
                        // walkway used flat DEFAULT_LIGHT = pack(15, 15) when the car has
                        // interior lighting — full sky opens Beryl's sun gate AND full block
                        // adds 1.76x warm emission, blowing a white gangway texture past the
                        // bloom threshold (the "inner glow", an overexposed milky doorway).
                        // Both sides are now clamped: the outer follows the same block-light
                        // ceiling as every other EXTERIOR surface (block <= 4, sky truthful),
                        // the lit inner walkway takes the overlay interior clamp (block 8,
                        // sky 11 — clearly lit, never sun-gated, never blooming) and the unlit
                        // inner follows the outer clamp. Plain GL / plain VulkanMod keep the
                        // vanilla lightmap semantics unchanged.
                        final int lightConnection = org.mtr.client.VulkanCompat.capBlockLightForBeryl(lightConnectionRaw);
                        final int lightConnectionInner = canHaveLight && isOnRoute ? org.mtr.client.VulkanCompat.overlayLightForBeryl(IGui.DEFAULT_LIGHT) : lightConnection;

                        MainRenderer.scheduleRender(outerSideTexture, false, QueuedRenderLayer.EXTERIOR, (matrixStack, vertexConsumer, offset) -> {
                                // Sides
                                drawTexture(matrixStack, vertexConsumer, position1, position2, position7, position8, useOffset ? offset : Vec3.ZERO, lightConnection);
                                drawTexture(matrixStack, vertexConsumer, position5, position6, position3, position4, useOffset ? offset : Vec3.ZERO, lightConnection);
                        });

                        MainRenderer.scheduleRender(outerTopTexture, false, QueuedRenderLayer.EXTERIOR, (matrixStack, vertexConsumer, offset) -> {
                                // Top
                                drawTexture(matrixStack, vertexConsumer, position2, position3, position6, position7, useOffset ? offset : Vec3.ZERO, lightConnection);
                        });

                        MainRenderer.scheduleRender(outerBottomTexture, false, QueuedRenderLayer.EXTERIOR, (matrixStack, vertexConsumer, offset) -> {
                                // Bottom
                                drawTexture(matrixStack, vertexConsumer, position4, position1, position8, position5, useOffset ? offset : Vec3.ZERO, lightConnection);
                        });

                        MainRenderer.scheduleRender(innerSideTexture, false, QueuedRenderLayer.EXTERIOR, (matrixStack, vertexConsumer, offset) -> {
                                // Sides
                                drawTexture(matrixStack, vertexConsumer, position8, position7, position2, position1, useOffset ? offset : Vec3.ZERO, lightConnectionInner);
                                drawTexture(matrixStack, vertexConsumer, position4, position3, position6, position5, useOffset ? offset : Vec3.ZERO, lightConnectionInner);
                        });

                        MainRenderer.scheduleRender(innerTopTexture, false, QueuedRenderLayer.EXTERIOR, (matrixStack, vertexConsumer, offset) -> {
                                // Top
                                drawTexture(matrixStack, vertexConsumer, position7, position6, position3, position2, useOffset ? offset : Vec3.ZERO, lightConnectionInner);
                        });

                        MainRenderer.scheduleRender(innerBottomTexture, false, QueuedRenderLayer.EXTERIOR, (matrixStack, vertexConsumer, offset) -> {
                                // Bottom
                                drawTexture(matrixStack, vertexConsumer, position5, position8, position1, position4, useOffset ? offset : Vec3.ZERO, lightConnectionInner);
                        });
                }

                if (shouldRender2) {
                        previousConnectionPositions.position1 = positionAndRotation.transformForwards(new Vector(width / 2, yOffset + IGui.SMALL_OFFSET, -zOffset + halfLength).rotateZ(newOscillationAmount), Vector::rotateX, Vector::rotateY, Vector::rotateZ, Vector::add);
                        previousConnectionPositions.position2 = positionAndRotation.transformForwards(new Vector(width / 2, height + yOffset + IGui.SMALL_OFFSET, -zOffset + halfLength).rotateZ(newOscillationAmount), Vector::rotateX, Vector::rotateY, Vector::rotateZ, Vector::add);
                        previousConnectionPositions.position3 = positionAndRotation.transformForwards(new Vector(-width / 2, height + yOffset + IGui.SMALL_OFFSET, -zOffset + halfLength).rotateZ(newOscillationAmount), Vector::rotateX, Vector::rotateY, Vector::rotateZ, Vector::add);
                        previousConnectionPositions.position4 = positionAndRotation.transformForwards(new Vector(-width / 2, yOffset + IGui.SMALL_OFFSET, -zOffset + halfLength).rotateZ(newOscillationAmount), Vector::rotateX, Vector::rotateY, Vector::rotateZ, Vector::add);
                } else {
                        previousConnectionPositions.position1 = null;
                        previousConnectionPositions.position2 = null;
                        previousConnectionPositions.position3 = null;
                        previousConnectionPositions.position4 = null;
                }
        }

        private static void drawTexture(PoseStack matrixStack, VertexConsumer vertexConsumer, Vector position1, Vector position2, Vector position3, Vector position4, Vec3 offset, int light) {
                IDrawing.drawTexture(
                        matrixStack, vertexConsumer,
                        position1.x(), position1.y(), position1.z(),
                        position2.x(), position2.y(), position2.z(),
                        position3.x(), position3.y(), position3.z(),
                        position4.x(), position4.y(), position4.z(),
                        offset, 0, 0, 1, 1, Direction.UP, GuiHelper.WHITE_COLOR, light
                );
        }

        private static <T> void iterateWithIndex(ObjectArrayList<T> list, IndexedConsumer<T> indexedConsumer) {
                for (int i = 0; i < list.size(); i++) {
                        indexedConsumer.accept(i, list.get(i));
                }
        }

        private static double getPositionFromPercentage(double percentage, double min, double max) {
                return min + Math.max(0, max - min) * percentage;
        }

        public static class RidingPlayerInterpolation {

                private int ridingCar;
                private double previousX;
                private double previousY;
                private double previousZ;
                private long lastUsedMillis;

                public final UUID uuid;
                private final Interpolation interpolationX;
                private final Interpolation interpolationY;
                private final Interpolation interpolationZ;

                public RidingPlayerInterpolation(UUID uuid) {
                        this.uuid = uuid;
                        interpolationX = new Interpolation(VehicleRidingMovement.SEND_UPDATE_FREQUENCY);
                        interpolationY = new Interpolation(VehicleRidingMovement.SEND_UPDATE_FREQUENCY);
                        interpolationZ = new Interpolation(VehicleRidingMovement.SEND_UPDATE_FREQUENCY);
                }
        }

        public static class PreviousConnectionPositions {

                @Nullable
                private Vector position1;
                @Nullable
                private Vector position2;
                @Nullable
                private Vector position3;
                @Nullable
                private Vector position4;

                private boolean isValid() {
                        return position1 != null && position2 != null && position3 != null && position4 != null;
                }
        }

        private static class PreviousGangwayMovementPositions {

                @Nullable
                private GangwayMovementPositions gangwayMovementPositions;
        }

        @FunctionalInterface
        private interface IndexedConsumer<T> {
                void accept(int index, T object);
        }
}
