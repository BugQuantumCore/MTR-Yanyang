package org.mtr.model;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.*;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.OverlayTexture;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.jspecify.annotations.Nullable;
import org.mtr.MTR;
import org.mtr.libraries.it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.nativeobj.NativeModel;
import net.minecraft.client.renderer.LightTexture;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Consumer;

//? if >= 1.21.4 {
import net.minecraft.client.renderer.CompiledShaderProgram;
//? } else {
/*import net.minecraft.client.renderer.ShaderInstance;
 *///? }

/**
 * One drawable mesh — a single texture, a single GPU vertex buffer, one draw call.
 *
 * <p>Instances are created during model build (see
 * {@link NewOptimizedModelGroup#build(VertexFormat.Mode)}) and live for the rest of
 * the parent loader's lifetime. The buffer is uploaded once via
 * {@link VertexBuffer#uploadStatic}; subsequent frames just call {@link #render} and
 * the GPU re-uses the stored vertices.</p>
 *
 * <p>If the supplied {@code callback} is {@code null}, no buffer is allocated and
 * {@link #render} no-ops. This is the path for empty groups.</p>

 * <p>Every instance that owns a GL buffer registers itself in a live-instance registry;
 * {@code CustomResourceLoader#reload()} closes them all via {@link #releaseAll()} before
 * the model caches are cleared, so no VAO/VBO outlives its model set.</p>
 *
 * <p><b>Naming note:</b> the "New" prefix is historical — there is no non-{@code New}
 * counterpart any more. See {@code docs/MIGRATIONS.md} §4 for the planned rename.</p>
 */
public final class NewOptimizedModel {

        public final ResourceLocation texture;
        @Nullable
        private final VertexBuffer vertexBuffer;
        /**
         * The native Vulkan mesh when this model was built through the native
         * pipeline (see {@code docs/NATIVE_VULKAN.md}); null means the GL path.
         * Dual-path build: when present, the GL {@link #vertexBuffer} is built
         * too, and the render drain decides per frame which path draws — native
         * under plain VulkanMod, GL under Beryl's pipeline or on plain OpenGL.
         */
        @Nullable
        private final NativeModel nativeModel;
        private final VertexFormat.Mode drawMode;
        @Nullable
        private final Consumer<VertexConsumer> capturedVertices;
        /**
         * Source vertex count of the retained emitter, for the multi-instance batching
         * heuristic in {@code MainRenderer#renderModel} (see {@link #getVertexCount()});
         * {@code -1} when unknown.
         */
        private final int vertexCount;
        /**
         * Set for meshes whose vertex stream already carries a per-vertex baked lightmap
         * (the shared rail-region batches). On the Radiance capture path
         * {@link #appendCaptured} must then forward the recorded light instead of
         * overwriting every vertex with the single per-instance light value.
         */
        private final boolean bakedLight;
        private static final CapturedVertexConsumer CAPTURED_CONSUMER = new CapturedVertexConsumer();

        /**
         * Reusable model-view matrix scratch — render is single-threaded on the GL thread, so
         * a single buffer avoids a per-draw allocation. See {@code docs/PERFORMANCE.md} §3.2.
         */
        private static final Matrix4f MODEL_VIEW_SCRATCH = new Matrix4f();
        /**
         * Reusable shader-colour save/restore scratch, same render-thread-confinement pattern
         * as {@link #MODEL_VIEW_SCRATCH}. Copied element-wise because getShaderColor may hand
         * back RenderSystem's internal array, so it must never be kept across a draw.
         */
        private static final float[] SAVED_COLOR_SCRATCH = new float[4];
        /**
         * Live instances that own a GL vertex buffer, so a resource reload can close them all
         * before the model caches holding them are cleared (see {@link #releaseAll()}). Without
         * this, every F3+T / pack change / Beryl toggle leaked the entire previous model set's
         * VAO+VBO ids — the caches were cleared but the buffers were never closed. Guarded by
         * itself; {@code CustomResourceLoader.reload()} drains it on the render thread.
         */
        private static final Set<NewOptimizedModel> LIVE_GL_MODELS = new HashSet<>();

