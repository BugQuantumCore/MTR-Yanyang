package org.mtr.fabric;

//? if fabric {

import com.mojang.authlib.GameProfile;
import net.fabricmc.fabric.api.entity.FakePlayer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.mtr.data.AiPassengerServerPlayer;

/**
 * Fabric implementation of the server-side AI passenger pseudo player. It is a genuine
 * {@code ServerPlayer} (entity type {@code minecraft:player}) backed by Fabric API's
 * FakePlayer network handler, so it never needs a real network connection or PlayerList entry.
 * It is added to the ServerLevel alongside the passengers near online players by
 * ServerAiPassengerManager.
 */
public final class FabricAiPassengerPlayer extends FakePlayer implements AiPassengerServerPlayer {

	public FabricAiPassengerPlayer(ServerLevel level, GameProfile profile) {
		super(level, profile);
	}

	/**
	 * Never track/spawn this fake player to real clients: MTR already renders AI passengers
	 * from its own synced data, and vanilla clients would otherwise receive add-entity packets
	 * for a player they have no PlayerInfo for.
	 */
	@Override
	public boolean broadcastToPlayer(ServerPlayer player) {
		return false;
	}
}

//? }
