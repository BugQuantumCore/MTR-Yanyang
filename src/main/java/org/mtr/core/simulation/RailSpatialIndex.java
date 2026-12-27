package org.mtr.core.simulation;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectArraySet;
import org.mtr.core.data.Position;
import org.mtr.core.data.Rail;

/**
 * Uniform-grid broad phase for pushing rail signal-block state changes to connected clients.
 *
 * <p>The simulator used to run {@code rails × clients} bounding tests every tick: on a large
 * network (tens of thousands of rail segments) with several dashboard clients that dominated the
 * tick. Rails are static geometry, so the bounding boxes are indexed once (rebuilt when the rail
 * set changes through {@link org.mtr.core.data.Data#sync()}) and each client only visits the cells
 * intersecting its update radius. The exact {@link Rail#closeTo(Position, double)} test still runs
 * for every candidate, so the set of clients updated is identical to the exhaustive scan.</p>
 */
final class RailSpatialIndex {

	private static final int CELL_SIZE = 256;

	private final Long2ObjectOpenHashMap<ObjectArrayList<Rail>> cells = new Long2ObjectOpenHashMap<>();
	private final ObjectArraySet<Rail> seen = new ObjectArraySet<>();

	void rebuild(ObjectArraySet<Rail> rails) {
		cells.clear();
		for (final Rail rail : rails) {
			final int minCellX = Math.floorDiv((int) rail.railMath.minX, CELL_SIZE);
			final int maxCellX = Math.floorDiv((int) rail.railMath.maxX, CELL_SIZE);
			final int minCellZ = Math.floorDiv((int) rail.railMath.minZ, CELL_SIZE);
			final int maxCellZ = Math.floorDiv((int) rail.railMath.maxZ, CELL_SIZE);
			for (int cellX = minCellX; cellX <= maxCellX; cellX++) {
				for (int cellZ = minCellZ; cellZ <= maxCellZ; cellZ++) {
					final long key = cellKey(cellX, cellZ);
					ObjectArrayList<Rail> bucket = cells.get(key);
					if (bucket == null) {
						bucket = new ObjectArrayList<>();
						cells.put(key, bucket);
					}
					bucket.add(rail);
				}
			}
		}
	}

	/**
	 * Visits every rail whose bounding box may intersect the square around {@code position} with
	 * the given radius. Each rail is visited at most once even when it spans several cells.
	 */
	void forEachNear(Position position, double radius, RailVisitor visitor) {
		if (cells.isEmpty()) {
			return;
		}
		final double effectiveRadius = Math.max(0, radius);
		final int minCellX = (int) Math.floor((position.getX() - effectiveRadius) / CELL_SIZE);
		final int maxCellX = (int) Math.floor((position.getX() + effectiveRadius) / CELL_SIZE);
		final int minCellZ = (int) Math.floor((position.getZ() - effectiveRadius) / CELL_SIZE);
		final int maxCellZ = (int) Math.floor((position.getZ() + effectiveRadius) / CELL_SIZE);
		// Guard against an absurd radius (many millions of cells): fall back to the flat bounds
		// test over all indexed rails rather than growing the visited cell rectangle unbounded.
		final long cellCount = (long) (maxCellX - minCellX + 1) * (maxCellZ - minCellZ + 1);
		if (cellCount > 4096) {
			seen.clear();
			for (final ObjectArrayList<Rail> bucket : cells.values()) {
				for (int i = 0; i < bucket.size(); i++) {
					final Rail rail = bucket.get(i);
					if (seen.add(rail)) {
						visitor.accept(rail);
					}
				}
			}
			seen.clear();
			return;
		}
		seen.clear();
		for (int cellX = minCellX; cellX <= maxCellX; cellX++) {
			for (int cellZ = minCellZ; cellZ <= maxCellZ; cellZ++) {
				final ObjectArrayList<Rail> bucket = cells.get(cellKey(cellX, cellZ));
				if (bucket != null) {
					for (int i = 0; i < bucket.size(); i++) {
						final Rail rail = bucket.get(i);
						if (seen.add(rail)) {
							visitor.accept(rail);
						}
					}
				}
			}
		}
		seen.clear();
	}

	private static long cellKey(int cellX, int cellZ) {
		return ((long) cellX << 32) ^ (cellZ & 0xFFFFFFFFL);
	}

	@FunctionalInterface
	interface RailVisitor {
		void accept(Rail rail);
	}
}