        /**
         * Per-light static buffer variants — see {@link #lightVariant(int)}.
         *
         * <p>The static {@link #vertexBuffer} of a model carries ONE baked lightmap
         * coordinate for every vertex (full brightness, {@code 0xF000F0}). That is right
         * for the self-lit stages and was the upstream way of drawing the scene-lit
         * {@code EXTERIOR} stage too: dim the shader colour by {@code max(block, sky) / 15}.
         * The colour route cannot darken what the lightmap then adds back — a train
         * standing under the open sky at midnight is sampled at sky light 15, so the
         * colour stays undimmed and the full-bright lightmap texel draws it at daytime
         * brightness (the long-standing "models glow at night" look), and a shader pack
         * reads the baked block-light component (15) straight into its own torch-light
         * term. Nothing in the vanilla entity pipeline lets a static VBO change its
         * lightmap per instance, so the direct-draw path draws the EXTERIOR instances
         * through a <em>second static buffer per distinct packed light</em> instead: the
         * retained emitter is replayed once with that light written into every vertex
         * ({@code setLight}), exactly like the captured replay does per frame, and the
         * result is cached. Per frame this costs nothing beyond a VBO bind; the
         * vanilla lightmap (and any shader pack) then light the model exactly like the
         * blocks around it, at every time of day.</p>
         *
         * <p>Budget: at most {@value #MAX_LIGHT_VARIANTS_PER_MODEL} variants per model
         * (a car meets a handful of distinct light values on its runs: open sky, lit
         * platform, tunnel) and {@value #LIGHT_VARIANT_BUDGET_BYTES >> 20} MiB of vertex
         * data across all models, least-recently-used first. A car that moves through a
         * lit/unlit boundary needs a new variant at most once per distinct value; at
         * most {@value #MAX_LIGHT_VARIANT_BUILDS_PER_FRAME} are built per frame (a
         * build is one replay of the stored vertices and one GPU upload), the rest of
         * that frame falls back to the colour-dimmed base buffer and are built on the
         * next frames. Render thread only.</p>
         */
        private static final int MAX_LIGHT_VARIANTS_PER_MODEL = 4;
        private static final long LIGHT_VARIANT_BUDGET_BYTES = 64L << 20;
        private static final int MAX_LIGHT_VARIANT_BUILDS_PER_FRAME = 16;
        /**
         * Wall-clock allowance for building light variants per frame. The count cap alone let
         * sixteen large models be replayed and uploaded synchronously inside one frame (tens
         * of thousands of vertices => visible stutter when several cars enter a new light
         * level together); past the allowance the instances keep the colour-dimmed fallback
         * and their variant is built on a later frame.
         */
        private static final long LIGHT_VARIANT_BUILD_BUDGET_NANOS = 1_000_000L;
        /** NEW_ENTITY stride, the bytes one vertex of a variant occupies. */
        private static final int VARIANT_VERTEX_BYTES = 36;
        /** Per-model variant buffers and the frame each was last used in, keyed by packed light. */
        private final Int2ObjectOpenHashMap<VertexBuffer> lightVariants = new Int2ObjectOpenHashMap<>();
        private final Int2LongOpenHashMap lightVariantLastUse = new Int2LongOpenHashMap();
        private long lightVariantBytes;
        private static long liveLightVariantBytes;
        private static int lightVariantBuildsThisFrame;
        private static long lightVariantBuildDeadlineNanos;
        private static long lightVariantFrame;
        /** Global LRU of every live variant (oldest first), for the byte budget. */
        private static final ArrayDeque<LightVariantEntry> LIGHT_VARIANT_LRU = new ArrayDeque<>();

        private record LightVariantEntry(NewOptimizedModel model, int packedLight) {
        }

        /**
         * Start a new MTR frame for the variant bookkeeping: resets the per-frame build
         * allowance. Called once at the start of the drain ({@code MainRenderer#render}).
         */
        public static void resetLightVariantBuildBudget() {
                lightVariantBuildsThisFrame = 0;
                lightVariantFrame++;
                lightVariantBuildDeadlineNanos = System.nanoTime() + LIGHT_VARIANT_BUILD_BUDGET_NANOS;
        }

        /**
         * @return the static buffer carrying the given packed light in every vertex for
         *         this model, or {@code null} when no variant can be served right now
         *         (no retained source vertices, no GL buffer, a per-vertex baked light
         *         stream, or this frame's build allowance is spent — the caller then
         *         falls back to the full-bright buffer with colour dimming).
         *         {@code LightTexture.FULL_BRIGHT} maps onto the base buffer itself.
         */
        @Nullable
        public VertexBuffer lightVariant(int packedLight) {
                if (vertexBuffer == null || bakedLight) {
                        return null;
                }
                if (packedLight == LightTexture.FULL_BRIGHT) {
                        return vertexBuffer;
                }
                final VertexBuffer cached = lightVariants.get(packedLight);
                if (cached != null) {
                        lightVariantLastUse.put(packedLight, lightVariantFrame);
                        return cached;
                }
                if (capturedVertices == null || lightVariantBuildsThisFrame >= MAX_LIGHT_VARIANT_BUILDS_PER_FRAME || System.nanoTime() >= lightVariantBuildDeadlineNanos) {
                        return null;
                }
                // Per-model cap: retire the variant that has gone unused the longest, but
                // never one drawn earlier in this same frame (its VAO may still be the
                // bound one until the next begin()). All of them used this frame: skip.
                if (lightVariants.size() >= MAX_LIGHT_VARIANTS_PER_MODEL) {
                        int oldestLight = 0;
                        long oldestUse = Long.MAX_VALUE;
                        for (final int key : lightVariantLastUse.keySet()) {
                                final long use = lightVariantLastUse.get(key);
                                if (use < oldestUse) {
                                        oldestUse = use;
                                        oldestLight = key;
                                }
                        }
                        if (oldestUse >= lightVariantFrame) {
                                return null;
                        }
                        closeLightVariant(oldestLight, true);
                }
                lightVariantBuildsThisFrame++;
                final VertexBuffer variant;
                try {
                        // A translation-only replay with zero offset: positions and normals
                        // pass through and every vertex gets the instance light.
                        variant = createVertexBuffer(drawMode, DefaultVertexFormat.NEW_ENTITY, vertexConsumer -> appendCapturedTranslated(vertexConsumer, 0, 0, 0, packedLight));
                } catch (Throwable t) {
                        MTR.LOGGER.warn("Failed to build a light variant for texture [{}]", texture, t);
                        return null;
                }
                final long bytes = Math.max(0, vertexCount) * VARIANT_VERTEX_BYTES;
                lightVariants.put(packedLight, variant);
                lightVariantLastUse.put(packedLight, lightVariantFrame);
                lightVariantBytes += bytes;
                LIGHT_VARIANT_LRU.addLast(new LightVariantEntry(this, packedLight));
                liveLightVariantBytes += bytes;
                evictLightVariants();
                return variant;
        }

