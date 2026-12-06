package org.mtr.config;

import org.mtr.Keys;
import org.mtr.core.serializer.ReaderBase;
import org.mtr.generated.config.ClientSchema;

public final class Client extends ClientSchema {

        public static final int DYNAMIC_RESOLUTION_COUNT = 8;
        public static final int TRAIN_OSCILLATION_COUNT = 150;
        /**
         * Rail geometry baking (BakedRailRenderer): the size of the spatial regions the static
         * rail geometry is baked into, the per-frame bake budget and the total baked-vertex cap.
         * The defaults reproduce the previous hard-coded behaviour (2M vertices keeps the heap
         * and GPU copies under ~150 MB); the effective vertex cap is additionally scaled by
         * the JVM heap size (see {@link #getRailBakeMaxVertices()}).
         */
        public static final int RAIL_BAKE_CELL_SIZE_MIN = 64;
        public static final int RAIL_BAKE_CELL_SIZE_MAX = 2048;
        public static final int RAIL_BAKE_CELL_SIZE_DEFAULT = 512;
        public static final long RAIL_BAKE_BUDGET_MIN_NANOS = 250_000L;
        public static final long RAIL_BAKE_BUDGET_MAX_NANOS = 10_000_000L;
        public static final int RAIL_BAKE_MAX_VERTICES_MIN = 100_000;
        public static final int RAIL_BAKE_MAX_VERTICES_MAX = 32_000_000;
        public static final int RAIL_BAKE_MAX_VERTICES_DEFAULT = 2_000_000;

        public Client(ReaderBase readerBase) {
                super(readerBase);
                updateData(readerBase);
        }

        public boolean getChatAnnouncements() {
                return chatAnnouncements;
        }

        public boolean getTextToSpeechAnnouncements() {
                return textToSpeechAnnouncements;
        }

        public boolean getHideTranslucentParts() {
                return hideTranslucentParts;
        }

        public LanguageDisplay getLanguageDisplay() {
                return languageDisplay == null ? LanguageDisplay.NORMAL : languageDisplay;
        }

        /**
         * The transport the native Vulkan OBJ pipeline uses; never null. A null in
         * the config file (or an old file) resolves to the documented default.
         */
        public NativeCommMethod getNativeCommMethod() {
                return nativeCommMethod == null ? NativeCommMethod.SHARED_MEMORY : nativeCommMethod;
        }

        public void cycleNativeCommMethod() {
                final NativeCommMethod[] values = NativeCommMethod.values();
                nativeCommMethod = values[(getNativeCommMethod().ordinal() + 1) % values.length];
        }

        public int getDynamicTextureResolution() {
                return (int) dynamicTextureResolution;
        }

        /**
         * @return the spatial cell size (in blocks) the static rail geometry is baked into;
         *         smaller cells cull more aggressively behind the camera at the cost of more
         *         draw calls, larger cells share more geometry per draw
         */
        public int getRailBakeCellSize() {
                return (int) Math.max(RAIL_BAKE_CELL_SIZE_MIN, Math.min((long) railBakeCellSize, RAIL_BAKE_CELL_SIZE_MAX));
        }

        /**
         * @return the per-frame time budget (in nanoseconds) rail geometry baking may spend
         *         before falling back to the dynamic path for the rest of the frame
         */
        public long getRailBakeBudgetNanos() {
                return Math.max(RAIL_BAKE_BUDGET_MIN_NANOS, Math.min((long) railBakeBudgetNanos, RAIL_BAKE_BUDGET_MAX_NANOS));
        }

        /**
         * @return the total baked-vertex cap. The configured value is the cap for a 2 GiB heap
         *         and scales linearly (clamped to 0.5x-2x) with the JVM max heap size, so large
         *         modpacks with generous heaps keep more rail geometry resident while small
         *         installations do not commit buffers they cannot afford.
         */
        public int getRailBakeMaxVertices() {
                final long configured = Math.max(RAIL_BAKE_MAX_VERTICES_MIN, Math.min((long) railBakeMaxVertices, RAIL_BAKE_MAX_VERTICES_MAX));
                final double heapScale = Math.max(0.5, Math.min(2, Runtime.getRuntime().maxMemory() / (double) (2L * 1024 * 1024 * 1024)));
                return (int) Math.min((long) RAIL_BAKE_MAX_VERTICES_MAX, Math.round(configured * heapScale));
        }

        public void setRailBakeCellSize(int railBakeCellSize) {
                this.railBakeCellSize = railBakeCellSize;
        }

        public void setRailBakeBudgetNanos(long railBakeBudgetNanos) {
                this.railBakeBudgetNanos = railBakeBudgetNanos;
        }

        public void setRailBakeMaxVertices(int railBakeMaxVertices) {
                this.railBakeMaxVertices = railBakeMaxVertices;
        }

        public double getVehicleOscillationMultiplier() {
                return vehicleOscillationMultiplier;
        }

        public boolean getDefaultRail3D() {
                return defaultRail3D;
        }

        public boolean getUseMTRFont() {
                return useMTRFont;
        }

        public boolean getDisableShadowsForShaders() {
                return disableShadowsForShaders;
        }

        public boolean matchesPreloadResourcePattern(String id) {
                return id.replaceFirst(preloadResourcePattern, "").isEmpty();
        }

        public boolean showBetaWarningScreen() {
                return !Keys.MOD_VERSION.equals(betaWarningVersion);
        }

        public void toggleChatAnnouncements() {
                chatAnnouncements = !chatAnnouncements;
        }

        public void toggleTextToSpeechAnnouncements() {
                textToSpeechAnnouncements = !textToSpeechAnnouncements;
        }

        public void toggleHideTranslucentParts() {
                hideTranslucentParts = !hideTranslucentParts;
        }

        public void cycleLanguageDisplay() {
                languageDisplay = LanguageDisplay.values()[(languageDisplay.ordinal() + 1) % LanguageDisplay.values().length];
        }

        public void setDynamicTextureResolution(int dynamicTextureResolution) {
                this.dynamicTextureResolution = Math.clamp(dynamicTextureResolution, 0, DYNAMIC_RESOLUTION_COUNT);
        }

        public void setVehicleOscillationMultiplier(double trainOscillationMultiplier) {
                this.vehicleOscillationMultiplier = Math.clamp(trainOscillationMultiplier, 0, (TRAIN_OSCILLATION_COUNT / 100.0));
        }

        public void toggleDefaultRail3D() {
                defaultRail3D = !defaultRail3D;
        }

        public void toggleUseMTRFont() {
                useMTRFont = !useMTRFont;
        }

        public void toggleDisableShadowsForShaders() {
                disableShadowsForShaders = !disableShadowsForShaders;
        }

        public void hideBetaWarningScreen() {
                betaWarningVersion = Keys.MOD_VERSION;
        }
}
