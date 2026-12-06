package org.mtr.render;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import org.mtr.Keys;
import org.mtr.client.MinecraftClientData;
import org.mtr.client.VulkanCompat;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.nativeobj.NativeRuntime;

/**
 * In-game render statistics overlay, toggled with the {@code key.mtr.toggle_debug_overlay}
 * key binding (F8 by default). Renders an F3-style text block in the top-left corner with
 * the numbers a performance report needs: draw counts, rail-baking state and budget usage.
 *
 * <p>Motivation: every performance conclusion about this fork was a code-path inference —
 * when a user reports "it stutters", this overlay turns the report into data (how many
 * baked cells were drawn or culled, how much of the bake budget the frame used, how many
 * rails fell back to the dynamic path) without needing to reproduce the environment.</p>
 *
 * <p>The overlay is a pure reader: it displays the per-frame counters {@link MainRenderer}
 * and {@link BakedRailRenderer} maintain anyway and computes nothing on its own beyond a
 * rolling frames-per-second figure.</p>
 */
public final class DebugOverlayRenderer {

        private static boolean visible;

        private static long fpsFrameCounter;
        private static long fpsWindowStartNanos = System.nanoTime();
        private static int fps;

        private DebugOverlayRenderer() {
        }

        public static boolean isVisible() {
                return visible;
        }

        public static void setVisible(boolean visible) {
                DebugOverlayRenderer.visible = visible;
        }

        public static void toggle() {
                visible = !visible;
        }

        /**
         * Counts one rendered frame for the rolling FPS figure. Called from
         * {@link MainRenderer#render} once per frame, whether or not the overlay is visible,
         * so the figure is correct the moment the overlay is toggled on.
         */
        public static void tickFrame() {
                fpsFrameCounter++;
                final long now = System.nanoTime();
                if (now - fpsWindowStartNanos >= 1_000_000_000L) {
                        fps = (int) (fpsFrameCounter * 1_000_000_000L / (now - fpsWindowStartNanos));
                        fpsFrameCounter = 0;
                        fpsWindowStartNanos = now;
                }
        }

        public static void render(GuiGraphics context) {
                if (!visible) {
                        return;
                }
                final Minecraft minecraftClient = Minecraft.getInstance();
                final Font textRenderer = minecraftClient.font;

                final ObjectArrayList<String> lines = new ObjectArrayList<>();
                lines.add(String.format("MTR %s render stats (%s)", Keys.MOD_VERSION, "F8 to hide"));
                lines.add(String.format("env: %s", environmentDescription()));
                lines.add(String.format("fps: %d  rails: %d  vehicles: %d", fps, MinecraftClientData.getInstance().railWrapperList.size(), MinecraftClientData.getInstance().vehicles.size()));
                lines.add(String.format("models: %d groups, %d instances (batched groups: %d, native: %d, captured: %d)",
                        MainRenderer.getStatModelGroups(), MainRenderer.getStatInstanceDraws(), MainRenderer.getStatBatchedGroups(), MainRenderer.getStatNativeInstances(), MainRenderer.getStatCapturedGroups()));
                lines.add(String.format("scheduled draws: %d  text draws: %d", MainRenderer.getStatScheduledDraws(), MainRenderer.getStatTextDraws()));
                lines.add(String.format("rail bake: %d rails, %d batches (drawn %d / culled %d), %d / %d vertices",
                        BakedRailRenderer.getBakedRailCount(), BakedRailRenderer.getBatchCount(), BakedRailRenderer.getStatDrawnBatches(), BakedRailRenderer.getStatCulledBatches(), BakedRailRenderer.getTotalBakedVertices(), BakedRailRenderer.getEffectiveMaxVertices()));
                lines.add(String.format("bake: %.2f ms this frame (%d bakes, %d batch rebuilds), light rechecks: %d, dynamic fallbacks: %d, unbakeable: %d",
                        BakedRailRenderer.getStatBakeNanos() / 1_000_000F, BakedRailRenderer.getStatBakes(), BakedRailRenderer.getStatRebuilds(), BakedRailRenderer.getStatLightRechecks(), BakedRailRenderer.getStatDynamicFallbacks(), BakedRailRenderer.getStatUnbakeableCount()));
                lines.add(String.format("config: region %d blocks, budget %.1f ms", BakedRailRenderer.getEffectiveCellSize(), BakedRailRenderer.getEffectiveBakeBudgetNanos() / 1_000_000F));

                int y = 4;
                for (int i = 0; i < lines.size(); i++) {
                        final String line = lines.get(i);
                        context.fill(4, y - 2, 6 + textRenderer.width(line), y + 10, 0x90000000);
                        context.drawString(textRenderer, line, 5, y, 0xFFFFFFFF, false);
                        y += 12;
                }
        }

        private static String environmentDescription() {
                if (VulkanCompat.isRadianceActive()) {
                        return "Radiance (capture)";
                }
                if (NativeRuntime.isActive()) {
                        return "VulkanMod (native wrvk)";
                }
                if (VulkanCompat.isVulkanModActive()) {
                        return VulkanCompat.isBerylActive() ? "VulkanMod + Beryl (Java renderer)" : "VulkanMod (Java renderer)";
                }
                if (VulkanCompat.isIrisShaderPackActive()) {
                        return "plain OpenGL (Iris shader pack)";
                }
                return "plain OpenGL";
        }
}