        private static void evictLightVariants() {
                if (liveLightVariantBytes <= LIGHT_VARIANT_BUDGET_BYTES) {
                        return;
                }
                // One sweep over the deque as it stands: a variant drawn earlier this frame
                // may still be the bound VAO until the next begin(), so it is re-queued
                // instead of being closed; if every live variant is in that state the
                // budget waits for the next frame.
                final int sweep = LIGHT_VARIANT_LRU.size();
                for (int i = 0; i < sweep && liveLightVariantBytes > LIGHT_VARIANT_BUDGET_BYTES && !LIGHT_VARIANT_LRU.isEmpty(); i++) {
                        final LightVariantEntry eldest = LIGHT_VARIANT_LRU.removeFirst();
                        if (eldest.model.lightVariantLastUse.get(eldest.packedLight) >= lightVariantFrame) {
                                LIGHT_VARIANT_LRU.addLast(eldest);
                                continue;
                        }
                        eldest.model.closeLightVariant(eldest.packedLight, false);
                }
        }

        private void closeLightVariant(int packedLight, boolean removeFromLru) {
                final VertexBuffer variant = lightVariants.remove(packedLight);
                if (variant == null) {
                        return;
                }
                lightVariantLastUse.remove(packedLight);
                final long bytes = Math.max(0, vertexCount) * VARIANT_VERTEX_BYTES;
                lightVariantBytes -= bytes;
                liveLightVariantBytes -= bytes;
                if (removeFromLru) {
                        LIGHT_VARIANT_LRU.removeIf(entry -> entry.model() == this && entry.packedLight() == packedLight);
                }
                try {
                        variant.close();
                } catch (Throwable t) {
                        MTR.LOGGER.warn("Failed to close a light variant of texture [{}]", texture, t);
                }
        }

        private void closeLightVariants() {
                // Copy the keys: closeLightVariant removes from the map being iterated.
                for (final int key : lightVariants.keySet().toIntArray()) {
                        closeLightVariant(key, true);
                }
                lightVariants.clear();
                lightVariantLastUse.clear();
        }

        /**
         * Whether this model's vertex stream carries a per-vertex baked lightmap (the
         * shared rail-region batches); such models are drawn as they are.
         */
        public boolean hasBakedLight() {
                return bakedLight;
        }
        /**
         * Pre-built {@code colorModulator} arrays for every value of {@code lightMultiplier}
         * the renderer ever emits. The renderer derives {@code lightMultiplier} from a 4-bit
         * lightmap value (16 levels), or sets {@code 1.0f} for full-bright stages. We pack
         * that into a 17-entry table — index {@code 0..15} for {@code i / 15f}, index
         * {@code 16} for the full-bright case. Callers that supply a different value (e.g.
         * fractional dimming for cinematic fades) fall back to a freshly allocated array.
         * See {@code docs/PERFORMANCE.md} §3.2 item 1.
         */
        private static final float[][] COLOR_MODULATORS;

        static {
                COLOR_MODULATORS = new float[17][];
                for (int i = 0; i < 16; i++) {
                        final float v = i / 15f;
                        COLOR_MODULATORS[i] = new float[]{v, v, v, 1f};
                }
                COLOR_MODULATORS[16] = new float[]{1f, 1f, 1f, 1f};
        }

        /**
         * @param texture  the texture this mesh draws with
         * @param drawMode the GL primitive type ({@code TRIANGLES} for OBJ, {@code QUADS} for
         *                 Blockbench)
         * @param callback the vertex-emitter callback invoked exactly once to populate the
         *                 buffer, or {@code null} to skip buffer creation entirely
         */
        public NewOptimizedModel(ResourceLocation texture, VertexFormat.Mode drawMode, @Nullable Consumer<VertexConsumer> callback) {
                this(texture, drawMode, callback, null);
        }

        public NewOptimizedModel(ResourceLocation texture, VertexFormat.Mode drawMode, @Nullable Consumer<VertexConsumer> callback, @Nullable NativeModel nativeModel) {
                this(texture, drawMode, callback, nativeModel, -1);
        }

        public NewOptimizedModel(ResourceLocation texture, VertexFormat.Mode drawMode, @Nullable Consumer<VertexConsumer> callback, @Nullable NativeModel nativeModel, int vertexCount) {
                this(texture, drawMode, callback, nativeModel, vertexCount, false);
        }

        /**
         * @param bakedLight {@code true} when the emitter's vertex stream carries its own
         *                   baked lightmap and the captured (Radiance) replay must preserve
         *                   it instead of applying the per-instance light
         */
        public NewOptimizedModel(ResourceLocation texture, VertexFormat.Mode drawMode, @Nullable Consumer<VertexConsumer> callback, @Nullable NativeModel nativeModel, int vertexCount, boolean bakedLight) {
                final boolean capture = org.mtr.client.VulkanCompat.isRadianceActive();
                this.vertexBuffer = callback == null || capture ? null : createVertexBuffer(drawMode, DefaultVertexFormat.NEW_ENTITY, callback);
                // The emitter is retained on the GL path too (not just under Radiance): the
                // group's stored vertex data already outlives this model, so this only pins
                // the closure, and it lets the render drain replay MANY instances of one
                // small mesh through a single shared buffer (MainRenderer#renderModel's
                // multi-instance batching) instead of paying one draw call per instance —
                // hundreds of repeated rail segments and per-car vehicle parts otherwise
                // turn into hundreds of setupRenderState + drawWithShader rounds per frame,
                // which shader pipelines (Iris + a pack) make painfully expensive.
                this.capturedVertices = callback;
                this.drawMode = drawMode;
                this.texture = texture;
                this.nativeModel = nativeModel;
                this.vertexCount = callback == null ? -1 : vertexCount;
                this.bakedLight = bakedLight;
                if (vertexBuffer != null) {
                        synchronized (LIVE_GL_MODELS) {
                                LIVE_GL_MODELS.add(this);
                        }
                }
        }

