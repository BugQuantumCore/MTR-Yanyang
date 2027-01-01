package org.mtr.registry;

import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MobCategory;
import org.mtr.entity.PassengerEntity;

/**
 * Registers the {@code mtr:passenger} entity type and its attributes through the shared
 * loader abstraction ({@link RegistryServer}).
 *
 * <p>The entity uses the vanilla mob category {@code MISC} (it is a runtime projection of the
 * simulator, not part of world spawn populations), player-identical {@code 0.6 x 1.8} standing
 * dimensions with {@code 1.62} eye height, a 10-chunk client tracking range and a per-tick
 * position update interval so walking passengers animate smoothly on clients.</p>
 */
public final class PassengerEntityTypes {

	public static final ObjectHolder<EntityType<PassengerEntity>> PASSENGER = RegistryServer.registerEntityType("passenger",
			EntityType.Builder.of(PassengerEntity::new, MobCategory.MISC)
					.sized(PassengerEntity.WIDTH, PassengerEntity.HEIGHT)
					.eyeHeight(PassengerEntity.EYE_HEIGHT)
					.clientTrackingRange(10)
					.updateInterval(1)
					.noSave()
	);

	private PassengerEntityTypes() {
	}

	public static void init() {
		RegistryServer.registerEntityAttributes(() -> PASSENGER.get(), PassengerEntity::createAttributes);
	}
}
