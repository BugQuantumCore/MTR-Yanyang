package org.mtr.render;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import lombok.Getter;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.LightTexture;
//? if >= 1.21.4 {
import net.minecraft.client.renderer.FogParameters;
//? }
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.jspecify.annotations.Nullable;
import org.mtr.MTR;
import org.mtr.MTRClient;
import org.mtr.client.DynamicTextureCache;
import org.mtr.client.MinecraftClientData;
import org.mtr.client.VehicleRidingMovement;
import org.mtr.client.VulkanCompat;
import org.mtr.core.data.InterchangeColorsForStationName;
import org.mtr.data.ArrivalsCacheClient;
import org.mtr.data.IGui;
import org.mtr.generated.lang.TranslationProvider;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2ObjectLinkedOpenHashMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2ObjectMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectIntImmutablePair;
import org.mtr.model.NewOptimizedModel;
import org.mtr.nativeobj.NativeFrameRecorder;
import org.mtr.registry.KeyBindings;
import org.mtr.resource.RenderStage;

import java.awt.*;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Top-level coordinator for every per-frame rendering operation the mod performs.
 *
 * <p>Three responsibilities live here:</p>
 * <ol>
 *   <li><b>Tick management</b> — {@link #render(PoseStack, MultiBufferSource, Vec3)}
 *       is the single entry point the loader (Fabric / NeoForge) wires into the world-render
 *       pipeline. It advances {@link #timerMillis}, ticks {@link DynamicTextureCache},
 *       riding state, and the arrivals cache, then dispatches into the per-domain
 *       renderers ({@link RenderVehicles}, {@link RenderLifts}, {@link RenderRails}).</li>
 *   <li><b>Batched draw scheduling</b> — code anywhere in the mod can call
 *       {@link #scheduleRender(ResourceLocation, boolean, QueuedRenderLayer, ScheduledRender)} or
 *       {@link #renderModel(Object2ObjectOpenHashMap, StoredMatrixTransformations, int)} to
 *       enqueue draw work for the current frame. The drains at the end of
 *       {@link #render(PoseStack, MultiBufferSource, Vec3)} sort and dispatch by
 *       {@link QueuedRenderLayer} and {@link RenderStage}.</li>
 *   <li><b>Shared frame utilities</b> — {@link #getFlashingLight()},
 *       {@link #getFlashingColor(Color, int)}, and {@link #getInterchangeRouteNames(Consumer)}
 *       hand out values derived from the current frame timer / world state, so renderers
 *       don't reinvent them.</li>
 * </ol>
 *
 * <p>The class also exposes the shared {@link #WORKER_THREAD} used for off-main-thread work
 * (occlusion culling, dynamic-texture generation, model parsing). See
 * {@link WorkerThread} for the queueing contract.</p>
 *
 * <p><b>Threading:</b> every method on this class except {@code WORKER_THREAD}'s public
 * surface must be called on the render thread. The internal {@code RENDERS} /
 * {@code CURRENT_RENDERS} / {@code MODEL_RENDERS*} maps are not thread-safe.</p>
 *
 * @see WorkerThread
 * @see QueuedRenderLayer
 * @see NewOptimizedModel
 */
public class MainRenderer {

        /**
         * Get a continuously ticking timer for rendering, suitable for animations.
         * Returns a value in milliseconds representing the time elapsed, incremented when
         * {@link MainRenderer#render(PoseStack, MultiBufferSource, Vec3)} is invoked.
         */
        @Getter
        private static long timerMillis;
        private static long lastRenderedMillis;
        /**
         * Renderer-owner state mirror for the mid-session transition detector in
         * {@link #render} — {@code rendererOwnerInitialized} stays {@code false}
         * until the first frame establishes the baseline (the first frame must
         * not trigger a rebuild). The owner, not the raw Beryl flag, decides
         * when models must be rebuilt: {@code javaRenderer} is true while Beryl
         * drives the frame OR while the native pipeline is latched off (Beryl
         * at boot / failed boot / VulkanMod absent).
         */
        private static boolean rendererOwnerInitialized;
        private static boolean javaRendererLast;
        /**
         * Grace frames left after the most recent Beryl state flip. While the
         * countdown runs, {@link #render} keeps ticking the simulation but drops
         * every queued MTR draw (vehicles, lifts, rails, passengers, models,
         * scheduled renders), keeping MTR geometry entirely off the GPU while
         * Beryl's transition settles — see {@link #BERYL_TRANSITION_GRACE_FRAMES}.
         */
        private static int berylTransitionCountdown;
        /**
         * Set when the renderer OWNER flipped (native Vulkan &harr; Java GL) during the
         * grace window; the deferred {@code CustomResourceLoader.reload()} runs on
         * the first frame after the window instead of on the transition frame
         * itself (a multi-second blocking reload inside the frame that swaps
         * Beryl's MainPass and rebuilds every terrain section is exactly the kind
         * of load that takes the driver down).
         */
        private static boolean rebuildPendingAfterBerylTransition;
        /**
         * Length of the MTR draw pause around a Beryl pipeline flip.
         *
         * <p>Beryl 0.2.0-alpha toggles its pipeline on the render thread's key
         * handling — mid-session, between two frames. The flip replaces
         * VulkanMod's MainPass object, swaps the terrain vertex format and
         * builder, and forces a full terrain rebuild
         * ({@code LevelRenderer.setBlocksDirty()}); opening any screen (for
         * example Beryl's own options screen, where the shaders checkbox lives)
         * additionally frees every Beryl GPU object
         * ({@code MemoryManager.addFrameOp(RenderingPipeline::clearResources)}).
         * MTR's per-frame load — thousands of model quads, hundreds of passenger
         * models, dynamic texture uploads — submitted into that transition
         * window has repeatedly killed the driver outright (hard process death,
         * no Minecraft crash report and no JVM hs_err). Pausing MTR's drawing
         * for a second while Beryl settles removes every MTR draw from that
         * window at the cost of a one-second invisible-trains pause.</p>
         */
        private static final int BERYL_TRANSITION_GRACE_FRAMES = 60;

        /**
         * Shared off-main-thread worker for occlusion culling and dynamic texture generation.
         * Submit work via {@link WorkerThread#scheduleVehicles(Consumer)} and friends, or by
         * posting directly to {@link WorkerThread#worker} for one-shot tasks like model parsing.
         */
        public static final WorkerThread WORKER_THREAD = new WorkerThread();

        private static final int FLASHING_INTERVAL = 1000;
        private static final int TOTAL_RENDER_STAGES = 2;
        /**
         * Cached enum-values arrays. The render loop walks these many times per frame so we hold a single
         * shared snapshot. See {@code docs/PERFORMANCE.md} §3.3.
         */
        private static final QueuedRenderLayer[] QUEUED_RENDER_LAYERS = QueuedRenderLayer.values();
        /**
         * Reusable identifier for {@link #scheduleRender(QueuedRenderLayer, ScheduledRender)} — see {@code docs/PERFORMANCE.md} §4.3.
         */
        private static final ResourceLocation EMPTY_IDENTIFIER = ResourceLocation.parse("");
        private static final ObjectArrayList<ObjectArrayList<Object2ObjectLinkedOpenHashMap<ResourceLocation, ObjectArrayList<ScheduledRender>>>> RENDERS = new ObjectArrayList<>(TOTAL_RENDER_STAGES);
        private static final ObjectArrayList<ObjectArrayList<Object2ObjectLinkedOpenHashMap<ResourceLocation, ObjectArrayList<ScheduledRender>>>> CURRENT_RENDERS = new ObjectArrayList<>(TOTAL_RENDER_STAGES);
        private static final ObjectArrayList<ScheduledTextRender> TEXT_RENDERS = new ObjectArrayList<>(TOTAL_RENDER_STAGES);
        private static final ObjectArrayList<ScheduledTextRender> CURRENT_TEXT_RENDERS = new ObjectArrayList<>(TOTAL_RENDER_STAGES);
        private static final Object2ObjectOpenHashMap<NewOptimizedModel, Object2ObjectOpenHashMap<RenderStage, ObjectArrayList<ObjectIntImmutablePair<StoredMatrixTransformations>>>> MODEL_RENDERS = new Object2ObjectOpenHashMap<>();
        private static final Object2ObjectOpenHashMap<NewOptimizedModel, Object2ObjectOpenHashMap<RenderStage, ObjectArrayList<ObjectIntImmutablePair<StoredMatrixTransformations>>>> MODEL_RENDERS_TRANSLUCENT = new Object2ObjectOpenHashMap<>();
        /**
         * Free-list of per-texture callback lists, refilled when the drained current-frame maps are
         * swapped out. Avoids allocating a fresh list for every texture, every render layer, every
         * frame.
         */
        private static final ArrayDeque<ObjectArrayList<ScheduledRender>> RENDER_LIST_POOL = new ArrayDeque<>();
        private static final int RENDER_LIST_POOL_LIMIT = 256;
        private static final int RECYCLABLE_LIST_SIZE = 1024;
        /**
         * Multi-instance batching thresholds for the {@link #renderModel} drain: a mesh
         * queued this many times or more (and small enough to replay cheaply) is drawn by
         * replaying every instance into the one shared per-(layer, texture) buffer of the
         * scheduled path instead of paying one {@code setupRenderState} +
         * {@code drawWithShader} round per instance. Repeated rail segments and per-car
         * vehicle parts are exactly this shape — a 300 m siding is hundreds of identical
         * rail-model instances, and a train multiplies every shared part by its car count —
         * and shader pipelines (Iris + a shader pack) make each per-instance round trip
         * expensive enough to tank the frame rate.
         */
        private static final int MODEL_INSTANCE_BATCH_MIN_INSTANCES = 3;
        private static final int MODEL_INSTANCE_BATCH_MAX_VERTICES = 4096;
        /**
         * Log-once bookkeeping for scheduled draws that throw (see
         * {@link #logScheduledRenderFailure}); bounded so a broken pack cannot grow it
         * without end.
         */
        private static final Set<String> LOGGED_RENDER_FAILURES = Collections.synchronizedSet(new HashSet<>());
        private static final int LOGGED_RENDER_FAILURES_LIMIT = 128;

        /**
         * Per-frame render statistics for the debug overlay ({@link DebugOverlayRenderer}).
         * Reset by {@link #resetFrameStats} at the start of each frame.
         */
        private static int statModelGroups;
        private static int statInstanceDraws;
        private static int statBatchedGroups;
        private static int statNativeInstances;
        private static int statCapturedGroups;
        private static int statScheduledDraws;
        private static int statTextDraws;
        /**
         * Camera position used to sort translucent model groups back-to-front; written once
         * per drain, read by {@link #compareTranslucentGroupsBackToFront}.
         */
        private static double translucentSortCameraX;
        private static double translucentSortCameraY;
        private static double translucentSortCameraZ;
        /**
         * Reusable scratch list for the translucent back-to-front sort — entries are the live
         * map entries of the current translucent queue, valid only inside the drain.
         */
        private static final ObjectArrayList<Object2ObjectMap.Entry<NewOptimizedModel, Object2ObjectOpenHashMap<RenderStage, ObjectArrayList<ObjectIntImmutablePair<StoredMatrixTransformations>>>>> TRANSLUCENT_SORT_SCRATCH = new ObjectArrayList<>();

        static {
                for (int i = 0; i < TOTAL_RENDER_STAGES; i++) {
                        final int renderStageCount = QUEUED_RENDER_LAYERS.length;
                        final ObjectArrayList<Object2ObjectLinkedOpenHashMap<ResourceLocation, ObjectArrayList<ScheduledRender>>> rendersList = new ObjectArrayList<>(renderStageCount);
                        final ObjectArrayList<Object2ObjectLinkedOpenHashMap<ResourceLocation, ObjectArrayList<ScheduledRender>>> currentRendersList = new ObjectArrayList<>(renderStageCount);

                        for (int j = 0; j < renderStageCount; j++) {
                                rendersList.add(j, new Object2ObjectLinkedOpenHashMap<>());
                                currentRendersList.add(j, new Object2ObjectLinkedOpenHashMap<>());
                        }

                        RENDERS.add(i, rendersList);
                        CURRENT_RENDERS.add(i, currentRendersList);
                }
        }

        /**
         * Per-frame entry point invoked by the loader's world-render hook.
         *
         * <p>Advances {@link #timerMillis} by the elapsed wall-clock time, ticks the simulation
         * mirror (vehicles, lifts, riding state, arrivals cache, dynamic texture cache), then
         * dispatches into {@link RenderVehicles}, {@link RenderLifts} and {@link RenderRails}.
         * Finally drains the {@code MODEL_RENDERS*} maps and the scheduled-render queues into
         * actual draw calls grouped by render layer.</p>
         *
         * @param matrixStack            the current world matrix stack (caller-owned, do not retain)
         * @param vertexConsumerProvider the buffer source for this frame
         * @param offset                 the camera-relative offset for the world frame
         */
        /**
         * Drops every queued draw scheduled for a world that is being left (disconnect,
         * dimension change). The queues hold lambdas that capture block entities and the
         * previous level, so leaving them populated kept the old world reachable and could
         * draw one frame of it after reconnecting.
         */
        public static void clearRenderQueues() {
                MODEL_RENDERS.clear();
                MODEL_RENDERS_TRANSLUCENT.clear();
                for (int i = 0; i < TOTAL_RENDER_STAGES; i++) {
                        final ObjectArrayList<Object2ObjectLinkedOpenHashMap<ResourceLocation, ObjectArrayList<ScheduledRender>>> rendersList = RENDERS.get(i);
                        final ObjectArrayList<Object2ObjectLinkedOpenHashMap<ResourceLocation, ObjectArrayList<ScheduledRender>>> currentRendersList = CURRENT_RENDERS.get(i);
                        for (int j = 0; j < QUEUED_RENDER_LAYERS.length; j++) {
                                final Object2ObjectLinkedOpenHashMap<ResourceLocation, ObjectArrayList<ScheduledRender>> pendingMap = rendersList.get(j);
                                pendingMap.forEach((identifier, renderList) -> recycleRenderList(renderList));
                                pendingMap.clear();
                                final Object2ObjectLinkedOpenHashMap<ResourceLocation, ObjectArrayList<ScheduledRender>> currentMap = currentRendersList.get(j);
                                currentMap.forEach((identifier, renderList) -> recycleRenderList(renderList));
                                currentMap.clear();
                        }
                }
                TEXT_RENDERS.clear();
                CURRENT_TEXT_RENDERS.clear();
        }

        public static void render(PoseStack matrixStack, MultiBufferSource vertexConsumerProvider, Vec3 offset) {
                final Minecraft minecraftClient = Minecraft.getInstance();
                final ClientLevel clientWorld = minecraftClient.level;
                final LocalPlayer clientPlayerEntity = minecraftClient.player;

                if (clientWorld == null || clientPlayerEntity == null) {
                        return;
                }

                resetFrameStats();
                NewOptimizedModel.resetLightVariantBuildBudget();
                DebugOverlayRenderer.tickFrame();
                org.mtr.tool.BenchmarkManager.frame();
                runGuarded("preload", org.mtr.client.CustomResourceLoader::tickPreload);

                // Spark / F3-compatible profiler sections around the MTR frame: the vanilla
                // profiler tree gets one "mtr" section per frame with the domain renderers and
                // the draw drains as children, so a sampling profiler attributes time to
                // "vehicle simulation" vs "model drain" vs "rail baking" instead of one blob.
                try (final ProfilerSection mtrSection = ProfilerSection.push("mtr")) {

                // Idempotent, auto-detected: brings up the native Vulkan pipeline when
                // VulkanMod is driving the frame; a no-op on the GL path. Also
                // finalises a deferred teardown on this, the only thread that
                // ever unmaps the exchange region.
                org.mtr.nativeobj.NativeRuntime.initialise();
                org.mtr.nativeobj.NativeRuntime.tickTeardown();

                // Beryl's keybind toggles its shader pipeline while the client runs,
                // and the renderer that must own the models changes with it (native
                // under plain VulkanMod, Java GL under Beryl). Models are built for
                // one path at load time, so an owner change needs a full rebuild —
                // the same reload F3+T performs. Dual-path models (native mesh + GL
                // buffer) cover the pause while the deferred rebuild runs.
                //
                // ANY Beryl state flip opens the transition grace window first (see
                // BERYL_TRANSITION_GRACE_FRAMES): the reload — when the OWNER really
                // changed, tracked through the native pipeline's live state — fires on
                // the first frame after the window, never inside the transition frame.
                // With the native pipeline latched off (Beryl ran at boot — see
                // NativeRuntime#initialise) both sides of the toggle draw through the
                // Java GL path, the already-correct models are reused and the grace
                // window only costs the one-second draw pause.
                final boolean berylActiveNow = org.mtr.client.VulkanCompat.isVulkanModActive() && org.mtr.client.VulkanCompat.isBerylActive();
                final boolean javaRendererNow = berylActiveNow || !org.mtr.nativeobj.NativeRuntime.isActive();
                if (rendererOwnerInitialized && javaRendererNow != javaRendererLast) {
                        MTR.LOGGER.info("[wrvk] Beryl shader pipeline {} — pausing MTR drawing for {} frames while the transition settles, then reloading the models for the {} renderer",
                                        berylActiveNow ? "enabled" : "disabled",
                                        BERYL_TRANSITION_GRACE_FRAMES,
                                        javaRendererNow ? "Java GL" : "native Vulkan");
                        berylTransitionCountdown = BERYL_TRANSITION_GRACE_FRAMES;
                        rebuildPendingAfterBerylTransition = true;
                }
                javaRendererLast = javaRendererNow;
                rendererOwnerInitialized = true;
                // The riding cooldown (ticked below) must not count the frames whose draws the
                // grace window drops: without the per-frame movePlayer the rider would be
                // dismounted five frames into the window.
                VehicleRidingMovement.setRenderPaused(berylTransitionCountdown > 0);

                final long millisElapsed = getMillisElapsed();
                timerMillis += millisElapsed;

                MinecraftClientData.getInstance().blockedRailIds.clear();
                MinecraftClientData.getInstance().vehicles.forEach(vehicle -> {
                        try {
                                vehicle.simulate(millisElapsed);
                        } catch (Throwable t) {
                                // One vehicle with a broken path / schedule must not take the whole
                                // client down every frame; the server keeps simulating it and the next
                                // dynamic update usually repairs the client copy.
                                logRenderFailure("vehicle-" + vehicle.getId(), t);
                        }
                });
                MinecraftClientData.getInstance().lifts.forEach(lift -> {
                        // Guarded per lift like the vehicles above: one lift with broken data
                        // must not abort the rest of the MTR frame (queued draws would then
                        // linger until the next successful frame).
                        try {
                                lift.tick(millisElapsed);
                        } catch (Throwable t) {
                                logRenderFailure("lift-" + lift.getId(), t);
                        }
                        if (VehicleRidingMovement.isRiding(lift.getId()) && VehicleRidingMovement.showShiftProgressBar()) {
                                clientPlayerEntity.displayClientMessage(TranslationProvider.GUI_MTR_PRESS_TO_SELECT_FLOOR.getText(KeyBindings.LIFT_MENU.getTranslatedKeyMessage().getString()), true);
                        }
                });
                lastRenderedMillis = MTRClient.getGameMillis();
                WORKER_THREAD.start();
                DynamicTextureCache.instance.tick();
                // Tick the riding cool down (dismount player if they are no longer riding a vehicle) and store the player offset cache
                VehicleRidingMovement.tick();
                ArrivalsCacheClient.INSTANCE.tick();

                // Beryl transition grace window: the simulation above keeps ticking
                // (trains stay on schedule) but every MTR draw is dropped while Beryl
                // swaps its MainPass / vertex format and the full terrain rebuild churns
                // (see BERYL_TRANSITION_GRACE_FRAMES). Queued draw state is cleared so
                // nothing buffered before the flip bursts out at the end of the window;
                // a deferred owner rebuild (native Vulkan ↔ Java GL) fires on the first
                // frame AFTER the window instead of inside the transition frame.
                if (berylTransitionCountdown > 0) {
                        berylTransitionCountdown--;
                        MODEL_RENDERS.clear();
                        MODEL_RENDERS_TRANSLUCENT.clear();
                        for (int i = 0; i < TOTAL_RENDER_STAGES; i++) {
                                final ObjectArrayList<Object2ObjectLinkedOpenHashMap<ResourceLocation, ObjectArrayList<ScheduledRender>>> rendersList = RENDERS.get(i);
                                for (int j = 0; j < QUEUED_RENDER_LAYERS.length; j++) {
                                        final Object2ObjectLinkedOpenHashMap<ResourceLocation, ObjectArrayList<ScheduledRender>> pendingMap = rendersList.get(j);
                                        pendingMap.forEach((identifier, renderList) -> renderList.clear());
                                        pendingMap.clear();
                                }
                        }
                        TEXT_RENDERS.clear();
                        if (berylTransitionCountdown == 0 && rebuildPendingAfterBerylTransition) {
                                rebuildPendingAfterBerylTransition = false;
                                MTR.LOGGER.info("[wrvk] Beryl transition settled — rebuilding the MTR models for the {} renderer", javaRendererLast ? "Java GL" : "native Vulkan");
                                org.mtr.client.CustomResourceLoader.reload();
                        }
                        return;
                }

                final Vec3 cameraShakeOffset = clientPlayerEntity.position().subtract(offset);
                // Last line of defence per domain: an exception on the render thread is fatal
                // for the whole client, so a failure in one renderer (vehicles, lifts, rails,
                // passengers, models) is logged once and the frame continues without it. The
                // scheduled draws drained below keep their own per-draw guard.
                try (final ProfilerSection ignored1 = ProfilerSection.push("mtr.vehicles")) {
                        runGuarded("vehicles", () -> RenderVehicles.render(millisElapsed, cameraShakeOffset));
                }
                try (final ProfilerSection ignored2 = ProfilerSection.push("mtr.lifts")) {
                        runGuarded("lifts", () -> RenderLifts.render(millisElapsed, cameraShakeOffset));
                }
                try (final ProfilerSection ignored3 = ProfilerSection.push("mtr.rails")) {
                        runGuarded("rails", () -> RenderRails.render(matrixStack, vertexConsumerProvider, offset));
                }
                try (final ProfilerSection ignored4 = ProfilerSection.push("mtr.modelsOpaque")) {
                        try {
                                runGuarded("models-opaque", () -> renderModel(matrixStack, MODEL_RENDERS, offset));
                        } finally {
                                MODEL_RENDERS.clear();
                        }
                }
                try (final ProfilerSection ignored5 = ProfilerSection.push("mtr.modelsTranslucent")) {
                        try {
                                runGuarded("models-translucent", () -> renderModel(matrixStack, MODEL_RENDERS_TRANSLUCENT, offset));
                        } finally {
                                MODEL_RENDERS_TRANSLUCENT.clear();
                        }
                }
                try (final ProfilerSection scheduledSection = ProfilerSection.push("mtr.scheduled")) {

                for (int i = 0; i < TOTAL_RENDER_STAGES; i++) {
                        final ObjectArrayList<Object2ObjectLinkedOpenHashMap<ResourceLocation, ObjectArrayList<ScheduledRender>>> rendersList = RENDERS.get(i);
                        final ObjectArrayList<Object2ObjectLinkedOpenHashMap<ResourceLocation, ObjectArrayList<ScheduledRender>>> currentRendersList = CURRENT_RENDERS.get(i);
                        for (int j = 0; j < QUEUED_RENDER_LAYERS.length; j++) {
                                // Swap the freshly filled pending map into the current-frame slot and recycle the
                                // drained map (plus its callback lists) for the next frame — no per-frame copying.
                                final Object2ObjectLinkedOpenHashMap<ResourceLocation, ObjectArrayList<ScheduledRender>> drainedMap = currentRendersList.set(j, rendersList.get(j));
                                rendersList.set(j, drainedMap);
                                drainedMap.forEach((identifier, renderList) -> recycleRenderList(renderList));
                                drainedMap.clear();
                        }
                }

                CURRENT_TEXT_RENDERS.clear();
                CURRENT_TEXT_RENDERS.addAll(TEXT_RENDERS);
                TEXT_RENDERS.clear();

                for (int i = 0; i < TOTAL_RENDER_STAGES; i++) {
                        for (int j = 0; j < QUEUED_RENDER_LAYERS.length; j++) {
                                final QueuedRenderLayer queuedRenderLayer = QUEUED_RENDER_LAYERS[j];
                                CURRENT_RENDERS.get(i).get(j).forEach((key, value) -> {
                                        final RenderType renderLayer = switch (queuedRenderLayer) {
                                                case LIGHT -> MoreRenderLayers.getLight(key, false);
                                                case LIGHT_TRANSLUCENT -> MoreRenderLayers.getLight(key, true);
                                                case LIGHT_2 -> MoreRenderLayers.getLight2(key);
                                                case INTERIOR -> MoreRenderLayers.getInterior(key);
                                                case INTERIOR_TRANSLUCENT -> MoreRenderLayers.getInteriorTranslucent(key);
                                                case EXTERIOR -> MoreRenderLayers.getExterior(key);
                                                case EXTERIOR_TRANSLUCENT -> MoreRenderLayers.getExteriorTranslucent(key);
                                                case LINES -> RenderType.lines();
                                        };
                                        // One buffer lookup per (layer, texture) bucket — every draw in the
                                        // bucket resolves to the same RenderType instance, so the per-draw
                                        // getBuffer round-trip through the buffer source was pure overhead
                                        // (one call per scheduled draw, thousands per frame).
                                        final VertexConsumer buffer = vertexConsumerProvider.getBuffer(renderLayer);
                                        statScheduledDraws += value.size();
                                        value.forEach(renderer -> {
                                                final PoseStack.Pose poseMarker = matrixStack.last();
                                                try {
                                                        renderer.accept(matrixStack, buffer, offset);
                                                } catch (Throwable t) {
                                                        logScheduledRenderFailure(key, queuedRenderLayer, t);
                                                        rebalancePoseStack(matrixStack, poseMarker);
                                                }
                                        });
                                });
                        }
                }

                }

                CURRENT_TEXT_RENDERS.forEach(scheduledTextRender -> {
                        final PoseStack.Pose poseMarker = matrixStack.last();
                        try {
                                scheduledTextRender.accept(matrixStack, offset);
                        } catch (Throwable t) {
                                // One throwing text draw (PIDS / route map / sign) must not take
                                // the rest of the frame — and the game — down with it.
                                logRenderFailure("(text)", t);
                                rebalancePoseStack(matrixStack, poseMarker);
                        }
                });
                statTextDraws = CURRENT_TEXT_RENDERS.size();
                }
        }

        /**
         * Enqueue a set of pre-built {@link NewOptimizedModel} instances to be drawn this frame
         * at the given transformation and light level. Models are grouped by render stage —
         * translucent stages drain after opaque stages so transparency sorts correctly.
         *
         * @param models                      the pre-built optimised models keyed by render stage
         * @param storedMatrixTransformations the transform applied at draw time
         * @param light                       packed lightmap value ({@code LightTexture.pack(block, sky)});
         *                                  a raw 0-15 brightness is still accepted by the captured replay
         */
        public static void renderModel(Object2ObjectOpenHashMap<RenderStage, ObjectArrayList<NewOptimizedModel>> models, StoredMatrixTransformations storedMatrixTransformations, int light) {
                // Normalise the legacy raw 0-15 brightness once at the public boundary, so every
                // downstream path (VBO light variants, captured replay, native brightness, Beryl
                // clamps) receives a real packed LightTexture value. Callers that already pass a
                // packed value are unchanged (CapturedModelLight.toPackedLight is idempotent).
                final int packedLight = CapturedModelLight.toPackedLight(light);
                models.forEach((renderStage, newOptimizedModels) -> newOptimizedModels.forEach(newOptimizedModel -> (renderStage.isTranslucent ? MODEL_RENDERS_TRANSLUCENT : MODEL_RENDERS)
                        .computeIfAbsent(newOptimizedModel, key -> new Object2ObjectOpenHashMap<>())
                        .computeIfAbsent(renderStage, key -> new ObjectArrayList<>())
                        .add(new ObjectIntImmutablePair<>(storedMatrixTransformations, packedLight))
                ));
        }

        /**
         * Schedule a vertex-consumer-style draw to run later this frame against the given
         * {@link QueuedRenderLayer}. Use {@code priority = true} when the draw should land in
         * front of normal-priority work (e.g. UI overlays drawn over world geometry).
         *
         * @param identifier        the texture identifier driving the render layer, or {@code null} to skip
         * @param priority          {@code true} for the priority bucket, {@code false} for normal
         * @param queuedRenderLayer the render-layer family to dispatch into
         * @param scheduledRender   the draw callback invoked during the drain pass
         */
        public static void scheduleRender(@Nullable ResourceLocation identifier, boolean priority, QueuedRenderLayer queuedRenderLayer, ScheduledRender scheduledRender) {
                if (identifier != null) {
                        final Object2ObjectLinkedOpenHashMap<ResourceLocation, ObjectArrayList<ScheduledRender>> renders = RENDERS.get(priority ? 1 : 0).get(queuedRenderLayer.ordinal());
                        ObjectArrayList<ScheduledRender> renderList = renders.get(identifier);
                        if (renderList == null) {
                                renderList = RENDER_LIST_POOL.isEmpty() ? new ObjectArrayList<>() : RENDER_LIST_POOL.removeFirst();
                                renders.put(identifier, renderList);
                        }
                        renderList.add(scheduledRender);
                }
        }

        /**
         * Convenience overload of
         * {@link #scheduleRender(ResourceLocation, boolean, QueuedRenderLayer, ScheduledRender)}
         * for draws that aren't keyed to a specific texture (e.g. line / debug renders).
         */
        public static void scheduleRender(QueuedRenderLayer queuedRenderLayer, ScheduledRender scheduledRender) {
                scheduleRender(EMPTY_IDENTIFIER, false, queuedRenderLayer, scheduledRender);
        }

        /**
         * Schedule a text render to run later this frame.
         *
         * @param scheduledTextRender the draw callback invoked during the drain pass
         */
        public static void scheduleTextRender(ScheduledTextRender scheduledTextRender) {
                TEXT_RENDERS.add(scheduledTextRender);
        }

        /**
         * Drop every queued draw associated with the given identifier from both the pending
         * and current frame buckets. Called when a dynamic texture is evicted so stale draws
         * don't reference a disposed {@link DynamicTexture}.
         */
        public static void cancelRender(ResourceLocation identifier) {
                RENDERS.forEach(renderForPriority -> renderForPriority.forEach(renderForPriorityAndQueuedRenderLayer -> renderForPriorityAndQueuedRenderLayer.remove(identifier)));
                CURRENT_RENDERS.forEach(renderForPriority -> renderForPriority.forEach(renderForPriorityAndQueuedRenderLayer -> renderForPriorityAndQueuedRenderLayer.remove(identifier)));
        }

        /**
         * Returns an emptied callback list to the pool for reuse by later frames, dropping it
         * instead if it grew very large or the pool is full. Callback lists used to be allocated
         * fresh for every texture, every layer, every frame.
         */
        private static void recycleRenderList(ObjectArrayList<ScheduledRender> renderList) {
                if (renderList.size() <= RECYCLABLE_LIST_SIZE && RENDER_LIST_POOL.size() < RENDER_LIST_POOL_LIMIT) {
                        renderList.clear();
                        RENDER_LIST_POOL.add(renderList);
                }
        }

        /**
         * Maps a {@link RenderStage} onto the queued-layer family whose scheduled drain
         * resolves to the same render layer the direct {@code renderModel} drain uses, so
         * a batched replay lands in the identical pipeline. While VulkanMod owns the GL,
         * the light stages redirect to the entity layers exactly like the direct drain's
         * {@code lightStagesNeedNewEntity} switch (the beacon-beam layers are
         * BLOCK-formatted and VulkanMod's translated pipeline misreads NEW_ENTITY
         * vertices through them).
         */
        private static QueuedRenderLayer stageToQueuedRenderLayer(RenderStage renderStage, boolean lightStagesNeedNewEntity) {
                return switch (renderStage) {
                        case LIGHT -> lightStagesNeedNewEntity ? QueuedRenderLayer.EXTERIOR : QueuedRenderLayer.LIGHT;
                        case ALWAYS_ON_LIGHT -> lightStagesNeedNewEntity ? QueuedRenderLayer.EXTERIOR_TRANSLUCENT : QueuedRenderLayer.LIGHT_TRANSLUCENT;
                        case INTERIOR -> QueuedRenderLayer.INTERIOR;
                        case INTERIOR_TRANSLUCENT -> QueuedRenderLayer.INTERIOR_TRANSLUCENT;
                        case EXTERIOR -> QueuedRenderLayer.EXTERIOR;
                };
        }

        /**
         * Whether the render layers the scheduled drain resolves for this queued layer
         * build quad-based buffers ({@code VertexFormat.Mode.QUADS}).
         *
         * <p>The multi-instance batching replays model vertices directly into those
         * shared buffers, so the replay's primitive grouping must match the buffer's
         * mode: a 3-vertices-per-triangle OBJ stream appended into a QUADS builder is
         * regrouped into 4-vertex chunks and mangled — the yanyang.19 rail-model
         * regression (OBJ rails, including the default 3D rail, rendered as sheared
         * fragments on both the OpenGL and the VulkanMod+Beryl paths). The answer is
         * probed from the actual layer objects at runtime (not assumed), cached per
         * family; if a future Minecraft version flips any family away from QUADS, the
         * batching simply stops engaging for it and every draw falls back to the
         * per-instance VBO path, which is always correct.</p>
         */
        private static final Object2ObjectOpenHashMap<QueuedRenderLayer, Boolean> QUAD_BASED_QUEUED_LAYER = new Object2ObjectOpenHashMap<>();

        /**
         * Whether the multi-instance batching (replaying every queued instance of a mesh
         * into the shared scheduled buffer) actually pays off under the renderer driving
         * this frame.
         *
         * <p>The batching trades one {@code setupRenderState} + {@code drawWithShader} per
         * instance for CPU vertex work: every vertex of every instance is re-transformed
         * and re-written through the shared {@code BufferBuilder} each frame, and the whole
         * bucket is re-uploaded to the GPU. Under the Vulkan environment — VulkanMod's
         * translated pipeline, with or without its Beryl shader layer — and under
         * Radiance's captured layer path, each per-instance draw round-trips a pipeline
         * dispatch, so replaying wins — that is what the batching was introduced for. On
         * <b>plain OpenGL</b> (environment 1, including Iris) none of that
         * applies: static-VBO draws with one uniform upload are near-free, while the
         * replay makes a rail network queue hundreds of thousands of CPU-written vertices
         * per frame (every rail segment of every in-range rail, × 4/3 for OBJ meshes
         * replayed as degenerate quads) and a multi-megabyte buffer re-upload — the direct
         * per-instance path is several times cheaper there. Plain GL therefore keeps the
         * upstream draw behaviour, which is also the fastest configuration measured.</p>
         *
         * <p>This predicate is also the exact complement of the direct-uniform draw path
         * ({@code plainGlDraws} below), so the batching decision and the draw-path choice come
         * from this one probe per frame and can never disagree.</p>
         *
         * <p>Iris is deliberately <b>not</b> in the list. Iris wraps the vanilla shader programs
         * (its {@code ExtensibleShaderProgram} keeps the {@code MODEL_VIEW_MATRIX} /
         * {@code COLOR_MODULATOR} fields and the {@code setDefaultUniforms} / {@code apply}
         * contract), so the upstream group-level uniform setup is exact under it — that is
         * the path upstream users with Iris + a shader pack have been running all along. What
         * made per-instance draws expensive under Iris was this fork's own per-instance
         * {@code drawWithShader} (a full default-uniform set plus a sampler pass per draw),
         * which the batching then traded for CPU vertex replay. With the group-level path the
         * per-instance cost is two uniform writes and a bare draw, so the replay no longer
         * pays for itself there either.</p>
         */
        private static boolean isMultiInstanceBatchingBeneficial() {
                // Environments 2 and 3 of the three-environment taxonomy (see VulkanCompat):
                // the Vulkan environment — VulkanMod's translated pipeline, including when its
                // Beryl shader layer redirects the entity pipelines (Beryl runs ON VulkanMod and
                // is subsumed by its probe) — and Radiance, the C++ Vulkan renderer that
                // replaces the frame. Environment 1 (plain OpenGL, including Iris) is the exact
                // complement and takes the upstream draw path instead.
                return org.mtr.client.VulkanCompat.isVulkanModActive() || org.mtr.client.VulkanCompat.isRadianceActive();
        }

        private static boolean isQuadBasedQueuedLayer(QueuedRenderLayer queuedRenderLayer) {
                final Boolean cached = QUAD_BASED_QUEUED_LAYER.get(queuedRenderLayer);
                if (cached != null) {
                        return cached;
                }
                final RenderType probeLayer = switch (queuedRenderLayer) {
                        case LIGHT -> MoreRenderLayers.getLight(EMPTY_IDENTIFIER, false);
                        case LIGHT_TRANSLUCENT -> MoreRenderLayers.getLight(EMPTY_IDENTIFIER, true);
                        case LIGHT_2 -> MoreRenderLayers.getLight2(EMPTY_IDENTIFIER);
                        case INTERIOR -> MoreRenderLayers.getInterior(EMPTY_IDENTIFIER);
                        case INTERIOR_TRANSLUCENT -> MoreRenderLayers.getInteriorTranslucent(EMPTY_IDENTIFIER);
                        case EXTERIOR -> MoreRenderLayers.getExterior(EMPTY_IDENTIFIER);
                        case EXTERIOR_TRANSLUCENT -> MoreRenderLayers.getExteriorTranslucent(EMPTY_IDENTIFIER);
                        case LINES -> RenderType.lines();
                };
                // Creating a RenderType is pure Java (no GL state); probing one instance
                // per family through the same factories the drain uses reads the mode the
                // actual buffers will be built with.
                final boolean quadBased = probeLayer.mode() == VertexFormat.Mode.QUADS;
                QUAD_BASED_QUEUED_LAYER.put(queuedRenderLayer, quadBased);
                return quadBased;
        }

        /**
         * One throwing scheduled draw must not take the render thread — and with it the
         * game — down. The concrete case this guards: a pack references a texture that no
         * resource pack provides (missing {@code <id>/<id>_connector_*.png} files), the
         * render layer binds it anyway, and under VulkanMod the missing-texture fallback
         * carries a {@code null VkGlTexture} whose bind throws
         * {@code NullPointerException: getVulkanImage()} straight out of
         * {@code RenderLayer#startDrawing} (the 2026-11-21 crash). The first failure per
         * (identifier, layer) is logged in full; repeats are silenced, and the set is
         * capped so a pathological pack cannot grow it without end.
         */
        private static void logScheduledRenderFailure(@Nullable ResourceLocation identifier, @Nullable QueuedRenderLayer queuedRenderLayer, Throwable t) {
                final String key = (identifier == null || identifier.equals(EMPTY_IDENTIFIER) ? "(none)" : identifier.toString()) + "->" + queuedRenderLayer;
                logRenderFailure(key, t);
        }

        /** Log-once variant of {@link #logScheduledRenderFailure} for draws without a (texture, layer) key. */
        private static void logRenderFailure(String key, Throwable t) {
                final boolean first;
                synchronized (LOGGED_RENDER_FAILURES) {
                        first = LOGGED_RENDER_FAILURES.add(key);
                        if (first && LOGGED_RENDER_FAILURES.size() > LOGGED_RENDER_FAILURES_LIMIT) {
                                LOGGED_RENDER_FAILURES.clear();
                                LOGGED_RENDER_FAILURES.add(key);
                        }
                }
                if (first) {
                        MTR.LOGGER.warn("[{}] Scheduled draw failed; further failures of this draw are silenced", key, t);
                }
        }

        /**
         * Pops what a throwing scheduled draw left on the shared world stack: a draw that
         * pushed (its transform) and threw before its {@code popPose()} used to leave every
         * later draw — vanilla's included — one pose deeper. Only run for a draw that threw;
         * a draw that returned normally is back at its marker already. Bounded so a draw
         * that popped more than it pushed (a bug elsewhere) cannot strip the rest of the frame.
         */
        private static void rebalancePoseStack(PoseStack matrixStack, PoseStack.Pose poseMarker) {
                for (int i = 0; i < 16 && matrixStack.last() != poseMarker; i++) {
                        matrixStack.popPose();
                }
        }

        /** Run one per-frame renderer; a throwable is logged once under {@code key} instead of killing the client. */
        private static void runGuarded(String key, Runnable runnable) {
                try {
                        runnable.run();
                } catch (Throwable t) {
                        logRenderFailure(key, t);
                }
        }

        /**
         * Flatten interchange data for a station into the comma-joined display string used by
         * "Interchange:" signs and PIDS rows.
         *
         * @param getInterchanges visitor producing {@code (connectingStationName, colors)} pairs
         * @return the formatted interchange list, ready to render
         */
        public static String getInterchangeRouteNames(Consumer<BiConsumer<String, InterchangeColorsForStationName>> getInterchanges) {
                final ObjectArrayList<String> interchangeRouteNames = new ObjectArrayList<>();
                getInterchanges.accept((connectingStationName, interchangeColorsForStationName) -> interchangeColorsForStationName.forEach((color, interchangeRouteNamesForColor) -> interchangeRouteNamesForColor.forEach(interchangeRouteNames::add)));
                return IGui.mergeStationsWithCommas(interchangeRouteNames);
        }

        /**
         * @return the level's current {@code Level#getSkyDarken()} (0-11), cached per drain
         */
        private static int getSkyDarken() {
                final ClientLevel clientLevel = Minecraft.getInstance().level;
                return clientLevel == null ? 0 : clientLevel.getSkyDarken();
        }

        /**
         * The 0-15 brightness the native pipeline applies to one instance. Scene-lit stages
         * are reduced from the packed light with vanilla's own scalar rule (see
         * {@link PositionAndRotation#getDarkenedLightLevel}); a mesh whose vertex stream
         * already carries per-segment light (the shared rail-region batches) cannot hand
         * that per-vertex light to the native recorder, so it takes the light at its
         * instance position instead.
         */
        private static int nativeLightLevel(NewOptimizedModel newOptimizedModel, RenderStage renderStage, ObjectIntImmutablePair<StoredMatrixTransformations> renderDetailsEntry, int skyDarken) {
                if (renderStage.isFullBrightness) {
                        return 0xF;
                }
                if (newOptimizedModel.hasBakedLight()) {
                        final StoredMatrixTransformations transform = renderDetailsEntry.left();
                        return PositionAndRotation.getDarkenedLightLevel(PositionAndRotation.getLight(transform.getX(), transform.getY() + 1, transform.getZ()), skyDarken);
                }
                return PositionAndRotation.getDarkenedLightLevel(renderDetailsEntry.rightInt(), skyDarken);
        }

        /**
         * @return a packed lightmap value that pulses sinusoidally between 0 and 0xF on a
         * {@link #FLASHING_INTERVAL}-millisecond period. Suitable for signal-light and
         * door-warning glows.
         */
        public static int getFlashingLight() {
                final int light = (int) Math.round(((Math.sin(Math.PI * 2 * (getTimerMillis() % FLASHING_INTERVAL) / FLASHING_INTERVAL) + 1) / 2) * 0xF);
                return LightTexture.pack(light, light);
        }

        public static Color getFlashingColor(Color color, int multiplier) {
                final double flashingProgress = ((Math.sin(Math.PI * 2 * (getTimerMillis() % FLASHING_INTERVAL) / FLASHING_INTERVAL) + 1) / 2);
                return new Color(
                        (int) (color.getRed() * Math.min(1, flashingProgress * multiplier)),
                        (int) (color.getGreen() * Math.min(1, flashingProgress * multiplier)),
                        (int) (color.getBlue() * Math.min(1, flashingProgress * multiplier))
                );
        }

        public static int getFlashingColor(int color, int multiplier) {
                return getFlashingColor(new Color(color), multiplier).getRGB();
        }

        private static boolean isTranslationOnly(Matrix4f matrix) {
                // Column-major (JOML): the rotation/scaling part must be the identity and the
                // projection row must stay (0, 0, 0, 1); the translation column (m30/m31/m32) is
                // exactly what the fast replay folds in.
                return matrix.m00() == 1 && matrix.m11() == 1 && matrix.m22() == 1 && matrix.m33() == 1
                                && matrix.m01() == 0 && matrix.m02() == 0 && matrix.m03() == 0
                                && matrix.m10() == 0 && matrix.m12() == 0 && matrix.m13() == 0
                                && matrix.m20() == 0 && matrix.m21() == 0 && matrix.m23() == 0;
        }

        private static void renderModel(PoseStack matrixStack, Object2ObjectOpenHashMap<NewOptimizedModel, Object2ObjectOpenHashMap<RenderStage, ObjectArrayList<ObjectIntImmutablePair<StoredMatrixTransformations>>>> modelRenders, Vec3 offset) {
                // Beryl is the shader layer OF the Vulkan environment: it redirects the
                // entity-family pipelines of VulkanMod's translated GL and only ever runs on
                // top of it. The gate mirrors the transition detection in render() — never an
                // independent third renderer.
                final boolean berylActive = org.mtr.client.VulkanCompat.isVulkanModActive() && org.mtr.client.VulkanCompat.isBerylActive();
                // Decided once per drain (the Beryl activity read is a reflective field lookup,
                // and this used to be re-evaluated for every model × stage of the frame).
                final boolean batchingBeneficial = isMultiInstanceBatchingBeneficial();
                final boolean lightStagesNeedNewEntity = org.mtr.client.VulkanCompat.isVulkanModActive();
                // Environment 1 — plain OpenGL, including Iris, which wraps the vanilla
                // programs rather than translating them: no translated or redirected pipeline
                // anywhere. Exactly the complement of the batching predicate above, so the two
                // decisions can never disagree about the renderer driving this frame. Only there
                // may the direct-draw path use the upstream group-level uniform setup
                // (NewOptimizedModel#begin + #renderBound); environment 2 (Vulkan — VulkanMod's
                // translated pipeline, whether or not its Beryl shader layer redirects the
                // entity pipelines) and environment 3 (Radiance) need the per-draw
                // drawWithShader contract (see NewOptimizedModel#render).
                final boolean plainGlDraws = !batchingBeneficial;
                // Native Vulkan pipeline (protocol v2): models built through the exchange
                // carry a native mesh; their draws are queued into the shared-memory frame
                // slot as RAW pose matrices + the RAW packed lightmap int, and the C++ side
                // records them inside VulkanMod's command buffer — no model-view, normal or
                // colour math happens in Java on this path. GL models in the same bucket keep
                // drawing exactly as before.
                //
                // The gate is a RUNTIME Beryl check: while Beryl's shader pipeline is active
                // the models must draw through the Java renderer so Beryl shades them through
                // its own pipelines. Native-built models carry their GL vertex buffer too
                // (dual-path build), so this fallback is exact. The GL draw goes through
                // VertexBuffer#drawWithShader (never a raw draw), which under VulkanMod binds
                // the shader's current pipeline — translated or Beryl-redirected — instead of
                // re-using whatever pipeline the previous unrelated draw left bound.
                final org.mtr.nativeobj.NativeFrameRecorder nativeRecorder;
                if (org.mtr.nativeobj.NativeRuntime.isActive() && !berylActive) {
                        nativeRecorder = new org.mtr.nativeobj.NativeFrameRecorder(org.mtr.nativeobj.NativeRuntime.getInstance());
                } else {
                        nativeRecorder = null;
                }
                if (nativeRecorder != null) {
                        // re-upload dynamic textures (PIDS displays, route maps) whose pixels
                        // changed since the last drain, before this frame's items land
                        org.mtr.nativeobj.NativeTextureManager.INSTANCE.flushDirty();
                }
                try {
                        if (modelRenders == MODEL_RENDERS_TRANSLUCENT && modelRenders.size() > 1) {
                                // Translucent groups (glass, light strips, translucent rail cells) draw
                                // back-to-front: the merged buffers sort at cell granularity, and the
                                // vanilla entity-sorting that used to approximate this cannot see
                                // inside a single draw. Sorting the groups by the distance of their
                                // reference transform keeps the blend order stable and correct for
                                // everything larger than one cell.
                                final Vec3 cameraPosition = net.minecraft.client.Minecraft.getInstance().gameRenderer.getMainCamera().getPosition();
                                translucentSortCameraX = cameraPosition.x;
                                translucentSortCameraY = cameraPosition.y;
                                translucentSortCameraZ = cameraPosition.z;
                                TRANSLUCENT_SORT_SCRATCH.clear();
                                modelRenders.object2ObjectEntrySet().forEach(TRANSLUCENT_SORT_SCRATCH::add);
                                Collections.sort(TRANSLUCENT_SORT_SCRATCH, MainRenderer::compareTranslucentGroupsBackToFront);
                                for (int i = 0; i < TRANSLUCENT_SORT_SCRATCH.size(); i++) {
                                        final var sortEntry = TRANSLUCENT_SORT_SCRATCH.get(i);
                                        renderModelGroup(matrixStack, nativeRecorder, berylActive, batchingBeneficial, plainGlDraws, lightStagesNeedNewEntity, sortEntry.getKey(), sortEntry.getValue(), offset);
                                }
                                TRANSLUCENT_SORT_SCRATCH.clear();
                        } else {
                                modelRenders.forEach((newOptimizedModel, modelsForRenderStage) -> renderModelGroup(matrixStack, nativeRecorder, berylActive, batchingBeneficial, plainGlDraws, lightStagesNeedNewEntity, newOptimizedModel, modelsForRenderStage, offset));
                        }
                } finally {
                        // Always flush (or drop) the queued native items so a failed drain never
                        // leaks last frame's items into the next one.
                        if (nativeRecorder != null) {
                                nativeRecorder.submitAndClear();
                        }
                }
        }

        private static void renderModelGroup(PoseStack matrixStack, @Nullable NativeFrameRecorder nativeRecorder, boolean berylActive, boolean batchingBeneficial, boolean plainGlDraws, boolean lightStagesNeedNewEntity, NewOptimizedModel newOptimizedModel, Object2ObjectOpenHashMap<RenderStage, ObjectArrayList<ObjectIntImmutablePair<StoredMatrixTransformations>>> modelsForRenderStage, Vec3 offset) {
                modelsForRenderStage.forEach((renderStage, renderDetails) -> {
                        try {
                                statModelGroups++;
                                renderModelEntries(matrixStack, nativeRecorder, berylActive, batchingBeneficial, plainGlDraws, lightStagesNeedNewEntity, newOptimizedModel, renderStage, renderDetails, offset);
                        } catch (Throwable t) {
                                // The direct VBO path and the native queue have no per-draw guard of
                                // their own; without this a single broken model (disposed buffer,
                                // failed texture bind, bad pose) would take the whole world render down.
                                logScheduledRenderFailure(newOptimizedModel.texture, stageToQueuedRenderLayer(renderStage, lightStagesNeedNewEntity), t);
                        }
                });
        }

        /**
         * Orders two queued model groups far-to-near by the distance of their reference
         * transform to the camera (see the translucent drain in {@link #renderModel}).
         */
        private static int compareTranslucentGroupsBackToFront(Object2ObjectMap.Entry<NewOptimizedModel, Object2ObjectOpenHashMap<RenderStage, ObjectArrayList<ObjectIntImmutablePair<StoredMatrixTransformations>>>> group1, Object2ObjectMap.Entry<NewOptimizedModel, Object2ObjectOpenHashMap<RenderStage, ObjectArrayList<ObjectIntImmutablePair<StoredMatrixTransformations>>>> group2) {
                return Double.compare(translucentGroupDistanceSq(group2), translucentGroupDistanceSq(group1));
        }

        private static double translucentGroupDistanceSq(Object2ObjectMap.Entry<NewOptimizedModel, Object2ObjectOpenHashMap<RenderStage, ObjectArrayList<ObjectIntImmutablePair<StoredMatrixTransformations>>>> group) {
                for (final ObjectArrayList<ObjectIntImmutablePair<StoredMatrixTransformations>> renderDetails : group.getValue().values()) {
                        if (!renderDetails.isEmpty()) {
                                final StoredMatrixTransformations transform = renderDetails.get(0).left();
                                final double dx = transform.getX() - translucentSortCameraX;
                                final double dy = transform.getY() - translucentSortCameraY;
                                final double dz = transform.getZ() - translucentSortCameraZ;
                                return dx * dx + dy * dy + dz * dz;
                        }
                }
                return Double.NEGATIVE_INFINITY;
        }

        private static void renderModelEntries(PoseStack matrixStack, @Nullable NativeFrameRecorder nativeRecorder, boolean berylActive, boolean batchingBeneficial, boolean plainGlDraws, boolean lightStagesNeedNewEntity, NewOptimizedModel newOptimizedModel, RenderStage renderStage, ObjectArrayList<ObjectIntImmutablePair<StoredMatrixTransformations>> renderDetails, Vec3 offset) {
                final org.mtr.nativeobj.NativeModel nativeModel = newOptimizedModel.getNativeModel();
                if (nativeRecorder != null && nativeModel != null) {
                        statNativeInstances += renderDetails.size();
                        // The native pipeline has no lightmap: it scales the material colour by
                        // one 0-15 brightness per instance (see brightnessForStage in wrvk.cpp),
                        // so the packed light is reduced the way vanilla's own
                        // Level#getMaxLocalRawBrightness does — max(block, sky - skyDarken) —
                        // which lets the sky component follow the time of day instead of
                        // lighting every model as if it stood under a lamp.
                        final int skyDarken = getSkyDarken();
                        renderDetails.forEach(renderDetailsEntry -> {
                                try {
                                        renderDetailsEntry.left().transform(matrixStack, offset);
                                        nativeRecorder.queue(nativeModel, matrixStack.last().pose(), nativeLightLevel(newOptimizedModel, renderStage, renderDetailsEntry, skyDarken));
                                } finally {
                                        matrixStack.popPose();
                                }
                        });
                        return;
                }
                final ResourceLocation texture = newOptimizedModel.texture;
                // The light stages must NOT go through the beacon-beam render type while
                // VulkanMod owns the GL. Every NewOptimizedModel buffer is uploaded in
                // DefaultVertexFormat.NEW_ENTITY (36-byte stride), but the vanilla beacon
                // beam render type — and therefore the VulkanMod-translated
                // rendertype_beacon_beam pipeline — is built on DefaultVertexFormat.BLOCK
                // (32-byte stride). OpenGL never notices (the VAO carries its own stride),
                // and the native wrvk pipeline never touches GL buffers — but under
                // Beryl, which does not redirect the beacon shader to any of its own
                // pipelines, the mismatch reaches the GPU: the pipeline advances the
                // vertex binding by 32 bytes per vertex through 36-byte vertices, so every
                // vertex after the first reads 4 bytes early — positions, colours and UVs
                // all smear across neighbours and the lamp / light-module parts render as
                // huge stretched black bands sweeping through the train. That is the
                // long-standing "train model rendering error" (see the yanyang.11
                // changelog). Both replacement layers are NEW_ENTITY — the format the
                // buffers are actually in — and Beryl's entity pipeline handles their
                // baked full-bright lightmap exactly like the other stages.
                final RenderType renderLayer = switch (renderStage) {
                        case LIGHT -> lightStagesNeedNewEntity ? MoreRenderLayers.getExterior(texture) : MoreRenderLayers.getLight(texture, false);
                        case ALWAYS_ON_LIGHT -> lightStagesNeedNewEntity ? MoreRenderLayers.getExteriorTranslucent(texture) : MoreRenderLayers.getLight(texture, true);
                        case INTERIOR -> MoreRenderLayers.getInterior(texture);
                        case INTERIOR_TRANSLUCENT -> MoreRenderLayers.getInteriorTranslucent(texture);
                        case EXTERIOR -> MoreRenderLayers.getExterior(texture);
                };
                if (newOptimizedModel.usesCapturedRendering()) {
                        statCapturedGroups++;
                        newOptimizedModel.renderCaptured(renderLayer, consumer -> renderDetails.forEach(renderDetailsEntry -> {
                                try {
                                        renderDetailsEntry.left().transform(matrixStack, offset);
                                        final int packedLight = renderStage.isFullBrightness ? LightTexture.FULL_BRIGHT : VulkanCompat.capBlockLightForBeryl(CapturedModelLight.toPackedLight(renderDetailsEntry.rightInt()));
                                        final Matrix4f poseMatrix = matrixStack.last().pose();
                                        if (isTranslationOnly(poseMatrix)) {
                                                // Baked rail cells (and any other purely translated instance) skip
                                                // the per-vertex matrix and normal transforms on the Radiance
                                                // capture path — the translation is folded into the replay, so the
                                                // Java-side vertex work stays proportionate to the cell size.
                                                newOptimizedModel.appendCapturedTranslated(consumer, poseMatrix.m30(), poseMatrix.m31(), poseMatrix.m32(), packedLight);
                                        } else {
                                                newOptimizedModel.appendCaptured(consumer, matrixStack.last(), packedLight);
                                        }
                                } finally {
                                        matrixStack.popPose();
                                }
                        }));
                        return;
                }
                // Multi-instance batching: when the same small mesh is queued many
                // times this frame (repeated rail segments, a part shared by every
                // car of a train, per-car script modules), replay every instance
                // into the shared scheduled buffer for its (layer, texture) bucket
                // instead of one VBO bind + drawWithShader per instance. The replay
                // drains later this same frame (the pending maps swap after this
                // drain returns), through exactly the render layers mapped by
                // stageToQueuedRenderLayer, so the geometry lands in the same
                // pipelines the direct draws would have used.
                //
                // Primitive-mode safety (the yanyang.19 rail-model regression): the
                // shared scheduled buffers are QUADS-based, so a QUADS-mode mesh
                // (Blockbench) replays its vertex stream directly, while a
                // TRIANGLES-mode mesh (OBJ — the default 3D rail and most custom
                // rails) replays as degenerate quads (v0, v1, v2, v2). Anything
                // else — or a queued layer that no longer builds quad-based
                // buffers — skips the batching and keeps the per-instance VBO path.
                final QueuedRenderLayer replayLayer = stageToQueuedRenderLayer(renderStage, lightStagesNeedNewEntity);
                final VertexFormat.Mode modelDrawMode = newOptimizedModel.getDrawMode();
                if (renderDetails.size() >= MODEL_INSTANCE_BATCH_MIN_INSTANCES
                                && batchingBeneficial
                                && newOptimizedModel.canAppendVertices()
                                && newOptimizedModel.getVertexCount() >= 0
                                && newOptimizedModel.getVertexCount() <= MODEL_INSTANCE_BATCH_MAX_VERTICES
                                && (modelDrawMode == VertexFormat.Mode.QUADS || modelDrawMode == VertexFormat.Mode.TRIANGLES)
                                && isQuadBasedQueuedLayer(replayLayer)) {
                        final ObjectArrayList<ObjectIntImmutablePair<StoredMatrixTransformations>> batchDetails = renderDetails;
                        statBatchedGroups++;
                        statInstanceDraws += batchDetails.size();
                        scheduleRender(texture, false, replayLayer, (ms, vc, off) -> {
                                for (int i = 0; i < batchDetails.size(); i++) {
                                        final ObjectIntImmutablePair<StoredMatrixTransformations> renderDetailsEntry = batchDetails.get(i);
                                        renderDetailsEntry.left().transform(ms, off);
                                        try {
                                                // Beryl reads the block component of a packed light as an additive
                                                // warm emission; cap it like the humanoid riders (see
                                                // VulkanCompat#capBlockLightForBeryl) so a train on a fully lit
                                                // platform is not a beacon, while the sky component keeps
                                                // Beryl's ambient / sun gates working with the truthful value.
                                                final int packedLight = renderStage.isFullBrightness ? LightTexture.FULL_BRIGHT : VulkanCompat.capBlockLightForBeryl(CapturedModelLight.toPackedLight(renderDetailsEntry.rightInt()));
                                                if (modelDrawMode == VertexFormat.Mode.QUADS) {
                                                        newOptimizedModel.appendCaptured(vc, ms.last(), packedLight);
                                                } else {
                                                        newOptimizedModel.appendCapturedAsQuads(vc, ms.last(), packedLight);
                                                }
                                        } finally {
                                                ms.popPose();
                                        }
                                }
                        });
                        return;
                }
                // Direct per-instance VBO draws. Both the layer's GL state and the pose stack
                // are restored in finally blocks: a throwing draw (disposed buffer, failed
                // texture bind, bad pose) used to leave depth/blend/cull in the layer's state
                // and the pose stack one push deeper for everything drawn afterwards.
                // The entity shader derives its fog distance from the raw vertex Position attribute,
                // assuming Minecraft's usual CPU-transformed camera-relative vertices. MTR's static
                // model VBOs instead store model/anchor-relative positions and translate them through
                // the GPU model-view matrix, so for large-coordinate meshes — the region-shared rail
                // batches, whose anchor-relative positions span up to a whole region cell and carry a
                // world Y offset — fog_distance() reads hundreds of blocks and linear_fog() replaces
                // the albedo with the fog colour (rails turned sky-blue by day and dark-warm at
                // night). MTR's other static models only escaped this because their local coordinates
                // are tiny, which also means MTR static models have never been fogged in practice.
                // Keep that contract explicit by suppressing shader fog for the direct VBO draws and
                // restoring the frame's fog range immediately afterwards.
//? if >= 1.21.4 {
                final FogParameters savedFog = RenderSystem.getShaderFog();
                RenderSystem.setShaderFog(new FogParameters(1.0E9F, 1.0E9F, savedFog.shape(), savedFog.red(), savedFog.green(), savedFog.blue(), savedFog.alpha()));
//? } else {
                /*final float savedFogStart = RenderSystem.getShaderFogStart();
                final float savedFogEnd = RenderSystem.getShaderFogEnd();
                RenderSystem.setShaderFogStart(1.0E9F);
                RenderSystem.setShaderFogEnd(1.0E9F);
*///? }
                renderLayer.setupRenderState();
                try {
                        if (plainGlDraws) {
                                // Plain OpenGL takes the upstream 4.1.x path: bind the mesh and prime
                                // the default uniforms ONCE per (model, stage) group, then write only
                                // the model-view and colour modulator per instance before the bare
                                // draw. drawWithShader per instance re-derived the projection, fog,
                                // screen-size and sampler state for every single car part and rail
                                // segment — tens of thousands of redundant GL calls per frame on a
                                // busy network — for a per-draw pipeline binding plain GL never had
                                // any use for. The bound VAO is released with the layer state.
                                // Scene-lit stages draw through a static buffer per distinct packed light
                                // (NewOptimizedModel#lightVariant): every vertex then carries the real
                                // block/sky lightmap coordinate, so the vanilla lightmap — and any
                                // shader pack reading it — darkens the model at night and in tunnels
                                // exactly like the surrounding blocks. Until a variant exists (first
                                // frames, or the build allowance is spent) the instance falls back to
                                // the full-bright base buffer dimmed through the colour modulator by
                                // vanilla's own scalar reduction of its light, the upstream look.
                                final var shader = RenderSystem.getShader();
                                final int skyDarken = getSkyDarken();
                                final VertexBuffer baseBuffer = newOptimizedModel.begin(shader);
                                VertexBuffer[] boundBuffer = {baseBuffer};
                                renderDetails.forEach(renderDetailsEntry -> {
                                        try {
                                                renderDetailsEntry.left().transform(matrixStack, offset);
                                                final int light = renderDetailsEntry.rightInt();
                                                final VertexBuffer lightBuffer = renderStage.isFullBrightness ? null : newOptimizedModel.lightVariant(light);
                                                final VertexBuffer buffer = lightBuffer == null ? baseBuffer : lightBuffer;
                                                if (buffer != null && buffer != boundBuffer[0]) {
                                                        newOptimizedModel.bindVariant(buffer);
                                                        boundBuffer[0] = buffer;
                                                }
                                                final float lightMultiplier = renderStage.isFullBrightness || lightBuffer != null ? 1 : (float) PositionAndRotation.getDarkenedLightLevel(light, skyDarken) / 0xF;
                                                if (lightBuffer == null) {
                                                        newOptimizedModel.renderBound(matrixStack.last().pose(), lightMultiplier, shader);
                                                } else {
                                                        newOptimizedModel.renderVariant(lightBuffer, matrixStack.last().pose(), lightMultiplier, shader);
                                                }
                                        } finally {
                                                matrixStack.popPose();
                                        }
                                });
                        } else {
                                statInstanceDraws += renderDetails.size();
                                final int skyDarken = getSkyDarken();
                                renderDetails.forEach(renderDetailsEntry -> {
                                        try {
                                                renderDetailsEntry.left().transform(matrixStack, offset);
                                                // Per-draw dimming travels through ColorModulator. While Beryl drives
                                                // the frame the multiplier is pinned at 1: the darkened-level/15
                                                // formula below degenerates to 1 in almost every lit scene anyway,
                                                // but it hits exact 0 in fully dark ones (block 0, sky 0) —
                                                // multiplying ColorModulator to 0 erases everything Beryl's own
                                                // lighting just computed (ambient, GGX direct light, shadow
                                                // occlusion) and leaves pitch-black silhouettes. With the corrected
                                                // per-stage Beryl bake (VulkanCompat#staticModelBakedLight) the
                                                // division of labour under Beryl is: the shader pack owns the
                                                // light, the colour modulator stays neutral.
                                                final float lightMultiplier = renderStage.isFullBrightness || berylActive ? 1 : (float) PositionAndRotation.getDarkenedLightLevel(renderDetailsEntry.rightInt(), skyDarken) / 0xF;
                                                newOptimizedModel.render(matrixStack.last().pose(), lightMultiplier, RenderSystem.getShader());
                                        } finally {
                                                // transform() pushed the pose; a throwing draw must not leave the
                                                // shared world stack one push deeper for everything after it.
                                                matrixStack.popPose();
                                        }
                                });
                        }
                } finally {
                        if (plainGlDraws) {
                                VertexBuffer.unbind();
                        }
                        renderLayer.clearRenderState();
//? if >= 1.21.4 {
                        RenderSystem.setShaderFog(savedFog);
//? } else {
                        /*RenderSystem.setShaderFogStart(savedFogStart);
                        RenderSystem.setShaderFogEnd(savedFogEnd);
*///? }
                }
        }

        /**
         * Resets the per-frame render statistics; called once at the start of
         * {@link #render} so the debug overlay always shows the current frame.
         */
        private static void resetFrameStats() {
                statModelGroups = 0;
                statInstanceDraws = 0;
                statBatchedGroups = 0;
                statNativeInstances = 0;
                statCapturedGroups = 0;
                statScheduledDraws = 0;
                statTextDraws = 0;
        }

        public static int getStatModelGroups() {
                return statModelGroups;
        }

        public static int getStatInstanceDraws() {
                return statInstanceDraws;
        }

        public static int getStatBatchedGroups() {
                return statBatchedGroups;
        }

        public static int getStatNativeInstances() {
                return statNativeInstances;
        }

        public static int getStatCapturedGroups() {
                return statCapturedGroups;
        }

        public static int getStatScheduledDraws() {
                return statScheduledDraws;
        }

        public static int getStatTextDraws() {
                return statTextDraws;
        }

        private static long getMillisElapsed() {
                final long millisElapsed = MTRClient.getGameMillis() - lastRenderedMillis;
                final long gameMillisElapsed = (long) (MTRClient.getGameTimeDeltaTicks() * 50);
                return Math.abs(gameMillisElapsed - millisElapsed) < 50 ? gameMillisElapsed : millisElapsed;
        }

        @FunctionalInterface
        public interface ScheduledRender {
                /**
                 * Run the deferred draw against the given buffer and offset.
                 *
                 * @param matrixStack    the frame's matrix stack, already positioned for world space
                 * @param vertexConsumer the buffer for the resolved {@code RenderLayer}
                 * @param offset         camera-relative world offset
                 */
                void accept(PoseStack matrixStack, VertexConsumer vertexConsumer, Vec3 offset);
        }

        @FunctionalInterface
        public interface ScheduledTextRender {
                /**
                 * Run the deferred text draw against the given buffer and offset.
                 *
                 * @param matrixStack the frame's matrix stack, already positioned for world space
                 * @param offset      camera-relative world offset
                 */
                void accept(PoseStack matrixStack, Vec3 offset);
        }
}