        /** The native mesh handle, or null when this model renders through MC's GL path. */
        @Nullable
        public NativeModel getNativeModel() {
                return nativeModel;
        }

        /**
         * Whether this mesh MUST render through the captured (vertex-replay) path —
         * i.e. it has retained vertices but no GL buffer (the Radiance build mode).
         * Models that own a GL buffer but also retain their emitter answer
         * {@code false} here; they render per-instance VBO draws unless the drain's
         * multi-instance batching chooses to replay them instead.
         */
        public boolean usesCapturedRendering() {
                return vertexBuffer == null && capturedVertices != null;
        }

        /**
         * Whether this mesh can replay its source vertices into a shared buffer —
         * the prerequisite for multi-instance batching (see
         * {@code MainRenderer#renderModel}).
         */
        public boolean canAppendVertices() {
                return capturedVertices != null;
        }

        /**
         * The primitive mode the emitter's vertex stream is structured in ({@code QUADS}
         * for Blockbench models — 4 vertices per face, {@code TRIANGLES} for OBJ —
         * 3 vertices per face). The multi-instance batching replay must respect this:
         * the shared scheduled buffers are quad-based, so a triangle stream is replayed
         * through {@link #appendCapturedAsQuads} as degenerate quads
         * (v0, v1, v2, v2) — the zero-area second triangle is discarded by the
         * rasterizer and the geometry stays exact.
         */
        public VertexFormat.Mode getDrawMode() {
                return drawMode;
        }

        /**
         * Source vertex count for the batching heuristic, or {@code -1} when the
         * emitter was not retained / the count was not supplied at build time.
         */
        public int getVertexCount() {
                return vertexCount;
        }

        /**
         * Radiance captures RenderType.draw(MeshData), not direct VBO draws. One
         * mesh per model/stage batch gives it all instances with camera-relative
         * positions and transformed normals already in the vertex stream.
         * Ownership of the built mesh passes to RenderType/Radiance.
         */
        /**
         * Dedicated builder for the captured meshes and the buffer uploads of this class —
         * never vanilla's shared {@code Tesselator}: a throwing emitter leaves a half-written
         * vertex in the builder, and on 1.21.1 {@code BufferBuilder#build} then throws from
         * its end-vertex check before resetting, so the shared ByteBufferBuilder kept the
         * partial bytes and every later vanilla mesh began with that garbage (and every later
         * begin() on it failed). A tainted builder is replaced by a fresh one (the old
         * native buffer is released with the failed build when it can be, otherwise it is
         * simply dropped — rare, and at most a few hundred KB).
         */
        private static final Tesselator[] UPLOAD_TESSELATOR = {new Tesselator()};

        private static Tesselator uploadTesselator() {
                return UPLOAD_TESSELATOR[0];
        }

        public void renderCaptured(RenderType layer, Consumer<VertexConsumer> instances) {
                final BufferBuilder builder = uploadTesselator().begin(drawMode, DefaultVertexFormat.NEW_ENTITY);
                final MeshData mesh;
                try {
                        instances.accept(builder);
                        mesh = builder.build();
                } catch (Throwable t) {
                        // Finalise (discard) the half-written build; when the finalisation itself
                        // fails (the 1.21.1 end-vertex check), replace the tainted builder.
                        try {
                                builder.build();
                        } catch (RuntimeException ignored) {
                                UPLOAD_TESSELATOR[0] = new Tesselator();
                        }
                        MTR.LOGGER.error("Failed to capture model vertices for texture [{}]", texture, t);
                        return;
                }
                if (mesh != null) {
                        layer.draw(mesh);
                }
        }

        public void appendCaptured(VertexConsumer target, PoseStack.Pose pose, int light) {
                if (capturedVertices != null) {
                        CAPTURED_CONSUMER.target = target;
                        CAPTURED_CONSUMER.pose = pose;
                        CAPTURED_CONSUMER.translationOnly = false;
                        CAPTURED_CONSUMER.light = light;
                        CAPTURED_CONSUMER.preserveLight = bakedLight;
                        try {
                                capturedVertices.accept(CAPTURED_CONSUMER);
                        } finally {
                                // The consumer is shared across every model in the drain; never
                                // leak a baked-light flag into the next (per-instance) replay.
                                CAPTURED_CONSUMER.preserveLight = false;
                        }
                }
        }

