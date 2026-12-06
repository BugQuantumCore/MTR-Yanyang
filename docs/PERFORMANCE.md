# Performance Sweep — Findings and Action Plan

> A detailed inventory of inefficiencies, sources of lag, and concrete improvements identified
> by a full read-through of the client-side rendering and resource pipelines. Use this file
> as the source of truth when scheduling performance work. Items are grouped by the three
> reported pain points first, then by miscellaneous frame-time and memory issues found while
> tracing those paths.
>
> Each item carries:
> - **Where** — the file(s) and method(s) involved.
> - **Why it costs** — the mechanism that produces the lag, allocation, or stall.
> - **Fix** — the concrete refactor to apply, with enough detail to act on without re-reading
>   the surrounding code.
> - **Risk / scope** — how invasive the change is.
>
> Cross-references use `path:line-range` so an IDE "Go to Line" works directly.

> **Update (per-segment region split, frustum culling, config, observability)** —
> the yanyang.22 region batches kept the whole rail in its bounding-box-min region;
> the follow-up batch extends the region model and adds the instrumentation the fork
> lacked:
>
> - **Per-segment region assignment** (`BakedRailRenderer`): each segment and each
>   repeated model instance joins the region containing its centre, so a rail longer
>   than the region size contributes its geometry to every region it passes through.
>   A long tunnel no longer uploads or draws its far-off-screen part from the
>   min-corner region's batch.
> - **Batch frustum culling**: every batch records the exact world-space bounds of the
>   vertices it was built from, and the per-frame draw pass tests them against the
>   vanilla level frustum captured by `BlockEntityRenderCulling` (fail-open outside a
>   world render, so shadow passes and hand rendering simply draw everything). Distance
>   culling stays per rail in `RenderRails`; the batch test only removes what the view
>   cone cannot see.
> - **Configurable bake parameters**: region size (default 512, 64-2048), per-frame
>   bake budget (default 2 ms) and the baked vertex cap (default 2,000,000, matching
>   the yanyang.22 tightening) moved to client config entries with number sliders in
>   the mod options screen. The effective vertex cap scales with the JVM max heap (the
>   configured value is the cap for a 2 GiB heap, scaled 0.5x-2x). Changing the region
>   size invalidates and rebuilds everything.
> - **Light refresh, event-assisted and time-boxed**: chunk load events mark baked
>   rails intersecting the chunk (expanded by the 15-block light propagation radius)
>   dirty immediately; the staggered re-sample fallback is time-boxed (0.5 ms/frame,
>   256-rail hard cap) instead of a fixed 4-per-frame count — on a large network the
>   full refresh cycle scales with machine speed instead of taking tens of seconds.
>   A true per-light-update event would need a `LevelLightEngine` hook (mixin); the
>   chunk event plus the time-boxed poll covers the same cases without one.
> - **Translucent ordering**: translucent model groups (glass, light strips,
>   translucent rail batches) drain back-to-front by the distance of their reference
>   transform. With merged batches the previous unsorted drain let the hash order
>   decide the blend; the sort restores painter's ordering at batch granularity.
> - **Radiance fast replay for pure translations**: region batches draw with a pure
>   translation, so the captured (Radiance) replay folds the pose into three additions
>   per vertex and passes normals through untouched instead of running a 4x4 transform
>   and a normal-matrix pass per vertex
>   (`NewOptimizedModel#appendCapturedTranslated`, orthogonal to the `bakedLight`
>   preservation). Native-side capture sharing remains the follow-up — it needs
>   `native/` changes and the seven-platform native CI.
> - **Render debug overlay** (F3-style, bound to F8 / `key.mtr.toggle_debug_overlay`):
>   per-frame model groups, instance draws, batched / native / captured groups,
>   scheduled and text draws, baked rails / batches (drawn vs frustum-culled), baked
>   vertices against the cap, bake time (including batch rebuilds), light re-checks,
>   dynamic-path fallbacks and the effective region / budget values. "It stutters"
>   reports can now carry numbers without a reproduction environment.
> - **Profiler sections** (`mtr`, `mtr.vehicles`, `mtr.lifts`, `mtr.rails`,
>   `mtr.passengers`, `mtr.modelsOpaque`, `mtr.modelsTranslucent`, `mtr.scheduled`,
>   `mtr.railBake`, `mtr.railBakeEndFrame`): Spark and other sampling profilers can
>   now attribute MTR time per pipeline stage instead of one blob.
> - **Benchmark harness** (`/mtr benchmark start|orbit|stop`): records frame intervals
>   into a JSON report (percentiles, dropped frames, environment classification, world
>   counts) under `mtr-benchmarks/`; `tools/benchmark_compare.py` turns two reports
>   into a pass/fail gate (default p95 1.10x + 0.5 ms). See `docs/BENCHMARK.md`.
>
> All conclusions are code-path inferences pending benchmark reports; the harness above
> is the tool that can produce them.
>
> **Update (yanyang.22, shared region batches)** — a plain-OpenGL regression was
> reintroduced by the post-yanyang.21 per-rail bake. Baking removed the per-frame
> geometry walk, but it also turned every rail into its own `NewOptimizedModel`
> group: `MainRenderer#renderModel` performs one `setupRenderState` +
> `setDefaultUniforms` + `apply` + draw + `unbind` + `clearRenderState` round per
> (model, stage) group, so the number of state switches and draw calls became
> O(visible rails × buckets) instead of upstream's O((texture, layer) buckets).
> With Iris and a shader pack each `apply` additionally re-syncs custom program
> uniforms/UBOs. `BakedRailRenderer` now concatenates all rails of a 512-block
> region that share a (texture, stage, primitive mode) into ONE static VBO, with
> vertices stored relative to the region anchor and a camera-relative draw
> transform. Steady state: one draw per (region, bucket), zero CPU vertex replay,
> zero geometry/trigonometry/light re-derivation. Batches carry the exact set of
> rails present in their VBO, so a newly visible rail uses the dynamic path until
> every one of its buckets is ready — no half-drawn or double-drawn rail. Light
> re-samples and edits only mark batches dirty; the old VBO keeps drawing until
> the rebuild is published atomically. Bake/rebuild share a 2 ms frame budget
> (max 8 dirty batches per frame), cap failures and failed re-bakes back off
> instead of re-walking the same rail every frame, and the heap+GPU vertex cap is
> 2,000,000. `NewOptimizedModel` gained a `bakedLight` flag so Radiance's captured
> replay forwards the baked per-segment lightmap instead of flattening it. All
> conclusions are code-path inferences; no in-game frame-time benchmark was run.
>
> **Update (gl-perf batch, yanyang.20)** — the OpenGL frame-time regression against
> upstream 4.1.x is closed. Root cause: the yanyang.19 multi-instance batching replayed
> every queued mesh instance through the shared `BufferBuilder` each frame — the right
> trade under translated/redirected pipelines (VulkanMod, Beryl, Radiance, Iris with a
> shader pack, where every draw round-trips a pipeline dispatch), but on plain OpenGL it
> re-wrote and re-uploaded every vertex on the CPU every frame (~MBs per frame on a busy
> network) where the upstream per-instance static-VBO draw is near-free. The batching is
> now gated by `MainRenderer#isMultiInstanceBatchingBeneficial` and plain GL keeps the
> upstream draw behaviour. Also landed in the same batch: §3.5 (stream chains → loops),
> §3.7 (whole-vehicle distance early-out before the smoothed bogie build), §3.8 (one
> `getBuffer` per (layer, texture) bucket instead of per draw), riding-player
> interpolation O(1) via UUID map, standing-car collision-hull rebuild skip, and the
> lift path cache expiry spread (was: every lift's recursive shaft scan in the same
> frame, every 2 s). §3.1 (MODEL_RENDERS churn) was evaluated and deliberately deferred
> — the per-frame allocation is ~µs-scale, not worth the structural risk.
>
> **Update (yanyang.21 review)** — a second plain-GL regression was found by diffing
> the draw path against upstream line by line: with the batching off, every direct
> instance still went through `VertexBuffer#drawWithShader`, which re-applies the whole
> default uniform set (projection, fog, screen size, line width, samplers) per draw,
> plus a bind/unbind and two `RenderSystem.setShaderColor` writes. Upstream does the
> default uniforms ONCE per (model, stage) group (`begin`) and writes only MODEL_VIEW
> and COLOR_MODULATOR per instance before a bare `draw()`. Plain GL now runs exactly
> that (`NewOptimizedModel#begin` + `#renderBound`, gated by the same predicate as the
> batching, inverted); VulkanMod / Beryl / Radiance / Iris-with-a-pack keep
> `drawWithShader` because its per-draw pipeline binding is a correctness requirement
> there. The Iris input to that predicate now probes `IrisApiV0` at runtime for whether
> a shader pack is actually loaded — Iris installed with no pack is a vanilla-GL
> pass-through and was previously (slower than upstream) treated as a translated
>
> **Update (post-yanyang.21 log review)** — a user log (Iris 1.8.14 +
> ComplementaryReimagined, Sodium 0.8.13, Voxy; 1.21.1 NeoForge) still showed stutter with
> rails and trains in view, and a mis-rendered lift cabin. Three more items landed:
>
> - §3.10 rails are now **baked** (`BakedRailRenderer`). The remaining per-frame rail cost
>   was not the culling but the re-derivation: a scheduled lambda plus two light lookups
>   per half block, and a transform object, trigonometry, a light lookup and a model
>   instance per model interval — tens of thousands per frame on a busy network, either
>   drawn one by one or replayed vertex by vertex on the CPU. Static geometry is baked once
>   per rail into GPU buffers (per-segment light in the vertices, staggered re-sample),
>   with a per-frame bake budget, a vertex cap and LRU eviction.
> - Door scans for stopped cars are memoised per exact input (`RenderVehicleHelper`): the
>   ~45-block "is there a platform or an unlocked screen door here" scan used to repeat for
>   every doorway of every stopped car every frame.
> - Iris is treated like plain GL for the draw path. The per-instance `drawWithShader`
>   contract only exists for VulkanMod/Beryl (translated or redirected pipelines); Iris
>   extends the vanilla shader classes, so upstream's group-level uniform path is exact
>   under it, and with that path the batching's CPU replay no longer pays for itself.
>
> The lift cabin offset was a port bug, not a performance item: `ModelLift1#renderPart`
> overwrote the `ModelPart` position fields and dropped the authored `PartPose(0, 24, 0)`
> that cancels the model's `(0, -1.5, 0)` translate, floating the whole cabin 1.5 blocks
> above the riding floor.
>
> **Taxonomy note** — the project's three renderer environments (now stated in
> `VulkanCompat`'s class javadoc and followed by every render-path decision) are: (1) plain
> OpenGL, including Iris, which wraps the vanilla shader programs rather than translating the
> GL; (2) the Vulkan environment — VulkanMod's translated pipeline, **including Beryl**,
> which is its shader layer (Beryl redirects the entity-family pipelines inside VulkanMod
> and cannot run without it — it is not an independent renderer); (3) Radiance, the C++
> Vulkan renderer that replaces the frame. Earlier revisions of this document's companion
> release notes grouped Beryl with Radiance as a "third environment"; the code never
> depended on that grouping, and the Beryl term in the batching predicate was subsumed by
> the VulkanMod probe (behaviour identical in every real configuration).

