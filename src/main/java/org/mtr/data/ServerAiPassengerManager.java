package org.mtr.data;

import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.mtr.MTR;
import org.mtr.core.data.Home;
import org.mtr.core.data.Landmark;
import org.mtr.core.data.Passenger;
import org.mtr.core.data.PassengerDirection;
import org.mtr.core.data.Platform;
import org.mtr.core.data.Rail;
import org.mtr.core.data.Siding;
import org.mtr.core.data.SimpleAreaBase;
import org.mtr.core.data.Vehicle;
import org.mtr.core.simulation.Simulator;
import org.mtr.core.tool.Utilities;
import org.mtr.core.tool.Vector;
import org.mtr.entity.PassengerEntity;
import org.mtr.libraries.it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.registry.PassengerEntityTypes;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/**
 * Spawns and drives the real {@code mtr:passenger} entities ({@link PassengerEntity}) that
 * represent Transport Simulation Core AI passengers near online players.
 *
 * <p>The manager runs on the server thread once per server level tick. Every two ticks it asks
 * the simulator thread for a lightweight snapshot of the passengers near real players (the
 * simulator data is only touched on the simulator thread). On the server thread every snapshot
 * pose is resolved against the {@link ServerLevel}: deterministic wander/standing points are
 * ground-snapped with the same block scan the old client renderer used, walking legs are
 * interpolated along the standable surface, and on-board passengers are placed deterministically
 * inside their vehicle car. Each pose is handed to the matching {@link PassengerEntity}, which
 * walks there through vanilla mob physics and animation.</p>
 *
 * <p>Entities are tracked to clients with the ordinary vanilla entity-tracking path, so clients
 * no longer synthesise passenger entities from render passes: the entity definition, the
 * server-side collision box, the client-side hit-box and the rendered player model all describe
 * the same {@code mtr:passenger} mob.</p>
 */
public final class ServerAiPassengerManager {

	/** Max distance (blocks) from any real player for a passenger to be spawned. */
	private static final double SEARCH_RADIUS = 96.0;
	private static final double SEARCH_RADIUS_SQUARED = SEARCH_RADIUS * SEARCH_RADIUS;
	/** Upper bound of concurrently live passenger entities per dimension. */
	private static final int MAX_PASSENGERS = 64;
	/** New entities created per snapshot to spread entity construction cost. */
	private static final int MAX_CREATIONS_PER_SNAPSHOT = 8;
	/** Ticks without appearing in a snapshot before an entity is discarded. */
	private static final int STALE_TICKS = 60;
	/** Snapshot cadence in server ticks. */
	private static final int SNAPSHOT_INTERVAL_TICKS = 2;
	/** Target jumps beyond this distance (blocks) snap the entity instead of walking across the map. */
	private static final double TELEPORT_SNAP_DISTANCE_SQUARED = 64.0;

	/** Walk-cycle constants mirrored from the former client renderer (milliseconds, blocks/ms). */
	private static final long MIN_MOVE_TIME = 10 * Utilities.MILLIS_PER_SECOND;
	private static final long MAX_MOVE_TIME = 40 * Utilities.MILLIS_PER_SECOND;
	private static final double MIN_WALKING_SPEED = 1D / Utilities.MILLIS_PER_SECOND;
	private static final double MAX_WALKING_SPEED = 4D / Utilities.MILLIS_PER_SECOND;
	private static final double TURNING_TIME = 1000;
	private static final long RESOLUTION = 1000000;
	private static final long GOLDEN_RATIO_FRACTION = 0x9E3779B97F4A7C15L;

	private static final Object2ObjectOpenHashMap<ServerLevel, LevelState> LEVEL_STATES = new Object2ObjectOpenHashMap<>();
	private static long globalTick;

	private ServerAiPassengerManager() {
	}

	/**
	 * Advances passenger entities for one server level. Called once per server tick from the
	 * server level tick hook.
	 *
	 * @param level     the server level
	 * @param simulator the matching TSC simulator, or {@code null} when unavailable
	 */
	public static void tick(ServerLevel level, @Nullable Simulator simulator) {
		globalTick++;
		if (simulator == null) {
			return;
		}

		final LevelState state = LEVEL_STATES.computeIfAbsent(level, ignored -> new LevelState(level));
		state.serverTick++;

		final Snapshot snapshot = state.pendingSnapshot;
		if (snapshot != null && snapshot.sequence() != state.appliedSequence) {
			state.appliedSequence = snapshot.sequence();
			applySnapshot(state, snapshot);
		}

		pruneStale(state);

		if (!state.requestInFlight && state.serverTick % SNAPSHOT_INTERVAL_TICKS == 0) {
			final ObjectArrayList<double[]> realPlayerPositions = new ObjectArrayList<>();
			final List<ServerPlayer> players = level.players();
			for (int i = 0; i < players.size(); i++) {
				final ServerPlayer player = players.get(i);
				if (!player.isRemoved()) {
					realPlayerPositions.add(new double[]{player.getX(), player.getY(), player.getZ()});
				}
			}
			if (!realPlayerPositions.isEmpty()) {
				state.requestInFlight = true;
				final long sequence = ++state.snapshotSequence;
				try {
					simulator.run(() -> {
						try {
							final List<PassengerSnapshot> computed = computeSnapshot(simulator, realPlayerPositions);
							if (state.active) {
								state.pendingSnapshot = new Snapshot(sequence, computed);
							}
						} catch (Throwable t) {
							logSnapshotFailure(state, t);
						} finally {
							state.requestInFlight = false;
						}
					});
				} catch (Throwable t) {
					state.requestInFlight = false;
					logSnapshotFailure(state, t);
				}
			}
		}
	}