        /**
         * Pure-translation variant of {@link #appendCaptured}: identical vertex output, but
         * the pose matrix and normal transform are folded into three additions per vertex.
         * Shared rail-region batches are drawn with exactly such a pose (their geometry is
         * already rotated at bake time and the per-frame transform only translates to the
         * region anchor), and under Radiance every visible batch replays its full stream
         * each frame — skipping the per-vertex matrix math keeps that replay proportionate
         * to the region size instead of paying a 4x4 transform and a normal-matrix pass per
         * vertex.
         *
         * @param target  the downstream consumer (the capture builder)
         * @param offsetX camera-relative translation applied to every recorded position
         * @param offsetY see {@code offsetX}
         * @param offsetZ see {@code offsetX}
         * @param light   packed lightmap written to every vertex
         */
        public void appendCapturedTranslated(VertexConsumer target, float offsetX, float offsetY, float offsetZ, int light) {
                if (capturedVertices != null) {
                        CAPTURED_CONSUMER.target = target;
                        CAPTURED_CONSUMER.translationOnly = true;
                        CAPTURED_CONSUMER.offsetX = offsetX;
                        CAPTURED_CONSUMER.offsetY = offsetY;
                        CAPTURED_CONSUMER.offsetZ = offsetZ;
                        CAPTURED_CONSUMER.light = light;
                        CAPTURED_CONSUMER.preserveLight = bakedLight;
                        try {
                                capturedVertices.accept(CAPTURED_CONSUMER);
                        } finally {
                                // The consumer is shared across every model in the drain; never
                                // leak a baked-light flag into the next (per-instance) replay.
                                CAPTURED_CONSUMER.preserveLight = false;
                        }
                }
        }

        /**
         * Multi-instance batching replay for {@code TRIANGLES}-mode meshes (OBJ models).
         *
         * <p>The shared scheduled buffers the batching replays into are quad-based (see
         * {@code MainRenderer#isQuadBasedQueuedLayer}), so a 3-vertices-per-triangle
         * stream cannot be appended directly — the builder would regroup it into
         * 4-vertex chunks and mangle everything after the first triangle. That was the
         * yanyang.19 rail-model regression: OBJ rails (including the default 3D rail)
         * on a long siding queued hundreds of instances, tripped the batching
         * threshold and rendered as sheared fragments on both the OpenGL and the
         * VulkanMod+Beryl (Java-renderer) paths.</p>
         *
         * <p>Fix: the emitter is recorded once (lazily, on the first batched replay)
         * and replayed as <b>degenerate quads</b> — every triangle (v0, v1, v2) is
         * emitted as (v0, v1, v2, v2). The duplicated vertex forms a zero-area second
         * triangle that rasterizers discard, so the rendered geometry is exact while
         * the vertex stream stays 4-per-primitive for the quad-based buffer. The
         * per-instance light overrides the recorded lightmap exactly like
         * {@link #appendCaptured}.</p>
         */
        public void appendCapturedAsQuads(VertexConsumer target, PoseStack.Pose pose, int light) {
                if (capturedVertices == null) {
                        return;
                }
                if (quadReplay == null) {
                        final QuadReplayRecorder recorder = new QuadReplayRecorder();
                        capturedVertices.accept(recorder);
                        recorder.finish();
                        quadReplay = recorder;
                }
                CAPTURED_CONSUMER.target = target;
                CAPTURED_CONSUMER.pose = pose;
                // A previous appendCapturedTranslated left translation-only mode set;
                // this replay transforms through the pose like appendCaptured does.
                CAPTURED_CONSUMER.translationOnly = false;
                CAPTURED_CONSUMER.light = light;
                CAPTURED_CONSUMER.preserveLight = bakedLight;
                try {
                        quadReplay.replayAsDegenerateQuads(CAPTURED_CONSUMER);
                } finally {
                        CAPTURED_CONSUMER.preserveLight = false;
                }
        }

        /** Lazily-recorded triangle stream of {@link #capturedVertices}, for {@link #appendCapturedAsQuads}. */
        @Nullable
        private QuadReplayRecorder quadReplay;

        /**
         * Close the GL vertex buffer owned by this model and forget it in the live registry.
         * Idempotent: the registry removal happens exactly once per instance, so a later close
         * (for example one racing the reload's {@link #releaseAll()}) is a no-op. The native
         * mesh, when present, is owned and freed by the native runtime instead.
         */
        public void close() {
                synchronized (LIVE_GL_MODELS) {
                        if (!LIVE_GL_MODELS.remove(this)) {
                                return;
                        }
                }
                closeLightVariants();
                if (vertexBuffer != null) {
                        vertexBuffer.close();
                }
        }

        /**
         * Close every live model's GL vertex buffer and clear the registry. Called from
         * {@code CustomResourceLoader#reload()} on the render thread right before the model
         * caches are cleared — the GL-path counterpart of the native pipeline's
         * {@code freeAllModelsForReload} leak safety. Models rebuilt later in the same reload
         * register fresh buffers.
         */
        public static void releaseAll() {
                final ObjectArrayList<NewOptimizedModel> models;
                synchronized (LIVE_GL_MODELS) {
                        models = new ObjectArrayList<>(LIVE_GL_MODELS);
                }
                // close() unregisters each model, so the registry is left empty by the loop;
                // clear it afterwards for anything that registered concurrently. Outside the
                // registry lock, one failure at a time: a single GL error used to abort the
                // loop and leak every remaining VAO/VBO of the old set. Every model's light
                // variants go with it.
                for (int i = 0; i < models.size(); i++) {
                        try {
                                models.get(i).close();
                        } catch (Throwable t) {
                                MTR.LOGGER.warn("Failed to close a model's vertex buffers during resource reload", t);
                        }
                }
                synchronized (LIVE_GL_MODELS) {
                        LIVE_GL_MODELS.clear();
                }
        }

