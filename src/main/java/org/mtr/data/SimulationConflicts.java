package org.mtr.data;

import org.mtr.MTR;
import org.mtr.core.Main;
import org.mtr.core.data.Route;
import org.mtr.core.data.Vehicle;
import org.mtr.core.simulation.Simulator;
import org.mtr.libraries.it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;

/**
 * Server-side snapshot of live timetable conflicts: vehicles that the simulation core
 * considers stuck ({@code Simulator#isRouteJammed} — no movement for the core's jam
 * threshold, usually a vehicle blocking or blocked by another on the same route).
 *
 * <p>The simulation core owns the jam state, but a player currently has no way to see it
 * short of reading server logs. This class samples the state once per server tick —
 * hopping onto each simulator thread through {@link Simulator#run} exactly like the HTTP
 * servlets do — and publishes an immutable snapshot the conflict screen reads through
 * {@link org.mtr.packet.PacketFetchConflicts}. Stopped durations are tracked per vehicle
 * so the panel can answer "since when" rather than only "right now".</p>
 *
 * <p>Threading: {@link #tick()} is called on the server thread; the collectors run on the
 * simulator threads; the snapshot hand-off is guarded by {@link #LOCK} and the published
 * list is never mutated afterwards.</p>
 */
public final class SimulationConflicts {

	private static final Object LOCK = new Object();
	private static final Object2ObjectOpenHashMap<Simulator, ObjectArrayList<Conflict>> PER_SIMULATOR = new Object2ObjectOpenHashMap<>();
	private static final Long2LongOpenHashMap FIRST_SEEN_MILLIS = new Long2LongOpenHashMap();
	private static volatile ObjectArrayList<Conflict> snapshot = new ObjectArrayList<>();

	private SimulationConflicts() {
	}

	/**
	 * @return the most recent conflict snapshot; safe to read from any thread, never null,
	 *         and never mutated after publication
	 */
	public static ObjectArrayList<Conflict> getSnapshot() {
		return snapshot;
	}

	/**
	 * Forgets every simulator's conflicts and the published snapshot (server stopping). The
	 * per-simulator map used to survive a singleplayer world reload, keeping the previous
	 * world's {@code Simulator} objects alive and merging their last conflicts into the new
	 * world's {@code /mtr conflicts} screen.
	 */
	public static void clear() {
		synchronized (LOCK) {
			PER_SIMULATOR.clear();
			FIRST_SEEN_MILLIS.clear();
			snapshot = new ObjectArrayList<>();
		}
	}

	/**
	 * Requests one collection pass. Called once per server tick; each simulator collects on
	 * its own thread at the start of its next tick, so this never blocks the server thread.
	 */
	public static void tick() {
		final Main main = MTR.getMain();
		if (main != null) {
			main.getSimulators().forEach(simulator -> simulator.run(() -> collect(simulator, System.currentTimeMillis())));
		}
	}

	private static void collect(Simulator simulator, long nowMillis) {
		final ObjectArrayList<Conflict> conflicts = new ObjectArrayList<>();
		simulator.sidings.forEach(siding -> siding.iterateVehicles(vehicle -> {
			final long routeId = vehicle.vehicleExtraData.getThisRouteId();
			if (routeId == 0 || vehicle.isMoving() || !simulator.isRouteJammed(routeId)) {
				return;
			}

			final long vehicleId = vehicle.getId();
			final long firstSeen;
			synchronized (LOCK) {
				final long seen = FIRST_SEEN_MILLIS.get(vehicleId);
				if (seen == 0) {
					FIRST_SEEN_MILLIS.put(vehicleId, nowMillis);
					firstSeen = nowMillis;
				} else {
					firstSeen = seen;
				}
			}

			final Route route = simulator.routeIdMap.get(routeId);
			final Vehicle.PositionAndTiltAngle headPosition = vehicle.getHeadPositionAndTiltAngle();
			conflicts.add(new Conflict(
					routeId,
					route == null ? "" : route.getName(),
					route == null ? 0 : route.getColor(),
					vehicleId,
					vehicle.getName(),
					headPosition == null ? 0 : headPosition.position().x(),
					headPosition == null ? 0 : headPosition.position().y(),
					headPosition == null ? 0 : headPosition.position().z(),
					nowMillis - firstSeen
			));
		}));

		synchronized (LOCK) {
			PER_SIMULATOR.put(simulator, conflicts);
			final ObjectArrayList<Conflict> merged = new ObjectArrayList<>();
			PER_SIMULATOR.values().forEach(merged::addAll);
			// Forget the first-seen bookkeeping of vehicles that are no longer listed, so the
			// map cannot grow without end over a long server session.
			FIRST_SEEN_MILLIS.long2LongEntrySet().removeIf(entry -> {
				for (int i = 0; i < merged.size(); i++) {
					if (merged.get(i).vehicleId == entry.getLongKey()) {
						return false;
					}
				}
				return true;
			});
			snapshot = merged;
		}
	}

	public static final class Conflict {
		public final long routeId;
		public final String routeName;
		public final int routeColor;
		public final long vehicleId;
		public final String vehicleName;
		public final double x;
		public final double y;
		public final double z;
		/** How long the vehicle has been listed as stuck, in milliseconds (0 on the first pass). */
		public final long stoppedMillis;

		public Conflict(long routeId, String routeName, int routeColor, long vehicleId, String vehicleName, double x, double y, double z, long stoppedMillis) {
			this.routeId = routeId;
			this.routeName = routeName;
			this.routeColor = routeColor;
			this.vehicleId = vehicleId;
			this.vehicleName = vehicleName;
			this.x = x;
			this.y = y;
			this.z = z;
			this.stoppedMillis = stoppedMillis;
		}
	}
}
