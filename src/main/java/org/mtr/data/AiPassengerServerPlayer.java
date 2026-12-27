package org.mtr.data;

/**
 * Marker interface implemented by the server-side pseudo players that represent MTR's AI
 * passengers. They are real {@code minecraft:player} entities ({@code ServerPlayer} subclasses)
 * added to the server level so server-side mods can discover and query them through the normal
 * player/entity APIs, while never being exposed to real clients as vanilla players.
 *
 * <p>Use {@link ServerAiPassengerManager#isAiPassenger(net.minecraft.world.entity.player.Player)}
 * or an {@code instanceof AiPassengerServerPlayer} check to distinguish them from real players
 * when broadcasting chat or handling player input.</p>
 */
public interface AiPassengerServerPlayer {
}