        /**
         * Issue the draw call for this mesh through {@code VertexBuffer#drawWithShader}.
         *
         * <p>This is the full-contract path every backend can rely on: it applies the whole
         * default uniform set per draw and, under VulkanMod, binds the shader's current
         * pipeline. The renderer uses it in the Vulkan environment (VulkanMod's translated
         * pipeline, including when its Beryl shader layer redirects the entity pipelines) and
         * under Radiance. On plain OpenGL — including under Iris, whose wrapped programs keep
         * the vanilla uniform contract — the drain pairs {@link #begin} with
         * {@link #renderBound} instead; see there.</p>
         *
         * @param matrix4f        the per-instance model matrix (the pose, without the camera view)
         * @param lightMultiplier brightness scale in {@code [0, 1]}; {@code 1} for full-bright stages
         * @param shaderProgram   the active shader (set by the render layer's state setup), may be {@code null} during reload
        */
//? if >= 1.21.4 {
        public void render(Matrix4f matrix4f, float lightMultiplier, @Nullable CompiledShaderProgram shaderProgram) {
//? } else {
        /*public void render(Matrix4f matrix4f, float lightMultiplier, @Nullable ShaderInstance shaderProgram) {
//
*///? }
                if (vertexBuffer != null && shaderProgram != null) {
                        // Full per-instance model-view: camera view (RenderSystem snapshot) * pose.
                        MODEL_VIEW_SCRATCH.set(RenderSystem.getModelViewMatrix()).mul(matrix4f);
                        final float[] colorModulator = colorModulatorFor(lightMultiplier);
                        // The light multiplier travels through the shader colour so every backend picks
                        // it up: pure GL reads COLOR_MODULATOR via setDefaultUniforms inside
                        // drawWithShader, and VulkanMod's translated pipelines plus Beryl's redirected
                        // pipelines read the VRenderSystem colour that RenderSystem.setShaderColor
                        // keeps in sync. The colour is restored afterwards so later vanilla batches
                        // are not tinted by this instance.
                        final float[] currentColor = RenderSystem.getShaderColor();
                        System.arraycopy(currentColor, 0, SAVED_COLOR_SCRATCH, 0, 4);
                        RenderSystem.setShaderColor(colorModulator[0], colorModulator[1], colorModulator[2], colorModulator[3]);
                        // drawWithShader — never the raw draw() — is the same contract every vanilla
                        // batch uses: it applies setDefaultUniforms (the per-instance MODEL_VIEW,
                        // COLOR_MODULATOR and fog uniforms) and, under VulkanMod, additionally binds
                        // the shader's CURRENT pipeline (VulkanMod-translated, or Beryl-redirected),
                        // syncs the per-draw MVP into VRenderSystem, binds the shader textures and
                        // uploads the UBOs, then restores the frame MVP. The previous raw draw()
                        // relied on whichever pipeline the previous unrelated draw left bound: under
                        // VulkanMod/Beryl that drew NEW_ENTITY data through stale terrain or entity
                        // pipelines — stretched rectangles, wrong-blend translucent stages
                        // (see-through ceilings and windows) and non-additive light stages
                        // (misplaced colour blocks).
                        try {
                                vertexBuffer.bind();
                                vertexBuffer.drawWithShader(MODEL_VIEW_SCRATCH, RenderSystem.getProjectionMatrix(), shaderProgram);
                        } finally {
                                VertexBuffer.unbind();
                                RenderSystem.setShaderColor(SAVED_COLOR_SCRATCH[0], SAVED_COLOR_SCRATCH[1], SAVED_COLOR_SCRATCH[2], SAVED_COLOR_SCRATCH[3]);
                        }
                }
        }

        /**
         * Bind this mesh's vertex buffer and initialise the shader's default uniforms once for a
         * run of {@link #renderBound} draws — the upstream 4.1.x group-level setup.
         *
         * <p>Plain OpenGL is the one renderer where nothing has to be re-derived per draw: the
         * layer's {@code setupRenderState} has already selected the shader, and the frame-level
         * uniforms (projection, fog, screen size, samplers) are the same for every instance of
         * the group. Doing them once per (model, stage) group and leaving only the two
         * per-instance uniforms to {@link #renderBound} is exactly what upstream does; routing
         * every instance through {@link #render} instead costs a bind, the full default uniform
         * set, a sampler pass and two colour writes <em>per instance</em> — on a busy network
         * that is tens of thousands of redundant GL calls per frame for no visual difference.
         * The Vulkan environment (VulkanMod's translated pipeline, including its Beryl shader
         * layer) and Radiance keep {@link #render}: there the per-draw pipeline binding inside
         * {@code drawWithShader} is what makes the draw land in the right pipeline at all.
         * Iris needs no such binding — its programs extend the vanilla shader classes, so this
         * upstream path is exact under a shader pack too.</p>
         *
         * <p>Must be paired with one or more {@link #renderBound} calls and followed by
         * {@code VertexBuffer.unbind()} (the drain does both in its {@code finally}).</p>
         */
//? if >= 1.21.4 {
        public VertexBuffer begin(@Nullable CompiledShaderProgram shaderProgram) {
//? } else {
        /*public VertexBuffer begin(@Nullable ShaderInstance shaderProgram) {
//
*///? }
                return vertexBuffer == null ? null : beginVariant(vertexBuffer, shaderProgram);
        }

        /**
         * Bind the given buffer of this model — the base buffer or a light variant —
         * and prime the default uniforms once for a run of {@link #renderVariant} draws
         * (same contract as {@link #begin}).
         *
         * @return the bound buffer
         */
//? if >= 1.21.4 {
        public VertexBuffer beginVariant(VertexBuffer buffer, @Nullable CompiledShaderProgram shaderProgram) {
//? } else {
        /*public VertexBuffer beginVariant(VertexBuffer buffer, @Nullable ShaderInstance shaderProgram) {
//
*///? }
                if (shaderProgram != null) {
                        buffer.bind();
                        shaderProgram.setDefaultUniforms(drawMode, RenderSystem.getModelViewMatrix(), RenderSystem.getProjectionMatrix(), Minecraft.getInstance().getWindow());
                        shaderProgram.apply();
                }
                return buffer;
        }

