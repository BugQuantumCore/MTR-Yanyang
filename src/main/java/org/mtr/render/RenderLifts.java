package org.mtr.render;

import com.logisticscraft.occlusionculling.OcclusionCullingInstance;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.mtr.MTR;
import org.mtr.block.BlockLiftTrackFloor;
import org.mtr.client.CustomResourceLoader;
import org.mtr.client.IDrawing;
import org.mtr.client.MinecraftClientData;
import org.mtr.client.VehicleRidingMovement;
import org.mtr.core.data.Lift;
import org.mtr.core.data.LiftDirection;
import org.mtr.core.data.LiftFloor;
import org.mtr.core.data.Position;
import org.mtr.core.tool.Vector;
import org.mtr.data.IGui;
import org.mtr.font.FontRenderHelper;
import org.mtr.font.FontRenderOptions;
import org.mtr.item.ItemLiftRefresher;
import org.mtr.libraries.it.unimi.dsi.fastutil.ints.IntObjectImmutablePair;
import org.mtr.libraries.it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2ObjectLinkedOpenHashMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectBooleanImmutablePair;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectImmutableList;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectObjectImmutablePair;
import org.mtr.model.ModelLift1;
import org.mtr.registry.Items;
import org.mtr.resource.LiftResource;
import org.mtr.tool.Drawing;

import java.awt.*;
import java.util.function.Function;

public class RenderLifts implements IGui {

        private static final int LIFT_DISPLAY_COLOR = 0xFFFF0000;
        private static final float LIFT_DOOR_VALUE = 0.75F;
        private static final float LIFT_FLOOR_PADDING = 0.25F;
        private static final ResourceLocation LIFT_ARROW_TEXTURE = ResourceLocation.fromNamespaceAndPath(MTR.MOD_ID, "textures/block/sign/lift_arrow.png");

