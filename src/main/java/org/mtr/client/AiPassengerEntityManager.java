package org.mtr.client;

import com.mojang.authlib.GameProfile;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.entity.Entity;
import org.jspecify.annotations.Nullable;
import org.mtr.MTR;
import org.mtr.core.data.Passenger;
import org.mtr.libraries.it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;

import java.util.UUID;

/**
 * Owns the client-side {@link AiPassengerEntity} instances that back AI passengers with real
 * {@code minecraft:player} entities in the client level.
 *
 * <p>Entities are created lazily for passengers that are actually rendered (or on-board a
 * rendered car), kept in a small LRU and removed from the level once they have not been seen
 * for a while, on dimension change and on disconnect. All access is on the client/render
 * thread.</p>
 */
public final class AiPassengerEntityManager {

	private static final int MAX_ENTITIES = 2048;
	/** Frames without a sync after which an entity is removed from the level. */
	private static final int STALE_FRAMES = 80;

	private static final Long2ObjectLinkedOpenHashMap<Entry> ENTITIES = new Long2ObjectLinkedOpenHashMap<>();
	@Nullable
	private static ClientLevel currentLevel;
	private static long frame;
	private static int nextEntityId = -1_000_000;

	private AiPassengerEntityManager() {
	}

	/**
	 * Starts/advances one render frame for the given level, clearing entities from a previous
	 * level first. Called at the start of each passenger/vehicle render pass.
	 */
	public static void startFrame(@Nullable ClientLevel level) {
		if (level != currentLevel) {
			clear();
			currentLevel = level;
		}
		if (level == null) {
			clear();
		} else {
			frame++;
		}
	}

	/**
	 * Returns the entity for a passenger, creating and registering it in the level when needed.
	 * Must be called on the client thread.
	 */
	@Nullable
	public static AiPassengerEntity getOrCreate(@Nullable ClientLevel level, Passenger passenger) {
		if (level == null) {
			clear();
			return null;
		}
		if (level != currentLevel) {
			clear();
			currentLevel = level;
		}
		final long passengerId = passenger.getId();
		final String name = sanitizeName(passenger.getName(), passengerId);
		Entry entry = ENTITIES.getAndMoveToFirst(passengerId);
		if (entry != null && !entry.entity.getName().getString().equals(name)) {
			removeFromLevel(entry.entity);
			ENTITIES.remove(passengerId);
			entry = null;
		}
		if (entry == null) {
			final AiPassengerEntity entity = createEntity(level, passengerId, name);
			level.addEntity(entity);
			entry = new Entry(entity, name);
			ENTITIES.putAndMoveToFirst(passengerId, entry);
			trim();
		}
		entry.lastFrame = frame;
		return entry.entity;
	}

	/** Records that the entity was used this frame (entities referenced before startFrame). */
	public static void touch(AiPassengerEntity entity) {
		final Entry entry = ENTITIES.get(entity.getPassengerId());
		if (entry != null) {
			entry.lastFrame = frame;
		}
	}

	/** Removes entities that have not been rendered for {@link #STALE_FRAMES} frames. */
	public static void endFrame() {
		final var iterator = ENTITIES.long2ObjectEntrySet().iterator();
		while (iterator.hasNext()) {
			final Entry entry = iterator.next().getValue();
			if (frame - entry.lastFrame > STALE_FRAMES) {
				removeFromLevel(entry.entity);
				iterator.remove();
			}
		}
	}

	/** Removes every AI passenger entity from its level and drops the cache. */
	public static void clear() {
		for (final Entry entry : ENTITIES.values()) {
			removeFromLevel(entry.entity);
		}
		ENTITIES.clear();
		currentLevel = null;
	}

	private static AiPassengerEntity createEntity(ClientLevel level, long passengerId, String name) {
		final GameProfile profile = new GameProfile(new UUID(passengerId, 0), name);
		final AiPassengerEntity entity = new AiPassengerEntity(level, profile, passengerId);
		entity.setId(nextEntityId--);
		if (nextEntityId < Integer.MIN_VALUE + 1024) {
			nextEntityId = -1_000_000;
		}
		return entity;
	}

	private static void removeFromLevel(AiPassengerEntity entity) {
		try {
			if (entity.level() instanceof ClientLevel level) {
				level.removeEntity(entity.getId(), Entity.RemovalReason.DISCARDED);
			}
		} catch (Throwable t) {
			MTR.LOGGER.warn("[ai-passenger] Failed to remove entity {} from the client level", entity.getPassengerId(), t);
		}
	}

	private static void trim() {
		while (ENTITIES.size() > MAX_ENTITIES) {
			final Entry oldest = ENTITIES.removeLast();
			removeFromLevel(oldest.entity);
		}
	}

	private static String sanitizeName(@Nullable String name, long passengerId) {
		if (name == null || name.isBlank()) {
			return "Passenger_" + Long.toUnsignedString(passengerId);
		}
		return name;
	}

	private static final class Entry {
		private final AiPassengerEntity entity;
		private final String name;
		private long lastFrame;

		private Entry(AiPassengerEntity entity, String name) {
			this.entity = entity;
			this.name = name;
			this.lastFrame = frame;
		}
	}
}
