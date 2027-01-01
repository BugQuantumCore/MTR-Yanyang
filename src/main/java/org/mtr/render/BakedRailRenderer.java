package org.mtr.render;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.jspecify.annotations.Nullable;
import org.mtr.MTR;
import org.mtr.client.CustomResourceLoader;
import org.mtr.client.IDrawing;
import org.mtr.client.MinecraftClientData;
import org.mtr.client.MinecraftClientData.RailWrapper;
import org.mtr.client.VulkanCompat;
import org.mtr.config.Config;
import org.mtr.core.data.Rail;
import org.mtr.core.data.TransportMode;
import org.mtr.data.IGui;
import org.mtr.libraries.it.unimi.dsi.fastutil.floats.FloatArrayList;
import org.mtr.libraries.it.unimi.dsi.fastutil.ints.IntArrayList;
import org.mtr.libraries.it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import org.mtr.model.NewOptimizedModel;
import org.mtr.resource.RailResource;
import org.mtr.resource.RenderStage;
import org.mtr.tool.Drawing;

import java.util.function.Consumer;

/**
 * Bakes the static geometry of rails into <b>shared, region-scoped GPU vertex buffers</b>.
 *
 * <p><b>Why a shared buffer per region.</b> Rails never move, so their geometry and the
 * light along them are a pure function of the rail, its resources and the world. The
 * original dynamic path re-derived every half-block quad and every repeated 3D model
 * instance each frame. A naive "one baked VBO per rail" fixes that re-derivation but
 * replaces it with a worse problem on plain OpenGL (including Iris/Sodium): every rail
 * becomes its own model group in {@link MainRenderer#renderModel}, so a network with a
 * few hundred rails in view costs a few hundred × (bucket count) separate
 * {@code setupRenderState} / {@code setDefaultUniforms} / {@code apply} / draw /
 * {@code clearRenderState} rounds per frame. Under Iris with a shader pack each of those
 * rounds re-syncs uniforms and pipelines, which is precisely the frame-time regression
 * this fork showed against upstream 4.1.0-beta-2.</p>
 *
 * <p><b>What this does instead.</b> Every rail is still walked exactly once and its
 * geometry recorded, but all geometry that falls in the same region (a
 * {@code options.mtr.rail_bake_cell_size}-block cell, default {@value #DEFAULT_CELL_SIZE})
 * and shares a (texture, render stage, primitive mode) bucket is concatenated into
 * <em>one</em> static VBO. Per frame the drain sees one model and one draw call per
 * (region, bucket), not per rail: the same asymptotics as upstream's shared
 * BufferBuilder path, with none of its per-frame geometry, trigonometry or light work.
 * Vertices are stored relative to the region anchor, so the per-draw transform stays
 * camera-relative and float precision is preserved even in far-off worlds.</p>
 *
 * <p><b>Region assignment is per segment, not per rail.</b> A rail longer than the region
 * size is split at region boundaries: each segment and each repeated model instance is
 * assigned to the region containing its centre, so a long tunnel or bridge contributes
 * its geometry to (and is drawn from) every region it passes through — no batch carries
 * the far-off-screen part of a rail, and a batch's bounds stay tight.</p>
 *
 * <p><b>Culling.</b> Each batch tracks the exact world-space bounds of the vertices it
 * was built from, and the per-frame draw pass frustum-tests them against the vanilla
 * level frustum captured by {@link BlockEntityRenderCulling} (fail-open outside a world
 * render, so shadow passes and hand rendering simply draw everything). Distance culling
 * stays per rail in {@code RenderRails}; regions with no visible rails cost nothing.</p>
 *
 * <p><b>Consistency.</b> A {@link Batch} carries the exact set of rails whose geometry
 * is in its VBO ({@code included}). A rail is handed to the dynamic path until every
 * one of its (region, bucket) pairs is present in a ready batch that was built with this
 * rail; once batched it is never drawn twice. Light re-samples and rail edits only mark
 * batches dirty — the old VBO keeps drawing (slightly stale light for a few frames)
 * until the rebuild lands, so nothing flickers or disappears. Rebuilds are spread
 * across frames under a time budget and replace the VBO atomically; the previous model
 * is closed only after the new one is published.</p>
 *
 * <p><b>Freshness / budgets.</b> Bakes and rebuilds share a per-frame budget
 * ({@code options.mtr.rail_bake_budget}, default {@value #DEFAULT_BAKE_BUDGET_NANOS} ns),
 * a capped total vertex count ({@code options.mtr.rail_bake_max_vertices}, scaled by the
 * JVM heap size), a staggered light re-sample ({@value #LIGHT_REFRESH_NANOS} — also
 * triggered immediately for rails around a freshly loaded chunk), and LRU eviction
 * after {@value #STALE_FRAMES} idle frames. The staggered re-sample is time-boxed
 * ({@value #LIGHT_RECHECK_BUDGET_NANOS} per frame) instead of a fixed rail count, so a
 * large network refreshes in proportion to the machine instead of taking tens of
 * seconds. A cap or rebuild failure backs off instead of re-walking the same rail every
 * frame. Resource reloads, dimension changes, cell-size changes and the default-3D-rail
 * setting invalidate everything. Held-tool overlays (coloured / flashing rails,
 * arrows, signal lines, nodes, stats) stay on the dynamic path.</p>
 *
 * <p><b>Statistics.</b> Per-frame counters (drawn / frustum-culled batches, bakes and
 * rebuilds, bake time, light re-checks, dynamic-path fallbacks) feed the render debug
 * overlay ({@link DebugOverlayRenderer}) so a "it stutters" report can be answered with
 * numbers.</p>
 */
public final class BakedRailRenderer implements IGui {

        private static final long DEFAULT_BAKE_BUDGET_NANOS = 2_000_000L;
        private static final int DEFAULT_CELL_SIZE = 512;
        private static final long LIGHT_REFRESH_NANOS = 4_000_000_000L;
        /**
         * Time the staggered light re-sample may spend per frame. A fixed rail count made
         * the full-network refresh latency proportional to the network size (hundreds of
         * rails at 4 per frame is tens of seconds); a time box keeps the same worst-case
         * frame cost while letting fast machines refresh the whole network in seconds.
         */
        private static final long LIGHT_RECHECK_BUDGET_NANOS = 500_000L;
        private static final int MAX_LIGHT_RECHECKS_PER_FRAME = 256;
        private static final int MAX_DIRTY_REBUILDS_PER_FRAME = 8;
        private static final int STALE_FRAMES = 600;
        private static final long CAP_BACKOFF_FRAMES = 120;
        /**
         * Stale-rail, unbakeable-rail and empty-batch sweeps used to scan every collection
         * every frame (milliseconds per frame at tens of thousands of rails). They only need
         * to run periodically; dirty rebuilds and draws are driven by explicit sets instead.
         */
        private static final int SWEEP_INTERVAL_FRAMES = 60;
        /**
         * Staggered light refresh only needs to look for expired rails a few times per second;
         * the per-frame budget still bounds the actual re-walk.
         */
        private static final int LIGHT_SWEEP_INTERVAL_FRAMES = 20;
        private static final double LIGHT_REFERENCE_OFFSET = 0.1;
        /**
         * Light propagates 15 blocks, so a chunk loading can change the baked light of
         * rails up to this far outside the chunk's own bounds.
         */
        private static final double CHUNK_LIGHT_BLEED = 16;