        /**
         * Bind another buffer of the same model inside a {@link #begin} group without
         * re-priming the default uniforms: the shader program and its group-level uniforms
         * are unchanged, only the VAO changes. Re-applying the whole default uniform set on
         * every base/variant switch put {@code setDefaultUniforms}/{@code apply} back into
         * the per-instance loop that the plain-GL path exists to avoid.
         */
        public void bindVariant(@Nullable VertexBuffer buffer) {
                if (buffer != null) {
                        buffer.bind();
                }
        }

        /**
         * Issue one draw after {@link #begin} bound the buffer and primed the default uniforms
         * for this group: only the model-view and the colour modulator change per instance, so
         * only those two uniforms are written before the bare {@code VertexBuffer#draw()}.
         * Plain-OpenGL counterpart of {@link #render}; same arguments.
         */
//? if >= 1.21.4 {
        public void renderBound(Matrix4f matrix4f, float lightMultiplier, @Nullable CompiledShaderProgram shaderProgram) {
//? } else {
        /*public void renderBound(Matrix4f matrix4f, float lightMultiplier, @Nullable ShaderInstance shaderProgram) {
//
*///? }
                if (vertexBuffer != null) {
                        renderVariant(vertexBuffer, matrix4f, lightMultiplier, shaderProgram);
                }
        }

        /**
         * Issue one draw of a bound buffer of this model — the base buffer or a light
         * variant — after {@link #beginVariant}; same arguments as {@link #renderBound}.
         */
//? if >= 1.21.4 {
        public void renderVariant(VertexBuffer buffer, Matrix4f matrix4f, float lightMultiplier, @Nullable CompiledShaderProgram shaderProgram) {
//? } else {
        /*public void renderVariant(VertexBuffer buffer, Matrix4f matrix4f, float lightMultiplier, @Nullable ShaderInstance shaderProgram) {
//
*///? }
                if (buffer != null && shaderProgram != null) {
                        if (shaderProgram.MODEL_VIEW_MATRIX != null) {
                                MODEL_VIEW_SCRATCH.set(RenderSystem.getModelViewMatrix()).mul(matrix4f);
                                shaderProgram.MODEL_VIEW_MATRIX.set(MODEL_VIEW_SCRATCH);
                                shaderProgram.MODEL_VIEW_MATRIX.upload();
                        }
                        if (shaderProgram.COLOR_MODULATOR != null) {
                                // The light multiplier goes straight into the uniform — no RenderSystem
                                // colour save/restore, because nothing else reads the colour on this path.
                                shaderProgram.COLOR_MODULATOR.set(colorModulatorFor(lightMultiplier));
                                shaderProgram.COLOR_MODULATOR.upload();
                        }
                        buffer.draw();
                }
        }

        public static VertexBuffer createVertexBuffer(VertexFormat.Mode drawMode, VertexFormat vertexFormat, Consumer<VertexConsumer> callback) {
//? if >= 1.21.4 {
                return VertexBuffer.uploadStatic(drawMode, vertexFormat, callback);
//? } else {
                /*final BufferBuilder builder = uploadTesselator().begin(drawMode, vertexFormat);
                callback.accept(builder);
                final MeshData renderedBuffer;
                try {
                        renderedBuffer = builder.build();
                } catch (RuntimeException e) {
                        UPLOAD_TESSELATOR[0] = new Tesselator();
                        throw e;
                }
                final VertexBuffer vertexBuffer = new VertexBuffer(VertexBuffer.Usage.STATIC);
                vertexBuffer.bind();
                vertexBuffer.upload(renderedBuffer);
                return vertexBuffer;
*///? }
        }

        private static float[] colorModulatorFor(float lightMultiplier) {
                // Map [0, 1] → 16-step quantised table when possible; otherwise allocate.
                if (lightMultiplier >= 1f) {
                        return COLOR_MODULATORS[16];
                }
                if (lightMultiplier <= 0f) {
                        return COLOR_MODULATORS[0];
                }
                final int index = Math.round(lightMultiplier * 15f);
                final float quantised = index / 15f;
                // Only return the cached array when the requested value rounds cleanly — otherwise
                // allocate to preserve exact appearance for callers passing arbitrary floats.
                //noinspection FloatingPointEquality
                if (quantised == lightMultiplier) {
                        return COLOR_MODULATORS[index];
                }
                return new float[]{lightMultiplier, lightMultiplier, lightMultiplier, 1f};
        }

        /** Render-thread scratch adapter; source geometry is retained without a redundant GL upload. */
        private static final class CapturedVertexConsumer implements VertexConsumer {
                private VertexConsumer target;
                private PoseStack.Pose pose;
                private int light;
                /**
                 * When set, positions are offset by (offsetX/Y/Z) and normals pass through —
                 * see {@link #appendCapturedTranslated}.
                 */
                private boolean translationOnly;
                private float offsetX;
                private float offsetY;
                private float offsetZ;
                /** When set, the recorded lightmap passes through instead of the per-instance light (see {@link #appendCaptured}). */
                private boolean preserveLight;
                private final Vector3f normal = new Vector3f();

                @Override
                public VertexConsumer addVertex(float x, float y, float z) {
                        if (translationOnly) {
                                target.addVertex(x + offsetX, y + offsetY, z + offsetZ);
                        } else {
                                target.addVertex(pose.pose(), x, y, z);
                        }
                        return this;
                }

