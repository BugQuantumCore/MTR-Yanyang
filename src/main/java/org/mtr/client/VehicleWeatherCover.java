package org.mtr.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.mtr.MTR;
import org.mtr.core.data.Vehicle;
import org.mtr.core.data.VehicleCar;
import org.mtr.data.VehicleExtension;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectImmutableList;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectObjectImmutablePair;
import org.mtr.render.PositionAndRotation;
import org.mtr.render.RenderVehicleHelper;
import org.mtr.resource.VehicleResourceCache;

import java.util.List;

/**
 * Weather shelter of train cars (ported from the official repo's rain-cover branch).
 *
 * <p>{@code WEATHER_COVER} model parts declare roof-like boxes (see
 * {@link VehicleResourceCache#weatherCoverBoxes}). Every client tick this class caches the
 * world pose of every car that declares one and {@link #hasWeatherCoverAt} answers whether a
 * world position sits under such a box. The client-only {@code BiomeWeatherCoverMixin} turns
 * that answer into "no precipitation" for the position, so neither the weather renderer nor
 * the splash/sound pass — and nothing that asks the level whether it is raining there — sees
 * rain or snow under a sheltered car.</p>
 *
 * <p><b>Threading</b> — the snapshot is an immutable list behind a volatile field: the client
 * thread replaces it (see {@link #tick()}), any thread may read it. The integrated server
 * (singleplayer) queries {@code Biome#getPrecipitationAt} on its own thread; on a dedicated
 * server this class is never ticked and the snapshot stays empty, making every query a no-op.</p>
 */
public final class VehicleWeatherCover {

        /**
         * A car is only a candidate when the query is within its longest dimension plus this
         * padding of the car centre — anything farther is certainly outside every cover box.
         */
        private static final double WEATHER_COVER_CHECK_PADDING = 2;

        /**
         * Vehicles whose head is farther than this (Manhattan distance) from the local player
         * are left out of the snapshot: weather is only ever queried around the camera, and
         * skipping far consists keeps the per-tick rebuild proportional to what is in view.
         */
        private static final double REFERENCE_DISTANCE = 64;

        /** Immutable; replaced atomically by {@link #tick()}, read from any thread. */
        private static volatile List<CachedWeatherCover> cachedWeatherCovers = List.of();
        private static long lastBadVehicleWarnMillis;

        /**
         * @return whether the world position is under a train car's weather cover
         */
        public static boolean hasWeatherCoverAt(double x, double y, double z) {
                for (final CachedWeatherCover cachedWeatherCover : cachedWeatherCovers) {
                        if (cachedWeatherCover.hasWeatherCoverAt(x, y, z)) {
                                return true;
                        }
                }

                return false;
        }

        /**
         * Rebuilds the snapshot from the client's vehicle state. Client thread only, once per
         * client tick.
         */
        public static void tick() {
                final LocalPlayer clientPlayerEntity = Minecraft.getInstance().player;
                if (clientPlayerEntity == null) {
                        clear();
                        return;
                }

                final ObjectArrayList<CachedWeatherCover> newCachedWeatherCovers = new ObjectArrayList<>();
                final double playerX = clientPlayerEntity.getX();
                final double playerY = clientPlayerEntity.getY();
                final double playerZ = clientPlayerEntity.getZ();
                MinecraftClientData.getInstance().vehicles.forEach(vehicle -> {
                        try {
                                final Vehicle.PositionAndTiltAngle headPosition = vehicle.getHeadPositionAndTiltAngle();
                                if (headPosition != null && Math.abs(headPosition.position().x() - playerX) + Math.abs(headPosition.position().y() - playerY) + Math.abs(headPosition.position().z() - playerZ) > REFERENCE_DISTANCE + vehicle.vehicleExtraData.getTotalVehicleLength() * 2) {
                                        return;
                                }

                                final ObjectArrayList<ObjectObjectImmutablePair<VehicleCar, ObjectArrayList<Vehicle.BogiePosition>>> vehicleCarsAndPositions = vehicle.getSmoothedVehicleCarsAndPositions(0);
                                for (int carNumber = 0; carNumber < vehicleCarsAndPositions.size(); carNumber++) {
                                        addCachedWeatherCover(newCachedWeatherCovers, vehicle, vehicleCarsAndPositions.get(carNumber), carNumber);
                                }
                        } catch (RuntimeException e) {
                                // One malformed vehicle state must not break the client tick / the
                                // snapshot for every other train; its weather cover is skipped until
                                // its data is consistent again. Rate-limit the report to once per 5 s.
                                final long now = System.currentTimeMillis();
                                if (now - lastBadVehicleWarnMillis >= 5000) {
                                        lastBadVehicleWarnMillis = now;
                                        MTR.LOGGER.warn("Skipping weather cover for vehicle [{}]: {}", vehicle.getId(), e.getMessage());
                                }
                        }
                });
                cachedWeatherCovers = List.copyOf(newCachedWeatherCovers);
        }