        /**
         * Identity-keyed: core data classes may define equality by id, and two different
         * {@link Rail} instances with the same id (before / after a track edit) must not
         * share a bake.
         */
        private static final Reference2ObjectOpenHashMap<Rail, BakedRail> BAKED = new Reference2ObjectOpenHashMap<>();
        /**
         * Rails touched by each region cell. Dirty-batch rebuilds and chunk-load light
         * invalidation used to scan every baked rail in the world; looking up only the
         * rails of the affected cell keeps them proportional to the region instead of
         * the whole network.
         */
        private static final Long2ObjectOpenHashMap<ReferenceOpenHashSet<Rail>> CELL_RAILS = new Long2ObjectOpenHashMap<>();
        private static final ReferenceOpenHashSet<Rail> UNBAKEABLE = new ReferenceOpenHashSet<>();
        private static final Object2ObjectOpenHashMap<BatchKey, Batch> BATCHES = new Object2ObjectOpenHashMap<>();
        private static final ObjectArrayList<Batch> READY_BATCHES = new ObjectArrayList<>();
        /** Batches whose recorded geometry was invalidated and need one rebuild. */
        private static final ObjectOpenHashSet<Batch> DIRTY_BATCHES = new ObjectOpenHashSet<>();
        /** Batches that have at least one visible rail this frame; drawn without scanning all batches. */
        private static final ObjectArrayList<Batch> VISIBLE_BATCHES = new ObjectArrayList<>();
        /** Baked rails whose light was invalidated by a chunk load; processed under the frame budget. */
        private static final ReferenceOpenHashSet<BakedRail> LIGHT_DIRTY_BAKED = new ReferenceOpenHashSet<>();
        private static int totalBakedVertices;
        private static long frameCounter;
        private static long capBackoffUntilFrame;
        @Nullable
        private static ClientLevel cachedLevel;
        private static boolean cachedDefaultRail3D;
        private static int cachedCellSize;
        private static long bakeDeadlineNanos;
        private static boolean lastBakeAppendable;
        private static boolean lastBakeModelsReady = true;
        private static boolean lastBakeOverCap;
        private static final PoseStack BAKE_POSE_STACK = new PoseStack();
        private static final Vector3f BAKE_VECTOR = new Vector3f();

        // Per-frame statistics for the debug overlay; reset by beginFrame() every frame.
        private static int statDrawnBatches;
        private static int statCulledBatches;
        private static int statDynamicFallbacks;
        private static int statLightRechecks;
        private static int statBakes;
        private static int statRebuilds;
        private static long statBakeNanos;

        private BakedRailRenderer() {
        }

        /**
         * Starts a new frame: resets the per-frame statistics. Called once per frame from
         * {@code RenderRails#render} before any rail is drawn.
         */
        public static void beginFrame() {
                statDrawnBatches = 0;
                statCulledBatches = 0;
                statDynamicFallbacks = 0;
                statLightRechecks = 0;
                statBakes = 0;
                statRebuilds = 0;
                statBakeNanos = 0;
        }

        /**
         * Draws the static geometry of {@code rail} from its shared region batches,
         * baking it first if needed.
         *
         * @return {@code true} when the rail is fully covered by ready batches and the
         *         caller must not run the dynamic path; {@code false} when the dynamic
         *         path has to draw it this frame (ghost rail, unbuildable model, memory
         *         cap, or the frame's bake/rebuild budget is spent)
         */
        public static boolean render(ClientLevel clientWorld, Rail rail, float yOffset, float railWidth, ResourceLocation defaultTexture, float u1, float v1, float u2, float v2) {
                maintainEnvironment(clientWorld);

                // Ghost / preview rails are fresh objects every frame; they are not worth a bake.
                final RailWrapper railWrapper = MinecraftClientData.getInstance().railWrapperList.get(rail.getHexId());
                if (railWrapper == null || railWrapper.getRail() != rail || UNBAKEABLE.contains(rail)) {
                        return false;
                }

                BakedRail baked = BAKED.get(rail);
                if (baked == null) {
                        if (frameCounter < capBackoffUntilFrame || System.nanoTime() >= bakeDeadlineNanos) {
                                statDynamicFallbacks++;
                                return false;
                        }
                        final long bakeStartNanos = System.nanoTime();
                        baked = bake(clientWorld, rail, yOffset, railWidth, defaultTexture, u1, v1, u2, v2, 0);
                        statBakeNanos += System.nanoTime() - bakeStartNanos;
                        statBakes++;
                        if (baked == null) {
                                if (!lastBakeAppendable && lastBakeModelsReady) {
                                        // A model without a replayable vertex stream never bakes;
                                        // stop retrying until the next reload. (Models still being
                                        // built on the worker after a reload are only "not yet".)
                                        UNBAKEABLE.add(rail);
                                }
                                if (lastBakeOverCap) {
                                        capBackoffUntilFrame = frameCounter + CAP_BACKOFF_FRAMES;
                                }
                                statDynamicFallbacks++;
                                return false;
                        }
                        BAKED.put(rail, baked);
                        indexBaked(rail, baked);
                }
                baked.lastUsedFrame = frameCounter;

                // A rail is handed over to the batches only when EVERY one of its (region,
                // bucket) pairs is present in a ready VBO that was built with this rail.
                // Otherwise the dynamic path draws the whole rail and no batch may claim it
                // (no half-drawn / double drawn rail). Collect first, then mark the batches
                // visible in one pass; batches whose bounds fail the frustum test in
                // endFrame simply draw nothing, and with them only the off-screen regions
                // of this rail.
                // Shared scratch (render thread only; cleared on every return path): the
                // list was allocated per rail per frame.
                READY_BATCHES.clear();
                for (final var cellEntry : baked.bucketsByCell.long2ObjectEntrySet()) {
                        for (final Bucket bucket : cellEntry.getValue().keySet()) {
                                final Batch batch = batchFor(cellEntry.getLongKey(), bucket);
                                if (batch.model == null || !batch.included.contains(rail)) {
                                        return false;
                                }
                                READY_BATCHES.add(batch);
                        }
                }
                for (int i = 0; i < READY_BATCHES.size(); i++) {
                        final Batch batch = READY_BATCHES.get(i);
                        if (batch.visibleRailsThisFrame++ == 0) {
                                VISIBLE_BATCHES.add(batch);
                        }
                }
                return !READY_BATCHES.isEmpty();
        }