        public static void render(long millisElapsed, Vec3 cameraShakeOffset) {
                final Minecraft minecraftClient = Minecraft.getInstance();
                final ClientLevel clientWorld = minecraftClient.level;
                final LocalPlayer clientPlayerEntity = minecraftClient.player;
                if (clientWorld == null || clientPlayerEntity == null) {
                        return;
                }

                final ObjectArrayList<Function<OcclusionCullingInstance, Runnable>> cullingTasks = new ObjectArrayList<>();
                final Vec3 cameraPosition = minecraftClient.gameRenderer.getMainCamera().getPosition();
                final com.logisticscraft.occlusionculling.util.Vec3d camera = new com.logisticscraft.occlusionculling.util.Vec3d(cameraPosition.x, cameraPosition.y, cameraPosition.z);

                final boolean canRide = !clientPlayerEntity.isSpectator();
                final boolean isHoldingRefresher = clientPlayerEntity.isHolding(Items.LIFT_REFRESHER.get());

                MinecraftClientData.getInstance().liftWrapperList.values().forEach(liftWrapper -> {
                        final Lift lift = liftWrapper.getLift();

                        if (isHoldingRefresher) {
                                // Render lift path for debugging
                                final @Nullable LiftFloor[] previousLiftFloor = {null};
                                lift.iterateFloors(liftFloor -> {
                                        final Position position = liftFloor.getPosition();
                                        final StoredMatrixTransformations storedMatrixTransformations = new StoredMatrixTransformations(position.getX(), position.getY(), position.getZ());
                                        MainRenderer.scheduleRender(ResourceLocation.parse("textures/block/redstone_block.png"), false, QueuedRenderLayer.LIGHT, (matrixStack, vertexConsumer, offset) -> {
                                                storedMatrixTransformations.transform(matrixStack, offset);
                                                RenderPSDAPGDoor.MODEL_SMALL_CUBE.render(matrixStack, vertexConsumer, DEFAULT_LIGHT, OverlayTexture.NO_OVERLAY);
                                                matrixStack.popPose();
                                        });

                                        if (previousLiftFloor[0] != null) {
                                                final Position position1 = liftFloor.getPosition();
                                                final Position position2 = previousLiftFloor[0].getPosition();
                                                MainRenderer.scheduleRender(QueuedRenderLayer.LINES, (matrixStack, vertexConsumer, offset) -> {
                                                        final ObjectArrayList<Vector> trackPositions = ItemLiftRefresher.findPath(clientWorld, position1, position2);
                                                        for (int i = 1; i < trackPositions.size(); i++) {
                                                                IDrawing.drawLineInWorld(
                                                                        matrixStack,
                                                                        vertexConsumer,
                                                                        (float) (trackPositions.get(i - 1).x() - offset.x + 0.5),
                                                                        (float) (trackPositions.get(i - 1).y() - offset.y + 0.5),
                                                                        (float) (trackPositions.get(i - 1).z() - offset.z + 0.5),
                                                                        (float) (trackPositions.get(i).x() - offset.x + 0.5),
                                                                        (float) (trackPositions.get(i).y() - offset.y + 0.5),
                                                                        (float) (trackPositions.get(i).z() - offset.z + 0.5),
                                                                        ARGB_WHITE
                                                                );
                                                        }
                                                });
                                        }

                                        previousLiftFloor[0] = liftFloor;
                                });
                        }

                        // Calculating vehicle transformations in advance
                        final PositionAndRotation absolutePositionAndRotation = getLiftPositionAndRotation(clientWorld, lift);
                        // Distance cull against the real view distance before the occlusion query and the
                        // costly door scan / text layout / model scheduling below. The occlusion instance
                        // is capped at 32 chunks, so a smaller render distance previously let lifts
                        // hundreds of blocks away through every frame.
                        final double liftExtent = Math.max(lift.getHeight(), Math.max(lift.getWidth(), lift.getDepth()));
                        final double liftX = absolutePositionAndRotation.position.x();
                        final double liftY = absolutePositionAndRotation.position.y();
                        final double liftZ = absolutePositionAndRotation.position.z();
                        if (org.mtr.tool.CullingHelper.getDistanceFromCameraToBox(liftX - liftExtent, liftY - liftExtent, liftZ - liftExtent, liftX + liftExtent, liftY + liftExtent, liftZ + liftExtent) == Integer.MAX_VALUE) {
                                liftWrapper.shouldRender = false;
                                return;
                        }
                        cullingTasks.add(occlusionCullingInstance -> {
                                final double longestDimension = Math.max(lift.getHeight(), Math.max(lift.getWidth(), lift.getDepth()));
                                final boolean shouldRender = occlusionCullingInstance.isAABBVisible(new com.logisticscraft.occlusionculling.util.Vec3d(
                                        absolutePositionAndRotation.position.x() - longestDimension,
                                        absolutePositionAndRotation.position.y() - longestDimension,
                                        absolutePositionAndRotation.position.z() - longestDimension
                                ), new com.logisticscraft.occlusionculling.util.Vec3d(
                                        absolutePositionAndRotation.position.x() + longestDimension,
                                        absolutePositionAndRotation.position.y() + longestDimension,
                                        absolutePositionAndRotation.position.z() + longestDimension
                                ), camera);
                                return () -> liftWrapper.shouldRender = shouldRender;
                        });

                        if (liftWrapper.shouldRender) {
                                // Riding offset
                                final IntObjectImmutablePair<ObjectObjectImmutablePair<@Nullable Vec3, @Nullable Double>> ridingVehicleCarNumberAndOffset = VehicleRidingMovement.getRidingVehicleCarNumberAndOffset(lift.getId());
                                final PositionAndRotation ridingCarPositionAndRotation;
                                final Vec3 offsetVector;
                                final Double offsetRotation;
                                if (ridingVehicleCarNumberAndOffset == null) {
                                        ridingCarPositionAndRotation = null;
                                        offsetVector = null;
                                        offsetRotation = null;
                                } else {
                                        ridingCarPositionAndRotation = absolutePositionAndRotation;
                                        offsetVector = ridingVehicleCarNumberAndOffset.right().left();
                                        offsetRotation = ridingVehicleCarNumberAndOffset.right().right();
                                }

                                final PositionAndRotation renderingPositionAndRotation = RenderVehicles.getRenderPositionAndRotation(offsetVector, offsetRotation, ridingCarPositionAndRotation, absolutePositionAndRotation, cameraShakeOffset);

                                // A temporary list to store all floors and doorways
                                final ObjectArrayList<ObjectBooleanImmutablePair<AABB>> floorsAndDoorways = new ObjectArrayList<>();
                                // Find open doorways (close to platform blocks, unlocked platform screen doors, or unlocked automatic platform gates)
                                final ObjectArrayList<AABB> openDoorways = new ObjectArrayList<>();

                                final AABB doorway1 = new AABB(-LIFT_DOOR_VALUE, 0, -lift.getDepth() / 2 + LIFT_FLOOR_PADDING, LIFT_DOOR_VALUE, 0, -lift.getDepth() / 2);
                                final AABB doorway2 = new AABB(-LIFT_DOOR_VALUE, 0, lift.getDepth() / 2 - LIFT_FLOOR_PADDING, LIFT_DOOR_VALUE, 0, lift.getDepth() / 2);
                                final boolean doorway1Open;
                                final boolean doorway2Open;
                                if (lift.hasCoolDown()) {
                                        doorway1Open = RenderVehicleHelper.checkAndOpenNearbyDoors(doorway1, absolutePositionAndRotation, Math.min(lift.getDoorValue(), LIFT_DOOR_VALUE));
                                        doorway2Open = lift.getIsDoubleSided() && RenderVehicleHelper.checkAndOpenNearbyDoors(doorway2, absolutePositionAndRotation, Math.min(lift.getDoorValue(), LIFT_DOOR_VALUE));
                                        if (doorway1Open) {
                                                openDoorways.add(doorway1);
                                        }
                                        if (doorway2Open) {
                                                openDoorways.add(doorway2);
                                        }
                                } else {
                                        doorway1Open = false;
                                        doorway2Open = false;
                                }

                                if (canRide) {
                                        // Player position relative to the car
                                        final Vec3 playerPosition = absolutePositionAndRotation.transformBackwards(clientPlayerEntity.position(), Vec3::xRot, Vec3::yRot, Vec3::zRot, Vec3::add);
                                        // Check and mount player
                                        VehicleRidingMovement.startRiding(openDoorways, 0, 0, lift.getId(), 0, playerPosition.x, playerPosition.y, playerPosition.z, absolutePositionAndRotation.yaw);

                                        final AABB floor = new AABB(-lift.getWidth() / 2 + LIFT_FLOOR_PADDING, 0, -lift.getDepth() / 2 + LIFT_FLOOR_PADDING, lift.getWidth() / 2 - LIFT_FLOOR_PADDING, 0, lift.getDepth() / 2 - LIFT_FLOOR_PADDING);
                                        floorsAndDoorways.add(new ObjectBooleanImmutablePair<>(floor, true));
                                        RenderVehicleHelper.renderFloorOrDoorway(floor, ARGB_WHITE, playerPosition, renderingPositionAndRotation, offsetVector == null);

                                        openDoorways.forEach(doorway -> {
                                                floorsAndDoorways.add(new ObjectBooleanImmutablePair<>(doorway, false));
                                                RenderVehicleHelper.renderFloorOrDoorway(doorway, 0xFFFF0000, playerPosition, renderingPositionAndRotation, offsetVector == null);
                                        });
                                }

                                // Render the lift
                                final StoredMatrixTransformations storedMatrixTransformations = RenderVehicles.getStoredMatrixTransformations(offsetVector == null, renderingPositionAndRotation, 0);
                                // Render the lift car model, ported from the YanYang 4.0.5 ModelLift1.
                                // The model is parameterised by the lift dimensions, so it is cached per lift id
                                // and rebuilt only when the customisation changes.
                                final LiftResource liftResource = getLiftResource(lift.getStyle());
                                if (liftResource != null) {
                                        getLiftModel(lift).render(
                                                        storedMatrixTransformations,
                                                        liftResource.getTexture(),
                                                        absolutePositionAndRotation.light,
                                                        doorway1Open ? lift.getDoorValue() / LIFT_DOOR_VALUE : 0,
                                                        doorway2Open ? lift.getDoorValue() / LIFT_DOOR_VALUE : 0
                                        );
                                }

                                // Render the display inside the lift
                                for (int i = 0; i < (lift.getIsDoubleSided() ? 2 : 1); i++) {
                                        final boolean shouldRotate = i == 0;
                                        final StoredMatrixTransformations storedMatrixTransformationsNew = storedMatrixTransformations.copy();
                                        storedMatrixTransformationsNew.add(matrixStack -> {
                                                if (shouldRotate) {
                                                        Drawing.rotateYDegrees(matrixStack, 180);
                                                }
                                                matrixStack.translate(0.875F, -1.5, lift.getDepth() / 2 - 0.25 - SMALL_OFFSET);
                                        });
                                        renderLiftDisplay(storedMatrixTransformationsNew, clientWorld, lift, 0.1875F, 0.3125F);
                                }

                                if (canRide) {
                                        // Main logic for player movement inside the car
                                        VehicleRidingMovement.movePlayer(
                                                millisElapsed, lift.getId(), 0,
                                                floorsAndDoorways,
                                                null, null, null,
                                                absolutePositionAndRotation
                                        );
                                }
                        }
                });

                MainRenderer.WORKER_THREAD.scheduleLifts(occlusionCullingInstance -> {
                        final ObjectArrayList<Runnable> tasks = new ObjectArrayList<>();
                        cullingTasks.forEach(occlusionCullingInstanceRunnableFunction -> tasks.add(occlusionCullingInstanceRunnableFunction.apply(occlusionCullingInstance)));
                        minecraftClient.execute(() -> tasks.forEach(Runnable::run));
                });
        }