	/** Discards every passenger entity from all levels (server stopping / world unload). */
	public static void clearAll() {
		for (final LevelState state : LEVEL_STATES.values()) {
			state.active = false;
			for (final StateEntry entry : state.entities.values()) {
				removeEntity(entry);
			}
			state.entities.clear();
			state.pendingSnapshot = null;
		}
		LEVEL_STATES.clear();
	}

	private static void applySnapshot(LevelState state, Snapshot snapshot) {
		int created = 0;
		final ServerLevel level = state.level;
		for (int i = 0; i < snapshot.passengers().size(); i++) {
			final PassengerSnapshot ps = snapshot.passengers().get(i);
			final ResolvedPose pose;
			try {
				pose = resolveSnapshot(level, ps);
			} catch (Throwable t) {
				logFailure("resolve-passenger-" + ps.passengerId(), t);
				continue;
			}
			if (pose == null || !Double.isFinite(pose.x) || !Double.isFinite(pose.y) || !Double.isFinite(pose.z) || !Float.isFinite(pose.yawDegrees)) {
				continue;
			}

			final String name = sanitizeName(ps.name(), ps.passengerId());
			StateEntry entry = state.entities.get(ps.passengerId());
			if (entry == null) {
				if (state.entities.size() >= MAX_PASSENGERS || created >= MAX_CREATIONS_PER_SNAPSHOT) {
					continue;
				}
				try {
					final PassengerEntity entity = new PassengerEntity(PassengerEntityTypes.PASSENGER.get(), level);
					entity.setUUID(new UUID(ps.passengerId(), 0));
					entity.setCustomName(Component.literal(name));
					entity.setCustomNameVisible(true);
					entity.moveTo(pose.x, pose.y, pose.z, pose.yawDegrees, 0.0F);
					entity.setYRot(pose.yawDegrees);
					entity.setYHeadRot(pose.yawDegrees);
					entity.setYBodyRot(pose.yawDegrees);
					entity.setOldPosAndRot();
					entity.setDeltaMovement(Vec3.ZERO);
					entity.setNoGravity(pose.onVehicle);
					entity.setPassengerTarget(pose.x, pose.y, pose.z, pose.yawDegrees, pose.speed, pose.onVehicle, 0, 0, 0);
					if (!level.addFreshEntity(entity)) {
						entity.discard();
						continue;
					}
					entry = new StateEntry(entity, name, pose.x, pose.y, pose.z, pose.yawDegrees, pose.onVehicle);
					state.entities.put(ps.passengerId(), entry);
					created++;
				} catch (Throwable t) {
					logFailure("create-passenger-" + ps.passengerId(), t);
					continue;
				}
			} else {
				final PassengerEntity entity = entry.entity;
				if (entity.isRemoved()) {
					state.entities.remove(ps.passengerId());
					continue;
				}
				if (!entry.name.equals(name)) {
					entry.name = name;
					entity.setCustomName(Component.literal(name));
				}
				final double stepX = pose.x - entry.targetX;
				final double stepY = pose.y - entry.targetY;
				final double stepZ = pose.z - entry.targetZ;
				final double stepSquared = stepX * stepX + stepY * stepY + stepZ * stepZ;
				if (!Double.isFinite(stepSquared) || stepSquared > TELEPORT_SNAP_DISTANCE_SQUARED || pose.onVehicle != entry.onVehicle) {
					// Re-planned leg across the map / boarding transition: place directly and
					// restart the target velocity history.
					entity.moveTo(pose.x, pose.y, pose.z, pose.yawDegrees, 0.0F);
					entity.setYRot(pose.yawDegrees);
					entity.setYHeadRot(pose.yawDegrees);
					entity.setYBodyRot(pose.yawDegrees);
					entity.setOldPosAndRot();
					entity.setDeltaMovement(Vec3.ZERO);
					entity.setNoGravity(pose.onVehicle);
					entity.setPassengerTarget(pose.x, pose.y, pose.z, pose.yawDegrees, pose.speed, pose.onVehicle, 0, 0, 0);
					entry.velocityX = 0;
					entry.velocityY = 0;
					entry.velocityZ = 0;
				} else {
					// Velocity between consecutive snapshots lets on-board passengers glide with the
					// vehicle every tick instead of jumping once per snapshot interval.
					final double velocityX = stepX / SNAPSHOT_INTERVAL_TICKS;
					final double velocityY = stepY / SNAPSHOT_INTERVAL_TICKS;
					final double velocityZ = stepZ / SNAPSHOT_INTERVAL_TICKS;
					entry.velocityX = velocityX;
					entry.velocityY = velocityY;
					entry.velocityZ = velocityZ;
					entity.setPassengerTarget(pose.x, pose.y, pose.z, pose.yawDegrees, pose.speed, pose.onVehicle, velocityX, velocityY, velocityZ);
				}
				entry.targetX = pose.x;
				entry.targetY = pose.y;
				entry.targetZ = pose.z;
				entry.targetYaw = pose.yawDegrees;
				entry.onVehicle = pose.onVehicle;
			}
			entry.lastSeenTick = state.serverTick;
		}
	}

