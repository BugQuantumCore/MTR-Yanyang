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

	/**
	 * Pseudo passengers are transient runtime projections of the simulator, never persisted
	 * into the level save (ordinary players are saved; these are not real accounts).
	 */
	@Override
	public boolean shouldBeSaved() {
		return false;
	}

	/**
	 * The vanilla {@code ServerPlayer#doTick()} (which runs {@code Player#tick}: movement
	 * physics, block collisions, step height, entity pushing and the vanilla walk animation)
	 * is driven once per server tick by {@code ServerAiPassengerManager#advanceMovement}.
	 * Fabric's {@code FakePlayer#tick()} remains the bookkeeping no-op; doTick is the player
	 * physics tick that a real player's connection would otherwise drive.
	 */
}

//? }