        public static void renderLiftDisplay(StoredMatrixTransformations storedMatrixTransformations, ClientLevel world, Lift lift, float width, float height) {
                // A lift with no current floor (empty / out-of-sync floor list) has no floor
                // position to sample; fall back to its first floor, then to an arbitrary
                // position whose block entity lookup simply misses.
                final LiftFloor currentFloor = lift.getCurrentFloor();
                final BlockPos displayPos;
                if (currentFloor != null) {
                        displayPos = MTR.positionToBlockPos(currentFloor.getPosition());
                } else {
                        final ObjectArrayList<LiftFloor> floors = new ObjectArrayList<>();
                        lift.iterateFloors(floors::add);
                        displayPos = floors.isEmpty() ? BlockPos.ZERO : MTR.positionToBlockPos(floors.getFirst().getPosition());
                }
                final ObjectObjectImmutablePair<LiftDirection, ObjectObjectImmutablePair<String, String>> liftDetails = getLiftDetails(world, lift, displayPos);
                final LiftDirection liftDirection = liftDetails.left();

                MainRenderer.scheduleTextRender((matrixStack, offset) -> {
                        storedMatrixTransformations.transform(matrixStack, offset);
                        FontRenderHelper.render(matrixStack,
                                liftDetails.right().left(),
                                FontRenderOptions.builder()
                                        .horizontalTextAlignment(FontRenderOptions.Alignment.CENTER)
                                        .verticalTextAlignment(FontRenderOptions.Alignment.END)
                                        .horizontalPositioning(FontRenderOptions.Alignment.CENTER)
                                        .verticalPositioning(FontRenderOptions.Alignment.END)
                                        .offsetY(height)
                                        .horizontalSpace(width * 0.8F)
                                        .verticalSpace(width * 0.6F)
                                        .color(new Color(LIFT_DISPLAY_COLOR))
                                        .textOverflow(FontRenderOptions.TextOverflow.COMPRESS)
                                        .build()
                        );
                        matrixStack.popPose();
                });

                if (liftDirection != LiftDirection.NONE) {
                        MainRenderer.scheduleRender(LIFT_ARROW_TEXTURE, false, QueuedRenderLayer.LIGHT_TRANSLUCENT, (matrixStack, vertexConsumer, offset) -> {
                                storedMatrixTransformations.transform(matrixStack, offset);
                                IDrawing.drawTexture(matrixStack, vertexConsumer, -width / 6, 0, width / 3, width / 3, 0, liftDirection == LiftDirection.UP ? 0 : 1, 1, liftDirection == LiftDirection.UP ? 1 : 0, Direction.UP, LIFT_DISPLAY_COLOR, DEFAULT_LIGHT);
                                matrixStack.popPose();
                        });
                }
        }