	private static void pruneStale(LevelState state) {
		if (state.entities.isEmpty()) {
			return;
		}
		final var iterator = state.entities.long2ObjectEntrySet().iterator();
		while (iterator.hasNext()) {
			final StateEntry entry = iterator.next().getValue();
			if (state.serverTick - entry.lastSeenTick > STALE_TICKS) {
				removeEntity(entry);
				iterator.remove();
			}
		}
	}

	private static void removeEntity(StateEntry entry) {
		try {
			if (!entry.entity.isRemoved()) {
				entry.entity.discard();
			}
		} catch (Throwable t) {
			logFailure("remove-passenger-" + entry.entity.getUUID(), t);
		}
	}

	// ---------------------------------------------------------------------------------------
	// Snapshot computation (simulator thread; only touches TSC data, never the level)
	// ---------------------------------------------------------------------------------------

	private static List<PassengerSnapshot> computeSnapshot(Simulator simulator, ObjectArrayList<double[]> realPlayerPositions) {
		final long timeMillis = simulator.getCurrentMillis();
		final List<Candidate> candidates = new ArrayList<>();
		for (final Home home : simulator.homes) {
			try {
				home.iteratePassengers(passenger -> {
					try {
						final PassengerSnapshot snapshot = computePassengerSnapshot(simulator, passenger, timeMillis);
						if (snapshot != null) {
							final double distanceSquared = minPlayerDistanceSquared(realPlayerPositions, snapshot.approxX(), snapshot.approxY(), snapshot.approxZ());
							if (distanceSquared <= SEARCH_RADIUS_SQUARED) {
								candidates.add(new Candidate(snapshot, distanceSquared));
							}
						}
					} catch (Throwable t) {
						logFailure("snapshot-passenger-" + passenger.getId(), t);
					}
				});
			} catch (Throwable t) {
				logFailure("snapshot-home-" + home.getId(), t);
			}
		}
		candidates.sort(Comparator.comparingDouble(Candidate::distanceSquared));
		final List<PassengerSnapshot> result = new ArrayList<>(Math.min(candidates.size(), MAX_PASSENGERS));
		for (int i = 0; i < candidates.size() && i < MAX_PASSENGERS; i++) {
			result.add(candidates.get(i).snapshot);
		}
		return result;
	}

	private static double minPlayerDistanceSquared(ObjectArrayList<double[]> players, double x, double y, double z) {
		double minimum = Double.MAX_VALUE;
		for (int i = 0; i < players.size(); i++) {
			final double[] p = players.get(i);
			final double dx = p[0] - x;
			final double dy = p[1] - y;
			final double dz = p[2] - z;
			final double distanceSquared = dx * dx + dy * dy + dz * dz;
			if (distanceSquared < minimum) {
				minimum = distanceSquared;
			}
		}
		return minimum;
	}

