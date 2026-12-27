package org.mtr.data;

import com.mojang.authlib.GameProfile;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.phys.Vec3;
import net.minecraft.util.Mth;
import org.jspecify.annotations.Nullable;
import org.mtr.MTR;
import org.mtr.core.data.Home;
import org.mtr.core.data.Landmark;
import org.mtr.core.data.Passenger;
import org.mtr.core.data.PassengerDirection;
import org.mtr.core.data.Platform;
import org.mtr.core.data.Position;
import org.mtr.core.data.Siding;
import org.mtr.core.data.SimpleAreaBase;
import org.mtr.core.data.Vehicle;
import org.mtr.core.simulation.Simulator;
import org.mtr.core.tool.Vector;
import org.mtr.libraries.it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.mixin.PlayerListAccessor;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/**
 * Exposes MTR's TSC-simulated AI passengers as real server-side
 * {@code minecraft:player} entities ({@link ServerPlayer} subclasses) so server-side mods can
 * discover and query them through the standard level player/entity APIs.
 *
 * <p>This manager runs on the server thread. It snapshots passengers near real players on the
 * simulator thread (thread-safe when TSC runs its threaded simulation), then creates or updates
 * loader pseudo players ({@code FabricAiPassengerPlayer} / {@code NeoForgeAiPassengerPlayer})
 * added to the {@link ServerLevel}. The pseudo players:</p>
 * <ul>
 *   <li>are ordinary {@link ServerPlayer} entities of type {@code minecraft:player} with the
 *       same stable UUID ({@code new UUID(passengerId, 0)}) and name the client-side
 *       {@code AiPassengerEntity} uses;</li>
 *   <li>appear in {@code ServerLevel#players()}, {@code getPlayers(predicate)} and entity
 *       queries, so server mods can read position, rotation, name, UUID and profile;</li>
 *   <li>run vanilla player ticking and movement each server tick ({@code ServerPlayer#doTick()}
 *       through {@link #advanceMovement}, i.e. {@code Player#tick}): collision with blocks and
 *       entities, step height, gravity (disabled while on-board, like a carried rider),
 *       pushing, the ordinary 0.6&times;1.8 player hitbox, jump/fall/portal logic and vanilla
 *       {@code WalkAnimationState} updates driven by real displacement. Their velocity follows
 *       the TSC target motion so the entity walks/runs/turns like a normal player instead of
 *       being teleported to each snapshot;</li>
 *   <li>never broadcast/spawn to real clients ({@code broadcastToPlayer} returns false), so
 *       they cannot duplicate the client-side AI passenger entity or drive connections;</li>
 *   <li>are not saved to disk ({@code Player#shouldBeSaved()} is false), are removed once no
 *       longer near any real player, and have their per-UUID {@code PlayerList} stats /
 *       advancements cache entries cleared on removal.</li>
 * </ul>
 *
 * <p>Positions are derived deterministically from the TSC passenger state (idle wander around
 * home/landmark, walking-leg interpolation, platform wait, or vehicle head with a small stable
 * offset for on-board passengers). They are intentionally an approximation without client
 * world-block ground scans.</p>
 */
public final class ServerAiPassengerManager {

	/** Max distance (blocks) from any real player for a passenger to get a pseudo player. */
	private static final double SEARCH_RADIUS = 96.0;
	private static final double SEARCH_RADIUS_SQUARED = SEARCH_RADIUS * SEARCH_RADIUS;
	/** Upper bound of concurrently registered pseudo players per dimension. */
	private static final int MAX_FAKE_PLAYERS = 64;
	/** New pseudo players created per snapshot to spread ServerPlayer construction cost. */
	private static final int MAX_CREATIONS_PER_SNAPSHOT = 8;
	/** Ticks without appearing in a snapshot before a pseudo player is removed. */
	private static final int STALE_TICKS = 60;
	/** Snapshot cadence in server ticks. */
	private static final int SNAPSHOT_INTERVAL_TICKS = 2;
	/** Target jumps beyond this distance (blocks) snap instead of sliding across the world. */
	private static final double TELEPORT_SNAP_DISTANCE_SQUARED = 64.0;
	/** Proportional correction that pulls the pseudo player's simulated position to its target. */
	private static final double POSITION_CORRECTION = 0.35;
	/** Maximum per-tick velocity (blocks/tick) fed into vanilla player movement. */
	private static final double MAX_STEP_PER_TICK = 0.6;