        public static ObjectObjectImmutablePair<LiftDirection, ObjectObjectImmutablePair<String, String>> getLiftDetails(ClientLevel world, Lift lift, BlockPos blockPos) {
                // A lift whose floor list is empty (or out of sync on the client) has no current
                // floor; dereferencing it used to crash the lift renderer.
                final @Nullable LiftFloor liftFloor = lift.getCurrentFloor();
                final BlockEntity floorEntity = world.getBlockEntity(blockPos);
                final String floorNumber;
                final String floorDescription;

                if (floorEntity instanceof BlockLiftTrackFloor.LiftTrackFloorBlockEntity liftTrackFloorBlockEntity) {
                        floorNumber = liftTrackFloorBlockEntity.getFloorNumber();
                        floorDescription = liftTrackFloorBlockEntity.getFloorDescription();
                } else if (liftFloor != null) {
                        floorNumber = liftFloor.getNumber();
                        floorDescription = liftFloor.getDescription();
                } else {
                        floorNumber = "";
                        floorDescription = "";
                }

                return new ObjectObjectImmutablePair<>(lift.getDirection(), new ObjectObjectImmutablePair<>(floorNumber, floorDescription));
        }

        /**
         * @return the lift resource for the given style id, the first registered lift as a
         *         fallback, or {@code null} when no lift resource is loaded at all (so the
         *         caller can skip the model instead of crashing on an empty list)
         */
        @Nullable
        public static LiftResource getLiftResource(@Nullable String liftId) {
                final LiftResource liftResource;

                if (liftId == null) {
                        liftResource = null;
                } else {
                        final @Nullable LiftResource[] tempLiftResource = {null};
                        CustomResourceLoader.getLiftById(liftId, newLiftResource -> tempLiftResource[0] = newLiftResource);
                        liftResource = tempLiftResource[0];
                }

                if (liftResource != null) {
                        return liftResource;
                }
                final ObjectImmutableList<LiftResource> lifts = CustomResourceLoader.getLifts();
                return lifts.isEmpty() ? null : lifts.getFirst();
        }

