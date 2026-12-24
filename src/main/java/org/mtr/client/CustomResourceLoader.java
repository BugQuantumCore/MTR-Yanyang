package org.mtr.client;

import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceLocation;
import org.apache.commons.io.IOUtils;
import org.jspecify.annotations.Nullable;
import org.mtr.Keys;
import org.mtr.MTR;
import org.mtr.config.Config;
import org.mtr.core.data.TransportMode;
import org.mtr.legacy.resource.CustomResourcesConverter;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.*;
import org.mtr.model.ModelLoaderBase;
import org.mtr.resource.*;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Vehicle, sign, rail, object and lift resource loading and registration.
 *
 * <p>{@link #reload()} is the single entry point invoked on every Minecraft resource
 * reload. It clears every static cache, then loads in this order:</p>
 * <ol>
 *   <li>The bundled default rail.</li>
 *   <li>Every {@code mtr:mtr_custom_resources.json} found across active resource packs.
 *       Each file goes through {@link CustomResourcesConverter}
 *       which transparently upgrades MTR 3.x format JSON to the current schema (see
 *       {@code docs/MIGRATIONS.md} §1).</li>
 *   <li>The temporary {@code mtr_custom_resources_pending_migration.json} manifest, which
 *       holds bundled vehicles in the process of being moved to the new schema (see
 *       {@code docs/MIGRATIONS.md} §2).</li>
 *   <li>{@code mtrsteamloco}-namespaced rails and eyecandies, converted on the fly.</li>
 *   <li>Validation pass and then a synchronous preload pass for resources matching the
 *       user-configured preload pattern.</li>
 * </ol>
 *
 * <p>All public accessors return defensive snapshots so callers may iterate freely without
 * worrying about concurrent reloads.</p>
 *
 * <p>Performance notes for the load pipeline live in
 * {@code docs/PERFORMANCE.md} §1.</p>
 */
public class CustomResourceLoader {

        private static long TEST_DURATION;

        public static final String CUSTOM_RESOURCES_ID = "mtr_custom_resources";
        public static final String CUSTOM_RESOURCES_PENDING_MIGRATION_ID = "mtr_custom_resources_pending_migration";
        public static final String DEFAULT_RAIL_ID = "default";
        public static final String DEFAULT_RAIL_3D_ID = "default_3d";
        public static final String DEFAULT_RAIL_3D_SIDING_ID = "default_3d_siding";
        public static final String DEFAULT_LIFT_TRANSPARENT_ID = "default_transparent";

        /**
         * Shared, thread-safe LRU cache of resource-pack file contents keyed by the resource's
         * full string identifier. Reads happen from both the main thread (during
         * {@link #reload()}) and from worker threads (during deferred OBJ / Blockbench
         * parsing). Bounded by entry count and total characters so a large pack (hundreds of
         * vehicles' OBJ/MTL/JSON text) cannot pin hundreds of megabytes in the old generation
         * for the whole session — the previous unbounded ConcurrentHashMap was a major
         * amplifier of full-GC pauses. Evicted resources are simply re-read on the next miss.
         */
        private static final long RESOURCE_CACHE_MAX_CHARS = 8L * 1024 * 1024;
        private static final int RESOURCE_CACHE_MAX_ENTRIES = 2048;
        private static final LinkedHashMap<String, String> RESOURCE_CACHE = new LinkedHashMap<>(256, 0.75F, true);
        private static long resourceCacheChars;
        private static final Object2ObjectAVLTreeMap<TransportMode, ObjectArrayList<VehicleResource>> VEHICLES = new Object2ObjectAVLTreeMap<>();
        private static final Object2ObjectAVLTreeMap<TransportMode, Object2ObjectAVLTreeMap<String, ObjectBooleanImmutablePair<VehicleResource>>> VEHICLES_CACHE = new Object2ObjectAVLTreeMap<>();
        private static final Object2ObjectAVLTreeMap<TransportMode, Object2ObjectAVLTreeMap<String, Object2ObjectAVLTreeMap<String, ObjectArrayList<String>>>> VEHICLES_TAGS = new Object2ObjectAVLTreeMap<>();
        private static final ObjectArrayList<SignResource> SIGNS = new ObjectArrayList<>();
        private static final Object2ObjectAVLTreeMap<String, SignResource> SIGNS_CACHE = new Object2ObjectAVLTreeMap<>();
        private static final ObjectArrayList<RailResource> RAILS = new ObjectArrayList<>();
        private static final Object2ObjectAVLTreeMap<String, RailResource> RAILS_CACHE = new Object2ObjectAVLTreeMap<>();
        private static final ObjectArrayList<ObjectResource> OBJECTS = new ObjectArrayList<>();
        private static final Object2ObjectAVLTreeMap<String, ObjectResource> OBJECTS_CACHE = new Object2ObjectAVLTreeMap<>();
        private static final ObjectArraySet<MinecraftModelResource> MINECRAFT_MODEL_RESOURCES = new ObjectArraySet<>();
        private static final ObjectArraySet<String> MINECRAFT_TEXTURE_RESOURCES = new ObjectArraySet<>();
        private static final ObjectArrayList<LiftResource> LIFTS = new ObjectArrayList<>();
        private static final Object2ObjectAVLTreeMap<String, LiftResource> LIFTS_CACHE = new Object2ObjectAVLTreeMap<>();

        /**
         * Immutable snapshots of the resource lists, swapped atomically after every mutation
         * (reload / preview registration). The getters used to copy the backing list on every
         * call — including per-frame calls such as the lift renderer's default-lift lookup.
         */
        private static volatile ObjectImmutableList<RailResource> railsSnapshot = ObjectImmutableList.of();
        private static volatile ObjectImmutableList<ObjectResource> objectsSnapshot = ObjectImmutableList.of();
        private static volatile ObjectImmutableList<LiftResource> liftsSnapshot = ObjectImmutableList.of();

        /**
         * Deferred, frame-budgeted preload queue. The reload used to block the render thread in
         * {@code ModelLoaderBase.awaitParsing(10_000)} (the log showed this timing out after
         * ten frozen seconds) and then synchronously built every matching vehicle. Models are
         * now preloaded here a few per frame once their background parse has finished; the
         * on-demand render path builds any model that is needed before its preload turn.
         */
        private static final ObjectArrayFIFOQueue<PreloadTask> PRELOAD_TASKS = new ObjectArrayFIFOQueue<>();
        private static final long PRELOAD_FRAME_BUDGET_NANOS = 2_000_000L;
        private static final int PRELOAD_MAX_TASKS_PER_FRAME = 4;
        private static final int PRELOAD_MAX_PARSE_WAITS = 1200;
        private static int preloadedVehiclesThisReload;
        private static long preloadStartMillis;

        private static final class PreloadTask {
                private final VehicleResource vehicleResource;
                private int parseWaits;

                private PreloadTask(VehicleResource vehicleResource) {
                        this.vehicleResource = vehicleResource;
                }
        }

        static {
                for (final TransportMode transportMode : TransportMode.values()) {
                        VEHICLES.put(transportMode, new ObjectArrayList<>());
                        VEHICLES_CACHE.put(transportMode, new Object2ObjectAVLTreeMap<>());
                        VEHICLES_TAGS.put(transportMode, new Object2ObjectAVLTreeMap<>());
                }
        }

        /**
         * Rebuild every resource cache from active resource packs.
         *
         * <p>Idempotent and safe to call from a Minecraft resource-reload listener. Heavy:
         * blocks the main thread for the full duration of OBJ / Blockbench parsing for every
         * vehicle, then again for the preload pass. See {@code docs/PERFORMANCE.md} §1 for the
         * detailed cost breakdown and proposed parallelisation.</p>
         */
        public static void reload() {

        // Bring the native Vulkan pipeline up BEFORE the rebuild: models parse
        // during this reload, and a model built before the runtime is active is a
        // GL-only model (no native mesh) that keeps drawing through the Java GL
        // path until the next reload. Booting here — right after VulkanMod has
        // initialised its device but before any MTR model parses — makes every
        // rebuild pick the native path from its very first model. Cheap no-op on
        // GL (VulkanMod absent); while Beryl's shaders are driving the frame the
        // boot is LATCHED OFF for the session (mid-session attach crashes at the
        // driver level — see NativeRuntime#initialise), so the models bake GL
        // and stay GL for the whole session.
        org.mtr.nativeobj.NativeRuntime.initialise();

        // The native Vulkan pipeline owns GPU copies of every built model; free
        // them before the rebuild replaces the loader set (leak safety).
        org.mtr.nativeobj.NativeRuntime.freeAllModelsForReload();
        // The GL path owns its own copy of every built model (a VAO+VBO per
        // NewOptimizedModel); close them too before the caches below drop every
        // Java reference — same leak safety as the native free above.
        org.mtr.model.NewOptimizedModel.releaseAll();
        // Rail bakes hold GL buffers built from the previous loader set (and the rail
        // resources themselves are recreated below); drop them so the next frame re-bakes
        // against the new models. Closing is idempotent after the release above.
        org.mtr.render.BakedRailRenderer.invalidate();
                MINECRAFT_MODEL_RESOURCES.clear();
                MINECRAFT_TEXTURE_RESOURCES.clear();
                synchronized (RESOURCE_CACHE) {
                        RESOURCE_CACHE.clear();
                        resourceCacheChars = 0;
                }
                VEHICLES.forEach((transportMode, vehicleResources) -> vehicleResources.clear());
                VEHICLES_CACHE.forEach((transportMode, vehicleResourcesCache) -> vehicleResourcesCache.clear());
                VEHICLES_TAGS.forEach((transportMode, vehicleResourcesCache) -> vehicleResourcesCache.clear());
                SIGNS.clear();
                SIGNS_CACHE.clear();
                RAILS.clear();
                RAILS_CACHE.clear();
                OBJECTS.clear();
                OBJECTS_CACHE.clear();
                LIFTS.clear();
                LIFTS_CACHE.clear();
                TEST_DURATION = 0;
                DynamicTextureCache.instance.reload();

                final ObjectArrayList<SignResource> defaultSigns = new ObjectArrayList<>();

                final RailResource defaultRailResource = new RailResource(DEFAULT_RAIL_ID, "Default", CustomResourceLoader::readResource);
                RAILS.add(defaultRailResource);
                RAILS_CACHE.put(DEFAULT_RAIL_ID, defaultRailResource);

                ResourceManagerHelper.readAllResources(ResourceLocation.fromNamespaceAndPath(MTR.MOD_ID, CUSTOM_RESOURCES_ID + ".json"), inputStream -> {
                        try {
                                final CustomResources customResources = CustomResourcesConverter.convert(Config.readResource(inputStream).getAsJsonObject(), CustomResourceLoader::readResource);
                                customResources.iterateVehicles(vehicleResource -> registerVehicle(vehicleResource, false));
                                customResources.iterateSigns(signResource -> {
                                        if (signResource.isDefault) {
                                                defaultSigns.add(signResource);
                                        } else {
                                                SIGNS.add(signResource);
                                                SIGNS_CACHE.put(signResource.signId, signResource);
                                        }
                                });
                                customResources.iterateRails(railResource -> {
                                        RAILS.add(railResource);
                                        RAILS_CACHE.put(railResource.getId(), railResource);
                                });
                                customResources.iterateObjects(objectResource -> {
                                        OBJECTS.add(objectResource);
                                        OBJECTS_CACHE.put(objectResource.getId(), objectResource);
                                });
                                customResources.iterateLifts(liftResource -> {
                                        LIFTS.add(liftResource);
                                        LIFTS_CACHE.put(liftResource.getId(), liftResource);
                                });
                        } catch (Exception e) {
                                MTR.LOGGER.error("Failed to parse custom resources from {}.json — skipping this resource pack entry", CUSTOM_RESOURCES_ID, e);
                        }
                });

                // TODO temporary code for loading models pending migration
                ResourceManagerHelper.readAllResources(ResourceLocation.fromNamespaceAndPath(MTR.MOD_ID, CUSTOM_RESOURCES_PENDING_MIGRATION_ID + ".json"), inputStream -> {
                        try {
                                CustomResourcesConverter.convert(Config.readResource(inputStream).getAsJsonObject(), CustomResourceLoader::readResource).iterateVehicles(vehicleResource -> registerVehicle(vehicleResource, false));
                        } catch (Exception e) {
                                MTR.LOGGER.error("Failed to parse pending-migration custom resources from {}.json — skipping this resource pack entry", CUSTOM_RESOURCES_PENDING_MIGRATION_ID, e);
                        }
                });

                SIGNS.addAll(0, defaultSigns);
                defaultSigns.forEach(signResource -> SIGNS_CACHE.put(signResource.signId, signResource));

                try {
                        CustomResourcesConverter.convertRails(railResource -> {
                                RAILS.add(railResource);
                                RAILS_CACHE.put(railResource.getId(), railResource);
                        }, CustomResourceLoader::readResource);
                } catch (Exception e) {
                        // One malformed legacy rail file must not abort the whole reload — the
                        // caches above were already cleared, so an exception here used to leave
                        // the mod with half a resource set (or crash the F3+T / Beryl reload).
                        MTR.LOGGER.error("Failed to convert rail resources — continuing with the rails loaded so far", e);
                }

                try {
                        CustomResourcesConverter.convertObjects(objectResource -> {
                                OBJECTS.add(objectResource);
                                OBJECTS_CACHE.put(objectResource.getId(), objectResource);
                        }, CustomResourceLoader::readResource);
                } catch (Exception e) {
                        MTR.LOGGER.error("Failed to convert object resources — continuing with the objects loaded so far", e);
                }

                VEHICLES.forEach((transportMode, vehicleResources) -> validateDataset("Vehicle", vehicleResources, VehicleResource::getId));
                validateDataset("Sign", SIGNS, signResource -> signResource.signId);
                validateDataset("Rail", RAILS, RailResource::getId);
                validateDataset("Object", OBJECTS, ObjectResource::getId);
                validateDataset("Lift", LIFTS, LiftResource::getId);

                MTR.LOGGER.info("Loaded {} vehicles and completed door movement validation in {} ms", VEHICLES.values().stream().mapToInt(ObjectArrayList::size).reduce(0, Integer::sum), TEST_DURATION / 1E6);
                MTR.LOGGER.info("Loaded {} signs", SIGNS.size());
                MTR.LOGGER.info("Loaded {} rails", RAILS.size());
                MTR.LOGGER.info("Loaded {} objects", OBJECTS.size());
                MTR.LOGGER.info("Loaded {} lifts", LIFTS.size());

                // Queue the vehicle preload pass instead of blocking the render thread waiting
                // for async model parses (see tickPreload). The old awaitParsing(10_000) froze
                // the client for up to ten seconds on large packs and timed out in the field.
                PRELOAD_TASKS.clear();
                preloadedVehiclesThisReload = 0;
                preloadStartMillis = System.currentTimeMillis();
                VEHICLES.forEach((transportMode, vehicleResources) -> vehicleResources.forEach(vehicleResource -> {
                        if (vehicleResource.shouldPreload) {
                                PRELOAD_TASKS.enqueue(new PreloadTask(vehicleResource));
                        }
                }));

                refreshResourceListSnapshots();
        }

        /**
         * Drains a small slice of the deferred preload queue. Called once per render frame
         * from {@code MainRenderer#render}; each vehicle builds on the render thread (GL
         * upload) and models whose background parse is still running are retried next frame.
         */
        public static void tickPreload() {
                if (PRELOAD_TASKS.isEmpty()) {
                        return;
                }
                final long deadline = System.nanoTime() + PRELOAD_FRAME_BUDGET_NANOS;
                int processed = 0;
                while (!PRELOAD_TASKS.isEmpty() && processed < PRELOAD_MAX_TASKS_PER_FRAME) {
                        final PreloadTask task = PRELOAD_TASKS.first();
                        try {
                                if (task.vehicleResource.getCachedVehicleResource(0, 0) != null) {
                                        PRELOAD_TASKS.dequeue();
                                        preloadedVehiclesThisReload++;
                                        processed++;
                                        if (System.nanoTime() >= deadline) {
                                                break;
                                        }
                                        continue;
                                }
                        } catch (Throwable t) {
                                MTR.LOGGER.error("Failed to preload vehicle [{}]", task.vehicleResource.getId(), t);
                                PRELOAD_TASKS.dequeue();
                                processed++;
                                continue;
                        }
                        if (ModelLoaderBase.hasPendingParses() && task.parseWaits < PRELOAD_MAX_PARSE_WAITS) {
                                // Parse still running on the worker: wait for a later frame instead
                                // of blocking the render thread.
                                task.parseWaits++;
                                break;
                        }
                        // No parses left and the model still could not be built (empty/broken model):
                        // give up on this vehicle instead of retrying it every frame.
                        PRELOAD_TASKS.dequeue();
                        processed++;
                }
                if (PRELOAD_TASKS.isEmpty()) {
                        if (preloadedVehiclesThisReload > 0) {
                                MTR.LOGGER.info("Preloaded {} vehicles in {} ms", preloadedVehiclesThisReload, System.currentTimeMillis() - preloadStartMillis);
                        }
                        preloadedVehiclesThisReload = 0;
                }
        }

        /**
         * Rebuilds the immutable snapshots returned by {@link #getRails()}, {@link #getObjects()}
         * and {@link #getLifts()}. Must be called after every mutation of the backing lists.
         */
        private static void refreshResourceListSnapshots() {
                railsSnapshot = new ObjectImmutableList<>(RAILS);
                objectsSnapshot = new ObjectImmutableList<>(OBJECTS);
                liftsSnapshot = new ObjectImmutableList<>(LIFTS);
        }

        /**
         * Visit every registered vehicle for the given transport mode.
         */
        public static void iterateVehicles(TransportMode transportMode, Consumer<VehicleResource> consumer) {
                VEHICLES.get(transportMode).forEach(consumer);
        }

        /**
         * Drop preview vehicles published by the resource-pack creator. Pass {@code ""} to
         * clear every creator-registered vehicle; pass a specific id to clear just that one.
         * Vehicles loaded from a resource pack are not affected.
         */
        public static void clearCustomVehicles(String vehicleId) {
                final ObjectArrayList<VehicleResource> removedVehicles = new ObjectArrayList<>();
                for (final TransportMode transportMode : TransportMode.values()) {
                        final ObjectArrayList<String> vehicleIdsToRemove = new ObjectArrayList<>();
                        VEHICLES_CACHE.get(transportMode).values().forEach(vehicleResourceDetails -> {
                                final VehicleResource vehicleResource = vehicleResourceDetails.left();
                                if (vehicleResourceDetails.rightBoolean() && (vehicleId.isEmpty() || vehicleResource.getId().equals(vehicleId))) {
                                        vehicleIdsToRemove.add(vehicleResource.getId());
                                        VEHICLES.get(transportMode).remove(vehicleResource);
                                        VEHICLES_TAGS.get(transportMode).remove(vehicleResource.getId());
                                        removedVehicles.add(vehicleResource);
                                }
                        });
                        // Restore the resource-pack vehicle that a creator preview with the same
                        // id shadowed in the cache. The base entry was never removed from VEHICLES,
                        // so without this it disappeared from getVehicleById (trains vanished /
                        // could not be referenced) until the next full reload.
                        for (final String removedId : vehicleIdsToRemove) {
                                final ObjectBooleanImmutablePair<VehicleResource> cached = VEHICLES_CACHE.get(transportMode).get(removedId);
                                VehicleResource baseResource = null;
                                if (cached != null && !cached.rightBoolean()) {
                                        baseResource = cached.left();
                                } else {
                                        for (final VehicleResource candidate : VEHICLES.get(transportMode)) {
                                                if (candidate.getId().equals(removedId)) {
                                                        baseResource = candidate;
                                                        break;
                                                }
                                        }
                                }
                                if (baseResource != null) {
                                        VEHICLES_CACHE.get(transportMode).put(removedId, new ObjectBooleanImmutablePair<>(baseResource, false));
                                } else {
                                        VEHICLES_CACHE.get(transportMode).remove(removedId);
                                }
                        }
                }
                // Every editor update replaces the preview vehicles; their built models (GL
                // buffers, native meshes) must go with them, or each refresh re-uploads the whole
                // set while the previous one stays live until the next full reload. The buffers
                // and the exchange are closed on the render thread, which owns them.
                if (!removedVehicles.isEmpty()) {
                        Minecraft.getInstance().execute(() -> removedVehicles.forEach(VehicleResource::releaseBuiltModels));
                }
        }

        /**
         * For registering preview vehicles from the Resource Pack Creator
         *
         * @param vehicleResource the vehicle to register
         */
        public static void registerVehicle(VehicleResource vehicleResource) {
                registerVehicle(vehicleResource, true);
        }

        /**
         * Resolve a vehicle by id within the given transport mode, invoking the callback only
         * if a match exists. The callback receives a {@code (resource, fromResourcePackCreator)}
         * pair so callers can distinguish creator previews from on-disk packs.
         */
        public static void getVehicleById(TransportMode transportMode, String vehicleId, Consumer<ObjectBooleanImmutablePair<VehicleResource>> ifPresent) {
                final ObjectBooleanImmutablePair<VehicleResource> vehicleResourceDetails = VEHICLES_CACHE.get(transportMode).get(vehicleId);
                if (vehicleResourceDetails != null) {
                        ifPresent.accept(vehicleResourceDetails);
                }
        }

        /**
         * @return the tag-organised vehicle index for the given transport mode:
         * {@code tagKey -> tagValue -> [vehicleId, ...]}. Used by the dashboard's tag
         * filter.
         */
        public static Object2ObjectAVLTreeMap<String, Object2ObjectAVLTreeMap<String, ObjectArrayList<String>>> getVehicleTags(TransportMode transportMode) {
                return VEHICLES_TAGS.get(transportMode);
        }

        @Nullable
        public static SignResource getSignById(@Nullable String signId) {
                return signId == null ? null : SIGNS_CACHE.get(signId);
        }

        public static ObjectArrayList<SignResource> getSortedSigns() {
                return SIGNS;
        }

        public static ObjectImmutableList<RailResource> getRails() {
                return railsSnapshot;
        }

        /**
         * Looks up a rail resource by its ID.
         *
         * @param railId the rail resource ID
         * @return the matching rail resource, or null if not found
         */
        @Nullable
        public static RailResource getRailById(String railId) {
                return RAILS_CACHE.get(railId);
        }

        /**
         * Looks up a rail resource by its ID and performs an action if it exists.
         *
         * @param railId    the rail resource ID
         * @param ifPresent consumer to run with the matching rail resource
         */
        public static void getRailById(String railId, Consumer<RailResource> ifPresent) {
                final RailResource railResource = getRailById(railId);
                if (railResource != null) {
                        ifPresent.accept(railResource);
                }
        }

        public static ObjectImmutableList<ObjectResource> getObjects() {
                return objectsSnapshot;
        }

        public static void getObjectById(String objectId, Consumer<ObjectResource> ifPresent) {
                final ObjectResource objectResource = OBJECTS_CACHE.get(objectId);
                if (objectResource != null) {
                        ifPresent.accept(objectResource);
                }
        }

        public static ObjectImmutableList<LiftResource> getLifts() {
                return liftsSnapshot;
        }

        public static void getLiftById(String liftId, Consumer<LiftResource> ifPresent) {
                final LiftResource liftResource = LIFTS_CACHE.get(liftId);
                if (liftResource != null) {
                        ifPresent.accept(liftResource);
                }
        }

        public static ObjectArrayList<MinecraftModelResource> getMinecraftModelResources() {
                return new ObjectArrayList<>(MINECRAFT_MODEL_RESOURCES);
        }

        public static ObjectArrayList<String> getTextureResources() {
                return new ObjectArrayList<>(MINECRAFT_TEXTURE_RESOURCES);
        }

        private static void registerVehicle(VehicleResource vehicleResource, boolean fromResourcePackCreator) {
                final TransportMode transportMode = vehicleResource.getTransportMode();
                if (fromResourcePackCreator) {
                        // A repeated preview registration with the same id must replace the old
                        // preview in VEHICLES instead of stacking duplicates; a resource-pack
                        // vehicle with that id stays in VEHICLES untouched and is restored into
                        // the lookup cache by clearCustomVehicles.
                        final ObjectBooleanImmutablePair<VehicleResource> existing = VEHICLES_CACHE.get(transportMode).get(vehicleResource.getId());
                        if (existing != null && existing.rightBoolean() && existing.left() != vehicleResource) {
                                final VehicleResource previous = existing.left();
                                VEHICLES.get(transportMode).remove(previous);
                                VEHICLES_TAGS.get(transportMode).remove(vehicleResource.getId());
                                final ObjectArrayList<VehicleResource> removed = ObjectArrayList.of(previous);
                                if (Minecraft.getInstance() != null) {
                                        Minecraft.getInstance().execute(() -> removed.forEach(VehicleResource::releaseBuiltModels));
                                }
                        }
                }
                VEHICLES.get(transportMode).add(vehicleResource);
                VEHICLES_CACHE.get(transportMode).put(vehicleResource.getId(), new ObjectBooleanImmutablePair<>(vehicleResource, fromResourcePackCreator));
                vehicleResource.collectTags(VEHICLES_TAGS.get(transportMode));
                if (!fromResourcePackCreator) {
                        vehicleResource.writeMinecraftResource(MINECRAFT_MODEL_RESOURCES, MINECRAFT_TEXTURE_RESOURCES);
                }
        }

        /**
         * Validate and report any abnormalities of the loaded resources (for example, duplicated ids)
         */
        private static <T> void validateDataset(String dataSetName, ObjectArrayList<T> dataSet, Function<T, String> getId) {
                ObjectOpenHashSet<String> addedIds = new ObjectOpenHashSet<>();
                for (T data : dataSet) {
                        String id = getId.apply(data);
                        if (addedIds.contains(id)) {
                                MTR.LOGGER.warn("Custom [{}] resource contains duplicate ID [{}]!", dataSetName, id);
                        } else {
                                addedIds.add(id);
                        }
                }
        }

        private static String readResource(ResourceLocation identifier) {
                final String identifierString = identifier.toString();
                synchronized (RESOURCE_CACHE) {
                        final String cached = RESOURCE_CACHE.get(identifierString);
                        if (cached != null) {
                                return cached;
                        }
                }
                // Read outside the lock so parallel workers can decompress different resources
                // at the same time; a rare duplicate read of the same shared MTL is harmless.
                final String loaded;
                if (Keys.DEBUG) {
                        try (final InputStream inputStream = Files.newInputStream(Minecraft.getInstance().gameDirectory.toPath().resolve("../src/main/resources/assets").resolve(identifier.getNamespace()).resolve(identifier.getPath()), StandardOpenOption.READ)) {
                                loaded = IOUtils.toString(inputStream, StandardCharsets.UTF_8);
                        } catch (Exception e) {
                                MTR.LOGGER.error("Failed to read debug-mode resource [{}] from the development source tree", identifierString, e);
                                return "";
                        }
                } else {
                        loaded = ResourceManagerHelper.readResource(identifier);
                }
                if (loaded.length() > RESOURCE_CACHE_MAX_CHARS) {
                        // Never let one giant file evict the whole cache; it is returned directly.
                        return loaded;
                }
                synchronized (RESOURCE_CACHE) {
                        final String existing = RESOURCE_CACHE.get(identifierString);
                        if (existing != null) {
                                return existing;
                        }
                        RESOURCE_CACHE.put(identifierString, loaded);
                        resourceCacheChars += loaded.length();
                        final Iterator<Map.Entry<String, String>> iterator = RESOURCE_CACHE.entrySet().iterator();
                        while ((resourceCacheChars > RESOURCE_CACHE_MAX_CHARS || RESOURCE_CACHE.size() > RESOURCE_CACHE_MAX_ENTRIES) && iterator.hasNext()) {
                                final Map.Entry<String, String> oldest = iterator.next();
                                resourceCacheChars -= oldest.getValue().length();
                                iterator.remove();
                        }
                }
                return loaded;
        }
}