	@Nullable
	private static PassengerSnapshot computePassengerSnapshot(Simulator simulator, Passenger passenger, long timeMillis) {
		final long passengerId = passenger.getId();
		final ObjectArrayList<PassengerDirection> directions = passenger.getDirections();
		if (directions.isEmpty()) {
			final SimpleAreaBase area;
			if (passenger.getEndLandmarkId() != 0) {
				area = simulator.landmarkIdMap.get(passenger.getEndLandmarkId());
			} else {
				area = simulator.homeIdMap.get(passenger.getHomeId());
			}
			if (area == null) {
				return null;
			}
			return PassengerSnapshot.areaIdle(passengerId, passenger.getName(), Probe.area(area), timeMillis);
		}

		final PassengerDirection first = directions.getFirst();
		if (first.getRouteId() == 0) {
			final Probe startProbe = walkEndpointProbe(simulator, passenger, first.getStartPlatformId(), true);
			final Probe endProbe = walkEndpointProbe(simulator, passenger, first.getEndPlatformId(), false);
			if (startProbe == null || endProbe == null) {
				return null;
			}
			return PassengerSnapshot.walkLeg(passengerId, passenger.getName(), startProbe, endProbe, first.getStartTime(), first.getEndTime(), timeMillis);
		}

		if (passenger.getVehicleId() != 0) {
			final Vehicle vehicle = findVehicle(simulator, passenger);
			if (vehicle != null) {
				final PassengerSnapshot vehicleSnapshot = computeVehicleSnapshot(passenger, vehicle, timeMillis);
				if (vehicleSnapshot != null) {
					return vehicleSnapshot;
				}
			}
		}

		// Waiting for a vehicle at the boarding platform (or fallback home).
		final Platform platform = simulator.platformIdMap.get(first.getStartPlatformId());
		final Probe platformProbe = platformProbe(platform, passengerId);
		if (platformProbe != null) {
			return PassengerSnapshot.platformWait(passengerId, passenger.getName(), platformProbe, timeMillis);
		}
		final Home home = simulator.homeIdMap.get(passenger.getHomeId());
		if (home != null) {
			return PassengerSnapshot.areaIdle(passengerId, passenger.getName(), Probe.area(home), timeMillis);
		}
		return null;
	}

	@Nullable
	private static Probe walkEndpointProbe(Simulator simulator, Passenger passenger, long platformId, boolean start) {
		final Platform platform = simulator.platformIdMap.get(platformId);
		if (platform != null) {
			final Probe probe = platformProbe(platform, passenger.getId());
			if (probe != null) {
				return probe;
			}
		}
		if (!start && passenger.getEndLandmarkId() != 0) {
			final Landmark landmark = simulator.landmarkIdMap.get(passenger.getEndLandmarkId());
			if (landmark != null) {
				return Probe.area(landmark);
			}
		}
		final Home home = simulator.homeIdMap.get(passenger.getHomeId());
		return home == null ? null : Probe.area(home);
	}

	@Nullable
	private static PassengerSnapshot computeVehicleSnapshot(Passenger passenger, Vehicle vehicle, long timeMillis) {
		final Vehicle.PositionAndTiltAngle head = vehicle.getHeadPositionAndTiltAngle();
		if (head == null) {
			return null;
		}
		final Vector headPosition = head.position();
		double x = headPosition.x();
		double y = headPosition.y() + 0.2D;
		double z = headPosition.z();
		double yawRadians = 0.0D;
		boolean positioned = false;

		try {
			final long passengerId = passenger.getId();
			final ObjectArrayList<org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectObjectImmutablePair<org.mtr.core.data.VehicleCar, ObjectArrayList<Vehicle.BogiePosition>>> carsAndPositions = vehicle.getVehicleCarsAndPositions();
			if (!carsAndPositions.isEmpty()) {
				int carIndex = (int) passenger.getVehicleCarNumber();
				if (carIndex < 0 || carIndex >= carsAndPositions.size()) {
					carIndex = 0;
				}
				final var carAndBogies = carsAndPositions.get(carIndex);
				final ObjectArrayList<Vehicle.BogiePosition> bogies = carAndBogies.right();
				if (!bogies.isEmpty()) {
					final Vehicle.BogiePosition bogie1 = bogies.getFirst();
					final Vehicle.BogiePosition bogie2 = bogies.size() > 1 ? bogies.get(1) : bogie1;
					final Vector b1a = bogie1.positionAndTiltAngle1().position();
					final Vector b1b = bogie1.positionAndTiltAngle2().position();
					final Vector b2a = bogie2.positionAndTiltAngle1().position();
					final Vector b2b = bogie2.positionAndTiltAngle2().position();
					final double bogie1X = (b1a.x() + b1b.x()) / 2.0D;
					final double bogie1Y = (b1a.y() + b1b.y()) / 2.0D;
					final double bogie1Z = (b1a.z() + b1b.z()) / 2.0D;
					final double bogie2X = (b2a.x() + b2b.x()) / 2.0D;
					final double bogie2Y = (b2a.y() + b2b.y()) / 2.0D;
					final double bogie2Z = (b2a.z() + b2b.z()) / 2.0D;
					final double directionX = bogie2X - bogie1X;
					final double directionZ = bogie2Z - bogie1Z;
					final double length = Math.sqrt(directionX * directionX + directionZ * directionZ);
					if (length > 1.0E-4D) {
						final double normalX = directionX / length;
						final double normalZ = directionZ / length;
						final double perpendicularX = -normalZ;
						final double perpendicularZ = normalX;
						final double centerX = (bogie1X + bogie2X) / 2.0D;
						final double centerY = (bogie1Y + bogie2Y) / 2.0D;
						final double centerZ = (bogie1Z + bogie2Z) / 2.0D;
						final double halfLength = carAndBogies.left().getLength() / 2.0D;
						final double halfWidth = Math.max(0.1D, Math.min(0.45D, carAndBogies.left().getWidth() / 2.0D - 0.3D));
						final double along = getRandomValue(passengerId * 41L + 1L, -1.0D, 1.0D) * Math.max(0.15D, halfLength - 0.65D);
						final double lateral = getRandomValue(passengerId * 43L + 3L, -1.0D, 1.0D) * halfWidth;
						x = centerX + normalX * along + perpendicularX * lateral;
						y = centerY + 0.2D;
						z = centerZ + normalZ * along + perpendicularZ * lateral;
						yawRadians = Math.atan2(directionZ, directionX);
						positioned = true;
					}
				}
			}
		} catch (Throwable ignored) {
		}
		if (!positioned) {
			x = headPosition.x();
			y = headPosition.y() + 0.2D;
			z = headPosition.z();
		}
		return PassengerSnapshot.vehicle(passenger.getId(), passenger.getName(), x, y, z, toEntityYaw(yawRadians), timeMillis);
	}