        /**
         * Cache of parameterised lift car models, keyed by lift id. The YanYang ModelLift1 build
         * allocates the full block/cube list for the floor plan, so it must not run per frame;
         * entries are rebuilt only when the lift dimensions change.
         */
        private static final Long2ObjectLinkedOpenHashMap<LiftModelCacheEntry> LIFT_MODEL_CACHE = new Long2ObjectLinkedOpenHashMap<>();
        private static final int LIFT_MODEL_CACHE_LIMIT = 256;

        private static ModelLift1 getLiftModel(Lift lift) {
                final int height = (int) Math.round(lift.getHeight() * 2);
                final int width = (int) Math.round(lift.getWidth());
                final int depth = (int) Math.round(lift.getDepth());
                final boolean doubleSided = lift.getIsDoubleSided();

                final LiftModelCacheEntry cached = LIFT_MODEL_CACHE.getAndMoveToFirst(lift.getId());
                if (cached != null && cached.height == height && cached.width == width && cached.depth == depth && cached.doubleSided == doubleSided) {
                        return cached.model;
                }

                final ModelLift1 model = new ModelLift1(height, width, depth, doubleSided);
                LIFT_MODEL_CACHE.putAndMoveToFirst(lift.getId(), new LiftModelCacheEntry(model, height, width, depth, doubleSided));
                while (LIFT_MODEL_CACHE.size() > LIFT_MODEL_CACHE_LIMIT) {
                        LIFT_MODEL_CACHE.removeLast();
                }
                return model;
        }

