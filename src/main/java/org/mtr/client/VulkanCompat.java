package org.mtr.client;

import org.jspecify.annotations.Nullable;
import org.mtr.MTR;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Detects whether <a href="https://github.com/xCollateral/VulkanMod">VulkanMod</a> is driving the renderer.
 *
 * <p>VulkanMod replaces Minecraft's OpenGL context with a Vulkan backend. Any code that still
 * issues raw LWJGL OpenGL calls against the (now missing) context crashes the JVM with a native
 * {@code EXCEPTION_ACCESS_VIOLATION}. This class is the single switch used by the Vulkan
 * compatibility paths (for example the UniversalCraft mixins in {@code org.mtr.mixin}) to decide
 * whether the Vulkan-safe code paths should be used. When VulkanMod is absent, every caller keeps
 * the original OpenGL behaviour.</p>
 *
 * <p>Detection is done through class presence rather than loader-specific mod-list APIs so that it
 * works identically on Fabric and NeoForge, and it never initialises any VulkanMod class
 * ({@code Class.forName} is called with {@code initialize = false}). The NeoForge ports of
 * VulkanMod — <a href="https://github.com/yiyuyan/VulkanModNeoForge">yiyuyan/VulkanModNeoForge</a>
 * (1.21.4) and <a href="https://github.com/TrulyRin/VulkanMod-Reforged">TrulyRin/VulkanMod-Reforged</a>
 * (1.21.1) — keep the whole {@code net.vulkanmod.*} package tree (verified against both
 * repositories), so the same probes match them: the Vulkan-safe code paths, the beacon-beam
 * stage redirect and the native wrvk pipeline all work under the ports exactly as under the
 * official Fabric build. <a href="https://github.com/Minecraft-Radiance/Radiance">Radiance</a>
 * (the Vulkan C++ renderer with hardware ray tracing, 1.21.4 Fabric) is detected the same way
 * through {@link #isRadianceActive()}.</p>
 *
 * <p><b>Forward compatibility 保留触发接口.</b> Every probe in this class is un-gated reflection:
 * the 1.21.4 builds of the mod carry the full detection surface for mods that today only ship a
 * 1.21.1 build (official VulkanMod, VulkanMod-Reforged, Beryl), so the day those mods publish a
 * 1.21.4 version the compatibility paths engage without any change here — the probes simply
 * start matching. Absent mods cost one {@code ClassNotFoundException} per probe at class
 * initialisation and nothing afterwards.</p>
 *
 * <p>Beryl (the shader pipeline layered on top of VulkanMod) is detected in two tiers.
 * <b>Mod presence</b> — the Beryl jar is in the mods folder — is detected through class presence,
 * exactly like VulkanMod. <b>Pipeline activity</b> — Beryl's shader pipeline is actually driving
 * the current frame — is read from Beryl's own runtime flag
 * ({@code net.beryl.render.RenderingPipeline.useShaderPipeline}), falling back to the persisted
 * {@code net.beryl.BerylMod.CONFIG.shadersOn} setting (both verified against Beryl 0.2.0-alpha).
 * The distinction matters: with the mod installed but shaders <em>disabled</em>, Beryl's
 * {@code RenderingPipeline.beginRender} returns before touching anything, the frame is driven by
 * plain VulkanMod, and MTR's native Vulkan pipeline must run — a class-presence-only check used to
 * disable it permanently for anyone with the Beryl jar installed, no matter whether shaders were
 * on (see {@code NativeRuntime#initialise()}). When neither runtime hook resolves, the
 * class-presence result stands (conservative: keep the Java renderer).</p>
 *
 * <p>The activity flag is a cached-{@link Field} reflection read on every call — it must NOT be
 * cached as a value, because Beryl's keybind and options screen toggle
 * {@code useShaderPipeline} while the client runs.</p>
 *
 * <p><b>The three-environment taxonomy.</b> This fork classifies the renderer world as three
 * environments, and every render-path decision is expressed against it:</p>
 * <ol>
 * <li><b>Plain OpenGL</b> — vanilla's GL backend, <em>including Iris</em>: Iris wraps the
 * vanilla shader programs (keeping the uniform and sampler contract) rather than translating
 * the GL, so the upstream draw path is exact under it, with or without a shader pack.</li>
 * <li><b>Vulkan</b> — VulkanMod's translated pipeline, <em>including Beryl</em>: Beryl is the
 * shader layer layered on top of VulkanMod (it redirects the entity-family pipelines inside
 * VulkanMod's translated GL and drives its own render passes), not an independent renderer —
 * it cannot exist without VulkanMod. With Beryl's shaders off, the native wrvk recorder draws
 * MTR models straight into VulkanMod's command buffer; with shaders on, the Java renderer
 * draws through Beryl's redirected pipelines (recording natively would bypass its shading).</li>
 * <li><b>Radiance</b> — the Vulkan C++ renderer that replaces the whole frame; it captures
 * {@code RenderType.draw(MeshData)} instead of translating GL, so MTR models must submit
 * their vertices through the captured path.</li>
 * </ol>
 */
public final class VulkanCompat {

        private static volatile boolean vulkanModActive = detectVulkanMod();
        private static volatile boolean berylInstalled = detectBerylInstalled();
        private static volatile boolean radianceActive = detectRadiance();
        private static volatile boolean radianceGlInterop = detectRadianceGlInterop();
        /**
         * Whether an Iris-family shader pipeline (Iris, or the Oculus port keeping the old
         * package) is installed. Probed once like every other class-presence check.
         */
        private static volatile boolean irisPresent = detectIris();
        /**
         * Iris's public {@code IrisApiV0.getInstance()} accessor, resolved once for the
         * {@code net.irisshaders} lineage first and the legacy {@code net.coderbot} package
         * second. {@code null} when Iris is not installed or its API cannot be resolved.
         */
        @Nullable
        private static final Method IRIS_API_GET_INSTANCE = resolveIrisApiGetInstance();
        /**
         * {@code IrisApiV0#isShaderpackInUse()} (boolean) — or, on builds naming it
         * {@code getShaderpackInUse()}, the {@code String} variant where {@code null} means no
         * pack. {@code null} when unresolvable.
         */
        @Nullable
        private static final Method IRIS_SHADERPACK_IN_USE = resolveIrisShaderpackInUse();
        /** Latched when the runtime probe threw once: later calls skip the reflective path. */
        private static volatile boolean irisProbeFailed;
        /**
         * Beryl's runtime "the shader pipeline is driving this frame" flag — the
         * package-private static boolean
         * {@code net.beryl.render.RenderingPipeline.useShaderPipeline}, resolved
         * once. {@code null} when the field cannot be resolved.
         */
        @Nullable
        private static final Field BERYL_USE_SHADER_PIPELINE = resolveBerylUseShaderPipeline();
        /**
         * Beryl's persisted {@code shadersOn} setting holder — the public static
         * {@code net.beryl.BerylMod.CONFIG} object, resolved once. {@code null}
         * when unavailable.
         */
        @Nullable
        private static final Object BERYL_CONFIG = resolveBerylConfig();
        /**
         * The public boolean {@code shadersOn} field on Beryl's config object;
         * {@code null} when unavailable.
         */
        @Nullable
        private static final Field BERYL_CONFIG_SHADERS_ON = resolveBerylConfigShadersOn();

        private static boolean detectVulkanMod() {
                // "net.vulkanmod.Initializer" is the official Fabric entrypoint;
                // "net.vulkanmod.vulkan.Vulkan" is the core class present in every build. The NeoForge
                // ports — yiyuyan/VulkanModNeoForge and TrulyRin/VulkanMod-Reforged — keep the whole
                // net.vulkanmod.* tree (verified against both repositories), so both probes already
                // match them; "cn.ksmcbrigade.vulkan.NeoVulkanMod" (VulkanModNeoForge's NeoForge
                // bootstrap) is probed as well so detection survives a future port build dropping the
                // Fabric-era Initializer class.
                return isClassPresent("net.vulkanmod.Initializer")
                                || isClassPresent("net.vulkanmod.vulkan.Vulkan")
                                || isClassPresent("cn.ksmcbrigade.vulkan.NeoVulkanMod");
        }

        private static boolean detectRadiance() {
                // Radiance (Minecraft-Radiance/Radiance, Fabric 1.21.4) replaces the renderer with a
                // C++ Vulkan backend featuring hardware ray tracing. "com.radiance.Radiance" is the
                // main entrypoint and "com.radiance.client.RadianceClient" the client entrypoint; both
                // exist in every build, and probing both keeps detection stable if either is refactored.
                return isClassPresent("com.radiance.Radiance") || isClassPresent("com.radiance.client.RadianceClient");
        }

        private static boolean detectRadianceGlInterop() {
                // Radiance 0.1.6+ keeps a real OpenGL context alive for UI rendering through its
                // GL<->Vulkan interop: the opengl_ui package (OpenGLUiBridge adopts the window
                // context, OpenGLUiProxy.exportSurface hands the finished GL frame to the Vulkan
                // backend). Verified present in every shipped 0.1.6-alpha jar (fabric/neoforge,
                // 1.21.1/1.21.4). Versions before 0.1.6 register WindowMixins, which creates the
                // GLFW window with GLFW_NO_API, cancels glfwMakeContextCurrent and stubs
                // GL.createCapabilities (verified against the shipped 0.1.0-0.1.5 jars' bytecode):
                // no GL context exists at all, and any raw LWJGL GL call — UniversalCraft's
                // glGet*/glDraw* family in particular — crashes the JVM inside the driver.
                // Probing both classes keeps the probe stable if either is refactored; the probe
                // is deliberately independent of {@link #detectRadiance()} so a future Radiance
                // build renaming the interop classes reads as "no interop" (conservative).
                return isClassPresent("com.radiance.client.opengl_ui.OpenGLUiBridge")
                                || isClassPresent("com.radiance.client.opengl_ui.OpenGLUiProxy");
        }

        private static boolean detectBerylInstalled() {
                // "net.beryl.BerylMod" is Beryl's mod initialiser; "net.beryl.render.RenderingPipeline"
                // is the class that owns the shader-pipeline state and exists in every Beryl build.
                return isClassPresent("net.beryl.BerylMod") || isClassPresent("net.beryl.render.RenderingPipeline");
        }

        @Nullable
        private static Field resolveBerylUseShaderPipeline() {
                if (!berylInstalled) {
                        return null;
                }
                try {
                        final Class<?> pipeline = Class.forName("net.beryl.render.RenderingPipeline", false, VulkanCompat.class.getClassLoader());
                        final Field field = pipeline.getDeclaredField("useShaderPipeline");
                        field.setAccessible(true);
                        return field;
                } catch (ReflectiveOperationException | RuntimeException ignored) {
                        return null;
                }
        }

        @Nullable
        private static Object resolveBerylConfig() {
                if (!berylInstalled) {
                        return null;
                }
                try {
                        final Class<?> mod = Class.forName("net.beryl.BerylMod", false, VulkanCompat.class.getClassLoader());
                        return mod.getField("CONFIG").get(null);
                } catch (ReflectiveOperationException | RuntimeException ignored) {
                        return null;
                }
        }

        @Nullable
        private static Field resolveBerylConfigShadersOn() {
                if (BERYL_CONFIG == null) {
                        return null;
                }
                try {
                        return BERYL_CONFIG.getClass().getField("shadersOn");
                } catch (ReflectiveOperationException | RuntimeException ignored) {
                        return null;
                }
        }

        private static boolean isClassPresent(String className) {
                try {
                        Class.forName(className, false, VulkanCompat.class.getClassLoader());
                        return true;
                } catch (ClassNotFoundException | LinkageError ignored) {
                        return false;
                }
        }

        /**
         * @return {@code true} when VulkanMod has been detected in the mod instance
         */
        public static boolean isVulkanModActive() {
                return vulkanModActive;
        }

        private static boolean detectIris() {
                return isClassPresent("net.irisshaders.iris.Iris") || isClassPresent("net.coderbot.iris.Iris");
        }

        /**
         * @return {@code true} when an Iris-family mod (Iris, or a port keeping the old
         *         {@code net.coderbot} package) is installed — regardless of whether a shader
         *         pack is loaded. Render-path decisions want
         *         {@link #isIrisShaderPackActive()} instead: Iris without a pack is a
         *         pass-through to vanilla OpenGL.
         */
        public static boolean isIrisPresent() {
                return irisPresent;
        }

        @Nullable
        private static Method resolveIrisApiGetInstance() {
                for (final String className : new String[]{"net.irisshaders.iris.api.v0.IrisApiV0", "net.irisshaders.iris.api.impl.IrisApiV0Impl", "net.coderbot.iris.api.v0.IrisApiV0", "net.coderbot.iris.api.impl.IrisApiV0Impl"}) {
                        try {
                                return Class.forName(className, false, VulkanCompat.class.getClassLoader()).getMethod("getInstance");
                        } catch (ClassNotFoundException | LinkageError | NoSuchMethodException | RuntimeException ignored) {
                                // try the next lineage / implementation class
                        }
                }
                return null;
        }

        @Nullable
        private static Method resolveIrisShaderpackInUse() {
                for (final String className : new String[]{"net.irisshaders.iris.api.v0.IrisApiV0", "net.coderbot.iris.api.v0.IrisApiV0"}) {
                        try {
                                final Class<?> apiClass = Class.forName(className, false, VulkanCompat.class.getClassLoader());
                                for (final String methodName : new String[]{"isShaderpackInUse", "isShaderPackInUse", "getShaderpackInUse", "getShaderPackInUse"}) {
                                        try {
                                                return apiClass.getMethod(methodName);
                                        } catch (NoSuchMethodException ignored) {
                                                // try the next spelling
                                        }
                                }
                        } catch (ClassNotFoundException | LinkageError | RuntimeException ignored) {
                                // try the next lineage
                        }
                }
                return null;
        }

        /**
         * @return {@code true} when an Iris-family mod is installed <b>and</b> a shader pack is
         *         actually loaded. Diagnostic probe: the render drain deliberately treats Iris
         *         like plain OpenGL whether or not a pack is loaded — Iris wraps the vanilla
         *         shader programs instead of translating them, so the upstream group-level
         *         uniform path is exact under it (see
         *         {@code MainRenderer#isMultiInstanceBatchingBeneficial}). Re-evaluated on every
         *         call — the pack is toggled at runtime from Iris's own menu. Unknown Iris
         *         builds whose API cannot be resolved, or a probe that throws, read as active
         *         (conservative).
         */
        public static boolean isIrisShaderPackActive() {
                if (!irisPresent) {
                        return false;
                }
                if (irisProbeFailed || IRIS_API_GET_INSTANCE == null || IRIS_SHADERPACK_IN_USE == null) {
                        return true;
                }
                try {
                        final Object api = IRIS_API_GET_INSTANCE.invoke(null);
                        if (api == null) {
                                return false;
                        }
                        final Object inUse = IRIS_SHADERPACK_IN_USE.invoke(api);
                        if (inUse instanceof Boolean booleanValue) {
                                return booleanValue;
                        }
                        // getShaderpackInUse(): the pack name, or null when none is loaded
                        return inUse != null;
                } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
                        irisProbeFailed = true;
                        return true;
                }
        }

        /**
         * @return {@code true} when the Beryl <b>mod</b> is installed — independent of
         *         whether its shader pipeline is currently enabled
         */
        public static boolean isBerylInstalled() {
                return berylInstalled;
        }

        /**
         * @return {@code true} when <a href="https://github.com/Minecraft-Radiance/Radiance">Radiance</a>
         *         (the Vulkan C++ renderer with hardware ray tracing, 1.21.4 Fabric) is installed.
         *         Radiance drives the whole frame through its own backend, so MTR behaves exactly as
         *         under any full renderer replacement that is not VulkanMod: the native wrvk pipeline
         *         never attaches (it only ever attaches to VulkanMod's device/queue handles), and the
         *         Java renderer draws through Radiance's captured render layers. Two VulkanMod-specific
         *         workarounds deliberately stay off under Radiance: the beacon-beam stage redirect is
         *         unnecessary because Radiance captures each draw's actual {@code BuiltBuffer} with its
         *         real vertex format (verified against its {@code RenderLayerMixins}: it intercepts
         *         {@code RenderLayer#draw(BuiltBuffer)} and routes the buffer as-is), and the
         *         UniversalCraft GL-state fabrication is unnecessary because Radiance keeps an OpenGL
         *         context alive for UI rendering through its GL↔Vulkan interop ({@code OpenGLUiProxy}:
         *         {@code exportSurface} + GL-complete semaphore), so UniversalCraft's raw LWJGL state
         *         queries succeed against that context.
         */
        public static boolean isRadianceActive() {
                return radianceActive;
        }

        /**
         * @return {@code true} when the current renderer cannot host UniversalCraft/Elementa's
         *         raw-OpenGL renderer at all — i.e. <b>Radiance before 0.1.6</b>. Those builds
         *         create the GLFW window with {@code GLFW_NO_API} and cancel
         *         {@code glfwMakeContextCurrent}/{@code GL.createCapabilities}, so no GL context
         *         exists and no GL calls are virtualized (unlike VulkanMod, whose GL emulation
         *         layer hosts raw draws and whose un-virtualized {@code glGet*} family is covered
         *         by {@code UniversalCraftManagedGlStateMixin}). Radiance 0.1.6+ keeps a real GL
         *         context alive through its GL↔Vulkan interop, so it is fine. Callers must
         *         not let any UniversalCraft rendering happen while this returns {@code true} —
         *         {@code WindowBase#onDrawScreen} replaces the Elementa draw with a vanilla-font
         *         notice instead.
         */
        public static boolean isUniversalCraftRenderingUnsupported() {
                return radianceActive && !radianceGlInterop;
        }

        /**
         * @return {@code true} when Beryl's shader pipeline is actually driving the current
         *         frame (the mod is installed <b>and</b> its shaders are on). Beryl is the
         *         shader layer of the <b>Vulkan</b> environment (environment 2 of the taxonomy
         *         above): it runs on top of VulkanMod and redirects its entity-family
         *         pipelines — it is not an independent, frame-replacing renderer (that is
         *         Radiance, environment 3). This is the condition under which MTR must keep its
         *         models on the Java renderer — see {@code NativeRuntime#initialise()} and the
         *         drain in {@code MainRenderer#renderModel}; with shaders off, the native wrvk
         *         recorder runs instead. Re-evaluated on every call: Beryl's keybind toggles
         *         the flag at runtime.
         */
        public static boolean isBerylActive() {
                if (!berylInstalled) {
                        return false;
                }
                if (BERYL_USE_SHADER_PIPELINE != null) {
                        try {
                                return BERYL_USE_SHADER_PIPELINE.getBoolean(null);
                        } catch (IllegalAccessException | RuntimeException ignored) {
                                // fall through to the config fallback
                        }
                }
                if (BERYL_CONFIG != null && BERYL_CONFIG_SHADERS_ON != null) {
                        try {
                                return BERYL_CONFIG_SHADERS_ON.getBoolean(BERYL_CONFIG);
                        } catch (IllegalAccessException | RuntimeException ignored) {
                                // fall through to the conservative default
                        }
                }
                // runtime hooks unavailable (an unknown Beryl build) — assume active so
                // the Java renderer keeps handling it, exactly like the old behaviour
                return true;
        }

        /**
         * Ceiling for the block-light component fed to MTR-rendered humanoids (AI passengers
         * and riding players) while Beryl's shader pipeline drives the frame.
         *
         * <p>Beryl's entity vertex shader ({@code entity.vsh}, verified against
         * 0.2.0-alpha) turns the block-light lightmap coordinate into an <b>additive warm
         * emission</b> — {@code texColor * ((uv/256)^2 * 2) * vec3(1.0, 0.7, 0.5)} — instead of
         * the vanilla lightmap texture sample. At block light 15 that is a {@code 1.76&times;}
         * warm bloom on every entity; MTR stations keep light level 15 across whole platforms
         * (mob-spawn-proofing), so every passenger rendered with a truthful packed light
         * still glows after the yanyang.6 light-sampling fix — the real light simply IS 15.
         * The yanyang.7 cap of 8 still left a {@code (128/256)^2 &times; 2 = 0.5&times;} warm
         * bloom that read as glowing on the user's scenes, so the cap is now 4 —
         * {@code (64/256)^2 &times; 2 &asymp; 0.118&times;}, a faint "standing under a lamp"
         * warmth instead of a beacon. Plain VulkanMod and OpenGL use the vanilla lightmap
         * curve and keep the truthful value.</p>
         */
        public static final int BERYL_HUMANOID_BLOCK_LIGHT_CAP = 4;

        /**
         * Caps the block-light component of a packed lightmap value for an MTR-rendered
         * humanoid while Beryl is driving the frame; a passthrough everywhere else.
         *
         * <p>In the packed lightmap format the block component lives in bits 20-23
         * ({@code blockLight << 20}) and the sky component in bits 4-7 ({@code skyLight << 4}):
         * {@code LightTexture.pack} builds exactly that, and {@code setLight} splits the int
         * back into the two lightmap texture coordinates ({@code u2} = block &times; 16 in the
         * high half — the lightmap texture's horizontal axis is block light — and
         * {@code v2} = sky &times; 16 in the low half; {@code LightTexture.FULL_BRIGHT} =
         * {@code 0xF000F0} = {@code pack(15, 15)} is the canonical witness). The yanyang.7/8
         * version read {@code >> 4 & 0xF} — the <em>sky</em> nibble — and rebuilt the light
         * as {@code cap << 4 | light & 0xF}, dropping the real block bits entirely and
         * rewriting the sky nibble: with sky above the cap every rider was force-fed
         * {@code 0x40} (block 0, sky 4 — glow-free but dim, and the real sky light was
         * lost), while with sky at or below the cap the light passed through untouched and
         * lit-platform riders kept the full uncapped block light. The surgery now clamps
         * the actual block nibble and preserves the sky nibble exactly.</p>
         *
         * @param packedLight {@code LightTexture.pack(blockLight, skyLight)}
         * @return the same packed value with the block component clamped to
         *         {@link #BERYL_HUMANOID_BLOCK_LIGHT_CAP} when Beryl is active, unchanged otherwise
         */
        public static int capBlockLightForBeryl(int packedLight) {
                if (!isBerylActive()) {
                        return packedLight;
                }
                final int blockLight = packedLight >> 20 & 0xF;
                if (blockLight <= BERYL_HUMANOID_BLOCK_LIGHT_CAP) {
                        return packedLight;
                }
                return BERYL_HUMANOID_BLOCK_LIGHT_CAP << 20 | packedLight & 0xFF0FFFFF;
        }

        /**
         * Block-light component for MTR's brush-overlay family (rail type tints, one-way arrows,
         * signal dotted lines, node markers, rail statistics text) while Beryl drives the frame.
         *
         * <p>See {@link #capBlockLightForBeryl} for the packed layout. The block component feeds
         * Beryl's additive warm emission {@code 2·(block/16)²·(1−ambient)·(1, 0.7, 0.5)}, so the
         * humanoid cap of 4 leaves only a faint warmth — the yanyang.10 choice. The yanyang.11
         * cap is 8: at {@code (8/16)² × 2 = 0.5} the emission keeps the overlays clearly legible
         * in dark scenes (night, tunnels) where the ambient floor contributes almost nothing,
         * without any bloom risk (see below).</p>
         */
        public static final int BERYL_OVERLAY_BLOCK_LIGHT = 8;

        /**
         * Sky-light ceiling for the brush-overlay family while Beryl drives the frame.
         *
         * <p>Beryl's entity vertex shader ({@code entity.vsh}, verified against 0.2.0-alpha)
         * derives <em>three</em> terms from the packed light, not one:</p>
         * <ol>
         *   <li>{@code ambient = (sky/16)²·AmbientLightFactor − NightFactor} (floored at
         *       {@code MinAmbientLight}), contributing {@code albedo·0.3·ambient};</li>
         *   <li>{@code sunGate = max(((sky/16)² − 0.5)/0.5, 0)} multiplying the full GGX sun
         *       term — the gate opens as soon as {@code sky > 11.31};</li>
         *   <li>the warm emission above, from the block component.</li>
         * </ol>
         * <p>yanyang.10 kept {@code sky = 15} and capped only the block nibble. That closed the
         * emission term but left the gate wide open: the overlay quads face straight up
         * ({@code normal (0, 1, 0)}), so in daylight they took the <em>full sun GGX term plus the
         * full sky ambient</em> — saturated type colours (pure yellow, pure cyan) climbed past
         * r+g+b ≈ 2.0, Beryl's bloom filter threshold ({@code bloom/filter.fsh} discards fragments
         * below {@code r+g+b < 2.0}), and the overlays bloomed exactly as before. The cap the
         * user saw was the sun, not the lamp.</p>
         *
         * <p>{@code sky = 11} closes the gate exactly: {@code (11/16)² = 0.4727 < 0.5}, zero sun
         * term, while the ambient floor keeps the overlays readable. MTR's own
         * {@code IGui.MAX_LIGHT_INTERIOR = 0xF000B0} = {@code pack(15, 11)} — sky 11 — is the
         * precedent for "fully lit but never sun-gated".</p>
         */
        public static final int BERYL_OVERLAY_SKY_LIGHT = 11;

        /**
         * Clamps both lightmap components of a brush-overlay light value for Beryl: block to
         * {@link #BERYL_OVERLAY_BLOCK_LIGHT}, sky to {@link #BERYL_OVERLAY_SKY_LIGHT}. A
         * passthrough everywhere else.
         *
         * <p>Result: day — {@code ambient ≈ 0.14·albedo + emission ≈ 0.27·texColor·warm}, total
         * well under the bloom threshold; night — {@code emission ≈ 0.5·(1−ambient)} keeps the
         * overlays glowing softly like a lamp, never like a beacon. Flashing overlays pulse
         * through their colour multiplier, which is unaffected by this clamp.</p>
         *
         * @param packedLight {@code LightTexture.pack(blockLight, skyLight)}
         * @return the same packed value with block clamped to 8 and sky clamped to 11 while
         *         Beryl is active, unchanged otherwise
         */
        public static int overlayLightForBeryl(int packedLight) {
                if (!isBerylActive()) {
                        return packedLight;
                }
                final int blockLight = Math.min(packedLight >> 20 & 0xF, BERYL_OVERLAY_BLOCK_LIGHT);
                final int skyLight = Math.min(packedLight >> 4 & 0xF, BERYL_OVERLAY_SKY_LIGHT);
                // Rewrite exactly the two nibbles; any other bits pass through untouched, the
                // same discipline as capBlockLightForBeryl.
                return blockLight << 20 | skyLight << 4 | packedLight & 0xFF0FFF0F;
        }

        /**
         * Block-light component baked into EXTERIOR static models while Beryl owns the GL
         * models — the static-mesh companion of {@link #BERYL_HUMANOID_BLOCK_LIGHT_CAP}.
         *
         * <p>yanyang.8 baked the raw value {@code 0xF00000} believing it to be
         * {@code LightTexture.pack(0, 15)}. In the packed lightmap format the high 16 bits
         * are {@code u2} — the <em>block</em> axis of the lightmap texture — so
         * {@code 0xF00000} is actually {@code pack(15, 0)} ({@code 0xF000F0} =
         * {@code pack(15, 15)} = {@code LightTexture.FULL_BRIGHT} is the canonical witness).
         * Every static model therefore shipped with full block emission and zero sky
         * light: Beryl's entity shader fed the 240/256 block coordinate straight into its
         * squared warm-emission term while the collapsed sky component closed the ambient
         * and GGX direct-light gates — entire trains rendered as flat orange-glowing
         * silhouettes with no shading, in every scene, day or night. That is the yanyang.8
         * "model rendering much worse" regression.</p>
         *
         * <p>The corrected EXTERIOR bake is {@code pack(4, 15)}: block 4 — the same ceiling
         * the humanoid cap settled on after block 8 still read as glowing — leaves a faint
         * lamp-lit warmth instead of dead-black silhouettes, while sky 15 keeps Beryl's
         * ambient, GGX direct lighting, shadow-map occlusion and fog fully working (Beryl's
         * {@code light.z} direct-light gate needs {@code lightY > 0.707}, which a zeroed
         * sky coordinate never opens).</p>
         */
        public static final int BERYL_STATIC_EXTERIOR_BLOCK_LIGHT = 4;

        /**
         * The lightmap coordinate baked into a static {@code NewOptimizedModel} vertex
         * buffer at build time, keyed to the renderer that will own the finished model and
         * to the render stage the mesh belongs to.
         *
         * <p>Every MTR static model — train bodies, doors, rails, signs, PIDS casings, lift
         * shells — is built once into a GPU vertex buffer whose {@code UV2} (lightmap)
         * attribute is frozen at upload. The vanilla-GL path deliberately bakes
         * {@code DEFAULT_LIGHT} = {@code LightTexture.pack(15, 15)} and dims per draw
         * through the shader colour — the long-standing MTR cartoon look. Beryl's entity
         * pipeline, however, computes lighting from that baked coordinate (verified against
         * its {@code entity.vsh}/{@code entity.fsh} 0.2.0-alpha): the sky part drives
         * ambient and the direct-light gate, and the block part is added straight to the
         * fragment as a warm emission — {@code texColor * lightX * vec3(1, 0.7, 0.5)}.</p>
         *
         * <p>While Beryl owns the GL models the bake is therefore per render stage:</p>
         * <ul>
         * <li><b>Full-brightness stages</b> ({@code LIGHT}, {@code ALWAYS_ON_LIGHT},
         * {@code INTERIOR}, {@code INTERIOR_TRANSLUCENT}) keep the full-bright
         * {@code pack(15, 15)}. These stages are self-lit by design under every other
         * renderer, and Beryl's block-light emission is exactly what makes headlight and
         * light-module parts glow — yanyang.8's uniform zero-block bake silenced the train
         * model light modules and left interiors dark, the "module group emissive is
         * wrong" report.</li>
         * <li><b>{@code EXTERIOR}</b> — the only stage that follows the scene light — bakes
         * {@code pack(4, 15)}: a faint lamp-lit warmth, never a beacon.</li>
         * </ul>
         *
         * <p>Called from the model build ({@code NewOptimizedModelGroup#build}), which only
         * ever runs inside {@code CustomResourceLoader#reload()} — the same rebuild that
         * fires after every Beryl owner flip (the transition grace window defers it), so
         * the bake variant always matches the renderer that will actually draw the
         * buffer.</p>
         *
         * @param isFullBrightness whether the mesh belongs to a full-brightness render stage
         * @return the lightmap coordinate to bake: the vanilla MTR full-bright constant
         *         ({@code IGui.DEFAULT_LIGHT} = {@code 0xF000F0}) for non-Beryl renderers
         *         and for full-brightness stages, {@code pack(4, 15)} for EXTERIOR under Beryl
         */
        public static int staticModelBakedLight(boolean isFullBrightness) {
                if (!isBerylActive() || isFullBrightness) {
                        return 0xF000F0;
                }
                return BERYL_STATIC_EXTERIOR_BLOCK_LIGHT << 20 | 0xF0;
        }


        /**
         * One-shot startup diagnostic for the Radiance 0.1.6 native startup crash.
         *
         * <p>Radiance's native {@code core.dll} is linked against the current MSVC v14
         * runtime. Some Zulu JDKs bundle an older {@code msvcp140.dll} /
         * {@code vcruntime140*.dll} in {@code <JDK>/bin}; Windows loads that copy for
         * every DLL in the process (the JVM already loaded it at launch), and the C++
         * ABI mismatch inside the Radiance renderer surfaces as an uncaught C++ exception
         * ({@code EXCEPTION_UNCAUGHT_CXX_EXCEPTION}) in native frames such as
         * {@code OpenGLUiProxy.completeResize()} or {@code Pipeline.getAttributes()},
         * killing the JVM before the world or even minecraft initialises. This is not
         * fixable from inside the JVM (the stale module is already mapped), so detect
         * the configuration and log the exact remediation instead of a silent native
         * crash. Official Radiance README: "Windows fix: JDK runtime libraries".</p>
         */
        public static void warnIfRadianceJdkRuntimeShadowed() {
                if (!isRadianceActive()) {
                        return;
                }
                try {
                        final String javaHome = System.getProperty("java.home");
                        if (javaHome == null || javaHome.isEmpty()) {
                                return;
                        }
                        final Path bundledDir = Paths.get(javaHome, "bin");
                        final Path bundledMsvcp = bundledDir.resolve("msvcp140.dll");
                        final String systemRoot = System.getenv("SystemRoot");
                        if (!Files.isRegularFile(bundledMsvcp) || systemRoot == null) {
                                return;
                        }
                        final Path systemMsvcp = Paths.get(systemRoot, "System32", "msvcp140.dll");
                        if (!Files.isRegularFile(systemMsvcp) || Files.size(bundledMsvcp) >= Files.size(systemMsvcp)) {
                                return;
                        }
                        MTR.LOGGER.error("[compat] Radiance is installed but this JDK bundles an older MSVC runtime: {} ({} bytes) is loaded instead of {} ({} bytes). Radiance's core.dll throws uncaught C++ exceptions at startup with this mismatch. Rename msvcp140.dll, vcruntime140.dll and vcruntime140_1.dll in {} to *.bak (or update the JDK / repair the Microsoft Visual C++ v14 x64 Redistributable), then restart the launcher.",
                                bundledMsvcp, Files.size(bundledMsvcp), systemMsvcp, Files.size(systemMsvcp), bundledDir);
                } catch (Throwable ignored) {
                        // Diagnostic only: never let a probe failure affect startup.
                }
        }

        private VulkanCompat() {
        }
}
