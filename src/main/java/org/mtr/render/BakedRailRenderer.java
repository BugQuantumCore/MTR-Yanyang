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
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.jspecify.annotations.Nullable;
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
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import org.mtr.model.NewOptimizedModel;
import org.mtr.resource.RailResource;
import org.mtr.resource.RenderStage;
import org.mtr.tool.Drawing;

import java.util.function.Consumer;

/**
 * Bakes the static geometry of a rail — the default rail surface and every repeated
 * 3D rail model instance — into GPU vertex buffers once, and afterwards draws each rail
 * with one draw per (texture, render stage).
 *
 * <p><b>Why.</b> Rails never move, yet the per-frame path re-derived them completely:
 * every half block it allocated a scheduled-render lambda capturing a dozen coordinates,
 * took two light lookups and wrote eight vertices at drain time, and every model interval
 * it allocated a transform object, ran the yaw/pitch/tilt trigonometry, took a light lookup
 * and queued a model instance that the drain then either drew one by one or replayed vertex
 * by vertex on the CPU (the multi-instance batching). A network with a few hundred rails in
 * range means tens of thousands of segments and model instances per frame — the dominant
 * render-thread cost of a busy network, and the one the frame-rate reports point at
 * ("stutter as soon as rails come into view"). All of that work is a pure function of the
 * rail, its resources and the light along it, so it is done once.</p>
 *
 * <p><b>What is baked.</b> The exact geometry {@code RenderRails#renderRailStandard}
 * emits for {@code RenderState.NORMAL}: the default rail surface (two quads per half
 * block, with the per-segment texture offset) and every repeated instance of each custom
 * rail model, transformed into <em>rail-local</em> coordinates (relative to the rail's
 * bounding-box minimum corner) with its packed light baked into the vertices. Each
 * (texture, render stage, primitive mode) bucket becomes one {@link NewOptimizedModel};
 * per frame the rail is drawn by feeding those models through
 * {@link MainRenderer#renderModel} with a transform that only translates to the rail
 * origin, so per-stage lighting, layer selection, the plain-GL group-level uniform path,
 * the VulkanMod pipeline binding, the Radiance capture and the native recorder all behave
 * exactly as for any other model. Only the holding-a-rail-tool overlays (coloured /
 * flashing rails, one-way arrows, signal lines, nodes, stats) stay on the dynamic path.</p>
 *
 * <p><b>Freshness.</b> The bake is keyed by the {@link Rail} instance (a rail is replaced
 * whenever its track changes) and invalidated as a whole on a resource reload, a level
 * change or a flip of the default-3D-rail setting. Block light baked into the vertices is
 * re-sampled on a staggered schedule (every rail at most once per
 * {@value #LIGHT_REFRESH_NANOS}, a few rails per frame); a rail whose light actually
 * changed is re-baked within the frame budget. Sky light needs no refresh — it is a
 * lightmap coordinate and the game darkens it with the time of day.</p>
 *
 * <p><b>Budgets.</b> Baking is spread over frames ({@value #BAKE_BUDGET_NANOS} per frame)
 * so a rail newly coming into range never hitches — until its bake completes it simply
 * uses the dynamic path for that frame. The total baked vertex count is capped
 * ({@value #MAX_BAKED_VERTICES}); rails beyond the cap stay dynamic until entries are
 * evicted. Rails out of range for {@value #STALE_FRAMES} frames are evicted and their
 * buffers closed.</p>
 */
public final class BakedRailRenderer implements IGui {

        private static final long BAKE_BUDGET_NANOS = 2_000_000L;
        private static final long LIGHT_REFRESH_NANOS = 4_000_000_000L;
        private static final int MAX_LIGHT_RECHECKS_PER_FRAME = 4;
        private static final int STALE_FRAMES = 600;
        private static final int MAX_BAKED_VERTICES = 4_000_000;
        private static final double LIGHT_REFERENCE_OFFSET = 0.1;

        /**
         * Identity-keyed: core data classes may define equality by id, and two different
         * {@link Rail} instances with the same id (before / after a track edit) must not
         * share a bake.
         */
        private static final Reference2ObjectOpenHashMap<Rail, BakedRail> BAKED = new Reference2ObjectOpenHashMap<>();
        private static final ReferenceOpenHashSet<Rail> UNBAKEABLE = new ReferenceOpenHashSet<>();
        private static int totalBakedVertices;
        private static long frameCounter;
        @Nullable
        private static ClientLevel cachedLevel;
        private static boolean cachedDefaultRail3D;
        private static long bakeDeadlineNanos;
        private static boolean lastBakeAppendable;
        private static boolean lastBakeModelsReady = true;
        private static final PoseStack BAKE_POSE_STACK = new PoseStack();
        private static final Vector3f BAKE_VECTOR = new Vector3f();