	@Nullable
	private static Probe platformProbe(@Nullable Platform platform, long passengerId) {
		if (platform == null) {
			return null;
		}
		final org.mtr.core.data.Position midPosition = platform.getMidPosition();
		final Rail rail = platform.rail;
		if (rail == null) {
			return Probe.platformFallback(midPosition.getX(), midPosition.getY(), midPosition.getZ());
		}
		final double railLength = rail.railMath.getLength();
		if (!Double.isFinite(railLength) || railLength <= 0) {
			return Probe.platformFallback(midPosition.getX(), midPosition.getY(), midPosition.getZ());
		}
		final double alongTrack = getRandomValue(passengerId, 0, railLength);
		final Vector position = rail.railMath.getPosition(alongTrack, false);
		final Vector positionAhead = rail.railMath.getPosition(Math.min(railLength, alongTrack + 0.1D), false);
		final double differenceX = positionAhead.x() - position.x();
		final double differenceZ = positionAhead.z() - position.z();
		final double horizontalLength = Math.sqrt(differenceX * differenceX + differenceZ * differenceZ);
		if (horizontalLength < 1.0D / 1024.0D) {
			return Probe.platformFallback(position.x(), position.y(), position.z());
		}
		return Probe.platform(position.x(), position.y(), position.z(), -differenceZ / horizontalLength, differenceX / horizontalLength);
	}

	@Nullable
	private static Vehicle findVehicle(Simulator simulator, Passenger passenger) {
		final Siding siding = simulator.sidingIdMap.get(passenger.getSidingId());
		if (siding != null) {
			final Vehicle vehicle = siding.getVehicleById(passenger.getVehicleId());
			if (vehicle != null) {
				return vehicle;
			}
		}
		for (final Siding candidate : simulator.sidings) {
			final Vehicle vehicle = candidate.getVehicleById(passenger.getVehicleId());
			if (vehicle != null) {
				return vehicle;
			}
		}
		return null;
	}

	// ---------------------------------------------------------------------------------------
	// Pose resolution (server thread; may read block states in loaded chunks)
	// ---------------------------------------------------------------------------------------

	@Nullable
	private static ResolvedPose resolveSnapshot(ServerLevel level, PassengerSnapshot snapshot) {
		switch (snapshot.kind) {
			case VEHICLE -> {
				return new ResolvedPose(snapshot.x, snapshot.y, snapshot.z, snapshot.yawDegrees, 0.0D, true);
			}
			case AREA_IDLE -> {
				final Resolved resolved = resolveAreaIdle(level, snapshot.startProbe, snapshot.passengerId, snapshot.timeMillis);
				if (resolved == null) {
					return null;
				}
				return new ResolvedPose(resolved.x, resolved.y, resolved.z, toEntityYaw(resolved.yawRadians), resolved.speed, false);
			}
			case PLATFORM_WAIT -> {
				final Resolved resolved = resolvePlatformIdle(level, snapshot.startProbe, snapshot.passengerId);
				if (resolved == null) {
					return null;
				}
				return new ResolvedPose(resolved.x, resolved.y, resolved.z, toEntityYaw(resolved.yawRadians), 0.0D, false);
			}
			case WALK_LEG -> {
				final Resolved start = resolveEndpoint(level, snapshot.startProbe, snapshot.passengerId, snapshot.timeMillis);
				final Resolved end = resolveEndpoint(level, snapshot.endProbe, snapshot.passengerId, snapshot.timeMillis);
				if (start == null || end == null) {
					return null;
				}
				final double differenceX = end.x - start.x;
				final double differenceY = end.y - start.y;
				final double differenceZ = end.z - start.z;
				final double distance = Math.sqrt(differenceX * differenceX + differenceY * differenceY + differenceZ * differenceZ);
				final long progress = Math.max(0L, snapshot.timeMillis - snapshot.startTime);
				final long duration = snapshot.endTime - snapshot.startTime;
				final double requiredSpeed = duration <= 0 ? distance == 0 ? 0 : Double.POSITIVE_INFINITY : distance / duration;
				final double walkingSpeed = Math.max(getRandomValue(snapshot.passengerId, MIN_WALKING_SPEED, MAX_WALKING_SPEED), requiredSpeed);
				final double walkingTime = Double.isFinite(walkingSpeed) && walkingSpeed > 0 ? distance / walkingSpeed : 0;
				final double walkingTimeChange = walkingTime <= 0 ? 1 : Math.min(1, progress / walkingTime);
				final double x = start.x + walkingTimeChange * differenceX;
				final double z = start.z + walkingTimeChange * differenceZ;
				final double linearY = start.y + walkingTimeChange * differenceY;
				final double y;
				if (walkingTimeChange < 1) {
					final double sampledY = findGroundY(level, x, z,
							(long) Math.floor(Math.min(start.y, end.y)) - 1,
							(long) Math.floor(Math.max(start.y, end.y)) + 1);
					if (Double.isNaN(sampledY)) {
						return null;
					}
					y = Math.max(linearY - 2, Math.min(linearY + 2, sampledY));
				} else {
					y = linearY;
				}
				final double yawRadians = Math.atan2(differenceZ, differenceX);
				final double speed = walkingTimeChange < 1 && Double.isFinite(walkingSpeed)
						? Math.min(PassengerEntity.MAX_WALK_SPEED, walkingSpeed * Utilities.MILLIS_PER_SECOND / 20.0D)
						: 0.0D;
				return new ResolvedPose(x, y, z, toEntityYaw(yawRadians), Math.max(0, speed), false);
			}
		}
		return null;
	}