        /**
         * Marks the bake of {@code rail} as used this frame without drawing it: {@link #render}
         * only runs for rails in their {@code NORMAL} state, so while the player holds a rail
         * tool (every rail drawn coloured / flashing through the dynamic path) no bake was
         * touched and the stale eviction in {@link #endFrame} dropped them all after
         * {@value #STALE_FRAMES} — a full re-walk and re-bake of every visible rail on holster.
         */
        public static void touch(Rail rail) {
                final BakedRail baked = BAKED.get(rail);
                if (baked != null) {
                        baked.lastUsedFrame = frameCounter;
                }
        }

        /**
         * Ends the frame: evicts idle rails, runs the staggered light re-sample, rebuilds
         * dirty region batches within the frame budget, then queues one draw per visible,
         * frustum-intersecting batch through the normal model drain (so every renderer
         * keeps its own path).
         */
        public static void endFrame(ClientLevel clientWorld) {
                frameCounter++;
                bakeDeadlineNanos = 0;
                final long now = System.nanoTime();
                final long workDeadlineNanos = now + effectiveBakeBudgetNanos();

                try (final ProfilerSection ignored = ProfilerSection.push("mtr.railBakeEndFrame")) {
                        // 1. Periodic cleanup sweep: stale rails, unbakeable rails and empty batches.
                        //    Only runs every SWEEP_INTERVAL_FRAMES frames instead of scanning the
                        //    whole network on every frame.
                        if (frameCounter % SWEEP_INTERVAL_FRAMES == 0) {
                                final var unbakeableIterator = UNBAKEABLE.iterator();
                                while (unbakeableIterator.hasNext()) {
                                        final Rail rail = unbakeableIterator.next();
                                        final RailWrapper railWrapper = MinecraftClientData.getInstance().railWrapperList.get(rail.getHexId());
                                        if (railWrapper == null || railWrapper.getRail() != rail) {
                                                unbakeableIterator.remove();
                                        }
                                }

                                final var iterator = BAKED.reference2ObjectEntrySet().iterator();
                                while (iterator.hasNext()) {
                                        final var entry = iterator.next();
                                        final BakedRail baked = entry.getValue();
                                        final Rail rail = entry.getKey();
                                        final RailWrapper railWrapper = MinecraftClientData.getInstance().railWrapperList.get(rail.getHexId());
                                        if (frameCounter - baked.lastUsedFrame > STALE_FRAMES || railWrapper == null || railWrapper.getRail() != rail) {
                                                removeBaked(entry.getKey(), baked);
                                                LIGHT_DIRTY_BAKED.remove(baked);
                                                iterator.remove();
                                        }
                                }

                                final var batchIterator = BATCHES.values().iterator();
                                while (batchIterator.hasNext()) {
                                        final Batch batch = batchIterator.next();
                                        if (batch.model == null && batch.included.isEmpty()) {
                                                if (batch.emptySinceFrame == 0) {
                                                        batch.emptySinceFrame = frameCounter;
                                                } else if (frameCounter - batch.emptySinceFrame > STALE_FRAMES) {
                                                        DIRTY_BATCHES.remove(batch);
                                                        VISIBLE_BATCHES.remove(batch);
                                                        batch.visibleRailsThisFrame = 0;
                                                        batch.close();
                                                        batchIterator.remove();
                                                }
                                        } else {
                                                batch.emptySinceFrame = 0;
                                        }
                                }
                        }

                        // 2. Light-dirty rails (chunk loads): re-bake under the budget.
                        if (!LIGHT_DIRTY_BAKED.isEmpty()) {
                                final var lightDirtyIterator = LIGHT_DIRTY_BAKED.iterator();
                                while (lightDirtyIterator.hasNext()) {
                                        final BakedRail baked = lightDirtyIterator.next();
                                        if (!baked.lightDirty || BAKED.get(baked.rail) != baked) {
                                                lightDirtyIterator.remove();
                                                continue;
                                        }
                                        if (System.nanoTime() >= workDeadlineNanos) {
                                                break;
                                        }
                                        lightDirtyIterator.remove();
                                        final long bakeStartNanos = System.nanoTime();
                                        final BakedRail rebaked = bake(clientWorld, baked.rail, baked.yOffset, baked.railWidth, baked.defaultTexture, baked.u1, baked.v1, baked.u2, baked.v2, baked.vertexCount);
                                        statBakeNanos += System.nanoTime() - bakeStartNanos;
                                        statBakes++;
                                        if (rebaked != null) {
                                                unindexBaked(baked.rail, baked);
                                                BAKED.put(baked.rail, rebaked);
                                                indexBaked(baked.rail, rebaked);
                                                for (final var cellEntry : rebaked.bucketsByCell.long2ObjectEntrySet()) {
                                                        for (final Bucket bucket : cellEntry.getValue().keySet()) {
                                                                markDirty(batchFor(cellEntry.getLongKey(), bucket));
                                                        }
                                                }
                                        } else {
                                                baked.lightDirty = false;
                                                baked.lastLightSampleNanos = now;
                                        }
                                }
                        }

                        // 3. Staggered light re-sample: only look for expired rails a few times
                        //    per second; the actual re-walk is still bounded by the frame budget.
                        if (frameCounter % LIGHT_SWEEP_INTERVAL_FRAMES == 0) {
                                final long recheckStartNanos = now;
                                int rechecks = 0;
                                for (final var entry : BAKED.reference2ObjectEntrySet()) {
                                        final BakedRail baked = entry.getValue();
                                        if (baked.lightDirty) {
                                                continue;
                                        }
                                        if (now - baked.lastLightSampleNanos > LIGHT_REFRESH_NANOS
                                                        && rechecks < MAX_LIGHT_RECHECKS_PER_FRAME
                                                        && System.nanoTime() - recheckStartNanos < LIGHT_RECHECK_BUDGET_NANOS) {
                                                rechecks++;
                                                statLightRechecks++;
                                                baked.lastLightSampleNanos = now;
                                                if (lightsChanged(clientWorld, entry.getKey(), baked)) {
                                                        baked.lightDirty = true;
                                                        LIGHT_DIRTY_BAKED.add(baked);
                                                }
                                        }
                                }
                        }

                        // 4. Rebuild only batches that were explicitly marked dirty.
                        int rebuilds = 0;
                        final var dirtyIterator = DIRTY_BATCHES.iterator();
                        while (dirtyIterator.hasNext()) {
                                final Batch batch = dirtyIterator.next();
                                if (rebuilds >= MAX_DIRTY_REBUILDS_PER_FRAME || System.nanoTime() >= workDeadlineNanos) {
                                        break;
                                }
                                dirtyIterator.remove();
                                final long rebuildStartNanos = System.nanoTime();
                                try {
                                        rebuild(batch);
                                        statRebuilds++;
                                } catch (Throwable t) {
                                        // One broken batch must not skip the remaining batches and drop
                                        // the whole frame's baked rail geometry. Keep the previous VBO
                                        // and stop retrying this batch until it is marked dirty again.
                                        batch.dirty = false;
                                        MTR.LOGGER.warn("[railBake] Failed to rebuild a rail batch; keeping the previous buffer", t);
                                }
                                statBakeNanos += System.nanoTime() - rebuildStartNanos;
                                rebuilds++;
                        }

                        // 5. Draw the batches that rendered at least one rail this frame.
                        for (int i = 0; i < VISIBLE_BATCHES.size(); i++) {
                                final Batch batch = VISIBLE_BATCHES.get(i);
                                if (batch.visibleRailsThisFrame > 0 && batch.model != null) {
                                        if (batch.aabb == null || BlockEntityRenderCulling.isVisible(clientWorld, batch.aabb)) {
                                                MainRenderer.renderModel(batch.models, batch.transform, LightTexture.FULL_BRIGHT);
                                                statDrawnBatches++;
                                        } else {
                                                statCulledBatches++;
                                        }
                                }
                                batch.visibleRailsThisFrame = 0;
                        }
                        VISIBLE_BATCHES.clear();
                }
        }