        private BakedRailRenderer() {
        }

        /**
         * Draws the static geometry of {@code rail} from its bake, baking it first if needed.
         *
         * @param yOffset         the same surface offsets the dynamic path uses for this transport mode
         * @param railWidth       half the width of the default rail surface
         * @param defaultTexture  the default rail surface texture for this transport mode
         * @param u1/v1/u2/v2     the default rail surface texture coordinates
         * @return {@code true} when the rail was handled here and the caller must not run the
         *         dynamic path for it; {@code false} when the dynamic path has to draw it this
         *         frame (not persistent client data, a model that cannot replay its vertices,
         *         the memory cap, or the bake budget of this frame is already spent)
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
                        if (System.nanoTime() >= bakeDeadlineNanos) {
                                return false;
                        }
                        baked = bake(clientWorld, rail, yOffset, railWidth, defaultTexture, u1, v1, u2, v2);
                        if (baked == null) {
                                if (!lastBakeAppendable && lastBakeModelsReady) {
                                        // A model without a replayable vertex stream never bakes;
                                        // stop retrying until the next reload. (Models still being
                                        // built on the worker after a reload are only "not yet".)
                                        UNBAKEABLE.add(rail);
                                }
                                return false;
                        }
                        BAKED.put(rail, baked);
                }
                baked.lastUsedFrame = frameCounter;

                // The per-segment light is baked into the vertices; the drain's colour
                // modulation must stay neutral (15 / 15 = 1) so it is not applied twice.
                MainRenderer.renderModel(baked.models, baked.transform, 15);
                return true;
        }

        /**
         * Ends the frame: evicts rails that have not been drawn for a while and runs the
         * staggered light re-sample, re-baking the rails whose light changed within the
         * bake budget.
         */
        public static void endFrame(ClientLevel clientWorld) {
                frameCounter++;
                bakeDeadlineNanos = 0;
                // Re-bakes done here share the same per-frame budget the first bakes get.
                final long rebakeDeadlineNanos = System.nanoTime() + BAKE_BUDGET_NANOS;

                final long now = System.nanoTime();
                int rechecks = 0;
                final var iterator = BAKED.reference2ObjectEntrySet().iterator();
                while (iterator.hasNext()) {
                        final var entry = iterator.next();
                        final BakedRail baked = entry.getValue();
                        final Rail rail = entry.getKey();
                        final RailWrapper railWrapper = MinecraftClientData.getInstance().railWrapperList.get(rail.getHexId());
                        if (frameCounter - baked.lastUsedFrame > STALE_FRAMES || railWrapper == null || railWrapper.getRail() != rail) {
                                // Out of range for a while, or the track was edited (the client data
                                // now holds a different Rail instance for this id).
                                baked.close();
                                totalBakedVertices -= baked.vertexCount;
                                iterator.remove();
                                continue;
                        }
                        if (baked.lightDirty) {
                                if (System.nanoTime() < rebakeDeadlineNanos) {
                                        final BakedRail rebaked = bake(clientWorld, rail, baked.yOffset, baked.railWidth, baked.defaultTexture, baked.u1, baked.v1, baked.u2, baked.v2);
                                        if (rebaked != null) {
                                                baked.close();
                                                totalBakedVertices -= baked.vertexCount;
                                                entry.setValue(rebaked);
                                        }
                                }
                        } else if (now - baked.lastLightSampleNanos > LIGHT_REFRESH_NANOS && rechecks < MAX_LIGHT_RECHECKS_PER_FRAME) {
                                rechecks++;
                                baked.lastLightSampleNanos = now;
                                if (lightsChanged(clientWorld, rail, baked)) {
                                        baked.lightDirty = true;
                                }
                        }
                }
        }

        /**
         * Drops every bake (resource reload, level change, settings change). Closing the
         * models is idempotent, so a reload that already released every live GL buffer
         * through {@code NewOptimizedModel#releaseAll()} is harmless.
         */
        public static void invalidate() {
                BAKED.values().forEach(BakedRail::close);
                BAKED.clear();
                UNBAKEABLE.clear();
                totalBakedVertices = 0;
                cachedLevel = null;
        }

        private static void maintainEnvironment(ClientLevel clientWorld) {
                final boolean defaultRail3D = Config.getClient().getDefaultRail3D();
                if (clientWorld != cachedLevel || defaultRail3D != cachedDefaultRail3D) {
                        invalidate();
                        cachedLevel = clientWorld;
                        cachedDefaultRail3D = defaultRail3D;
                }
                if (bakeDeadlineNanos == 0) {
                        bakeDeadlineNanos = System.nanoTime() + BAKE_BUDGET_NANOS;
                }
        }