---

## 1. Real-time resource loading (OBJ models and friends)

Resource loading happens on `/reload`, when the player joins a world with a custom resource
pack, when the resource pack creator submits a preview, and in the in-game previewer. The
hot path is `CustomResourceLoader.reload()`
([`common/src/main/java/org/mtr/client/CustomResourceLoader.java:60-187`](../common/src/main/java/org/mtr/client/CustomResourceLoader.java)).

### 1.1 Resource files are decoded to `String`, then re-encoded to `InputStream`

**Where**
- [`CustomResourceLoader.readResource(Identifier)`](../common/src/main/java/org/mtr/client/CustomResourceLoader.java) at lines 302–323.
- [`ObjModelLoader.loadModel(...)`](../common/src/main/java/org/mtr/model/ObjModelLoader.java) at lines 26–52, in particular `IOUtils.toInputStream(objString, StandardCharsets.UTF_8)`.
- [`VehicleModel`](../common/src/main/java/org/mtr/resource/VehicleModel.java) — every constructor does `Utilities.parseJson(resourceProvider.get(...))` and then `getModelLoaderBase(...)` which re-wraps strings.
- [`ResourceManagerHelper.readResource(Identifier) -> String`](../common/src/main/java/org/mtr/resource/ResourceManagerHelper.java) lines 32–42.

**Why it costs**

The model bytes are read from the resource pack as an `InputStream`, copied into a UTF-8
`String` (`IOUtils.toString(...)`), cached in `RESOURCE_CACHE` as a `String`, then handed to
`ObjReader.read(IOUtils.toInputStream(objString, UTF_8))`, which decodes the `String` back
to bytes. For a multi-megabyte `.obj`, this is two complete UTF-8 transcodes plus a full
heap copy. JSON files (`bbmodel`, properties, position-definitions) take the same trip
through `Utilities.parseJson`. Worse, every resource ever loaded stays pinned in
`RESOURCE_CACHE` (`Object2ObjectAVLTreeMap<String, String>`) for the lifetime of the JVM —
there is no eviction, so memory grows monotonically with the size of the active pack.