        /**
         * A chunk finished loading on the client: its light data just became valid, so
         * every baked rail intersecting the chunk (expanded by the light propagation
         * radius) re-samples and re-bakes within the budget. Called from the client
         * chunk-load event.
         */
        public static void onChunkLoaded(int chunkX, int chunkZ) {
                final double minX = chunkX * 16 - CHUNK_LIGHT_BLEED;
                final double maxX = (chunkX + 1) * 16 + CHUNK_LIGHT_BLEED;
                final double minZ = chunkZ * 16 - CHUNK_LIGHT_BLEED;
                final double maxZ = (chunkZ + 1) * 16 + CHUNK_LIGHT_BLEED;
                final long now = System.nanoTime();
                final int cellSize = effectiveCellSize();
                final int minCellX = Math.floorDiv((int) Math.floor(minX), cellSize);
                final int maxCellX = Math.floorDiv((int) Math.floor(maxX), cellSize);
                final int minCellZ = Math.floorDiv((int) Math.floor(minZ), cellSize);
                final int maxCellZ = Math.floorDiv((int) Math.floor(maxZ), cellSize);
                for (int cellX = minCellX; cellX <= maxCellX; cellX++) {
                        for (int cellZ = minCellZ; cellZ <= maxCellZ; cellZ++) {
                                final ReferenceOpenHashSet<Rail> rails = CELL_RAILS.get((((long) cellX) << 32) ^ (cellZ & 0xFFFFFFFFL));
                                if (rails == null) {
                                        continue;
                                }
                                rails.forEach(rail -> {
                                        final BakedRail baked = BAKED.get(rail);
                                        if (baked != null && rail.railMath.minX <= maxX && rail.railMath.maxX >= minX && rail.railMath.minZ <= maxZ && rail.railMath.maxZ >= minZ) {
                                                baked.lightDirty = true;
                                                baked.lastLightSampleNanos = now;
                                                LIGHT_DIRTY_BAKED.add(baked);
                                        }
                                });
                        }
                }
        }

        /**
         * Drops every bake and every shared batch (resource reload, level change, settings
         * change). Closing a model is idempotent, so a reload that already released all live
         * GL buffers through {@code NewOptimizedModel#releaseAll()} is harmless.
         */
        public static void invalidate() {
                BATCHES.values().forEach(Batch::close);
                BATCHES.clear();
                BAKED.clear();
                CELL_RAILS.clear();
                READY_BATCHES.clear();
                DIRTY_BATCHES.clear();
                VISIBLE_BATCHES.clear();
                LIGHT_DIRTY_BAKED.clear();
                UNBAKEABLE.clear();
                totalBakedVertices = 0;
                cachedLevel = null;
                cachedCellSize = 0;
                capBackoffUntilFrame = 0;
        }

        public static int getBakedRailCount() {
                return BAKED.size();
        }

        public static int getBatchCount() {
                return BATCHES.size();
        }

        public static int getTotalBakedVertices() {
                return totalBakedVertices;
        }

        public static int getStatDrawnBatches() {
                return statDrawnBatches;
        }

        public static int getStatCulledBatches() {
                return statCulledBatches;
        }

        public static int getStatDynamicFallbacks() {
                return statDynamicFallbacks;
        }

        public static int getStatUnbakeableCount() {
                return UNBAKEABLE.size();
        }

        public static int getStatLightRechecks() {
                return statLightRechecks;
        }

        public static int getStatBakes() {
                return statBakes;
        }

        public static int getStatRebuilds() {
                return statRebuilds;
        }

        public static long getStatBakeNanos() {
                return statBakeNanos;
        }

        public static int getEffectiveCellSize() {
                return Config.getClient().getRailBakeCellSize();
        }

        public static long getEffectiveBakeBudgetNanos() {
                return Config.getClient().getRailBakeBudgetNanos();
        }

        public static int getEffectiveMaxVertices() {
                return Config.getClient().getRailBakeMaxVertices();
        }

        private static long effectiveBakeBudgetNanos() {
                return Config.getClient().getRailBakeBudgetNanos();
        }

        private static void maintainEnvironment(ClientLevel clientWorld) {
                final boolean defaultRail3D = Config.getClient().getDefaultRail3D();
                final int cellSize = Config.getClient().getRailBakeCellSize();
                if (clientWorld != cachedLevel || defaultRail3D != cachedDefaultRail3D || cellSize != cachedCellSize) {
                        invalidate();
                        cachedLevel = clientWorld;
                        cachedDefaultRail3D = defaultRail3D;
                        cachedCellSize = cellSize;
                }
                if (bakeDeadlineNanos == 0) {
                        bakeDeadlineNanos = System.nanoTime() + effectiveBakeBudgetNanos();
                }
        }

        @Nullable
        private static BakedRail bake(ClientLevel clientWorld, Rail rail, float yOffset, float railWidth, ResourceLocation defaultTexture, float u1, float v1, float u2, float v2, int replacedVertexCount) {
                try (final ProfilerSection ignored = ProfilerSection.push("mtr.railBake")) {
                        return bakeInner(clientWorld, rail, yOffset, railWidth, defaultTexture, u1, v1, u2, v2, replacedVertexCount);
                }
        }