        @Nullable
        private static BakedRail bake(ClientLevel clientWorld, Rail rail, float yOffset, float railWidth, ResourceLocation defaultTexture, float u1, float v1, float u2, float v2) {
                final Vec3 origin = new Vec3(rail.railMath.minX, rail.railMath.minY, rail.railMath.minZ);
                final Object2ObjectOpenHashMap<Bucket, Recorder> recorders = new Object2ObjectOpenHashMap<>();
                final IntArrayList lights = new IntArrayList();
                lastBakeModelsReady = true;
                lastBakeAppendable = walk(clientWorld, rail, yOffset, railWidth, defaultTexture, u1, v1, u2, v2, lights, new Baker(recorders, origin));
                if (!lastBakeAppendable) {
                        return null;
                }

                final Object2ObjectOpenHashMap<RenderStage, ObjectArrayList<NewOptimizedModel>> models = new Object2ObjectOpenHashMap<>();
                final ObjectArrayList<NewOptimizedModel> created = new ObjectArrayList<>();
                int vertexCount = 0;
                for (final var entry : recorders.object2ObjectEntrySet()) {
                        final Recorder recorder = entry.getValue();
                        if (recorder.vertices == 0) {
                                continue;
                        }
                        vertexCount += recorder.vertices;
                        if (totalBakedVertices + vertexCount > MAX_BAKED_VERTICES) {
                                // Over the memory cap: free what this bake already uploaded and let
                                // the rail stay dynamic until eviction frees budget.
                                created.forEach(NewOptimizedModel::close);
                                return null;
                        }
                        final Bucket bucket = entry.getKey();
                        final NewOptimizedModel model = new NewOptimizedModel(bucket.texture, bucket.mode, recorder.replayer());
                        created.add(model);
                        models.computeIfAbsent(bucket.stage, key -> new ObjectArrayList<>()).add(model);
                }

                totalBakedVertices += vertexCount;
                return new BakedRail(models, lights, rail, yOffset, railWidth, defaultTexture, u1, v1, u2, v2, vertexCount);
        }