**Fix**

- Change `ResourceManagerHelper.readResource(Identifier, Consumer<InputStream>)` to be the
  primary API and route `Obj`/`bbmodel`/MTL readers directly through the `InputStream` —
  drop the intermediate `String`.
- Replace `RESOURCE_CACHE` with one of:
  1. A `byte[]` cache (`Object2ObjectOpenHashMap<String, byte[]>`) — same eviction policy as
     today but half the size of the UTF-16 `String` form, and avoids the encode round-trip.
  2. **Preferred**: drop the cache entirely. The vanilla resource manager already keeps
     resource handles open and reading from a zip is fast; we are double-caching.
- If a JVM-life-of-pack cache is needed (debug mode, see lines 306–315), evict on the
  Minecraft resource-reload event so a `/reload` actually frees memory.
- Make `Utilities.parseJson` accept a `Reader` so we can stream JSON without materialising
  the full `String`.

**Risk / scope**

Medium. The `resourceProvider.get(...) -> String` contract is threaded through
`VehicleModel`, `ObjectResource`, `RailResource`, `LiftResource`, `SignResource`, and the
schema-generated `ResourceProvider`. Migration path: introduce a parallel
`getInputStream(Identifier)` on `ResourceProvider`, switch model loaders one at a time,
then delete the `String` API once nothing calls it.

### 1.2 OBJ parsing happens on the calling thread, only mesh build is async

**Where** — [`ObjModelLoader.loadModel`](../common/src/main/java/org/mtr/model/ObjModelLoader.java) lines 26–52.

**Why it costs**

`ObjReader.read(...)` and `MtlReader.read(...)` run synchronously on whatever thread called
`VehicleModel`'s constructor — i.e. the main thread during `CustomResourceLoader.reload()`.
Only the subsequent `splitByGroups` / face iteration / `addModel` step is submitted to
`MainRenderer.WORKER_THREAD.worker`. For a 50k-vertex car body the `ObjReader.read` step
alone is 50–150 ms.

**Fix**

Move the full pipeline (`ObjReader.read` → `MtlReader.read` → split → faces → `addModel`)
inside the `worker.submit(...)` block. Note this requires the `mtlResolver` and
`textureResolver` callbacks to be thread-safe — they currently route through
`CustomResourceLoader.readResource` which writes to `RESOURCE_CACHE`. Either swap that map
for a `ConcurrentHashMap` or pre-resolve the strings on the main thread before submitting
(safer, no concurrency surface).

Apply the same change to `BlockbenchModelLoader` (`common/src/main/java/org/mtr/model/BlockbenchModelLoader.java`) — its `loadModel` currently parses the entire `.bbmodel` JSON on the caller thread.

**Risk / scope** — Low. The worker executor is `Executors.newVirtualThreadPerTaskExecutor()` so it scales fine.

### 1.3 Models are eagerly parsed even when never rendered

**Where**
- `VehicleModel` constructors (lines 30–68): every constructor runs `getModelLoaderBase(...)` which immediately invokes `ObjReader.read` / Blockbench parse.
- `CustomResourceLoader.reload()` iterates **every** vehicle (line 87) and constructs a `VehicleResource` for it; that resource constructs every `VehicleModel`; every `VehicleModel` parses its `.obj`/`.bbmodel`.

So on `/reload`, the cost is **N_vehicles × parse(model)** even though most vehicles are
never spawned in the current world. Only the `shouldPreload`-matching subset then **also**
runs `getCachedVehicleResource(0, 0)` (line 152) which is the optimised-mesh build.

**Why it costs**

For a typical operator pack with 200 vehicles × 3 model files each, this is 600 model
parses on the main thread before the world becomes interactive again. Joining a server with
a large pack shows a 5–30 s "Reloading resource packs…" freeze that is dominated by this
loop.

**Fix**

Defer the parse. `VehicleModel` should hold the `modelResource`/`textureResource` strings
plus a `Lazy<ModelLoaderBase>` (e.g. `Suppliers.memoize` style) and only construct the
loader the first time `builtVehicleModelHolderSupplier.get()` is actually called — which
already happens lazily inside `vehicleResourceCacheInitializer` (lines 291–304). The
existing `MODEL_LIFESPAN = 60000` (`VehicleModel:28`) suggests an unused-eviction pass was
intended but never wired up.

Pair this with §1.2: when the lazy initialiser runs, submit the full parse to
`WORKER_THREAD.worker` and return a "still loading" sentinel until the future resolves.
Renderers already cope with a `null` `BuiltVehicleModelHolder` — see
`VehicleResource.vehicleResourceCacheInitializer` lines 309–339 which returns `null` if any
sub-model is not yet built.