        @Nullable
        private static BakedRail bakeInner(ClientLevel clientWorld, Rail rail, float yOffset, float railWidth, ResourceLocation defaultTexture, float u1, float v1, float u2, float v2, int replacedVertexCount) {
                final Long2ObjectOpenHashMap<CellBaker> cellBakers = new Long2ObjectOpenHashMap<>();
                final IntArrayList lights = new IntArrayList();
                lastBakeModelsReady = true;
                lastBakeOverCap = false;
                lastBakeAppendable = walk(clientWorld, rail, yOffset, railWidth, defaultTexture, u1, v1, u2, v2, lights, new Baker(cellBakers));
                if (!lastBakeAppendable) {
                        return null;
                }

                int vertexCount = 0;
                for (final var cellEntry : cellBakers.long2ObjectEntrySet()) {
                        for (final Recorder recorder : cellEntry.getValue().recorders.values()) {
                                // Close the last vertex of every stream so the count and the
                                // cap accounting include it (replay also commits, but the
                                // count is read here first).
                                recorder.finish();
                                vertexCount += recorder.vertices;
                        }
                }
                if (totalBakedVertices - replacedVertexCount + vertexCount > Config.getClient().getRailBakeMaxVertices()) {
                        // Over the cap: no VBO was created, so there is nothing to close. Back
                        // off instead of re-walking and re-recording this rail on every frame.
                        lastBakeOverCap = true;
                        return null;
                }
                totalBakedVertices += vertexCount - replacedVertexCount;

                final Long2ObjectOpenHashMap<Object2ObjectOpenHashMap<Bucket, Recorder>> bucketsByCell = new Long2ObjectOpenHashMap<>();
                for (final var cellEntry : cellBakers.long2ObjectEntrySet()) {
                        bucketsByCell.put(cellEntry.getLongKey(), cellEntry.getValue().recorders);
                }
                final BakedRail baked = new BakedRail(rail, bucketsByCell, lights, yOffset, railWidth, defaultTexture, u1, v1, u2, v2, vertexCount);
                for (final var cellEntry : bucketsByCell.long2ObjectEntrySet()) {
                        for (final Bucket bucket : cellEntry.getValue().keySet()) {
                                markDirty(batchFor(cellEntry.getLongKey(), bucket));
                        }
                }
                return baked;
        }

        private static boolean lightsChanged(ClientLevel clientWorld, Rail rail, BakedRail baked) {
                final IntArrayList lights = new IntArrayList();
                walk(clientWorld, rail, baked.yOffset, baked.railWidth, baked.defaultTexture, baked.u1, baked.v1, baked.u2, baked.v2, lights, null);
                return !lights.equals(baked.lights);
        }

        private static void indexBaked(Rail rail, BakedRail baked) {
                for (final long cell : baked.bucketsByCell.keySet()) {
                        CELL_RAILS.computeIfAbsent(cell, ignored -> new ReferenceOpenHashSet<>()).add(rail);
                }
        }

        private static void unindexBaked(Rail rail, BakedRail baked) {
                for (final long cell : baked.bucketsByCell.keySet()) {
                        final ReferenceOpenHashSet<Rail> rails = CELL_RAILS.get(cell);
                        if (rails != null) {
                                rails.remove(rail);
                                if (rails.isEmpty()) {
                                        CELL_RAILS.remove(cell);
                                }
                        }
                }
        }

        private static void removeBaked(Rail rail, BakedRail baked) {
                unindexBaked(rail, baked);
                totalBakedVertices -= baked.vertexCount;
                for (final var cellEntry : baked.bucketsByCell.long2ObjectEntrySet()) {
                        for (final Bucket bucket : cellEntry.getValue().keySet()) {
                                final Batch batch = batchFor(cellEntry.getLongKey(), bucket);
                                markDirty(batch);
                                batch.included.remove(rail);
                        }
                }
        }

        private static Batch batchFor(long cell, Bucket bucket) {
                final BatchKey key = new BatchKey(cell, bucket.texture(), bucket.stage(), bucket.mode());
                Batch batch = BATCHES.get(key);
                if (batch == null) {
                        batch = new Batch(key, anchorFor(cell));
                        BATCHES.put(key, batch);
                        DIRTY_BATCHES.add(batch);
                }
                return batch;
        }

        private static void markDirty(Batch batch) {
                batch.dirty = true;
                DIRTY_BATCHES.add(batch);
        }

        /**
         * Rebuilds one region bucket: concatenate every rail's recorded vertices for this
         * region into a single static VBO, then atomically publish it and close the
         * previous buffer. The batch's culling box is the exact union of the recorded
         * vertex bounds plus the region anchor.
         */
        private static void rebuild(Batch batch) {
                final Bucket bucket = batch.key.bucket();
                final ObjectArrayList<Recorder> recorders = new ObjectArrayList<>();
                final ReferenceOpenHashSet<Rail> included = new ReferenceOpenHashSet<>();
                int vertexCount = 0;
                double minX = Double.MAX_VALUE;
                double minY = Double.MAX_VALUE;
                double minZ = Double.MAX_VALUE;
                double maxX = -Double.MAX_VALUE;
                double maxY = -Double.MAX_VALUE;
                double maxZ = -Double.MAX_VALUE;
                final ReferenceOpenHashSet<Rail> cellRails = CELL_RAILS.get(batch.key.cell());
                if (cellRails != null) {
                    for (final Rail rail : cellRails) {
                        final BakedRail baked = BAKED.get(rail);
                        if (baked == null) {
                                continue;
                        }
                        final Object2ObjectOpenHashMap<Bucket, Recorder> buckets = baked.bucketsByCell.get(batch.key.cell());
                        if (buckets == null) {
                                continue;
                        }
                        final Recorder recorder = buckets.get(bucket);
                        if (recorder != null && recorder.vertices > 0) {
                                recorders.add(recorder);
                                included.add(rail);
                                vertexCount += recorder.vertices;
                                minX = Math.min(minX, batch.transform.getX() + recorder.minX);
                                minY = Math.min(minY, recorder.minY);
                                minZ = Math.min(minZ, batch.transform.getZ() + recorder.minZ);
                                maxX = Math.max(maxX, batch.transform.getX() + recorder.maxX);
                                maxY = Math.max(maxY, recorder.maxY);
                                maxZ = Math.max(maxZ, batch.transform.getZ() + recorder.maxZ);
                        }
                    }
                }

                final NewOptimizedModel oldModel = batch.model;
                if (vertexCount == 0) {
                        batch.model = null;
                        batch.models.clear();
                        batch.aabb = null;
                } else {
                        final ObjectArrayList<Recorder> sources = recorders;
                        final Consumer<VertexConsumer> emitter = target -> {
                                for (int i = 0; i < sources.size(); i++) {
                                        sources.get(i).replay(target);
                                }
                        };
                        // bakedLight=true: under Radiance the captured path must not overwrite
                        // the per-segment lightmap baked into these vertices with a flat value.
                        final NewOptimizedModel model = new NewOptimizedModel(bucket.texture(), bucket.mode(), emitter, null, vertexCount, true);
                        batch.model = model;
                        final Object2ObjectOpenHashMap<RenderStage, ObjectArrayList<NewOptimizedModel>> models = new Object2ObjectOpenHashMap<>();
                        final ObjectArrayList<NewOptimizedModel> list = new ObjectArrayList<>();
                        list.add(model);
                        models.put(bucket.stage(), list);
                        batch.models = models;
                        batch.aabb = new AABB(minX, minY, minZ, maxX, maxY, maxZ);
                }
                batch.included = included;
                batch.vertexCount = vertexCount;
                batch.dirty = false;
                if (oldModel != null) {
                        oldModel.close();
                }
        }

