package org.mtr.neoforge;

//? if neoforge {

/*import com.mojang.authlib.GameProfile;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.common.util.FakePlayer;
import org.mtr.data.AiPassengerServerPlayer;

// NeoForge implementation of the server-side AI passenger pseudo player: a genuine
// ServerPlayer (minecraft:player) backed by NeoForge's FakePlayer handler.
public final class NeoForgeAiPassengerPlayer extends FakePlayer implements AiPassengerServerPlayer {

	public NeoForgeAiPassengerPlayer(ServerLevel level, GameProfile profile) {
		super(level, profile);
	}

	// Keep fake passengers out of real clients' entity tracking; MTR renders them itself.
	@Override
	public boolean broadcastToPlayer(ServerPlayer player) {
		return false;
	}

	// Transient simulator projections: never persist into the level save.
	@Override
	public boolean shouldBeSaved() {
		return false;
	}
}

*///? }
