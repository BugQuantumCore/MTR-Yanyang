package org.mtr.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.biome.Biome;
import org.mtr.client.VehicleWeatherCover;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * A position under a train car's weather cover ({@code WEATHER_COVER} model parts, see
 * {@link VehicleWeatherCover}) has no precipitation.
 *
 * <p>{@code Biome#getPrecipitationAt} is the one funnel every rain and snow decision of the
 * client goes through, in both supported versions: the weather renderer asks it per column
 * (1.21.1 {@code LevelRenderer#renderSnowAndRain}, 1.21.4 {@code WeatherEffectRenderer}), the
 * splash-particle and rain-sound pass asks it per splash site, and {@code Level#isRainingAt} —
 * and with it {@code Entity#isInRain} — resolves to it. Returning {@code NONE} under a cover
 * therefore removes the rain sheet, the splashes, the sound and the "being rained on" state
 * in one place, without touching any of those renderer internals.</p>
 *
 * <p>This is the official repo's {@code rain-cover} feature re-homed for 1.21.x: upstream
 * redirects the {@code Biome#getPrecipitationAt} call inside the renderer and the
 * {@code addParticle} / {@code playLocalSound} calls inside its rain tick, whose shapes differ
 * between 1.21.1 and 1.21.4 (1.21.4 moved the weather into {@code WeatherEffectRenderer} and
 * added a sea-level argument) — the funnel itself only changes its descriptor.</p>
 *
 * <p>The config is client-only, so a dedicated server never loads it. In singleplayer the
 * integrated server shares the JVM and sees the client-built snapshot: an entity standing
 * under a cover is sheltered there too, which is exactly what the cover means.</p>
 */
@Mixin(Biome.class)
public abstract class BiomeWeatherCoverMixin {

        //? if >= 1.21.4 {
        @Inject(method = "getPrecipitationAt(Lnet/minecraft/core/BlockPos;I)Lnet/minecraft/world/level/biome/Biome$Precipitation;", at = @At("RETURN"), cancellable = true)
        private void mtr$returnNoneUnderWeatherCover(BlockPos pos, int seaLevel, CallbackInfoReturnable<Biome.Precipitation> cir) {
        //? } else {
        /*@Inject(method = "getPrecipitationAt(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/biome/Biome$Precipitation;", at = @At("RETURN"), cancellable = true)
        private void mtr$returnNoneUnderWeatherCover(BlockPos pos, CallbackInfoReturnable<Biome.Precipitation> cir) {
        //
        *///? }
                if (cir.getReturnValue() != Biome.Precipitation.NONE && VehicleWeatherCover.hasWeatherCoverAt(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5)) {
                        cir.setReturnValue(Biome.Precipitation.NONE);
                }
        }
}
