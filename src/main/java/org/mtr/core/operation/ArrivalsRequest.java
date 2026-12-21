package org.mtr.core.operation;

import it.unimi.dsi.fastutil.longs.LongAVLTreeSet;
import it.unimi.dsi.fastutil.longs.LongConsumer;
import it.unimi.dsi.fastutil.longs.LongImmutableList;
import it.unimi.dsi.fastutil.objects.ObjectAVLTreeSet;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import lombok.extern.log4j.Log4j2;
import org.mtr.core.data.Platform;
import org.mtr.core.data.Station;
import org.mtr.core.generated.operation.ArrivalsRequestSchema;
import org.mtr.core.serializer.ReaderBase;
import org.mtr.core.simulation.Simulator;

import java.util.Collections;

/**
 * Wire request for the {@code arrivals} operation: given a set of station / platform ids,
 * return the next-to-depart vehicles per platform up to a per-platform / global cap.
 *
 * <p>Hex-string ids are accepted alongside numeric ids so the same request shape works for
 * both the in-process API (numeric, fast-path) and HTTP clients (hex strings, human-readable).</p>
 */
@Log4j2
public final class ArrivalsRequest extends ArrivalsRequestSchema {

	/**
	 * Construct a request directly from numeric platform ids — the in-process fast path used by
	 * the embedding mod.
	 */
	public ArrivalsRequest(LongImmutableList platformIds, int maxCountPerPlatform, int maxCountTotal) {
		super(maxCountPerPlatform, maxCountTotal);
		this.platformIds.addAll(platformIds);
	}

	/**
	 * Deserialisation constructor used by the wire layer.
	 */
	public ArrivalsRequest(ReaderBase readerBase) {
		super(readerBase);
		updateData(readerBase);
	}

	/**
	 * Resolve the request against {@code simulator} and produce the matching response.
	 *
	 * @param simulator simulator the request was routed to
	 * @return populated, time-stamped response, sorted by departure time
	 */
	/** Bounds for client-supplied counts (the JSON schema's minimum is not enforced at runtime). */
	private static final int MAX_COUNT_PER_PLATFORM = 100;
	private static final int MAX_COUNT_TOTAL = 2000;

	public ArrivalsResponse getArrivals(Simulator simulator) {
		final ObjectArrayList<ArrivalResponse> arrivalResponseList = new ObjectArrayList<>();
		final ObjectAVLTreeSet<String> visitedKeys = new ObjectAVLTreeSet<>();
		final LongAVLTreeSet allPlatformIds = new LongAVLTreeSet();

		allPlatformIds.addAll(platformIds);
		platformIdsHex.forEach(platformIdHex -> allPlatformIds.add(parseHexId(platformIdHex)));
		stationIds.forEach(stationId -> iteratePlatformIds(simulator, stationId, allPlatformIds::add));
		stationIdsHex.forEach(stationIdHex -> iteratePlatformIds(simulator, parseHexId(stationIdHex), allPlatformIds::add));

		allPlatformIds.forEach(platformId -> {
			final Platform platform = simulator.platformIdMap.get(platformId);
			if (platform != null) {
				platform.routes.forEach(route -> route.depots.forEach(depot -> depot.savedRails.forEach(siding -> {
					final String key = String.format("%s_%s", platformId, siding.getId());
					if (!visitedKeys.contains(key)) {
						visitedKeys.add(key);
						final long effectivePerPlatform = Math.min(Math.max(0L, maxCountPerPlatform), MAX_COUNT_PER_PLATFORM);
						siding.getArrivals(simulator.getCurrentMillis(), platform, effectivePerPlatform, arrivalResponseList);
					}
				})));
			}
		});

		Collections.sort(arrivalResponseList);
		final ArrivalsResponse arrivalsResponse = new ArrivalsResponse(simulator.getCurrentMillis());

		final long effectiveTotal = maxCountTotal <= 0 ? MAX_COUNT_TOTAL : Math.min(maxCountTotal, MAX_COUNT_TOTAL);
		for (int i = 0; i < Math.min(arrivalResponseList.size(), effectiveTotal); i++) {
			arrivalsResponse.add(arrivalResponseList.get(i));
		}

		return arrivalsResponse;
	}

	private static long parseHexId(String id) {
		try {
			return Long.parseUnsignedLong(id, 16);
		} catch (Exception e) {
			// Treat malformed hex ids as "no such id" by returning 0 — caller will simply not
			// match any platform / station. Logged at debug per CODE_STYLES §3.14.
			log.debug("parseHexId({}) returning 0", id, e);
			return 0;
		}
	}

	private static void iteratePlatformIds(Simulator simulator, long stationId, LongConsumer consumer) {
		final Station station = simulator.stationIdMap.get(stationId);
		if (station != null) {
			station.savedRails.forEach(platform -> consumer.accept(platform.getId()));
		}
	}
}