        /**
         * Walks every style and every segment of the rail exactly like the dynamic
         * {@code RenderRails#renderRailStandard} path does for {@code RenderState.NORMAL}
         * (keep the two in step), recording each segment's light into {@code lights} and
         * handing the geometry to {@code baker} ({@code null} for a light-only pass).
         *
         * @return {@code false} when some model of this rail cannot replay its vertices into
         * a shared buffer, in which case the rail cannot be baked
         */
        private static boolean walk(ClientLevel clientWorld, Rail rail, float yOffset, float railWidth, ResourceLocation defaultTexture, float u1, float v1, float u2, float v2, IntArrayList lights, @Nullable Baker baker) {
                boolean renderDefault = false;
                for (final String style : rail.getStyles()) {
                        final String newStyle;
                        if (Config.getClient().getDefaultRail3D() && rail.getTransportMode() == TransportMode.TRAIN) {
                                newStyle = style.equals(CustomResourceLoader.DEFAULT_RAIL_ID) ? rail.isSiding() ? CustomResourceLoader.DEFAULT_RAIL_3D_SIDING_ID : CustomResourceLoader.DEFAULT_RAIL_3D_ID : style;
                        } else {
                                newStyle = style;
                        }

                        if (newStyle.equals(CustomResourceLoader.DEFAULT_RAIL_ID)) {
                                renderDefault = true;
                        } else {
                                final boolean flip = newStyle.endsWith("_2");
                                final RailResource railResource = CustomResourceLoader.getRailById(RailResource.getIdWithoutDirection(newStyle));
                                if (railResource == null) {
                                        continue;
                                }
                                if (baker != null) {
                                        final Boolean appendable = baker.canBake(railResource);
                                        if (appendable == null) {
                                                // The model is still being built on the worker (right after a
                                                // reload): draw the dynamic path this frame and bake later.
                                                lastBakeModelsReady = false;
                                                return false;
                                        }
                                        if (!appendable) {
                                                return false;
                                        }
                                }
                                forEachSegment(rail, railResource.getRepeatInterval(), 0, 0, (blockPos, x1, y1, z1, x2, y2, z2, x3, y3, z3, x4, y4, z4, tiltAngle) -> {
                                        // Packed block/sky light so the baked model segments darken at
                                        // night like the flat rail surface beside them.
                                        final int light = LightTexture.pack(clientWorld.getBrightness(LightLayer.BLOCK, blockPos), clientWorld.getBrightness(LightLayer.SKY, blockPos));
                                        lights.add(light);
                                        if (baker != null) {
                                                final double differenceX = x3 - x1;
                                                final double differenceZ = z3 - z1;
                                                final double yaw = Math.atan2(differenceZ, differenceX);
                                                final double pitch = Math.atan2((y3 + y4) / 2 - (y1 + y2) / 2, Math.sqrt(differenceX * differenceX + differenceZ * differenceZ));
                                                final StoredMatrixTransformations storedMatrixTransformations = new StoredMatrixTransformations((x1 + x3) / 2, (y1 + y2) / 2 + railResource.getModelYOffset(), (z1 + z3) / 2);
                                                storedMatrixTransformations.add(matrixStack -> {
                                                        Drawing.rotateYRadians(matrixStack, (float) (Math.PI / 2 - yaw + (flip ? Math.PI : 0)));
                                                        Drawing.rotateXRadians(matrixStack, (float) pitch * (flip ? 1 : -1));
                                                        Drawing.rotateZRadians(matrixStack, (float) (tiltAngle + Math.toRadians(((x1 * z1) % 10) / 100)));
                                                });
                                                baker.model(railResource, storedMatrixTransformations, light);
                                        }
                                });
                        }
                }

                // The default rail surface. In the NORMAL state the dynamic path only draws it
                // when the default style is present, and then always with the default texture
                // (the iron variant belongs to the coloured preview state).
                if (renderDefault) {
                        forEachSegment(rail, 0.5, -railWidth, railWidth, (blockPos, x1, y1, z1, x2, y2, z2, x3, y3, z3, x4, y4, z4, tiltAngle) -> {
                                final float textureOffset = (((int) (x1 + z1)) % 4) * 0.25F;
                                final int light = LightTexture.pack(clientWorld.getBrightness(LightLayer.BLOCK, blockPos), clientWorld.getBrightness(LightLayer.SKY, blockPos));
                                lights.add(light);
                                if (baker != null) {
                                        baker.quads(defaultTexture, ARGB_WHITE, light, x4, y4 + yOffset + SMALL_OFFSET, z4, x1, y1 + yOffset, z1, x2, y2 + yOffset + SMALL_OFFSET, z2, x3, y3 + yOffset, z3, u1 < 0 ? 0 : u1, v1 < 0 ? 0.1875F + textureOffset : v1, u2 < 0 ? 1 : u2, v2 < 0 ? 0.3125F + textureOffset : v2);
                                }
                        });
                }
                return true;
        }

        private interface SegmentCallback {
                void segment(BlockPos blockPos, double x1, double y1, double z1, double x2, double y2, double z2, double x3, double y3, double z3, double x4, double y4, double z4, double tiltAngle);
        }

        /**
         * The same segment walk as {@code RenderRails#renderWithinRenderDistance}. Only
         * called for persistent client-data rails, so the geometry cache is always used.
         */
        private static void forEachSegment(Rail rail, double interval, float offsetRadius1, float offsetRadius2, SegmentCallback callback) {
                MinecraftClientData.getInstance().railGeometryCache.render(rail.railMath, true, (x1, y1, z1, x2, y2, z2, x3, y3, z3, x4, y4, z4, tiltAngle) -> callback.segment(
                                BlockPos.containing(x1, y1 + LIGHT_REFERENCE_OFFSET, z1),
                                x1, y1, z1, x2, y2, z2, x3, y3, z3, x4, y4, z4, tiltAngle
                ), interval, offsetRadius1, offsetRadius2);
        }

        /**
         * The region containing the given world position. Region indices are kept exact by
         * floor-dividing before narrowing, so negative coordinates land in the region to
         * their lower side exactly like positive ones.
         */
        private static long cellFor(double x, double z) {
                final int cellX = Math.floorDiv((int) Math.floor(x), effectiveCellSize());
                final int cellZ = Math.floorDiv((int) Math.floor(z), effectiveCellSize());
                return ((long) cellX << 32) ^ (cellZ & 0xFFFFFFFFL);
        }

        private static int effectiveCellSize() {
                return Config.getClient().getRailBakeCellSize();
        }

