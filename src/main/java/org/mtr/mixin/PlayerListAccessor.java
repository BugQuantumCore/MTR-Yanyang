package org.mtr.mixin;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.players.PlayerList;
import net.minecraft.stats.ServerStatsCounter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.Map;
import java.util.UUID;

/**
 * Access to the PlayerList per-UUID caches so server-side AI passenger pseudo players can be
 * fully released when removed. The ServerPlayer constructor registers a stats counter and an
 * advancements tracker for every instance; without removing those entries a session that
 * spawns and retires many passengers would retain one entry per passenger forever.
 */
@Mixin(PlayerList.class)
public interface PlayerListAccessor {

	@Accessor("stats")
	Map<UUID, ServerStatsCounter> mtr$getStats();

	@Accessor("advancements")
	Map<UUID, PlayerAdvancements> mtr$getAdvancements();
}