        private record LiftModelCacheEntry(ModelLift1 model, int height, int width, int depth, boolean doubleSided) {
        }

        private static PositionAndRotation getLiftPositionAndRotation(ClientLevel clientWorld, Lift lift) {
                final Vector position = lift.getPosition((floorPosition1, floorPosition2) -> findPathCached(clientWorld, floorPosition1, floorPosition2));
                return new PositionAndRotation(new Vector(
                        position.x() + lift.getOffsetX(),
                        position.y() + lift.getOffsetY(),
                        position.z() + lift.getOffsetZ()
                ), -Math.PI / 2 - lift.getAngle().angleRadians, 0, 0);
        }

        /**
         * Cache for lift track paths. The underlying {@link ItemLiftRefresher#findPath} is a
         * recursive world scan that used to run every frame for every lift (including idle
         * lifts, since the floor-interval check is closed). Floor positions only change when
         * the lift is re-customised, so results are memoised per floor pair and expired after
         * {@value #LIFT_PATH_CACHE_TTL} milliseconds so world edits along the shaft are picked
         * up quickly.
         */
        @Nullable
        private static ClientLevel liftPathCacheLevel;
        private static final Object2ObjectLinkedOpenHashMap<ObjectObjectImmutablePair<Position, Position>, CachedLiftPath> liftPathCache = new Object2ObjectLinkedOpenHashMap<>();
        private static final long LIFT_PATH_CACHE_TTL = 2000;

        /**
         * Drops the memoised shaft paths and the world reference they were built from (client
         * disconnect, world or dimension change). Until this existed the disconnect hook left the
         * previous {@code ClientLevel} — its chunks, entities and block entities — reachable
         * from this static for as long as the title screen stayed open.
         */
        public static void clearPathCache() {
                liftPathCache.clear();
                liftPathCacheLevel = null;
        }
        /**
         * Per-entry expiry jitter. The previous global-TTL design expired the whole cache at
         * once every {@link #LIFT_PATH_CACHE_TTL} milliseconds, so every lift in the world ran
         * its recursive shaft scan in the <em>same</em> frame — a periodic stutter every two
         * seconds. Entries now expire individually, their expiries spread over a jitter window,
         * so at most a few scans land in any one frame.
         */
        private static final long LIFT_PATH_CACHE_JITTER = 3000;
        private static final int LIFT_PATH_CACHE_LIMIT = 1024;

        private record CachedLiftPath(ObjectArrayList<Vector> path, long expiry) {
        }

        private static ObjectArrayList<Vector> findPathCached(ClientLevel clientWorld, Position startPosition, Position endPosition) {
                if (clientWorld != liftPathCacheLevel) {
                        liftPathCache.clear();
                        liftPathCacheLevel = clientWorld;
                }

                final ObjectObjectImmutablePair<Position, Position> key = new ObjectObjectImmutablePair<>(startPosition, endPosition);
                final long now = System.currentTimeMillis();
                CachedLiftPath cached = liftPathCache.getAndMoveToFirst(key);
                if (cached == null || now >= cached.expiry()) {
                        final ObjectArrayList<Vector> path = ItemLiftRefresher.findPath(clientWorld, startPosition, endPosition);
                        cached = new CachedLiftPath(path, now + LIFT_PATH_CACHE_TTL + Math.floorMod(startPosition.getX() * 31 + endPosition.getX() + endPosition.getZ() * 7, LIFT_PATH_CACHE_JITTER));
                        liftPathCache.putAndMoveToFirst(key, cached);
                        while (liftPathCache.size() > LIFT_PATH_CACHE_LIMIT) {
                                // Evict the least-recently-used entry, never the whole cache: a
                                // mass clear would put every lift's shaft scan into one frame again.
                                liftPathCache.removeLast();
                        }
                }
                return cached.path();
        }
}