                @Override
                public VertexConsumer setColor(int red, int green, int blue, int alpha) {
                        target.setColor(red, green, blue, alpha);
                        return this;
                }

                @Override
                public VertexConsumer setUv(float u, float v) {
                        target.setUv(u, v);
                        return this;
                }

                @Override
                public VertexConsumer setUv1(int u, int v) {
                        target.setUv1(u, v);
                        return this;
                }

                @Override
                public VertexConsumer setUv2(int u, int v) {
                        if (preserveLight) {
                                // The emitter already wrote a baked per-vertex lightmap
                                // through this channel; forwarding it keeps every rail
                                // segment's own light instead of flattening the batch.
                                target.setUv2(u, v);
                        } else {
                                target.setLight(light);
                        }
                        return this;
                }

                @Override
                public VertexConsumer setNormal(float x, float y, float z) {
                        if (translationOnly) {
                                target.setNormal(x, y, z);
                                return this;
                        }
                        pose.normal().transform(x, y, z, normal);
                        if (normal.lengthSquared() > 0) {
                                normal.normalize();
                        }
                        target.setNormal(normal.x, normal.y, normal.z);
                        return this;
                }
        }

        /**
         * Records one {@link #capturedVertices} emitter run as a flat per-vertex list,
         * then replays it as degenerate quads for the multi-instance batching
         * (see {@link #appendCapturedAsQuads}). Render-thread only; built once per
         * model and reused every frame.
         *
         * <p>The emitter drives the 1.21 vertex-consumer chain (addVertex first, then
         * the per-vertex setters), so the recorder buffers one vertex's attributes at
         * a time and commits it when the next {@code addVertex} arrives (or on
         * {@link #finish()}). The recorded lightmap is deliberately dropped — the
         * replay supplies the per-instance light instead, exactly like
         * {@link CapturedVertexConsumer#setUv2}.</p>
         */
        private static final class QuadReplayRecorder implements VertexConsumer {

                /** x, y, z, u, v, nx, ny, nz per recorded vertex. */
                private final ObjectArrayList<float[]> vertices = new ObjectArrayList<>();
                private final ObjectArrayList<Integer> colors = new ObjectArrayList<>();
                private final ObjectArrayList<Integer> overlays = new ObjectArrayList<>();

                private final float[] current = new float[8];
                private int currentColor = 0xFFFFFFFF;
                private int currentOverlay = OverlayTexture.NO_OVERLAY;
                private boolean vertexStarted;

                @Override
                public VertexConsumer addVertex(float x, float y, float z) {
                        commit();
                        current[0] = x;
                        current[1] = y;
                        current[2] = z;
                        vertexStarted = true;
                        return this;
                }

                @Override
                public VertexConsumer setColor(int red, int green, int blue, int alpha) {
                        // Pack into the standard 0xAARRGGBB form so the replay can use the
                        // single-argument setColor(int) default, which unpacks it symmetrically.
                        currentColor = (alpha & 0xFF) << 24 | (red & 0xFF) << 16 | (green & 0xFF) << 8 | (blue & 0xFF);
                        return this;
                }

                @Override
                public VertexConsumer setUv(float u, float v) {
                        current[3] = u;
                        current[4] = v;
                        return this;
                }

                @Override
                public VertexConsumer setUv1(int u, int v) {
                        currentOverlay = (u & 0xFFFF) | (v & 0xFFFF) << 16;
                        return this;
                }

                @Override
                public VertexConsumer setUv2(int u, int v) {
                        // The per-instance light replaces the baked lightmap at replay time.
                        return this;
                }

                @Override
                public VertexConsumer setNormal(float x, float y, float z) {
                        current[5] = x;
                        current[6] = y;
                        current[7] = z;
                        return this;
                }

                private void commit() {
                        if (vertexStarted) {
                                vertices.add(current.clone());
                                colors.add(currentColor);
                                overlays.add(currentOverlay);
                        }
                        vertexStarted = false;
                }

                /** Commit the trailing vertex after the emitter run completes. */
                void finish() {
                        commit();
                }

                /**
                 * Replay the recorded triangle stream (3 vertices per triangle) as degenerate
                 * quads (v0, v1, v2, v2) into the given downstream consumer.
                 */
                void replayAsDegenerateQuads(VertexConsumer out) {
                        final int count = vertices.size();
                        for (int i = 0; i + 2 < count; i += 3) {
                                emit(out, i);
                                emit(out, i + 1);
                                emit(out, i + 2);
                                // Duplicate the closing vertex: quad (v0, v1, v2, v2) keeps the
                                // triangle exact and adds one zero-area triangle the rasterizer drops.
                                emit(out, i + 2);
                        }
                        // A trailing partial group (fewer than 3 vertices, or a stream that is not a
                        // whole number of triangles) cannot be replayed quad-safely; skip it —
                        // it renders nothing, exactly like an unindexed partial primitive.
                }

                private void emit(VertexConsumer out, int index) {
                        final float[] vertex = vertices.get(index);
                        final int color = colors.get(index);
                        final int overlay = overlays.get(index);
                        out.addVertex(vertex[0], vertex[1], vertex[2]);
                        out.setColor(color);
                        out.setUv(vertex[3], vertex[4]);
                        out.setUv1(overlay & 0xFFFF, overlay >>> 16);
                        out.setUv2(0, 0);
                        out.setNormal(vertex[5], vertex[6], vertex[7]);
                }
        }

}
