package org.mtr.entity;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Guards the entity definition constants that drive both the registered hit-box and the
 * player-model proportions: a real {@code mtr:passenger} must stay player-sized rather than
 * turning into a block-sized or half-sized slid entity.
 */
final class PassengerEntityDefinitionTest {

	@Test
	void hitBoxMatchesStandingPlayerProportions() {
		assertEquals(0.6F, PassengerEntity.WIDTH);
		assertEquals(1.8F, PassengerEntity.HEIGHT);
		assertEquals(1.62F, PassengerEntity.EYE_HEIGHT);
	}

	@Test
	void maximumWalkingSpeedStaysInNaturalPlayerRange() {
		// 0.215 blocks/tick is about 4.3 blocks/s, the vanilla player walking pace.
		assertTrue(PassengerEntity.MAX_WALK_SPEED > 0.15D && PassengerEntity.MAX_WALK_SPEED <= 0.25D);
	}
}