	@Nullable
	private static Resolved resolveEndpoint(ServerLevel level, @Nullable Probe probe, long passengerId, long timeMillis) {
		if (probe == null) {
			return null;
		}
		return probe.platform ? resolvePlatformIdle(level, probe, passengerId) : resolveAreaIdle(level, probe, passengerId, timeMillis);
	}

	@Nullable
	private static Resolved resolveAreaIdle(ServerLevel level, Probe area, long passengerId, long timeMillis) {
		if (area == null) {
			return null;
		}
		final double walkingSpeed = getRandomValue(passengerId, MIN_WALKING_SPEED, MAX_WALKING_SPEED) / 2.0D;
		final double longestWalkingTime = (Math.abs(area.maxX - area.minX) + Math.abs(area.maxZ - area.minZ)) / walkingSpeed;
		final long changePositionInterval = (long) Math.ceil(getRandomValue(passengerId, MIN_MOVE_TIME + longestWalkingTime, MAX_MOVE_TIME + longestWalkingTime));
		if (changePositionInterval <= 0) {
			return null;
		}
		final long position2Snapshot = timeMillis / changePositionInterval;
		final long position1Snapshot = position2Snapshot - 1;
		final long position3Snapshot = position2Snapshot + 1;
		final long progress = timeMillis - position2Snapshot * changePositionInterval;

		final double x1 = getRandomValue(position1Snapshot * 3, area.minX, area.maxX);
		final double x2 = getRandomValue(position2Snapshot * 3, area.minX, area.maxX);
		final double x3 = getRandomValue(position3Snapshot * 3, area.minX, area.maxX);
		final double differenceX = x2 - x1;
		final double z1 = getRandomValue(position1Snapshot * 5 + 1, area.minZ, area.maxZ);
		final double z2 = getRandomValue(position2Snapshot * 5 + 1, area.minZ, area.maxZ);
		final double z3 = getRandomValue(position3Snapshot * 5 + 1, area.minZ, area.maxZ);
		final double differenceZ = z2 - z1;

		final double walkingTime = Math.sqrt(differenceX * differenceX + differenceZ * differenceZ) / walkingSpeed;
		final double walkingTimeChange = walkingTime == 0 ? 1 : Math.min(1, progress / walkingTime);
		final double x = x1 + walkingTimeChange * differenceX;
		final double z = z1 + walkingTimeChange * differenceZ;
		final double y = findGroundY(level, x, z, (long) area.minY, (long) area.maxY);
		if (Double.isNaN(y)) {
			return null;
		}
		final double yaw1 = Math.atan2(differenceZ, differenceX);
		final double yaw2 = Math.atan2(z3 - z2, x3 - x2);
		final double turnProgress = Utilities.clampSafe((progress - walkingTime) / TURNING_TIME, 0, 1);
		final double yawRadians = yaw1 + turnProgress * Utilities.circularDifference(yaw2, yaw1, Math.PI * 2);
		final double speedBlocksPerTick = walkingTime > 0 && progress < walkingTime ? walkingSpeed * Utilities.MILLIS_PER_SECOND / 20.0D : 0.0D;
		return new Resolved(x, y, z, yawRadians, Math.min(PassengerEntity.MAX_WALK_SPEED, Math.max(0, speedBlocksPerTick)));
	}