        private static Vec3 anchorFor(long cell) {
                final int cellSize = effectiveCellSize();
                return new Vec3((double) (int) (cell >> 32) * cellSize, 0, (double) (int) (cell & 0xFFFFFFFFL) * cellSize);
        }

        private record Bucket(ResourceLocation texture, RenderStage stage, VertexFormat.Mode mode) {
        }

        private record BatchKey(long cell, ResourceLocation texture, RenderStage stage, VertexFormat.Mode mode) {
                private Bucket bucket() {
                        return new Bucket(texture, stage, mode);
                }
        }

        /** One shared static VBO for every rail geometry of one region that uses this bucket. */
        private static final class Batch {
                private final BatchKey key;
                /** Only a translation: vertices were recorded relative to this anchor, so the drain's camera-relative transform stays small and precise. */
                private final StoredMatrixTransformations transform;
                private Object2ObjectOpenHashMap<RenderStage, ObjectArrayList<NewOptimizedModel>> models = new Object2ObjectOpenHashMap<>();
                private ReferenceOpenHashSet<Rail> included = new ReferenceOpenHashSet<>();
                @Nullable
                private NewOptimizedModel model;
                /** Exact world-space bounds of the recorded vertices; {@code null} when the batch is empty. */
                @Nullable
                private AABB aabb;
                private int vertexCount;
                private boolean dirty;
                /** Frame since which the batch has had neither a model nor an included rail (0 = not empty). */
                private long emptySinceFrame;
                private int visibleRailsThisFrame;

                private Batch(BatchKey key, Vec3 anchor) {
                        this.key = key;
                        this.transform = new StoredMatrixTransformations(anchor.x, anchor.y, anchor.z);
                }

                private void close() {
                        if (model != null) {
                                model.close();
                                model = null;
                        }
                        models.clear();
                        included.clear();
                }
        }

        /**
         * Writes the walked geometry into one {@link Recorder} per (region, bucket), in
         * coordinates relative to the region's anchor. A segment or model instance is
         * assigned to the region containing its centre, so a rail longer than the region
         * size is split at region boundaries.
         */
        private static final class Baker {
                private final Long2ObjectOpenHashMap<CellBaker> cells;

                private Baker(Long2ObjectOpenHashMap<CellBaker> cells) {
                        this.cells = cells;
                }

                /**
                 * @return whether every model of the resource can replay its vertices into a
                 *         shared buffer, or {@code null} when the models are not built yet
                 */
                @Nullable
                private Boolean canBake(RailResource railResource) {
                        final Object2ObjectOpenHashMap<RenderStage, ObjectArrayList<NewOptimizedModel>> models = railResource.getOptimizedModel();
                        if (models == null) {
                                return null;
                        }
                        for (final var entry : models.object2ObjectEntrySet()) {
                                for (final NewOptimizedModel model : entry.getValue()) {
                                        if (!model.canAppendVertices()) {
                                                return false;
                                        }
                                }
                        }
                        return true;
                }

                private void model(RailResource railResource, StoredMatrixTransformations storedMatrixTransformations, int light) {
                        final Object2ObjectOpenHashMap<RenderStage, ObjectArrayList<NewOptimizedModel>> models = railResource.getOptimizedModel();
                        if (models == null) {
                                return;
                        }
                        final CellBaker cell = cell(storedMatrixTransformations.getX(), storedMatrixTransformations.getZ());
                        storedMatrixTransformations.transform(BAKE_POSE_STACK, cell.anchor);
                        try {
                                for (final var entry : models.object2ObjectEntrySet()) {
                                        final RenderStage stage = entry.getKey();
                                        // EXTERIOR rail geometry follows the real world light, but Beryl's
                                        // entity shader turns the block nibble into additive warm emission
                                        // (2 * (block/16)^2 * (1, 0.7, 0.5)): at block 15 — every lit
                                        // platform — the rail model glowed 1.76x over-bright and lost its
                                        // material colour while static models already bake the capped
                                        // pack(4, 15) (VulkanCompat#staticModelBakedLight). Clamp only the
                                        // block nibble while keeping the scene's sky light and daylight
                                        // darkening; passthrough on every other renderer.
                                        final int packedLight = stage.isFullBrightness ? LightTexture.FULL_BRIGHT : VulkanCompat.capBlockLightForBeryl(CapturedModelLight.toPackedLight(light));
                                        for (final NewOptimizedModel model : entry.getValue()) {
                                                model.appendCaptured(cell.recorder(new Bucket(model.texture, stage, model.getDrawMode())), BAKE_POSE_STACK.last(), packedLight);
                                        }
                                }
                        } finally {
                                BAKE_POSE_STACK.popPose();
                        }
                }

                private void quads(ResourceLocation texture, int color, int light, double x1, double y1, double z1, double x2, double y2, double z2, double x3, double y3, double z3, double x4, double y4, double z4, float u1, float v1, float u2, float v2) {
                        final CellBaker cell = cell((x1 + x3) / 2, (z1 + z3) / 2);
                        final Recorder recorder = cell.recorder(new Bucket(texture, RenderStage.EXTERIOR, VertexFormat.Mode.QUADS));
                        // Same Beryl block-light cap as the 3D rail models above: the default
                        // rail surface is an EXTERIOR static quad and must not pick up the
                        // shader's 1.76x warm emission on lit platforms (wrong rail colour).
                        final int bakedLight = VulkanCompat.capBlockLightForBeryl(light);
                        IDrawing.drawTexture(BAKE_POSE_STACK, recorder, x1, y1, z1, x2, y2, z2, x3, y3, z3, x4, y4, z4, cell.anchor, u1, v1, u2, v2, Direction.UP, color, bakedLight);
                        IDrawing.drawTexture(BAKE_POSE_STACK, recorder, x3, y3, z3, x2, y2, z2, x1, y1, z1, x4, y4, z4, cell.anchor, u1, v1, u2, v2, Direction.UP, color, bakedLight);
                }

                private CellBaker cell(double x, double z) {
                        final long cellKey = cellFor(x, z);
                        CellBaker cell = cells.get(cellKey);
                        if (cell == null) {
                                cell = new CellBaker(anchorFor(cellKey));
                                cells.put(cellKey, cell);
                        }
                        return cell;
                }
        }

        private static final class CellBaker {
                private final Vec3 anchor;
                private final Object2ObjectOpenHashMap<Bucket, Recorder> recorders = new Object2ObjectOpenHashMap<>();

                private CellBaker(Vec3 anchor) {
                        this.anchor = anchor;
                }

                private Recorder recorder(Bucket bucket) {
                        Recorder recorder = recorders.get(bucket);
                        if (recorder == null) {
                                recorder = new Recorder();
                                recorders.put(bucket, recorder);
                        }
                        return recorder;
                }
        }