        /**
         * Drops every cached cover (client disconnect, dimension change).
         */
        public static void clear() {
                cachedWeatherCovers = List.of();
        }

        private static void addCachedWeatherCover(ObjectArrayList<CachedWeatherCover> cachedWeatherCovers, VehicleExtension vehicle, ObjectObjectImmutablePair<VehicleCar, ObjectArrayList<Vehicle.BogiePosition>> vehicleCarAndPosition, int carNumber) {
                final VehicleCar vehicleCar = vehicleCarAndPosition.left();
                final VehicleResourceCache[] vehicleResourceCache = {null};
                CustomResourceLoader.getVehicleById(vehicle.getTransportMode(), vehicleCar.getVehicleId(), vehicleResourceDetails -> vehicleResourceCache[0] = vehicleResourceDetails.left().getCachedVehicleResource(carNumber, vehicle.vehicleExtraData.immutableVehicleCars.size()));
                final VehicleResourceCache vehicleResourceCacheResolved = vehicleResourceCache[0];
                if (vehicleResourceCacheResolved == null || vehicleResourceCacheResolved.weatherCoverBoxes.isEmpty()) {
                        return;
                }

                final ObjectArrayList<PositionAndRotation> bogiePositions = new ObjectArrayList<>();
                final double tiltMultiplier = vehicle.getReversed() ? -1 : 1;
                vehicleCarAndPosition.right().forEach(bogiePosition -> {
                        final Vehicle.PositionAndTiltAngle positionAndTiltAngle1 = bogiePosition.positionAndTiltAngle1();
                        final Vehicle.PositionAndTiltAngle positionAndTiltAngle2 = bogiePosition.positionAndTiltAngle2();
                        bogiePositions.add(new PositionAndRotation(positionAndTiltAngle1.position(), positionAndTiltAngle2.position(), positionAndTiltAngle1.tiltAngle() * tiltMultiplier, positionAndTiltAngle2.tiltAngle() * tiltMultiplier, true));
                });
                if (bogiePositions.isEmpty()) {
                        // PositionAndRotation with no bogie falls back to (0, 0, 0): that would
                        // shelter the world origin under a cover for a car whose pose is not
                        // resolved yet. Skip until its bogies are known.
                        return;
                }
                final PositionAndRotation positionAndRotation = new PositionAndRotation(bogiePositions, vehicleCar, vehicle.getTransportMode().hasPitchAscending || vehicle.getTransportMode().hasPitchDescending);
                final double[] longestDimensions = vehicle.persistentVehicleData.longestDimensions;
                final double longestDimension = (carNumber < longestDimensions.length ? longestDimensions[carNumber] : Math.max(vehicleCar.getLength(), vehicleCar.getWidth())) + WEATHER_COVER_CHECK_PADDING;
                cachedWeatherCovers.add(new CachedWeatherCover(positionAndRotation, longestDimension, vehicleResourceCacheResolved.weatherCoverBoxes));
        }

        private static final class CachedWeatherCover {

                private final PositionAndRotation positionAndRotation;
                private final double longestDimension;
                private final ObjectImmutableList<AABB> weatherCoverBoxes;

                private CachedWeatherCover(PositionAndRotation positionAndRotation, double longestDimension, ObjectImmutableList<AABB> weatherCoverBoxes) {
                        this.positionAndRotation = positionAndRotation;
                        this.longestDimension = longestDimension;
                        this.weatherCoverBoxes = weatherCoverBoxes;
                }

                private boolean hasWeatherCoverAt(double x, double y, double z) {
                        final double positionX = positionAndRotation.position.x();
                        final double positionY = positionAndRotation.position.y();
                        final double positionZ = positionAndRotation.position.z();
                        if (Math.abs(x - positionX) > longestDimension || Math.abs(y - positionY) > longestDimension || Math.abs(z - positionZ) > longestDimension) {
                                return false;
                        }

                        final Vec3 relativePosition = positionAndRotation.transformBackwards(new Vec3(x, y, z), Vec3::xRot, Vec3::yRot, Vec3::zRot, Vec3::add);
                        for (final AABB weatherCoverBox : weatherCoverBoxes) {
                                if (RenderVehicleHelper.isBelowWeatherCover(weatherCoverBox, relativePosition.x, relativePosition.y, relativePosition.z)) {
                                        return true;
                                }
                        }

                        return false;
                }
        }
}