**Risk / scope** — Medium. Touches the contract that `VehicleModel.addToTextureResource`
(lines 78–117) and `toVehicleModelWrapper` (lines 119–125) need access to `ModelProperties`
**without** loading the mesh. Fix: parse `modelProperties.json` and `positions.json` eagerly
(they're tiny) but defer the mesh.

### 1.4 `RESOURCE_CACHE` is unbounded and pinned

Already covered by §1.1. Listed separately because the fix is independent: even if §1.1 is
not done, swapping the cache for a `Caffeine` or simple LRU with a size cap removes the
"memory grows forever" footgun. Recommended cap: 32 MiB; on overflow, evict the
least-recently-read entry.

### 1.5 `validateDataset` uses `ObjectOpenHashSet` of `String` ids but iterates as `List`

**Where** — [`CustomResourceLoader.validateDataset`](../common/src/main/java/org/mtr/client/CustomResourceLoader.java) lines 290–300.

Minor: works correctly but allocates strings for `getId.apply(data)` twice in the duplicate
case. Acceptable; flagged only for completeness.

### 1.6 Preload step is sequential and blocks main thread

**Where** — `CustomResourceLoader.reload()` lines 149–186.

The three preload loops (vehicles, rails, objects) run sequentially on the main thread.
Each call to `vehicleResource.getCachedVehicleResource(0, 0)` synchronously waits for the
mesh build. With §1.2 fixed, this loop should `submit` all preloads to the worker pool then
`await` them as a batch with a progress callback to Minecraft's loading screen.

**Fix**

```java
final ObjectArrayList<CompletableFuture<?>> preloadFutures = new ObjectArrayList<>();
VEHICLES.forEach((transportMode, vehicleResources) -> vehicleResources.forEach(vehicleResource -> {
        if (vehicleResource.shouldPreload) {
                preloadFutures.add(CompletableFuture.runAsync(() -> vehicleResource.getCachedVehicleResource(0, 0), MainRenderer.WORKER_THREAD.worker));
        }
}));
// similar for rails and objects, then:
CompletableFuture.allOf(preloadFutures.toArray(new CompletableFuture[0])).join();
```

The `join()` keeps the existing "block until preload done" semantics; the wins come from
parallelism across virtual threads.

**Risk / scope** — Low.

### 1.7 Debug-mode resource read does disk I/O per call

**Where** — `CustomResourceLoader.readResource` lines 306–315.

In `Keys.DEBUG`, every cache miss opens a `Files.newInputStream` from the source tree —
fine for dev, but it means the first frame after `/reload` does dozens of small reads. The
`RESOURCE_CACHE` mitigates repeats; with §1.4's eviction policy the dev experience would
not regress.

---

## 2. Dynamic texture generation (frame-time spikes)

The dynamic texture path is `DynamicTextureCache.getResource(...)` →
`MainRenderer.WORKER_THREAD.scheduleDynamicTextures(...)` →
`WorkerThread` polls → main-thread `registerTexture`.
([`DynamicTextureCache.java:243-321`](../common/src/main/java/org/mtr/client/DynamicTextureCache.java),
[`WorkerThread.java:30-88`](../common/src/main/java/org/mtr/render/WorkerThread.java).)

### 2.1 BUG — only one dynamic-texture task survives per worker tick

**Where** — [`WorkerThread.dynamicTextureQueue`](../common/src/main/java/org/mtr/render/WorkerThread.java) line 31, and `scheduleDynamicTextures` line 86–88.

```java
private final AtomicReference<@Nullable Runnable> dynamicTextureQueue = new AtomicReference<>();
public void scheduleDynamicTextures(Runnable runnable) {
        dynamicTextureQueue.set(runnable);   // overwrites any pending task
}
```

The queue is a **single slot**. If thirty stations all request their dynamic textures in
the same frame (typical when the player turns a corner and a row of PIDS comes into view),
`scheduleDynamicTextures` is called thirty times and only the **last** runnable survives.
The other twenty-nine generation requests are silently dropped on the floor.

What rescues correctness is `DynamicTextureCache.getResource` lines 252–253: the lost keys
are still in `generatingResources`, so the caller keeps getting the
`DefaultRenderingColor` placeholder. They will be re-requested next frame (because the
`needsRefresh` flag is still set on the old `DynamicResource`, or because `dynamicResources`
still has no entry), so eventually each texture gets generated — but it takes **N frames
for N textures**, producing the well-known "textures pop in one at a time" effect when a
large station first appears.

**Fix**

Replace the `AtomicReference` slot with a real bounded queue:

```java
private final java.util.concurrent.ConcurrentLinkedQueue<Runnable> dynamicTextureQueue = new java.util.concurrent.ConcurrentLinkedQueue<>();
```

Drain the queue per worker tick, but cap how many runnables run per tick to keep the worker
responsive to occlusion-culling requests (e.g. up to 4 per 10 ms sleep cycle, configurable
via a new `Config` value next to `dynamicTextureResolution`). With virtual threads, the
"cap" is mostly a soft throttle to avoid flooding the main thread's
`resourceRegistryQueue` (see §2.4).

Apply the same fix to `occlusionQueueVehicle` / `occlusionQueueLift` / `occlusionQueueRail`
(lines 28–30) — they have the identical "single slot overwrites" issue, though the symptoms
are less visible because culling is per-frame and self-healing.

**Risk / scope** — Low. The worker loop already handles `null` tasks via the `run(...)`
helper at lines 102–111.

### 2.2 Font fallback scans every system font, per missing character

**Where** — [`DynamicTextureCache.getTextPixels`](../common/src/main/java/org/mtr/client/DynamicTextureCache.java) lines 188–196.

```java
for (final Font testFont : GraphicsEnvironment.getLocalGraphicsEnvironment().getAllFonts()) {
        if (testFont.canDisplay(character)) {
                defaultFont = testFont;
                break;
        }
}
```

`GraphicsEnvironment.getLocalGraphicsEnvironment().getAllFonts()` enumerates every font on
the user's machine — on Windows with a typical office install that's 200–400 fonts, and the
call itself takes 50–200 ms cold. We call it **per character that neither bundled font can
display**, every time a new station name is rendered. For a name like `Lo Wu (羅湖) [LZN]`
with a glyph the CJK font also lacks, this can stall the worker thread for hundreds of ms.

**Fix**

1. Lazy-cache the AWT font list once per JVM (`private static final Font[] SYSTEM_FONTS = GraphicsEnvironment.getLocalGraphicsEnvironment().getAllFonts();`) — but make the field
   initialise on the worker thread, not the main thread (use a `Lazy` holder).
2. Better: maintain a `Char2ObjectOpenHashMap<Font>` of "character → font that can display
   it" memoised across calls. The vast majority of glyphs in any single session resolve to
   one of three or four fonts.
3. Best: ship one extra fallback font in the resource pack (e.g. Noto Sans Symbols2) and
   skip the `GraphicsEnvironment` enumeration entirely. The current bundled fonts are
   `noto-sans-semibold.ttf` and `noto-serif-cjk-tc-semibold.ttf`; adding the symbols font
   would cover the common gap (arrows, emoji-adjacent symbols, line markers).

**Risk / scope** — Low.

### 2.3 `getTextPixels` allocates per-character

The inner loop (lines 180–199) calls `font.deriveFont(...)` twice per text part, computes
`getStringBounds` per character (allocates a `Rectangle2D.Double` then a `Rectangle`), and
walks `AttributedString.addAttribute` per character. For a 20-character station name on a
4-row PIDS, this is hundreds of small allocations.

**Fix**

- Hoist `font.deriveFont(...)` / `fontCjk.deriveFont(...)` out of the per-text-part loop —
  they only depend on `newFontSize`, which is constant per text part.
- Replace the per-character bounds with `font.getStringBounds(textSplit[index], context)`
  once, then walk the `GlyphVector` to assign per-glyph fonts. Reduces allocations from
  O(chars) to O(text-parts).
- Reuse a single `FontRenderContext` instance instead of `new FontRenderContext(new AffineTransform(), false, false)` per call.

**Risk / scope** — Low–medium. The glyph-vector path needs care for the CJK-vs-Latin mixed
case.

### 2.4 Main-thread image downscale loop

**Where** — [`DynamicTextureCache.getResource` lines 289–299](../common/src/main/java/org/mtr/client/DynamicTextureCache.java).

When a generated `NativeImage` exceeds `newMaxImageSize`, the code allocates a new image
and copies pixels with:

```java
for (int x = 0; x < ...; x++) {
        for (int y = 0; y < ...; y++) {
                newNativeImage.setColorArgb(x, y, nativeImage.getColorArgb(x, y));
        }
}
```

This runs inside `resourceRegistryQueue` which is drained on the **render thread** (see
`getResource` line 244 and the `process` call at the start of the next frame).
`setColorArgb` is a JNI call into native memory per pixel. A 2048×2048 downscale is 4 M JNI
hops on the main thread = 30–100 ms hitch.

**Fix**

- Do the downscale on the worker thread, **before** putting the runnable onto
  `resourceRegistryQueue`. Only `registerTexture` truly has to be main-thread.
- Replace the per-pixel loop with `NativeImage.copyFrom(other)` or a `MemoryUtil.memCopy`
  on the underlying buffers. If actual *scaling* is intended (which the current code does
  **not** do — it just crops to the top-left N×N), call `nativeImage.resizeSubRectTo(...)` or
  use a 2D mipmap step. **Note the current code is also a bug**: it crops, it doesn't scale
  down. A 4096×512 image becomes a 2048×512 image showing only the left half.

**Risk / scope** — Low for the move-to-worker change; medium for fixing the crop-vs-scale
bug (it's a behaviour change that affects appearance).

### 2.5 Cache key string churn

Every `getXxx(...)` accessor on `DynamicTextureCache` (lines 97–143) builds a key with
`String.format("…_%s_%s_…", …)`. These methods are called from `RenderPIDS`,
`RenderStationNameBase`, etc., **once per sign per frame**. `String.format` is famously slow
— ~1 µs per call, ~6 calls per sign, 100 signs in view = 600 µs/frame just on key
formatting.

**Fix**

- Replace `String.format` with `StringBuilder` concatenation, or with a record-typed key
  (`record TextKey(String text, int color, int maxWidth, double cjkSizeRatio, boolean fullPixel) {}`)
  and switch `dynamicResources` to `Object2ObjectOpenHashMap<Object, DynamicResource>`.
- Record-keyed maps generate identity hash codes from the components without string churn
  and let the JIT inline `equals`.

**Risk / scope** — Low. Mechanical refactor.

### 2.6 `tick()` walks the whole cache every render frame

**Where** — `DynamicTextureCache.tick()` lines 75–95.

Two full-map iterations every frame:

1. `dynamicResources.forEach(...)` — checks `expiryTime < currentTimeMillis`.
2. `deletedResources.forEach(...)` — checks deletion-cooldown expiry.

With several hundred cached textures, that's a few thousand entries scanned per frame even
when nothing is changing.

**Fix**

Order entries by expiry time. `dynamicResources` is already an
`Object2ObjectLinkedOpenHashMap` so insertion order is preserved — but `expiryTime` is
bumped on every access (line 248), so insertion order ≠ expiry order. Switch to a
`PriorityQueue<DynamicResource>` keyed by expiry (re-insert on access) or amortise: only
scan the map every 1 s, not every frame.

`deletedResources` should similarly be a min-heap by expiry.

**Risk / scope** — Low.

### 2.7 `refresh()` invalidates *all* cached textures

**Where** — `DynamicTextureCache.refresh()` lines 69–73.

Currently every reload, every config change, every `reload()` cascade nukes the whole cache
and forces regeneration of every dynamic texture in the world. Where is it called?
`reload()` itself, and any callers should be audited — wholesale invalidation should be
rare. If `refresh()` is being called from font/config setters, prefer per-key
invalidation.

**Action** — Audit callers of `refresh()` (`grep -r "DynamicTextureCache.instance.refresh"`)
and verify each is intentional. Document the contract on the method.

---

## 3. Rendering — frame-rate drops with many entities

The render path is `MainRenderer.render` → `RenderVehicles.render` / `RenderLifts.render` /
`RenderRails.render` → schedule → drain (lines 71–137 of
[`MainRenderer.java`](../common/src/main/java/org/mtr/render/MainRenderer.java)).

### 3.1 `MODEL_RENDERS` cleared and rebuilt every frame, with `computeIfAbsent` chains

**Where** — [`MainRenderer.java:83-84, 105-106, 139-145`](../common/src/main/java/org/mtr/render/MainRenderer.java).

`MODEL_RENDERS` and `MODEL_RENDERS_TRANSLUCENT` are `Object2ObjectOpenHashMap<NewOptimizedModel, Object2ObjectOpenHashMap<RenderStage, ObjectArrayList<...>>>`. Every frame:

1. `clear()` on both top-level maps.
2. For each scheduled instance, two `computeIfAbsent` calls create up to two new inner
   maps + one new `ObjectArrayList`.
3. Then `renderModel` walks the maps and drains them.

The `computeIfAbsent` lambdas allocate one map and one list per **first-seen
`<model, stage>` pair** per frame. With ~30 vehicle types, 5 render stages, 200 cars in
view, peak first-frame allocations are in the thousands.

**Fix**

- Reuse the inner maps and lists across frames: instead of `clear()`-ing the top map,
  iterate every entry, `clear()` each inner list, and free only entries whose lists
  remained empty for N frames (LRU pool).
- Even simpler: replace the nested map with a flat `ObjectArrayList<RenderJob>` where
  `RenderJob` is a record `(NewOptimizedModel, RenderStage, StoredMatrixTransformations, int light)`.
  Sort once at the end of `render(...)` by `(model, stage)` for batching, then walk.
  Sorting 1k–10k records is sub-millisecond; the map allocation is not.

**Risk / scope** — Medium. Touches the contract with `RenderVehicles`/`RenderLifts`/`RenderRails`.

### 3.2 Per-instance GPU state changes in `renderModel`

**Where** — [`MainRenderer.renderModel`](../common/src/main/java/org/mtr/render/MainRenderer.java) lines 186–205 and
[`NewOptimizedModel.render`](../common/src/main/java/org/mtr/model/NewOptimizedModel.java) lines 30–42.

For every instance of every model, `NewOptimizedModel.render` does:

```java
shaderProgram.modelViewMat.set(new Matrix4f(RenderSystem.getModelViewMatrix()).mul(matrix4f));
shaderProgram.modelViewMat.upload();
shaderProgram.colorModulator.set(new float[]{lightMultiplier, lightMultiplier, lightMultiplier, 1});
shaderProgram.colorModulator.upload();
vertexBuffer.draw();
```

Two `Matrix4f` allocations per draw call, plus a `float[4]` allocation per draw call, plus
two GL uniform uploads, plus a separate draw. With 200 cars × 4 stages × 6 sub-meshes that
is ~4800 draw calls, ~10k `Matrix4f` allocations, and ~10k uniform uploads per frame. On
laptop iGPUs this is the dominant cost.

**Fix**

1. **Cache the float[4]** — `colorModulator` only depends on `lightMultiplier` and we have
   16 possible values (light 0–15 + always-bright). Pre-build 17 static
   `float[4]` instances and pass by reference.
2. **Reuse a single `Matrix4f` scratch** — `private static final Matrix4f SCRATCH = new Matrix4f();`
   reset and `.mul` into it. The current code constructs a defensive copy because the
   shader uniform "borrows" the reference; the fix is to call
   `modelViewMat.set(SCRATCH)` which already does a defensive copy internally
   (or to fence the scratch with a clear before next use).
3. **Instanced rendering** — for repeated identical models (rails, identical PSD doors,
   identical seats), upload the per-instance matrices to a UBO/SSBO and issue a single
   `glDrawElementsInstanced`. This is the largest possible win but the most invasive change
   (touches `NewOptimizedModel`, `VertexBuffer`, and the shader).
4. **Sort by texture/shader before drawing** — `MODEL_RENDERS` is keyed by
   `NewOptimizedModel` which already groups by texture, but the two-stage emission
   (opaque pass then translucent pass) re-binds shaders for each model. Sort instead by
   `(shader, texture, model)` to minimise rebinds.

**Risk / scope** — Items 1 and 2 are trivial. Item 4 is medium. Item 3 is large but pays for itself ~10×.

### 3.3 `QueuedRenderLayer.values()` allocated per frame

**Where** — [`MainRenderer.render`](../common/src/main/java/org/mtr/render/MainRenderer.java) lines 109–117.

```java
for (int j = 0; j < QueuedRenderLayer.values().length; j++) {
        ...
        final QueuedRenderLayer queuedRenderLayer = QueuedRenderLayer.values()[j];
```

`Enum.values()` allocates a new array on every call. Called 2 × N_layers + 1 times per
frame, that is ~20 array allocations per frame for nothing.

**Fix**

Add `private static final QueuedRenderLayer[] QUEUED_RENDER_LAYERS = QueuedRenderLayer.values();`
once, then use the cached array. Same pattern applies to `RenderStage.values()` and
any other enum used in render loops.

**Risk / scope** — Trivial.

### 3.4 `cancelRender` is O(stages × priorities × map.size)

**Where** — [`MainRenderer.cancelRender`](../common/src/main/java/org/mtr/render/MainRenderer.java) lines 157–160.

```java
RENDERS.forEach(renderForPriority -> renderForPriority.forEach(renderForPriorityAndQueuedRenderLayer -> renderForPriorityAndQueuedRenderLayer.remove(identifier)));
CURRENT_RENDERS.forEach(...);
```

This is called from `DynamicTextureCache.DynamicResource.remove()` which fires whenever a
dynamic texture is evicted. During large `refresh()` waves (resource reload), this can be
called for hundreds of identifiers in one frame; each invocation walks the full nested
structure. The maps are tiny so the constant factor is small, but it's still wasted work.

**Fix**

Batch the cancellations: `cancelRenders(Collection<Identifier>)` that walks the structure
once and removes all identifiers in one pass.

**Risk / scope** — Low.

### 3.5 Heavy `Collectors.toCollection` chains inside per-vehicle loops

**Where** — [`RenderVehicles.render`](../common/src/main/java/org/mtr/render/RenderVehicles.java) lines 66–75.

```java
final ObjectArrayList<...> vehiclePropertiesList = vehicle.getSmoothedVehicleCarsAndPositions(millisElapsed)
        .stream()
        .map(vehicleCarAndPosition -> {
                final ObjectArrayList<PositionAndRotation> bogiePositions = vehicleCarAndPosition.right()
                        .stream()
                        .map(...)
                        .collect(Collectors.toCollection(ObjectArrayList::new));
                return new ObjectObjectImmutablePair<>(...);
        })
        .collect(Collectors.toCollection(ObjectArrayList::new));
```

Per vehicle, this allocates one outer stream + one inner stream **per car** + a `Pair` per
car. For a 12-car train that's ~25 stream pipelines plus ~25 list allocations, every frame,
per vehicle, even before any rendering happens. With 50 vehicles visible we're at ~1250
streams/frame.

**Fix**

Replace with imperative loops over fastutil lists. Pre-allocate `vehiclePropertiesList`
once (size known from `vehicle.getSmoothedVehicleCarsAndPositions(...)`); reuse it across
vehicles by clearing between iterations.

**Risk / scope** — Low. Mechanical.

### 3.6 `getInterchangeRouteNames` allocates per call

**Where** — [`MainRenderer.getInterchangeRouteNames`](../common/src/main/java/org/mtr/render/MainRenderer.java) lines 162–166.

`new ObjectArrayList<>()` plus `IGui.mergeStationsWithCommas` (which itself iterates +
concatenates). Called per station-name sign per frame.

**Fix**

Memoise on `(stationId, languageDisplay)` — the result only changes when interchange data
or language setting changes, both rare. Invalidate from the same hook that calls
`DynamicTextureCache.instance.refresh()`.

### 3.7 Rendering pipeline does not skip work for off-screen / far-away vehicles early enough

The occlusion-culling integration runs on the worker thread (see
[`WorkerThread.scheduleVehicles`](../common/src/main/java/org/mtr/render/WorkerThread.java)
lines 74–84), but the main thread in `RenderVehicles.render` still walks **every** vehicle
to compute smoothed positions and stream lists before checking
`CullingHelper.getDistanceFromCamera` (line 99). Move the distance check to be the very
first thing inside the per-vehicle loop, gating everything else.

### 3.8 `MoreRenderLayers` cache lookups in tight loops

`MoreRenderLayers.getLight(...)`, `.getExterior(...)`, etc. are called inside the
draw-loop dispatch (lines 119–132 of `MainRenderer`, and again inside `renderModel` at
lines 189–195). These methods cache by `Identifier`, but each call still does a map lookup.
For 200 cars × 5 render stages this is 1000 map probes per frame.

**Fix** — When the renderer is sorted by `(model, stage)` as proposed in §3.1, the
`RenderLayer` only needs to be looked up once per `(texture, stage)` group, not once per
instance. Hoist the lookup out of the inner loop.

### 3.9 `Object2ObjectOpenHashMap` keyed by `NewOptimizedModel` uses reference identity

`NewOptimizedModel` does not override `hashCode`/`equals`, so the maps in `MainRenderer`
hash by identity. This is correct *as long as* `NewOptimizedModel` instances are
singletons per (model, render-stage) pair. Verify this is true after a `/reload` — if
models are reloaded but old `NewOptimizedModel` instances are still referenced in queued
render jobs (between frames), the renderer will try to draw with a disposed
`VertexBuffer` and silently no-op (lines 31–32 of `NewOptimizedModel.render`). At minimum,
add an `assert` and a debug log when `vertexBuffer == null` to surface dangling refs.

### 3.10 Per-rail segment rendering — abrupt cutoffs and per-segment churn

**Where**
- [`RenderRails.render`](../common/src/main/java/org/mtr/render/RenderRails.java) — rail
  collection and dispatch loop.
- [`RenderRails.renderWithinRenderDistance`](../common/src/main/java/org/mtr/render/RenderRails.java) — the per-segment walk.
- [`RenderRails.renderRailStandard`](../common/src/main/java/org/mtr/render/RenderRails.java) — `IDrawing.drawTexture` emission per segment.
- [`CullingHelper.getDistanceFromCameraToBox`](../common/src/main/java/org/mtr/tool/CullingHelper.java) — the new whole-object cull helper.

**Why it costs (and looks bad)**

Each rail's geometry is walked with `rail.railMath.render(callback, interval, …)` every
frame. The callback fires once per `interval` step along the curve. For a 200-block rail
with `interval = 0.5`, that is 400 callbacks; multiplied by every visible style (default
texture + 3D model + colour overlay + signals) and every rail in the area, the per-frame
cost is dominated by:

1. Hundreds of `StoredMatrixTransformations` allocations per rail (the 3D-model path
   builds a fresh transform per segment).
2. Hundreds of `ScheduledRender` lambda allocations queued into `MainRenderer.RENDERS`.
3. The Minecraft render-distance check was performed *per segment*. A long rail whose
   far end fell outside the budget therefore stopped emitting segments halfway through —
   visually the rail "ends abruptly" mid-curve.

Users worked around the visual issue by lowering the in-game render distance until the
cutoff happened off-screen, which made the surrounding world look worse without solving
the underlying allocation churn.

**Fix (done in this pass)**

Move the distance test from per-segment to **per-rail**, using the rail's axis-aligned
bounding box (`railMath.minX/Y/Z` … `maxX/Y/Z`). A new helper
`CullingHelper.getDistanceFromCameraToBox` returns the orthogonal distance from the
camera to the *closest point* on the AABB; the rail is rendered fully if and only if that
distance is within the render-distance budget. Inside `renderWithinRenderDistance` the
per-segment culling is gone entirely.

This gives two wins at once:

- *Visual*: a long rail is either drawn end-to-end or skipped completely — no more
  mid-curve cutoffs, regardless of how the in-game render distance is configured.
- *Performance*: when the rail is off-screen, `railMath.render` is never invoked at all
  and zero allocations happen. When it is on-screen, the inner loop body is identical to
  before. Net work scales with **on-screen** rail count, not total rail count.

**Follow-up — per-rail vertex caching (deferred)**

The remaining per-frame cost for *visible* rails is still O(segments) — primarily the
`StoredMatrixTransformations` and `ScheduledRender` allocations. The natural next step is
to bake each rail's geometry exactly once and replay it from a cached vertex stream every
frame. Sketch:

1. Extend `MinecraftClientData.RailWrapper` with a `@Nullable RailRenderCache` field. The
   cache stores: (a) the pre-computed segment transforms for the 3D-model path; (b) a
   pre-built vertex buffer for the flat textured path. Both are computed lazily on first
   render.
2. Invalidate the cache when the `Rail` instance is replaced inside the wrapper (already
   the migration point — `RailWrapper.rail` is reassigned by the client-data updater).
3. Per-frame work becomes one bounding-box check plus one cache replay per visible rail.

This is a contained change (touches `RailWrapper`, `RenderRails`, and adds one new class)
but needs the rail-style hash to also feed cache invalidation. Tracked under
`docs/PENDING.md` → *Architecture cleanup* → "Per-rail vertex caching".

**Risk / scope** — low for the implemented part (one helper + two inlined edits, no API
changes); medium for the deferred vertex-caching follow-up.

---

## 4. Miscellaneous findings

### 4.1 `MTR.LOGGER.error("", e)` swallows the exception message — §3.14 violation

Found in 20 sites; see the inventory in
[`docs/PENDING.md`](PENDING.md#known-follow-ups). Each one should be replaced with a
descriptive message identifying the operation that failed. The eight sites in
`CustomResourceLoader.java`, `DynamicTextureCache.java`, `ObjModelLoader.java`,
`ResourceManagerHelper.java`, and `RouteMapGenerator.java` have already been fixed as part
of writing this document; the rest are tracked in `PENDING.md`.

### 4.2 Worker thread sleeps 10 ms even when work is pending

**Where** — [`WorkerThread.start`](../common/src/main/java/org/mtr/render/WorkerThread.java) lines 35–58.

The worker loop sleeps 10 ms unconditionally between iterations, even after a long task
just completed. This bounds dynamic-texture throughput to 100 tasks/s regardless of how
many are queued. Replace the unconditional sleep with `wait()` / `notify()` (or
`LockSupport.park`/`unpark` from `scheduleDynamicTextures`) so the worker only sleeps when
genuinely idle.

### 4.3 `Identifier.of("")` and `Identifier.of(MTR.MOD_ID, "id_" + MTR.randomString())` allocations

**Where** — [`MainRenderer.scheduleRender`](../common/src/main/java/org/mtr/render/MainRenderer.java) line 154, and [`DynamicTextureCache.getResource`](../common/src/main/java/org/mtr/client/DynamicTextureCache.java) line 302.

`Identifier.of("")` creates a new `Identifier` per call from
`MainRenderer.scheduleRender(QueuedRenderLayer, ScheduledRender)`. Hoist to
`private static final Identifier EMPTY_IDENTIFIER = Identifier.of("");`.

`Identifier.of(MTR.MOD_ID, "id_" + MTR.randomString())` is fine as a one-off per generated
texture, but `MTR.randomString()` should be checked — if it's `UUID.randomUUID().toString()`
that's a 36-char allocation plus secure-RNG draw per texture, which adds up during a
texture-burst.

### 4.4 `DynamicTextureCache.getResource` calls `RouteMapGenerator.setConstants()` per request

Line 311. `setConstants()` recomputes four `int` values from the config (lines 41–47 of
`RouteMapGenerator.java`). Two of them use `Math.pow(2, …)`. Should be invalidated only
when the config value actually changes, not on every texture request.

### 4.5 `CustomResourceLoader.getRails`/`.getObjects`/`.getLifts`/`.getMinecraftModelResources`/`.getTextureResources`

Each returns `new ObjectImmutableList<>(...)` or `new ObjectArrayList<>(...)` (lines
237–276). These are called from UI listing code; cache the immutable snapshot and
invalidate it from `reload()` rather than rebuilding per call.

### 4.6 `Object2ObjectAVLTreeMap` used as the primary cache type

`AVLTreeMap` is O(log n) per op and chases pointers; `Object2ObjectOpenHashMap` is O(1) for
the same operations and packs entries cache-friendly. Per §3.8 of `CODE_STYLES.md`,
fastutil is already the in-house choice — `AVLTreeMap` is only justified when ordered
iteration is needed. Most uses in `CustomResourceLoader` are point lookups; switch them to
`OpenHashMap`. (Keep `AVLTreeMap` for the sorted display lists in the UI.)

### 4.7 `MinecraftClientData.getInstance().vehicles.forEach(...)` called many times per frame

`MainRenderer.render` walks `vehicles` once for simulation and once via `RenderVehicles.render`
(which walks it again). Pass the list down instead of re-fetching it.

---

## 5. Suggested execution order

1. **Quick wins** (≤ 1 day each, low risk):
   - §3.3 cache `enum.values()` arrays.
   - §3.2 reuse `Matrix4f` scratch and pre-built `float[4]` arrays for light multipliers.
   - §2.5 replace `String.format` keys with `StringBuilder` (or records).
   - §4.3 hoist `Identifier.of("")` to a constant.
   - §4.4 stop calling `RouteMapGenerator.setConstants()` per texture request.
   - §4.2 replace `Thread.sleep(10)` with `wait/notify`.
2. **Medium fixes** (1–3 days each):
   - §2.1 fix the dropped-runnable bug in `WorkerThread.dynamicTextureQueue`.
   - §2.2 cache the AWT system-font enumeration.
   - §2.4 move the downscale loop off the render thread + fix the crop-vs-scale bug.
   - §2.6 amortise `DynamicTextureCache.tick()`.
   - §3.1 + §3.8 flatten `MODEL_RENDERS` to a sortable list, hoist render-layer lookup.
   - §3.5 replace stream chains in `RenderVehicles.render` with imperative loops.
   - §1.2 move OBJ/bbmodel parsing fully onto the worker thread.
3. **Larger refactors** (3+ days, design discussion needed):
   - §1.1 + §1.4 redesign resource caching to stream `InputStream`s and bound memory.
   - §1.3 lazy `VehicleModel` parsing.
   - §3.2 item 3 — instanced rendering for repeated meshes.

Numbers throughout this document are order-of-magnitude estimates derived from reading,
not profiling. Profile each item with a JFR recording on a populated world before and
after each change to confirm the gain.

---

## 6. Per-module predicted execution efficiency (4.1.0-beta-2.yanyang.4)

Order-of-magnitude per-frame / per-tick costs of the client's major modules at steady
state, derived from the current code paths (post the yanyang.4 fixes listed in
`CHANGELOG.md`). "N" = visible vehicles, "C" = cars per vehicle, "P" = AI passengers in
sync range, "Q" = queued textures. Frame assumed 60 FPS, 20 ticks/s.

| Module | Runs | Predicted cost | Notes |
|---|---|---|---|
| **Vehicle simulation mirror** (`VehicleExtension.simulate`) | per frame | O(N·C) float math, zero steady-state allocation | Interpolates smoothed rail progress; path metrics precomputed server-side |
| **Vehicle sound sim** (`PersistentVehicleData.playVehicleSound`) | per frame ×N·C | ~1–3 µs per car; flange adds one wrapped-angle diff | All `VehicleLoopingSoundInstance`s reused; `setData` only toggles active sounds. Scheduled brake/door/air events now play exactly once (was N×) |
| **Vehicle geometry render** (`RenderVehicles` + native/GL model draw) | per frame ×N·C | O(models per car) draw calls, batched per render layer | GL path: `NewOptimizedModel` per-texture batching; VulkanMod path: protocol v2 native recorder — zero per-draw Java model math |
| **AI passenger render — platform/street** (`RenderPassengers`) | per frame ×P | ~1 µs per passenger pose math + 1 model draw each; ground scan amortised to ≤1 column scan per passenger per 500 ms (shared 4096-entry LRU) | Was 3 block lookups × area height × P per frame before the yanyang.4 cache |
| **AI passenger render — on-board** (`RenderVehicles` standee loop) | per frame ×P on visible cars | cached deterministic standing position (LRU 4096), then the same model draw | No per-frame `Random` replay since the position cache landed |
| **Passenger model renderer** (`PassengerModelRenderer`) | per drawn passenger | ~2–4 µs: walk-cycle trig (5 `cos`), phone-pose lerp, age scale; +1 cuboid (12 quads) for phone watchers | Two shared baked `PlayerModel`s + one shared phone part; animation states LRU 4096 |
| **Passenger skins** (`PassengerSkinManager`) | per drawn passenger | ~0.1 µs: one volatile array index | Online fetch is a single daemon thread, disk-cached, retried ≥10 min apart |
| **Rails / block entities / signs** (`RenderRails`, sign renderers, culling) | per frame | Bounded by block-entity culling + occlusion instances; cached geometry (`RailGeometryCache`) | See §3 of this document; the yanyang perf series already applied |
| **Dynamic textures** (PIDS/displays, `DynamicTextureCache`) | per frame | `tick()` amortised over recent entries; rebuild work on the worker thread | See §2 of this document |
| **Data sync** (`PacketUpdateDynamicData` split) | per server tick | O(changed ids), incremental; ~4 KB/s steady state | See §4 of this document |
| **Server-side path finding** (`PathComputePool`) | per request | Bounded parallel batches; path hex id cache | Commit `0f76bba` (perf: bounded parallel path computation) |
| **Native exchange** (`org.mtr.nativeobj`, Vulkan path) | per frame | One shared-memory poll; model uploads only on (re)build; steady state ~0.1 ms | Vulkan-gated: entirely inactive when VulkanMod is absent |

**Memory ceiling** (steady state): vehicle mirrors O(N·C), passenger render caches ≤ 4096
entries each (entities, positions, animation states, ground columns), skin pool ≤ 73
textures (9 vanilla + up to 64 online), model GPU buffers immutable after build.

**Worst-case frame** (crowded station, 50 trains × 8 cars, 200 passengers visible): the
render queue drains ≤ a few thousand callbacks per frame; the passenger tier contributes
≤ ~0.8 ms at 200 drawn passengers (was ~2 ms pre-cache), sound sim ≤ ~0.5 ms, vehicle
math+buffers the remainder — comfortably inside a 16.6 ms frame budget on 2015+ hardware.