        /**
         * Records the vertex stream of one bucket. Attributes follow the NEW_ENTITY format
         * the MTR model buffers use (position, colour, UV, overlay, lightmap, normal).
         * The recording is kept for the lifetime of the rail: a region batch is rebuilt by
         * replaying these arrays, so no re-walk, trigonometry or light lookup is needed.
         * The exact bounds of the recorded positions feed the batch's culling box.
         */
        private static final class Recorder implements VertexConsumer {
                private final FloatArrayList positions = new FloatArrayList();
                private final IntArrayList colors = new IntArrayList();
                private final FloatArrayList uvs = new FloatArrayList();
                private final IntArrayList overlays = new IntArrayList();
                private final IntArrayList lights = new IntArrayList();
                private final FloatArrayList normals = new FloatArrayList();
                private int vertices;
                private double minX = Double.MAX_VALUE;
                private double minY = Double.MAX_VALUE;
                private double minZ = Double.MAX_VALUE;
                private double maxX = -Double.MAX_VALUE;
                private double maxY = -Double.MAX_VALUE;
                private double maxZ = -Double.MAX_VALUE;
                private int currentColor = ARGB_WHITE;
                private float currentU;
                private float currentV;
                private int currentOverlay;
                private int currentLight;
                private float currentNormalX;
                private float currentNormalY = 1;
                private float currentNormalZ;
                private float currentX;
                private float currentY;
                private float currentZ;
                private boolean vertexStarted;

                @Override
                public VertexConsumer addVertex(Matrix4f pose, float x, float y, float z) {
                        pose.transformPosition(x, y, z, BAKE_VECTOR);
                        return addVertex(BAKE_VECTOR.x, BAKE_VECTOR.y, BAKE_VECTOR.z);
                }

                @Override
                public VertexConsumer addVertex(float x, float y, float z) {
                        // The VertexConsumer contract is "start a vertex, then set its
                        // attributes". Writing the attribute snapshot here captured the
                        // PREVIOUS vertex's colour/UV/light (and dropped the last vertex
                        // entirely), which shifted every recorded vertex by one: bake
                        // geometry then sampled the atlas from its neighbour — the
                        // sheared rail textures / white stretched faces. Commit the
                        // finished vertex first, then start the new one.
                        commit();
                        currentX = x;
                        currentY = y;
                        currentZ = z;
                        vertexStarted = true;
                        return this;
                }

                /**
                 * Finishes the vertex whose {@code addVertex} has been seen, writing its
                 * position plus the attributes set since. Idempotent.
                 */
                private void commit() {
                        if (!vertexStarted) {
                                return;
                        }
                        positions.add(currentX);
                        positions.add(currentY);
                        positions.add(currentZ);
                        colors.add(currentColor);
                        uvs.add(currentU);
                        uvs.add(currentV);
                        overlays.add(currentOverlay);
                        lights.add(currentLight);
                        normals.add(currentNormalX);
                        normals.add(currentNormalY);
                        normals.add(currentNormalZ);
                        vertices++;
                        minX = Math.min(minX, currentX);
                        minY = Math.min(minY, currentY);
                        minZ = Math.min(minZ, currentZ);
                        maxX = Math.max(maxX, currentX);
                        maxY = Math.max(maxY, currentY);
                        maxZ = Math.max(maxZ, currentZ);
                        vertexStarted = false;
                }

                /** Commits the final vertex so {@link #vertices} and the arrays are complete. */
                private void finish() {
                        commit();
                }

                @Override
                public VertexConsumer setColor(int red, int green, int blue, int alpha) {
                        // Stored as ARGB so the replay goes through the same setColor(int) contract.
                        currentColor = (alpha & 0xFF) << 24 | (red & 0xFF) << 16 | (green & 0xFF) << 8 | (blue & 0xFF);
                        return this;
                }

                @Override
                public VertexConsumer setUv(float u, float v) {
                        currentU = u;
                        currentV = v;
                        return this;
                }

                @Override
                public VertexConsumer setOverlay(int packedOverlay) {
                        currentOverlay = packedOverlay;
                        return this;
                }

                @Override
                public VertexConsumer setLight(int packedLight) {
                        currentLight = packedLight;
                        return this;
                }

                // The (u, v) spellings are what the fork's other recorders override; both forms
                // funnel into the packed value so whichever the interface dispatches to is caught.
                @Override
                public VertexConsumer setUv1(int u, int v) {
                        return setOverlay((v & 0xFFFF) << 16 | (u & 0xFFFF));
                }

                @Override
                public VertexConsumer setUv2(int u, int v) {
                        return setLight((v & 0xFFFF) << 16 | (u & 0xFFFF));
                }

                @Override
                public VertexConsumer setNormal(float x, float y, float z) {
                        currentNormalX = x;
                        currentNormalY = y;
                        currentNormalZ = z;
                        return this;
                }

                private void replay(VertexConsumer target) {
                        // Ensure the trailing vertex (started but never closed by a following
                        // addVertex) is part of the stream before it is replayed.
                        commit();
                        for (int i = 0, p = 0, t = 0; i < vertices; i++, p += 3, t += 2) {
                                target.addVertex(positions.getFloat(p), positions.getFloat(p + 1), positions.getFloat(p + 2))
                                                .setColor(colors.getInt(i))
                                                .setUv(uvs.getFloat(t), uvs.getFloat(t + 1))
                                                .setOverlay(overlays.getInt(i))
                                                .setLight(lights.getInt(i))
                                                .setNormal(normals.getFloat(p), normals.getFloat(p + 1), normals.getFloat(p + 2));
                        }
                }
        }

        private static final class BakedRail {
                private final Rail rail;
                /**
                 * The recorded geometry of this rail, per region and per bucket: a rail longer
                 * than the region size contributes to every region it passes through.
                 */
                private final Long2ObjectOpenHashMap<Object2ObjectOpenHashMap<Bucket, Recorder>> bucketsByCell;
                private final IntArrayList lights;
                private final float yOffset;
                private final float railWidth;
                private final ResourceLocation defaultTexture;
                private final float u1;
                private final float v1;
                private final float u2;
                private final float v2;
                private final int vertexCount;
                private long lastUsedFrame;
                private long lastLightSampleNanos;
                private boolean lightDirty;

                private BakedRail(Rail rail, Long2ObjectOpenHashMap<Object2ObjectOpenHashMap<Bucket, Recorder>> bucketsByCell, IntArrayList lights, float yOffset, float railWidth, ResourceLocation defaultTexture, float u1, float v1, float u2, float v2, int vertexCount) {
                        this.rail = rail;
                        this.bucketsByCell = bucketsByCell;
                        this.lights = lights;
                        this.yOffset = yOffset;
                        this.railWidth = railWidth;
                        this.defaultTexture = defaultTexture;
                        this.u1 = u1;
                        this.v1 = v1;
                        this.u2 = u2;
                        this.v2 = v2;
                        this.vertexCount = vertexCount;
                        lastUsedFrame = frameCounter;
                        lastLightSampleNanos = System.nanoTime();
                }
        }
}