	@Nullable
	private static Resolved resolvePlatformIdle(ServerLevel level, Probe probe, long passengerId) {
		if (probe == null || !probe.platform) {
			return null;
		}
		if (!probe.hasRail || probe.perpendicularX == 0 && probe.perpendicularZ == 0) {
			return new Resolved(probe.railX, probe.railY, probe.railZ, 0, 0);
		}

		final double railY = probe.railY;
		final long minY = (long) Math.floor(railY);
		final long maxY = minY + 3;
		double bestX = probe.railX;
		double bestY = probe.railY;
		double bestZ = probe.railZ;
		double bestGroundY = Double.NEGATIVE_INFINITY;

		for (int side = 0; side < 2; side++) {
			final double sideSign = side == 0 ? 1 : -1;
			for (double offset = 1.5; offset <= 2.75; offset += 1.25) {
				final double x = probe.railX + probe.perpendicularX * offset * sideSign + getRandomValue(passengerId + side, -0.3, 0.3);
				final double z = probe.railZ + probe.perpendicularZ * offset * sideSign + getRandomValue(passengerId + side + 1, -0.3, 0.3);
				final double groundY = findGroundY(level, x, z, minY, maxY);
				if (Double.isNaN(groundY)) {
					return null;
				}
				if (groundY >= railY - 0.5 && groundY <= railY + 2.5 && groundY > bestGroundY) {
					bestGroundY = groundY;
					bestX = x;
					bestY = groundY;
					bestZ = z;
				}
			}
		}

		if (bestGroundY == Double.NEGATIVE_INFINITY) {
			return new Resolved(probe.railX, probe.railY, probe.railZ, 0, 0);
		}
		// Face the track while waiting (heading convention: atan2(dz, dx)).
		final double yawRadians = Math.atan2(probe.railZ - bestZ, probe.railX - bestX);
		return new Resolved(bestX, bestY, bestZ, yawRadians, 0);
	}

	/**
	 * Scans the candidate Y levels in the block column for the first standable position
	 * (solid below, air at feet and head), falling back to the motion-blocking heightmap.
	 *
	 * @return the ground Y, or {@link Double#NaN} when the column's chunk is not loaded
	 */
	private static double findGroundY(ServerLevel level, double x, double z, long minY, long maxY) {
		final int blockX = Mth.floor(x);
		final int blockZ = Mth.floor(z);
		if (level.getChunkSource().getChunkNow(blockX >> 4, blockZ >> 4) == null) {
			return Double.NaN;
		}
//? if >= 1.21.4 {
		final long minClamped = Math.max((long) level.getMinY(), minY);
		final long maxClamped = Math.min((long) level.getMaxY(), maxY);
//? } else {
		/*final long minClamped = Math.max((long) level.getMinBuildHeight(), minY);
		final long maxClamped = Math.min((long) level.getMaxBuildHeight() - 1L, maxY);
*///? }
		if (minClamped > maxClamped) {
			return Double.NaN;
		}
		final BlockPos.MutableBlockPos checkPos = new BlockPos.MutableBlockPos();
		final int min = (int) minClamped;
		final int max = (int) maxClamped;
		boolean belowAir = level.getBlockState(checkPos.set(blockX, min - 1, blockZ)).isAir();
		boolean feetAir = level.getBlockState(checkPos.set(blockX, min, blockZ)).isAir();
		for (int y = min; y <= max; y++) {
			final boolean headAir = level.getBlockState(checkPos.set(blockX, y + 1, blockZ)).isAir();
			if (!belowAir && feetAir && headAir) {
				return y;
			}
			belowAir = feetAir;
			feetAir = headAir;
		}
		return level.getHeight(Heightmap.Types.MOTION_BLOCKING, blockX, blockZ);
	}

	private static float toEntityYaw(double yawRadians) {
		return (float) (Math.toDegrees(yawRadians) - 90.0D);
	}

	private static double getRandomValue(long seed, double min, double max) {
		return min + (Math.floorMod(seed * GOLDEN_RATIO_FRACTION, RESOLUTION)) * (max - min) / RESOLUTION;
	}

	private static String sanitizeName(@Nullable String name, long passengerId) {
		if (name == null || name.isBlank()) {
			return "Passenger_" + Long.toUnsignedString(passengerId);
		}
		return name;
	}

	private static void logSnapshotFailure(LevelState state, Throwable t) {
		if (state.failureLogCooldown <= 0) {
			state.failureLogCooldown = 200;
			MTR.LOGGER.warn("[passenger] Failed to compute passenger snapshot for {}", state.level.dimension().location(), t);
		} else {
			state.failureLogCooldown--;
		}
	}

	private static void logFailure(String key, Throwable t) {
		MTR.LOGGER.warn("[passenger] {} failed", key, t);
	}

	private enum Kind {
		AREA_IDLE,
		WALK_LEG,
		PLATFORM_WAIT,
		VEHICLE
	}

