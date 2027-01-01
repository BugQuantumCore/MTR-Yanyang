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
         * Block-light ceiling for MTR-rendered humanoids (AI passengers and riding players) while
         * Beryl's shader pipeline drives the frame.
         *
         * <p>Beryl's entity/block vertex shaders (verified against 0.2.0-alpha) read the packed
         * lightmap from {@code UV2}: {@code UV2.y} is the sky nibble (bits 20-23) and drives the
         * ambient and GGX sun/shadow gate; {@code UV2.x} is the block nibble (bits 4-7) and feeds
         * an additive warm emission {@code texColor * (block / 16)^2 * 2 * (1, 0.7, 0.5)} instead of
         * vanilla's multiplicative lightmap. At block 15 that is a 1.76x warm bloom; MTR stations
         * keep block light at 15 across whole platforms, so a truthful packed light makes every
         * passenger and exterior model glow. Capping only the block nibble at 4 leaves a faint
         * lamp-lit warmth while the real sky light keeps daytime dimming, tunnels and sun/shadows
         * correct. Plain OpenGL and plain VulkanMod keep the unmodified packed value.</p>
         */
        public static final int BERYL_HUMANOID_BLOCK_LIGHT_CAP = BerylLight.HUMANOID_BLOCK_LIGHT_CAP;

        /**
         * Caps the block-light component (bits 4-7) of a packed lightmap value while Beryl is
         * driving the frame; a passthrough everywhere else. The sky component (bits 20-23) and all
         * other bits are preserved exactly.
         *
         * @param packedLight {@code LightTexture.pack(blockLight, skyLight)}
         * @return the same packed value with only the block nibble clamped to
         *         {@link #BERYL_HUMANOID_BLOCK_LIGHT_CAP} when Beryl is active, unchanged otherwise
         */
        public static int capBlockLightForBeryl(int packedLight) {
                return isBerylActive() ? BerylLight.capBlockLight(packedLight, BERYL_HUMANOID_BLOCK_LIGHT_CAP) : packedLight;
        }

        /**
         * Block-light ceiling for MTR's brush-overlay family (rail type tints, one-way arrows,
         * signal dotted lines, node markers, rail statistics text) while Beryl drives the frame.
         *
         * <p>The block nibble feeds Beryl's additive warm emission; capping it at 8 gives
         * {@code 2 * (8 / 16)^2 * (1 - ambient) = 0.5 * (1 - ambient)}: visible in dark scenes
         * (night, tunnels) where the ambient term is small, without a beacon-like bloom.</p>
         */
        public static final int BERYL_OVERLAY_BLOCK_LIGHT = BerylLight.OVERLAY_BLOCK_LIGHT_CAP;

        /**
         * Sky-light ceiling for the brush-overlay family while Beryl drives the frame.
         *
         * <p>Overlay quads face straight up, so Beryl's GGX sun term applies while the sky nibble
         * exceeds the gate threshold {@code sqrt(0.5) * 16 = 11.31}. Capping sky at 11 closes the
         * sun gate exactly ({@code (11 / 16)^2 = 0.4727 < 0.5}) while keeping the ambient floor,
         * so saturated type colours never bloom in daylight.</p>
         */
        public static final int BERYL_OVERLAY_SKY_LIGHT = BerylLight.OVERLAY_SKY_LIGHT_CAP;

        /**
         * Clamps both lightmap components of a light value for Beryl: block (bits 4-7) to
         * {@link #BERYL_OVERLAY_BLOCK_LIGHT} and sky (bits 20-23) to
         * {@link #BERYL_OVERLAY_SKY_LIGHT}. A passthrough everywhere else; all other bits are
         * preserved untouched.
         *
         * @param packedLight {@code LightTexture.pack(blockLight, skyLight)}
         * @return the same packed value with block clamped to 8 and sky clamped to 11 while
         *         Beryl is active, unchanged otherwise
         */
        public static int overlayLightForBeryl(int packedLight) {
                return isBerylActive() ? BerylLight.clampLight(packedLight, BERYL_OVERLAY_BLOCK_LIGHT, BERYL_OVERLAY_SKY_LIGHT) : packedLight;
        }

        /**
         * Block-light component baked into EXTERIOR static models while Beryl owns the GL
         * models — the static-mesh companion of {@link #BERYL_HUMANOID_BLOCK_LIGHT_CAP}.
         *
         * <p>Every MTR static model — train bodies, doors, rails, signs, PIDS casings, lift
         * shells — is built once into a GPU vertex buffer whose {@code UV2} (lightmap) attribute
         * is frozen at upload. Under Beryl that coordinate is evaluated directly by the entity
         * shader: sky (bits 20-23) drives ambient and the GGX sun/shadow gate, block (bits 4-7)
         * feeds additive warm emission. EXTERIOR meshes therefore bake
         * {@code pack(4, 15)}: full sky light keeps Beryl's shading, shadows and fog working,
         * while the clamped block nibble prevents the 1.76x warm bloom that made lit-platform
         * trains and rails lose their material colour. Full-brightness stages keep the
         * full-bright constant so headlights, light modules and interiors still glow.</p>
         */
        public static final int BERYL_STATIC_EXTERIOR_BLOCK_LIGHT = BerylLight.STATIC_EXTERIOR_BLOCK_LIGHT;

        /**
         * The lightmap coordinate baked into a static {@code NewOptimizedModel} vertex buffer at
         * build time, keyed to the renderer that will own the finished model and to the render
         * stage the mesh belongs to. Called from {@code NewOptimizedModelGroup#build} (a model
         * rebuild happens after every Beryl owner flip, so the bake matches the active renderer).
         *
         * @param isFullBrightness whether the mesh belongs to a full-brightness render stage
         * @return {@code IGui.DEFAULT_LIGHT} = {@code LightTexture.FULL_BRIGHT} ({@code pack(15, 15)})
         *         for non-Beryl renderers and full-brightness stages, and {@code pack(4, 15)} for
         *         EXTERIOR meshes under Beryl
         */
        public static int staticModelBakedLight(boolean isFullBrightness) {
                if (!isBerylActive() || isFullBrightness) {
                        return 0xF000F0;
                }
                return BerylLight.staticExteriorLight();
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