        private static boolean lightsChanged(ClientLevel clientWorld, Rail rail, BakedRail baked) {
                final IntArrayList lights = new IntArrayList();
                walk(clientWorld, rail, baked.yOffset, baked.railWidth, baked.defaultTexture, baked.u1, baked.v1, baked.u2, baked.v2, lights, null);
                return !lights.equals(baked.lights);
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
                                        final int light = clientWorld.getMaxLocalRawBrightness(blockPos);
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

        private record Bucket(ResourceLocation texture, RenderStage stage, VertexFormat.Mode mode) {
        }

        /**
         * Writes the walked geometry into one {@link Recorder} per bucket, in rail-local
         * coordinates relative to {@code origin}.
         */
        private static final class Baker {
                private final Object2ObjectOpenHashMap<Bucket, Recorder> recorders;
                private final Vec3 origin;

                private Baker(Object2ObjectOpenHashMap<Bucket, Recorder> recorders, Vec3 origin) {
                        this.recorders = recorders;
                        this.origin = origin;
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
                        storedMatrixTransformations.transform(BAKE_POSE_STACK, origin);
                        try {
                                for (final var entry : models.object2ObjectEntrySet()) {
                                        final RenderStage stage = entry.getKey();
                                        final int packedLight = stage.isFullBrightness ? LightTexture.FULL_BRIGHT : CapturedModelLight.toPackedLight(light);
                                        for (final NewOptimizedModel model : entry.getValue()) {
                                                model.appendCaptured(recorder(new Bucket(model.texture, stage, model.getDrawMode())), BAKE_POSE_STACK.last(), packedLight);
                                        }
                                }
                        } finally {
                                BAKE_POSE_STACK.popPose();
                        }
                }

                private void quads(ResourceLocation texture, int color, int light, double x1, double y1, double z1, double x2, double y2, double z2, double x3, double y3, double z3, double x4, double y4, double z4, float u1, float v1, float u2, float v2) {
                        final Recorder recorder = recorder(new Bucket(texture, RenderStage.EXTERIOR, VertexFormat.Mode.QUADS));
                        IDrawing.drawTexture(BAKE_POSE_STACK, recorder, x1, y1, z1, x2, y2, z2, x3, y3, z3, x4, y4, z4, origin, u1, v1, u2, v2, Direction.UP, color, light);
                        IDrawing.drawTexture(BAKE_POSE_STACK, recorder, x3, y3, z3, x2, y2, z2, x1, y1, z1, x4, y4, z4, origin, u1, v1, u2, v2, Direction.UP, color, light);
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
         * Records the vertex stream of one bucket so it can be uploaded once into a
         * {@link NewOptimizedModel} buffer. Attributes follow the NEW_ENTITY format the MTR
         * model buffers use (position, colour, UV, overlay, lightmap, normal).
         */
        private static final class Recorder implements VertexConsumer {
                private FloatArrayList positions = new FloatArrayList();
                private IntArrayList colors = new IntArrayList();
                private FloatArrayList uvs = new FloatArrayList();
                private IntArrayList overlays = new IntArrayList();
                private IntArrayList lights = new IntArrayList();
                private FloatArrayList normals = new FloatArrayList();
                private int vertices;
                private int currentColor = ARGB_WHITE;
                private float currentU;
                private float currentV;
                private int currentOverlay;
                private int currentLight;
                private float currentNormalX;
                private float currentNormalY = 1;
                private float currentNormalZ;

                @Override
                public VertexConsumer addVertex(Matrix4f pose, float x, float y, float z) {
                        pose.transformPosition(x, y, z, BAKE_VECTOR);
                        return addVertex(BAKE_VECTOR.x, BAKE_VECTOR.y, BAKE_VECTOR.z);
                }

                @Override
                public VertexConsumer addVertex(float x, float y, float z) {
                        positions.add(x);
                        positions.add(y);
                        positions.add(z);
                        colors.add(currentColor);
                        uvs.add(currentU);
                        uvs.add(currentV);
                        overlays.add(currentOverlay);
                        lights.add(currentLight);
                        normals.add(currentNormalX);
                        normals.add(currentNormalY);
                        normals.add(currentNormalZ);
                        vertices++;
                        return this;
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

                /**
                 * @return the upload callback. On the GL path the buffer keeps the geometry, so
                 *         the recording is released right after the single upload; under Radiance
                 *         the model has no buffer and replays the stream every frame, so it is kept.
                 */
                private Consumer<VertexConsumer> replayer() {
                        return target -> {
                                replay(target);
                                if (!VulkanCompat.isRadianceActive()) {
                                        release();
                                }
                        };
                }

                private void replay(VertexConsumer target) {
                        for (int i = 0, p = 0, t = 0; i < vertices; i++, p += 3, t += 2) {
                                target.addVertex(positions.getFloat(p), positions.getFloat(p + 1), positions.getFloat(p + 2))
                                                .setColor(colors.getInt(i))
                                                .setUv(uvs.getFloat(t), uvs.getFloat(t + 1))
                                                .setOverlay(overlays.getInt(i))
                                                .setLight(lights.getInt(i))
                                                .setNormal(normals.getFloat(p), normals.getFloat(p + 1), normals.getFloat(p + 2));
                        }
                }

                private void release() {
                        // The model keeps this recorder through its upload callback; clearing would
                        // retain the backing arrays, so replace them with empty ones instead.
                        positions = new FloatArrayList(0);
                        colors = new IntArrayList(0);
                        uvs = new FloatArrayList(0);
                        overlays = new IntArrayList(0);
                        lights = new IntArrayList(0);
                        normals = new FloatArrayList(0);
                        vertices = 0;
                }
        }

        private static final class BakedRail {
                private final Object2ObjectOpenHashMap<RenderStage, ObjectArrayList<NewOptimizedModel>> models;
                private final IntArrayList lights;
                private final StoredMatrixTransformations transform;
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

                private BakedRail(Object2ObjectOpenHashMap<RenderStage, ObjectArrayList<NewOptimizedModel>> models, IntArrayList lights, Rail rail, float yOffset, float railWidth, ResourceLocation defaultTexture, float u1, float v1, float u2, float v2, int vertexCount) {
                        this.models = models;
                        this.lights = lights;
                        this.yOffset = yOffset;
                        this.railWidth = railWidth;
                        this.defaultTexture = defaultTexture;
                        this.u1 = u1;
                        this.v1 = v1;
                        this.u2 = u2;
                        this.v2 = v2;
                        this.vertexCount = vertexCount;
                        transform = new StoredMatrixTransformations(rail.railMath.minX, rail.railMath.minY, rail.railMath.minZ);
                        lastUsedFrame = frameCounter;
                        lastLightSampleNanos = System.nanoTime();
                }

                private void close() {
                        models.values().forEach(list -> list.forEach(NewOptimizedModel::close));
                }
        }
}