	@FunctionalInterface
	public interface PlayerFactory {
		ServerPlayer create(ServerLevel level, GameProfile profile);
	}

	@Nullable
	private static volatile PlayerFactory playerFactory;
	private static boolean missingFactoryLogged;
	private static final Object2ObjectOpenHashMap<ServerLevel, LevelState> LEVEL_STATES = new Object2ObjectOpenHashMap<>();
	private static long globalTick;

	private ServerAiPassengerManager() {
	}

	/**
	 * Registers the loader-specific pseudo player factory. Called from the Fabric/NeoForge mod
	 * initializers before the server starts.
	 */
	public static void setPlayerFactory(@Nullable PlayerFactory factory) {
		playerFactory = factory;
	}

	/**
	 * @return whether the player is a server-side AI passenger pseudo player
	 */
	public static boolean isAiPassenger(@Nullable ServerPlayer player) {
		return player instanceof AiPassengerServerPlayer;
	}

	/**
	 * Advances pseudo players for one server level. Called once per server tick from the server
	 * level tick hook.
	 *
	 * @param level     the server level
	 * @param simulator the matching TSC simulator, or {@code null} when unavailable
	 */
	public static void tick(ServerLevel level, @Nullable Simulator simulator) {
		globalTick++;
		final PlayerFactory factory = playerFactory;
		if (factory == null) {
			if (!missingFactoryLogged) {
				missingFactoryLogged = true;
				MTR.LOGGER.warn("[ai-passenger] No server pseudo player factory registered; server-side AI passengers stay disabled");
			}
			return;
		}
		if (simulator == null) {
			return;
		}

		final LevelState state = LEVEL_STATES.computeIfAbsent(level, ignored -> new LevelState(level));
		state.serverTick++;

		final Snapshot snapshot = state.pendingSnapshot;
		if (snapshot != null && snapshot.sequence != state.appliedSequence) {
			state.appliedSequence = snapshot.sequence;
			applySnapshot(state, snapshot, factory);
		}

		advanceMovement(state);
		pruneStale(state);

		if (!state.requestInFlight && state.serverTick % SNAPSHOT_INTERVAL_TICKS == 0) {
			final ObjectArrayList<double[]> realPlayerPositions = new ObjectArrayList<>();
			final List<ServerPlayer> players = level.players();
			for (int i = 0; i < players.size(); i++) {
				final ServerPlayer player = players.get(i);
				if (!(player instanceof AiPassengerServerPlayer) && !player.isRemoved()) {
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

	/** Removes every pseudo player from all levels (server stopping / world unload). */
	public static void clearAll() {
		for (final LevelState state : LEVEL_STATES.values()) {
			state.active = false;
			for (final StateEntry entry : state.entities.values()) {
				removePlayer(state, entry);
			}
			state.entities.clear();
			state.pendingSnapshot = null;
		}
		LEVEL_STATES.clear();
	}

	private static void applySnapshot(LevelState state, Snapshot snapshot, PlayerFactory factory) {
		int created = 0;
		final ServerLevel level = state.level;
		for (int i = 0; i < snapshot.passengers.size(); i++) {
			final PassengerSnapshot ps = snapshot.passengers.get(i);
			if (!Double.isFinite(ps.x) || !Double.isFinite(ps.y) || !Double.isFinite(ps.z) || !Double.isFinite(ps.yaw)) {
				continue;
			}
			StateEntry entry = state.entities.get(ps.passengerId);
			final float entityYaw = (float) Math.toDegrees(ps.yaw) - 90.0F;
			if (entry == null) {
				if (state.entities.size() >= MAX_FAKE_PLAYERS || created >= MAX_CREATIONS_PER_SNAPSHOT) {
					continue;
				}
				final String name = sanitizeName(ps.name, ps.passengerId);
				final GameProfile profile = new GameProfile(new UUID(ps.passengerId, 0), name);
				final ServerPlayer player;
				try {
					player = factory.create(level, profile);
				} catch (Throwable t) {
					logFailure("create-passenger-" + ps.passengerId, t);
					continue;
				}
				if (player == null) {
					continue;
				}
				try {
					player.moveTo(ps.x, ps.y, ps.z, entityYaw, 0.0F);
					player.setYRot(entityYaw);
					player.setYHeadRot(entityYaw);
					player.setYBodyRot(entityYaw);
					player.setOldPosAndRot();
					player.setDeltaMovement(Vec3.ZERO);
					player.setNoGravity(ps.onVehicle);
					if (!level.addFreshEntity(player)) {
						cleanupPlayerListMaps(level, player.getUUID());
						player.discard();
						continue;
					}
				} catch (Throwable t) {
					logFailure("add-passenger-" + ps.passengerId, t);
					try {
						player.discard();
					} catch (Throwable ignored) {
					}
					cleanupPlayerListMaps(level, player.getUUID());
					continue;
				}
				entry = new StateEntry(player, ps.x, ps.y, ps.z, entityYaw, ps.onVehicle);
				state.entities.put(ps.passengerId, entry);
				created++;
			} else {
				// Derive the player-like velocity from consecutive simulator targets so the
				// vanilla ServerPlayer tick moves the pseudo player smoothly (collisions, step
				// height, pushing and walk animation all run through Player#tick via doTick()).
				final double stepX = ps.x - entry.targetX;
				final double stepY = ps.y - entry.targetY;
				final double stepZ = ps.z - entry.targetZ;
				final double stepSquared = stepX * stepX + stepY * stepY + stepZ * stepZ;
				if (!Double.isFinite(stepSquared) || stepSquared > TELEPORT_SNAP_DISTANCE_SQUARED) {
					entry.targetX = ps.x;
					entry.targetY = ps.y;
					entry.targetZ = ps.z;
					entry.targetYaw = entityYaw;
					entry.onVehicle = ps.onVehicle;
					entry.motionX = 0;
					entry.motionY = 0;
					entry.motionZ = 0;
					entry.snapPending = true;
				} else {
					entry.motionX = stepX / SNAPSHOT_INTERVAL_TICKS;
					entry.motionY = stepY / SNAPSHOT_INTERVAL_TICKS;
					entry.motionZ = stepZ / SNAPSHOT_INTERVAL_TICKS;
					entry.targetX = ps.x;
					entry.targetY = ps.y;
					entry.targetZ = ps.z;
					entry.targetYaw = entityYaw;
					entry.onVehicle = ps.onVehicle;
				}
			}
			entry.lastSeenTick = state.serverTick;
		}
	}

	/**
	 * Advances every registered pseudo player through vanilla's {@code ServerPlayer#doTick()}
	 * (which runs {@code Player#tick}: gravity, collision, step height, friction, entity
	 * pushing and the vanilla {@code WalkAnimationState} update) while steering its velocity
	 * along the TSC snapshot motion. This mirrors how a real player's connection drives a
	 * ServerPlayer each server tick; the old implementation simply teleported the entity with
	 * {@code moveTo} and never ran movement or animation ticks.
	 */
	private static void advanceMovement(LevelState state) {
		if (state.entities.isEmpty()) {
			return;
		}
		for (final StateEntry entry : state.entities.values()) {
			final ServerPlayer player = entry.player;
			if (player.isRemoved()) {
				continue;
			}
			try {
				if (entry.snapPending) {
					player.moveTo(entry.targetX, entry.targetY, entry.targetZ, entry.targetYaw, 0.0F);
					player.setYRot(entry.targetYaw);
					player.setYHeadRot(entry.targetYaw);
					player.setYBodyRot(entry.targetYaw);
					player.setOldPosAndRot();
					player.setDeltaMovement(Vec3.ZERO);
					entry.snapPending = false;
				}
				final double errorX = entry.targetX - player.getX();
				final double errorY = entry.targetY - player.getY();
				final double errorZ = entry.targetZ - player.getZ();
				final double errorSquared = errorX * errorX + errorY * errorY + errorZ * errorZ;
				if (errorSquared > TELEPORT_SNAP_DISTANCE_SQUARED) {
					player.moveTo(entry.targetX, entry.targetY, entry.targetZ, entry.targetYaw, 0.0F);
					player.setOldPosAndRot();
					player.setDeltaMovement(Vec3.ZERO);
					entry.motionX = 0;
					entry.motionY = 0;
					entry.motionZ = 0;
				} else {
					final double vx = clampAxis(entry.motionX + errorX * POSITION_CORRECTION);
					final double vy = clampAxis(entry.motionY + errorY * POSITION_CORRECTION);
					final double vz = clampAxis(entry.motionZ + errorZ * POSITION_CORRECTION);
					// On-foot pseudo players run with normal gravity so they land on blocks
					// through Player#tick (which also sets onGround for step height). On-board
					// passengers stand on the vehicle (no supporting block), so gravity is
					// disabled exactly like a real player carried by a vehicle.
					player.setNoGravity(entry.onVehicle);
					player.setDeltaMovement(vx, vy, vz);
					final float yawDelta = Mth.wrapDegrees(entry.targetYaw - player.getYRot());
					final float newYaw = player.getYRot() + (float) (yawDelta * POSITION_CORRECTION);
					player.setYRot(newYaw);
					player.setYHeadRot(newYaw);
					player.setYBodyRot(newYaw);
					player.doTick();
				}
				// Collision/step resolution can leave a small residual; close it with the same
				// collision-aware movement call rather than a teleport (falls back to a snap
				// only when fully blocked or far behind).
				final double residualX = entry.targetX - player.getX();
				final double residualY = entry.targetY - player.getY();
				final double residualZ = entry.targetZ - player.getZ();
				final double residualSquared = residualX * residualX + residualY * residualY + residualZ * residualZ;
				if (Double.isFinite(residualSquared) && residualSquared > 0.25D && residualSquared <= TELEPORT_SNAP_DISTANCE_SQUARED) {
					player.move(MoverType.PLAYER, new Vec3(residualX * POSITION_CORRECTION, residualY * POSITION_CORRECTION, residualZ * POSITION_CORRECTION));
				}
			} catch (Throwable t) {
				if (entry.failureLogCooldown <= 0) {
					entry.failureLogCooldown = 200;
					logFailure("tick-passenger-" + player.getUUID(), t);
				} else {
					entry.failureLogCooldown--;
				}
				try {
					player.moveTo(entry.targetX, entry.targetY, entry.targetZ, entry.targetYaw, 0.0F);
					player.setOldPosAndRot();
					player.setDeltaMovement(Vec3.ZERO);
				} catch (Throwable ignored) {
				}
			}
		}
	}

	private static double clampAxis(double value) {
		if (!Double.isFinite(value)) {
			return 0;
		}
		return Math.max(-MAX_STEP_PER_TICK, Math.min(MAX_STEP_PER_TICK, value));
	}

	private static void pruneStale(LevelState state) {
		if (state.entities.isEmpty()) {
			return;
		}
		final var iterator = state.entities.long2ObjectEntrySet().iterator();
		while (iterator.hasNext()) {
			final StateEntry entry = iterator.next().getValue();
			if (state.serverTick - entry.lastSeenTick > STALE_TICKS) {
				removePlayer(state, entry);
				iterator.remove();
			}
		}
	}

	private static void removePlayer(LevelState state, StateEntry entry) {
		final ServerPlayer player = entry.player;
		try {
			if (!player.isRemoved()) {
				state.level.removePlayerImmediately(player, Entity.RemovalReason.DISCARDED);
			}
		} catch (Throwable t) {
			logFailure("remove-passenger-" + player.getUUID(), t);
			try {
				player.discard();
			} catch (Throwable ignored) {
			}
		} finally {
			cleanupPlayerListMaps(state.level, player.getUUID());
		}
	}

	private static void cleanupPlayerListMaps(ServerLevel level, UUID uuid) {
		try {
			if (level.getServer().getPlayerList() instanceof PlayerListAccessor accessor) {
				accessor.mtr$getStats().remove(uuid);
				accessor.mtr$getAdvancements().remove(uuid);
			}
		} catch (Throwable ignored) {
		}
	}

	private static List<PassengerSnapshot> computeSnapshot(Simulator simulator, ObjectArrayList<double[]> realPlayerPositions) {
		final long timeMillis = simulator.getCurrentMillis();
		final List<Candidate> candidates = new ArrayList<>();
		for (final Home home : simulator.homes) {
			try {
				home.iteratePassengers(passenger -> {
					try {
						final double[] position = new double[4];
						if (computePassengerPosition(simulator, passenger, timeMillis, position)) {
							final double distanceSquared = minPlayerDistanceSquared(realPlayerPositions, position[0], position[1], position[2]);
							if (distanceSquared <= SEARCH_RADIUS_SQUARED) {
								candidates.add(new Candidate(new PassengerSnapshot(passenger.getId(), passenger.getName(), position[0], position[1], position[2], position[3], distanceSquared, passenger.getVehicleCarNumber() >= 0), distanceSquared));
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
		final List<PassengerSnapshot> result = new ArrayList<>(Math.min(candidates.size(), MAX_FAKE_PLAYERS));
		for (int i = 0; i < candidates.size() && i < MAX_FAKE_PLAYERS; i++) {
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

	/**
	 * Computes the approximate world-space passenger pose into {@code out} as
	 * {@code {x, y, z, yawRadians}}.
	 */
	private static boolean computePassengerPosition(Simulator simulator, Passenger passenger, long timeMillis, double[] out) {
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
				return false;
			}
			final long slot = timeMillis / 20000L;
			final double x = random(passengerId * 31L + slot * 3L, area.getMinX(), area.getMaxX());
			final double z = random(passengerId * 37L + slot * 5L + 1L, area.getMinZ(), area.getMaxZ());
			final double nextX = random(passengerId * 31L + (slot + 1L) * 3L, area.getMinX(), area.getMaxX());
			final double nextZ = random(passengerId * 37L + (slot + 1L) * 5L + 1L, area.getMinZ(), area.getMaxZ());
			out[0] = x;
			out[1] = (area.getMinY() + area.getMaxY()) / 2.0D;
			out[2] = z;
			out[3] = Math.atan2(nextZ - z, nextX - x);
			return true;
		}

		final PassengerDirection first = directions.getFirst();
		if (first.getRouteId() == 0) {
			final Position start = resolveLegStart(simulator, passenger, first);
			final Position end = resolveLegEnd(simulator, passenger, first);
			if (start == null || end == null) {
				return false;
			}
			final long duration = first.getEndTime() - first.getStartTime();
			final double progress = duration <= 0 ? 1.0D : Math.max(0.0D, Math.min(1.0D, (timeMillis - first.getStartTime()) / (double) duration));
			final double dx = end.getX() - start.getX();
			final double dy = end.getY() - start.getY();
			final double dz = end.getZ() - start.getZ();
			out[0] = start.getX() + dx * progress;
			out[1] = start.getY() + dy * progress;
			out[2] = start.getZ() + dz * progress;
			out[3] = dx * dx + dz * dz < 1.0E-6D ? 0.0D : Math.atan2(dz, dx);
			return true;
		}

		if (passenger.getVehicleId() != 0) {
			final Vehicle vehicle = findVehicle(simulator, passenger);
			if (vehicle != null) {
				try {
					final Vehicle.PositionAndTiltAngle head = vehicle.getHeadPositionAndTiltAngle();
					if (head != null) {
						final Vector position = head.position();
						final double angle = random(passengerId * 53L, 0.0D, Math.PI * 2.0D);
						final double radius = random(passengerId * 59L, 0.1D, 0.7D);
						out[0] = position.x() + Math.cos(angle) * radius;
						out[1] = position.y() + 0.2D;
						out[2] = position.z() + Math.sin(angle) * radius;
						out[3] = angle;
						return true;
					}
				} catch (Throwable ignored) {
				}
			}
		}

		// Waiting for a vehicle at the boarding platform (or fallback home).
		final Platform platform = simulator.platformIdMap.get(first.getStartPlatformId());
		if (platform != null) {
			final Position position = platform.getMidPosition();
			if (position != null) {
				out[0] = position.getX() + random(passengerId * 61L, -0.5D, 0.5D);
				out[1] = position.getY();
				out[2] = position.getZ() + random(passengerId * 67L, -0.5D, 0.5D);
				out[3] = random(passengerId * 71L, 0.0D, Math.PI * 2.0D);
				return true;
			}
		}
		final Home home = simulator.homeIdMap.get(passenger.getHomeId());
		if (home != null) {
			out[0] = random(passengerId * 73L, home.getMinX(), home.getMaxX());
			out[1] = (home.getMinY() + home.getMaxY()) / 2.0D;
			out[2] = random(passengerId * 79L, home.getMinZ(), home.getMaxZ());
			out[3] = 0.0D;
			return true;
		}
		return false;
	}

	@Nullable
	private static Position resolveLegStart(Simulator simulator, Passenger passenger, PassengerDirection direction) {
		final Platform platform = simulator.platformIdMap.get(direction.getStartPlatformId());
		if (platform != null) {
			final Position position = platform.getMidPosition();
			if (position != null) {
				return position;
			}
		}
		final Home home = simulator.homeIdMap.get(passenger.getHomeId());
		return home == null ? null : home.getCenter();
	}

	@Nullable
	private static Position resolveLegEnd(Simulator simulator, Passenger passenger, PassengerDirection direction) {
		final Platform platform = simulator.platformIdMap.get(direction.getEndPlatformId());
		if (platform != null) {
			final Position position = platform.getMidPosition();
			if (position != null) {
				return position;
			}
		}
		if (passenger.getEndLandmarkId() != 0) {
			final Landmark landmark = simulator.landmarkIdMap.get(passenger.getEndLandmarkId());
			if (landmark != null) {
				return landmark.getCenter();
			}
		}
		final Home home = simulator.homeIdMap.get(passenger.getHomeId());
		return home == null ? null : home.getCenter();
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

	private static double random(long seed, double min, double max) {
		long h = seed * 0x9E3779B97F4A7C15L;
		h ^= h >>> 29;
		h *= 0xBF58476D1CE4E5B9L;
		h ^= h >>> 32;
		return min + Math.floorMod(h, 1_000_000L) / 1_000_000.0D * (max - min);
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
			MTR.LOGGER.warn("[ai-passenger] Failed to compute server passenger snapshot for {}", state.level.dimension().location(), t);
		} else {
			state.failureLogCooldown--;
		}
	}

	private static void logFailure(String key, Throwable t) {
		MTR.LOGGER.warn("[ai-passenger] {} failed", key, t);
	}

	private record PassengerSnapshot(long passengerId, @Nullable String name, double x, double y, double z, double yaw, double distanceSquared, boolean onVehicle) {
	}

	private record Candidate(PassengerSnapshot snapshot, double distanceSquared) {
	}

	private record Snapshot(long sequence, List<PassengerSnapshot> passengers) {
	}

	private static final class StateEntry {
		private final ServerPlayer player;
		private long lastSeenTick;
		private double targetX;
		private double targetY;
		private double targetZ;
		private float targetYaw;
		private double motionX;
		private double motionY;
		private double motionZ;
		private boolean onVehicle;
		private boolean snapPending;
		private int failureLogCooldown;

		private StateEntry(ServerPlayer player, double targetX, double targetY, double targetZ, float targetYaw, boolean onVehicle) {
			this.player = player;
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