	/**
	 * Immutable description of a pose source produced on the simulator thread. Platform probes
	 * carry the rail sample and perpendicular so the server thread can pick a standable spot
	 * beside the track using the same deterministic offsets as before.
	 */
	private record Probe(boolean platform, boolean hasRail,
			double minX, double minY, double minZ, double maxX, double maxY, double maxZ,
			double railX, double railY, double railZ, double perpendicularX, double perpendicularZ) {

		private static Probe area(SimpleAreaBase area) {
			return new Probe(false, false, area.getMinX(), area.getMinY(), area.getMinZ(), area.getMaxX(), area.getMaxY(), area.getMaxZ(), 0, 0, 0, 0, 0);
		}

		private static Probe platform(double railX, double railY, double railZ, double perpendicularX, double perpendicularZ) {
			return new Probe(true, true, 0, 0, 0, 0, 0, 0, railX, railY, railZ, perpendicularX, perpendicularZ);
		}

		private static Probe platformFallback(double x, double y, double z) {
			return new Probe(true, false, 0, 0, 0, 0, 0, 0, x, y, z, 0, 0);
		}

		private double centerX() {
			return platform ? railX : (minX + maxX) / 2.0D;
		}

		private double centerY() {
			return platform ? railY : (minY + maxY) / 2.0D;
		}

		private double centerZ() {
			return platform ? railZ : (minZ + maxZ) / 2.0D;
		}
	}

	private record PassengerSnapshot(long passengerId, @Nullable String name, Kind kind, long timeMillis,
			@Nullable Probe startProbe, @Nullable Probe endProbe, long startTime, long endTime,
			double x, double y, double z, float yawDegrees,
			double approxX, double approxY, double approxZ) {

		private static PassengerSnapshot areaIdle(long passengerId, @Nullable String name, Probe probe, long timeMillis) {
			return new PassengerSnapshot(passengerId, name, Kind.AREA_IDLE, timeMillis, probe, null, 0, 0, 0, 0, 0, 0, probe.centerX(), probe.centerY(), probe.centerZ());
		}

		private static PassengerSnapshot walkLeg(long passengerId, @Nullable String name, Probe startProbe, Probe endProbe, long startTime, long endTime, long timeMillis) {
			return new PassengerSnapshot(passengerId, name, Kind.WALK_LEG, timeMillis, startProbe, endProbe, startTime, endTime, 0, 0, 0, 0,
					(startProbe.centerX() + endProbe.centerX()) / 2.0D, (startProbe.centerY() + endProbe.centerY()) / 2.0D, (startProbe.centerZ() + endProbe.centerZ()) / 2.0D);
		}

		private static PassengerSnapshot platformWait(long passengerId, @Nullable String name, Probe probe, long timeMillis) {
			return new PassengerSnapshot(passengerId, name, Kind.PLATFORM_WAIT, timeMillis, probe, null, 0, 0, 0, 0, 0, 0, probe.centerX(), probe.centerY(), probe.centerZ());
		}

		private static PassengerSnapshot vehicle(long passengerId, @Nullable String name, double x, double y, double z, float yawDegrees, long timeMillis) {
			return new PassengerSnapshot(passengerId, name, Kind.VEHICLE, timeMillis, null, null, 0, 0, x, y, z, yawDegrees, x, y, z);
		}
	}

	private record Resolved(double x, double y, double z, double yawRadians, double speed) {
	}

	private record ResolvedPose(double x, double y, double z, float yawDegrees, double speed, boolean onVehicle) {
	}

	private record Candidate(PassengerSnapshot snapshot, double distanceSquared) {
	}

	private record Snapshot(long sequence, List<PassengerSnapshot> passengers) {
	}

	private static final class StateEntry {
		private final PassengerEntity entity;
		private String name;
		private double targetX;
		private double targetY;
		private double targetZ;
		private float targetYaw;
		private double velocityX;
		private double velocityY;
		private double velocityZ;
		private boolean onVehicle;
		private long lastSeenTick;

		private StateEntry(PassengerEntity entity, String name, double targetX, double targetY, double targetZ, float targetYaw, boolean onVehicle) {
			this.entity = entity;
			this.name = name;
			this.targetX = targetX;
			this.targetY = targetY;
			this.targetZ = targetZ;
			this.targetYaw = targetYaw;
			this.onVehicle = onVehicle;
		}
	}

	private static final class LevelState {
		private final ServerLevel level;
		private final Long2ObjectOpenHashMap<StateEntry> entities = new Long2ObjectOpenHashMap<>();
		private volatile Snapshot pendingSnapshot;
		private volatile boolean requestInFlight;
		private volatile boolean active = true;
		private long snapshotSequence;
		private long appliedSequence;
		private long serverTick;
		private int failureLogCooldown;

		private LevelState(ServerLevel level) {
			this.level = level;
		}
	}
}
