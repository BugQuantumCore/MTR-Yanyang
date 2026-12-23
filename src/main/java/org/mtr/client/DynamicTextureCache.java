package org.mtr.client;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.state.BlockState;
import org.jspecify.annotations.Nullable;
import org.mtr.MTR;
import org.mtr.config.Config;
import org.mtr.config.LanguageDisplay;
import org.mtr.core.tool.Utilities;
import org.mtr.data.IGui;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2LongArrayMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2ObjectLinkedOpenHashMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.render.MainRenderer;
import org.mtr.render.MoreRenderLayers;
import org.mtr.resource.ResourceManagerHelper;

import java.awt.*;
import java.awt.font.FontRenderContext;
import java.awt.font.TextAttribute;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.text.AttributedString;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Supplier;

/**
 * Runtime texture generation and caching system.
 *
 * <p>Most "text on a sign" textures (station names, PIDS rows, exit letters, direction
 * arrows, …) are not shipped in the resource pack — they are drawn at runtime by
 * {@link RouteMapGenerator} from live simulation data, then uploaded to GL as
 * {@link DynamicTexture}s. This class owns that pipeline.</p>
 *
 * <p>Caller flow:</p>
 * <ol>
 *   <li>A renderer calls one of the {@code getXxx(...)} accessors per frame.</li>
 *   <li>If the texture is already cached and fresh, its {@link DynamicResource} is
 *       returned immediately with a refreshed expiry. The {@code identifier} field can be
 *       bound straight away.</li>
 *   <li>If not, a generation task is posted to
 *       {@link org.mtr.render.WorkerThread#scheduleDynamicTextures(Runnable)} and a
 *       placeholder ({@link DefaultRenderingColor}) is returned for this frame. The
 *       texture lands in the cache within a few frames.</li>
 * </ol>
 *
 * <p>{@link #tick()} runs once per render frame and evicts entries whose expiry has
 * passed; entries are then queued for GL texture deletion after a {@value #COOLDOWN_TIME}
 * ms grace period to outlast any draws still referring to them.</p>
 *
 * <p>Performance hotspots are documented in {@code docs/PERFORMANCE.md} §2.</p>
 */
public class DynamicTextureCache implements IGui {

        /**
         * The bundled fonts in glyph-lookup order: the Latin base font (Noto Sans), then
         * the CJK fonts (see {@link #loadFonts}). Every code point of a string is drawn
         * with the first font of this list that has a glyph for it, so Simplified-only
         * characters (们, 这, 说, 场, 换, 轨, …) no longer depend on the system fallback.
         */
        @Nullable
        private volatile Font[] fonts;
        /**
         * After all bundled fonts failed to load, wait this long before trying again: each
         * key requested every frame used to re-read all four (missing/corrupt) font files
         * on the worker, flooding the log and starving texture generation.
         */
        private static final long FONT_LOAD_RETRY_DELAY_MILLIS = 5000;
        private volatile long nextFontLoadMillis;
        /**
         * Fonts are read and parsed on a dedicated background thread so the single generation
         * worker never stalls behind font loading (which delayed every pending dynamic texture
         * and occlusion-culling refresh on the first plate after joining). Generation tasks
         * only publish the already-loaded array into {@link #fonts}.
         */
        private final Object fontPreloadLock = new Object();
        @Nullable
        private volatile Font[] preloadedFonts;
        private volatile long fontPreloadGeneration;
        private boolean fontPreloadRunning;

        private final Object2ObjectLinkedOpenHashMap<String, DynamicResource> dynamicResources = new Object2ObjectLinkedOpenHashMap<>();
        /**
         * In-flight generations, keyed by cache key and valued by the {@link #resourceEpoch}
         * the request was made in. Render-thread only: the generation worker releases its
         * entries through {@link #resourceRegistryQueue} (see {@link #releaseGenerating}).
         */
        private final Object2LongArrayMap<String> generatingResources = new Object2LongArrayMap<>();
        private final ConcurrentLinkedQueue<Runnable> resourceRegistryQueue = new ConcurrentLinkedQueue<>();
        private volatile long resourceEpoch;
        private volatile boolean closed;
        private boolean coalescedRefreshPending;
        private long nextCoalescedRefreshMillis;
        private static final long COALESCED_REFRESH_INTERVAL_MILLIS = 250;
        private long nextEvictionNanos = System.nanoTime();
        private final Object2LongArrayMap<ResourceLocation> deletedResources = new Object2LongArrayMap<>();

        public static DynamicTextureCache instance = new DynamicTextureCache();

        public static final float LINE_HEIGHT_MULTIPLIER = 1.25F;
        private static final int COOLDOWN_TIME = 180000; // Images not requested within the last 3 minutes will be unregistered (60 s still evicted seen signage, showing placeholder frames on return)
        private static final ResourceLocation DEFAULT_BLACK_RESOURCE = ResourceLocation.fromNamespaceAndPath(MTR.MOD_ID, "textures/block/black.png");
        private static final ResourceLocation DEFAULT_WHITE_RESOURCE = ResourceLocation.fromNamespaceAndPath(MTR.MOD_ID, "textures/block/white.png");
        private static final ResourceLocation DEFAULT_TRANSPARENT_RESOURCE = ResourceLocation.fromNamespaceAndPath(MTR.MOD_ID, "textures/block/transparent.png");
        private static final int MAX_IMAGE_SIZE = 2048;
        private static final int MAX_PENDING_TEXTURES = 32;
        private static final int MAX_UPLOADS_PER_FRAME = 4;
        private static final long EVICTION_INTERVAL_NANOS = 250_000_000L;
        // Bounded font-loading retries before the logical-font fallback (see loadBundledFont).
        private static final int FONT_LOAD_ATTEMPTS = 3;
        private static final String FALLBACK_LOGICAL_FONT = "Dialog";

        /**
         * Clear all asset-related cache and mark all dynamic textures to be drawn.
         */
        public synchronized void reload() {
                fonts = null;
                nextFontLoadMillis = 0;
                synchronized (fontPreloadLock) {
                        fontPreloadGeneration++;
                        preloadedFonts = null;
                        fontPreloadRunning = false;
                }
                refresh();
                requestFontPreload();
        }

        /**
         * Mark all dynamic textures to be redrawn.
         */
        public synchronized void refresh() {
                resourceEpoch++;
                MTR.LOGGER.debug("Refreshing dynamic resources; {} textures in memory; {} textures queued to be destroyed", dynamicResources.size(), deletedResources.size());
                dynamicResources.values().forEach(dynamicResource -> dynamicResource.needsRefresh = true);
                // The in-flight map is deliberately left alone: every request made before this
                // refresh is stale now, and its task releases its own entry when it finishes
                // (unless a newer request has taken the key over) — see releaseGenerating.
                // Clearing it here used to let the stale task's early return leave the key
                // marked as generating forever.
        }

        /**
         * Refresh driven by frequently arriving data updates. Coalesces bursts (for
         * example many depot-generation status pushes) to at most one full refresh per
         * {@value #COALESCED_REFRESH_INTERVAL_MILLIS} ms instead of invalidating and
         * re-queuing every dynamic texture on every packet.
         */
        public synchronized void refreshCoalesced() {
                final long now = System.currentTimeMillis();
                if (now >= nextCoalescedRefreshMillis) {
                        nextCoalescedRefreshMillis = now + COALESCED_REFRESH_INTERVAL_MILLIS;
                        coalescedRefreshPending = false;
                        refresh();
                } else {
                        coalescedRefreshPending = true;
                }
        }

        /**
         * Once-per-render-frame eviction pass. Removes entries whose expiry has passed (their
         * GL textures are queued for deletion after a {@value #COOLDOWN_TIME} ms grace period)
         * and finalises the deletion of any cooled-off textures from the previous tick.
         *
         * <p>Uploads are bounded per frame; expiry scans run at most four times per second.</p>
         */
        public void tick() {
                if (coalescedRefreshPending && System.currentTimeMillis() >= nextCoalescedRefreshMillis) {
                        refreshCoalesced();
                }
                for (int i = 0; i < MAX_UPLOADS_PER_FRAME; i++) {
                        final Runnable registration = resourceRegistryQueue.poll();
                        if (registration == null) {
                                break;
                        }
                        registration.run();
                }
                final long nowNanos = System.nanoTime();
                if (nowNanos - nextEvictionNanos < 0) {
                        return;
                }
                nextEvictionNanos = nowNanos + EVICTION_INTERVAL_NANOS;
                final ObjectArrayList<String> keysToRemove = new ObjectArrayList<>();
                final long currentTimeMillis = System.currentTimeMillis();
                dynamicResources.forEach((checkKey, checkDynamicResource) -> {
                        if (checkDynamicResource.expiryTime < currentTimeMillis) {
                                checkDynamicResource.remove();
                                deletedResources.put(checkDynamicResource.identifier, currentTimeMillis + COOLDOWN_TIME);
                                keysToRemove.add(checkKey);
                        }
                });
                keysToRemove.forEach(dynamicResources::remove);

                final ObjectArrayList<ResourceLocation> deletedResourcesToRemove = new ObjectArrayList<>();
                deletedResources.forEach((identifier, expiryTime) -> {
                        if (expiryTime < currentTimeMillis) {
                                Minecraft.getInstance().getTextureManager().release(identifier);
                                deletedResourcesToRemove.add(identifier);
                        }
                });
                deletedResourcesToRemove.forEach(deletedResources::removeLong);
        }

        public DynamicResource getPixelatedText(String text, int textColor, int maxWidth, double cjkSizeRatio, boolean fullPixel) {
                return getResource(String.format("pixelated_text_%s_%s_%s_%s_%s", text, textColor, maxWidth, cjkSizeRatio, fullPixel), () -> RouteMapGenerator.generatePixelatedText(text, textColor, maxWidth, cjkSizeRatio, fullPixel), DefaultRenderingColor.TRANSPARENT);
        }

        public DynamicResource getColorStrip(long platformId) {
                return getResource(String.format("color_%s", platformId), () -> RouteMapGenerator.generateColorStrip(platformId), DefaultRenderingColor.TRANSPARENT);
        }

        public DynamicResource getStationName(String stationName, float aspectRatio) {
                return getResource(String.format("station_name_%s_%s", stationName, aspectRatio), () -> RouteMapGenerator.generateStationName(stationName, aspectRatio), DefaultRenderingColor.TRANSPARENT);
        }

        public DynamicResource getTallStationName(int textColor, String stationName, int stationColor, float aspectRatio) {
                return getResource(String.format("tall_station_name_%s_%s_%s_%s", textColor, stationName, stationColor, aspectRatio), () -> RouteMapGenerator.generateTallStationName(textColor, stationName, stationColor, aspectRatio), DefaultRenderingColor.TRANSPARENT);
        }

        public DynamicResource getStationNameEntrance(int textColor, String stationName, float aspectRatio) {
                return getResource(String.format("station_name_entrance_%s_%s_%s", textColor, stationName, aspectRatio), () -> RouteMapGenerator.generateStationNameEntrance(textColor, stationName, aspectRatio), DefaultRenderingColor.TRANSPARENT);
        }

        public DynamicResource getSingleRowStationName(long platformId, float aspectRatio) {
                return getResource(String.format("single_row_station_name_%s_%s", platformId, aspectRatio), () -> RouteMapGenerator.generateSingleRowStationName(platformId, aspectRatio), DefaultRenderingColor.WHITE);
        }

        public DynamicResource getSignText(String text, HorizontalAlignment horizontalAlignment, float paddingScale, int backgroundColor, int textColor) {
                return getResource(String.format("sign_text_%s_%s_%s_%s_%s", text, horizontalAlignment, paddingScale, backgroundColor, textColor), () -> RouteMapGenerator.generateSignText(text, horizontalAlignment, paddingScale, backgroundColor, textColor), DefaultRenderingColor.TRANSPARENT);
        }

        public DynamicResource getLiftPanelDisplay(String originalText, int textColor) {
                return getResource(String.format("lift_panel_display_%s_%s", originalText, textColor), () -> RouteMapGenerator.generateLiftPanel(originalText, textColor), DefaultRenderingColor.BLACK);
        }

        public DynamicResource getExitSignLetter(String exitLetter, String exitNumber, int backgroundColor) {
                return getResource(String.format("exit_sign_letter_%s_%s_%s", exitLetter, exitNumber, backgroundColor), () -> RouteMapGenerator.generateExitSignLetter(exitLetter, exitNumber, backgroundColor), DefaultRenderingColor.TRANSPARENT);
        }

        public DynamicResource getRouteSquare(int color, String routeName, HorizontalAlignment horizontalAlignment) {
                return getResource(String.format("route_square_%s_%s_%s", color, routeName, horizontalAlignment), () -> RouteMapGenerator.generateRouteSquare(color, routeName, horizontalAlignment), DefaultRenderingColor.TRANSPARENT);
        }

        public DynamicResource getDirectionArrow(long platformId, boolean hasLeft, boolean hasRight, HorizontalAlignment horizontalAlignment, boolean showToString, float paddingScale, float aspectRatio, int backgroundColor, int textColor, int transparentColor) {
                return getResource(String.format("direction_arrow_%s_%s_%s_%s_%s_%s_%s_%s_%s_%s", platformId, hasLeft, hasRight, horizontalAlignment, showToString, paddingScale, aspectRatio, backgroundColor, textColor, transparentColor), () -> RouteMapGenerator.generateDirectionArrow(platformId, hasLeft, hasRight, horizontalAlignment, showToString, paddingScale, aspectRatio, backgroundColor, textColor, transparentColor), transparentColor == 0 && backgroundColor == ARGB_WHITE ? DefaultRenderingColor.WHITE : DefaultRenderingColor.TRANSPARENT);
        }

        public DynamicResource getRouteMap(long platformId, boolean vertical, boolean flip, float aspectRatio, boolean transparentWhite) {
                return getResource(String.format("route_map_%s_%s_%s_%s_%s", platformId, vertical, flip, aspectRatio, transparentWhite), () -> RouteMapGenerator.generateRouteMap(platformId, vertical, flip, aspectRatio, transparentWhite), transparentWhite ? DefaultRenderingColor.TRANSPARENT : DefaultRenderingColor.WHITE);
        }

        public byte[] getTextPixels(String text, int[] dimensions, int fontSizeCjk, int fontSize) {
                return getTextPixels(text, dimensions, Integer.MAX_VALUE, (int) (Math.max(fontSizeCjk, fontSize) * LINE_HEIGHT_MULTIPLIER), fontSizeCjk, fontSize, 0, null);
        }

        /**
         * Rasterise {@code text} into a packed grayscale pixel byte array, honouring the
         * current language-display setting, bundled-font glyph coverage, and AWT system-font
         * fallback when neither bundled font can render a character.
         *
         * @param text                raw text, with {@code |} treated as a part separator
         * @param dimensions          out-parameter: {@code [width, height]} of the rendered pixels
         * @param maxWidth            cap on the rendered width before clipping; {@link Integer#MAX_VALUE} for unbounded
         * @param maxHeight           cap on the rendered height
         * @param fontSizeCjk         font size to use when the text part contains CJK glyphs
         * @param fontSize            font size to use otherwise
         * @param padding             pixels of padding around each row (multi-row only)
         * @param horizontalAlignment {@code null} to lay out as a single horizontal row;
         *                            non-null to wrap parts vertically with the given alignment
         * @return tightly-packed {@code BYTE_GRAY} pixels suitable for compositing into a
         * {@link NativeImage}; empty if the fonts have not yet loaded
         */
        public byte[] getTextPixels(String text, int[] dimensions, int maxWidth, int maxHeight, int fontSizeCjk, int fontSize, int padding, @Nullable HorizontalAlignment horizontalAlignment) {
                final Font[] baseFonts = fonts;
                if (maxWidth <= 0 || maxHeight <= 0 || baseFonts == null || baseFonts.length == 0) {
                        dimensions[0] = 0;
                        dimensions[1] = 0;
                        return new byte[0];
                }

                final boolean oneRow = horizontalAlignment == null;
                final String[] defaultTextSplit = IGui.textOrUntitled(text).split("\\|");
                final String[] textSplit;
                if (Config.getClient().getLanguageDisplay() == LanguageDisplay.NORMAL) {
                        textSplit = defaultTextSplit;
                } else {
                        final String[] tempTextSplit = Arrays.stream(IGui.textOrUntitled(text).split("\\|")).filter(textPart -> IGui.isCjk(textPart) == (Config.getClient().getLanguageDisplay() == LanguageDisplay.CJK_ONLY)).toArray(String[]::new);
                        textSplit = tempTextSplit.length == 0 ? defaultTextSplit : tempTextSplit;
                }
                final int rowCount = textSplit.length;
                final AttributedString[] attributedStrings = new AttributedString[rowCount];
                final int[] textWidths = new int[rowCount];
                final int[] fontSizes = new int[rowCount];
                final FontRenderContext context = new FontRenderContext(new AffineTransform(), false, false);
                int width = 0;
                int height = 0;

                for (int index = 0; index < rowCount; index++) {
                        final boolean cjkRow = IGui.isCjk(textSplit[index]) || baseFonts[0].canDisplayUpTo(textSplit[index]) >= 0;
                        final int newFontSize = cjkRow ? fontSizeCjk : fontSize;
                        attributedStrings[index] = new AttributedString(textSplit[index]);
                        fontSizes[index] = newFontSize;

                        // One derived (sized) font per base font per row, not per code point.
                        final Font[] sizedFonts = new Font[baseFonts.length];
                        for (int fontIndex = 0; fontIndex < baseFonts.length; fontIndex++) {
                                sizedFonts[fontIndex] = baseFonts[fontIndex].deriveFont(Font.PLAIN, newFontSize);
                        }

                        for (int characterIndex = 0; characterIndex < textSplit[index].length();) {
                                final int character = textSplit[index].codePointAt(characterIndex);
                                final int characterEnd = characterIndex + Character.charCount(character);
                                final Font newFont = fontFor(sizedFonts, character, newFontSize);
                                textWidths[index] += newFont.getStringBounds(textSplit[index].substring(characterIndex, characterEnd), context).getBounds().width;
                                attributedStrings[index].addAttribute(TextAttribute.FONT, newFont, characterIndex, characterEnd);
                                characterIndex = characterEnd;
                        }

                        if (oneRow) {
                                if (index > 0) {
                                        width += padding;
                                }
                                width += textWidths[index];
                                height = Math.max(height, (int) (fontSizes[index] * LINE_HEIGHT_MULTIPLIER));
                        } else {
                                width = Utilities.clampSafe(textWidths[index], width, maxWidth);
                                height += (int) (fontSizes[index] * LINE_HEIGHT_MULTIPLIER);
                        }
                }

                final int imageHeight = Math.min(height, maxHeight);
                if (width <= 0 || imageHeight <= 0) {
                        dimensions[0] = 0;
                        dimensions[1] = 0;
                        return new byte[0];
                }
                final BufferedImage image = new BufferedImage(width + (oneRow ? 0 : padding * 2), imageHeight + (oneRow ? 0 : padding * 2), BufferedImage.TYPE_BYTE_GRAY);
                final Graphics2D graphics2D = image.createGraphics();
                graphics2D.setColor(Color.WHITE);
                graphics2D.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                final float[] rowScales = oneRow ? null : new float[rowCount];
                float rowStartImage = padding;
                if (!oneRow) {
                        // Rows are scaled UNIFORMLY to fit: the vertical factor is set by the
                        // available height, and a row that would overflow the width shrinks
                        // by the same factor on both axes. The previous anisotropic stretch
                        // (scaleX = textWidth / textWidths) squeezed long Latin names to a
                        // fraction of their height and, because CJK glyphs are square, hit
                        // Chinese text hardest — six-character names rendered at 0.6 of
                        // their width read as smeared glyphs ("乱码"). An empty row has no
                        // scale (0/0 used to become a NaN transform).
                        //
                        // The vertical cursor must follow the SCALED row slots: every row has
                        // its own uniform scale (a long Latin translation shrinks while the
                        // CJK row above it does not), and an unscaled cursor scaled by the
                        // current row's factor placed later rows on top of earlier ones.
                        final float scaleY = (float) imageHeight / height;
                        float totalScaledHeight = 0;
                        for (int index = 0; index < rowCount; index++) {
                                final float scale = textWidths[index] > 0 ? Math.min(scaleY, maxWidth / (float) textWidths[index]) : scaleY;
                                rowScales[index] = scale;
                                totalScaledHeight += fontSizes[index] * LINE_HEIGHT_MULTIPLIER * scale;
                        }
                        rowStartImage = padding + Math.max(0, (imageHeight - totalScaledHeight) / 2);
                }
                int textOffset = 0;
                float yImage = rowStartImage;
                for (int index = 0; index < rowCount; index++) {
                        if (oneRow) {
                                graphics2D.drawString(attributedStrings[index].getIterator(), textOffset, height / LINE_HEIGHT_MULTIPLIER);
                                textOffset += textWidths[index] + padding;
                        } else {
                                final float scale = rowScales[index];
                                final float drawnWidth = textWidths[index] * scale;
                                final AffineTransform uniform = new AffineTransform();
                                uniform.concatenate(AffineTransform.getScaleInstance(scale, scale));
                                graphics2D.setTransform(uniform);
                                // getOffset(0, w) yields 0 / -w/2 / -w: negate the slack so LEFT, CENTER and
                                // RIGHT place the row at the left edge, centred, or at the right edge.
                                final float xImage = horizontalAlignment.getOffset(0, drawnWidth - width) + padding;
                                graphics2D.drawString(attributedStrings[index].getIterator(), xImage / scale, yImage / scale + fontSizes[index]);
                                yImage += fontSizes[index] * LINE_HEIGHT_MULTIPLIER * scale;
                        }
                }

                dimensions[0] = width + (oneRow ? 0 : padding * 2);
                dimensions[1] = imageHeight + (oneRow ? 0 : padding * 2);
                final byte[] pixels = ((DataBufferByte) image.getRaster().getDataBuffer()).getData();
                graphics2D.dispose();
                image.flush();
                return pixels;
        }

        /**
         * The sized font that has a glyph for the code point: the first of the bundled fonts
         * (Latin first, then the CJK fonts in language order), else a system font that is not
         * one of Java's logical (composite) fonts — {@code Dialog.canDisplay} answers true for
         * every character and therefore used to win the search immediately, handing every
         * Simplified-only character to the platform's composite font, which is a different
         * typeface on Windows/macOS and has no CJK at all on a bare Linux host (tofu). The
         * logical font stays the last resort.
         */
        private static Font fontFor(Font[] sizedFonts, int codePoint, int fontSize) {
                for (final Font sizedFont : sizedFonts) {
                        if (sizedFont.canDisplay(codePoint)) {
                                return sizedFont;
                        }
                }
                return SystemFontFallback.find(codePoint).deriveFont(Font.PLAIN, fontSize);
        }

        /**
         * Load one of the bundled TrueType fonts used for dynamic text rendering, retrying a
         * bounded number of times before giving up until the next request.
         *
         * <p>The previous {@code while (font == null)} spin retried forever when the resource
         * was missing ({@code ResourceManagerHelper.readResource} then never invokes its
         * consumer) or corrupt ({@code Font.createFont} throwing on every iteration), wedging
         * the single {@link org.mtr.render.WorkerThread} task loop: dynamic texture generation
         * and occlusion culling stalled permanently behind a 100% CPU error-log flood.
         * Bounded retries keep the worker alive; a font that still fails returns
         * {@code null} and is retried by a later generation instead of being replaced by the
         * logical {@code Dialog} font for the rest of the session.</p>
         *
         * @param fontPath path of the font under the {@code mtr} namespace, e.g. {@code font/noto-sans-semibold.ttf}
         * @param fontName human-readable font name used in log messages
         * @return the loaded font, or {@code null} once every attempt has failed (retried later)
         */
        @Nullable
        private Font loadBundledFont(String fontPath, String fontName) {
                for (int attempt = 1; attempt <= FONT_LOAD_ATTEMPTS; attempt++) {
                        final Font[] loadedFont = {null};
                        final int attemptNumber = attempt;
                        ResourceManagerHelper.readResource(ResourceLocation.fromNamespaceAndPath(MTR.MOD_ID, fontPath), inputStream -> {
                                try {
                                        loadedFont[0] = Font.createFont(Font.TRUETYPE_FONT, inputStream);
                                } catch (Exception e) {
                                        MTR.LOGGER.error("Failed to load the {} font for dynamic text rendering (attempt {}/{})", fontName, attemptNumber, FONT_LOAD_ATTEMPTS, e);
                                }
                        });
                        if (loadedFont[0] != null) {
                                return loadedFont[0];
                        }
                }
                // Exactly one warning per failure, not per retry. No fallback font is cached here:
                // a transient read failure used to latch the logical font until the next reload,
                // and every plate then rendered in the platform's composite font (tofu on a host
                // without CJK system fonts). The caller treats null as "not available yet" and
                // retries on the next generation; the system fallback in {@link #fontFor}
                // covers individual missing glyphs.
                MTR.LOGGER.warn("Failed to load the {} font for dynamic text rendering after {} attempts; dynamic text waits for a later retry", fontName, FONT_LOAD_ATTEMPTS);
                return null;
        }

        private DynamicResource getResource(String key, Supplier<@Nullable NativeImage> supplier, DefaultRenderingColor defaultRenderingColor) {
                final DynamicResource dynamicResource = dynamicResources.get(key);
                if (dynamicResource != null) {
                        dynamicResource.expiryTime = System.currentTimeMillis() + COOLDOWN_TIME;
                }
                if (closed || dynamicResource != null && !dynamicResource.needsRefresh || generatingResources.containsKey(key) || generatingResources.size() >= MAX_PENDING_TEXTURES) {
                        return dynamicResource == null ? defaultRenderingColor.dynamicResource : dynamicResource;
                }

                final long requestEpoch = resourceEpoch;
                final int maximumImageSize = MAX_IMAGE_SIZE * (int) Math.pow(2, Config.getClient().getDynamicTextureResolution());
                final boolean accepted = MainRenderer.WORKER_THREAD.scheduleDynamicTextures(() -> {
                        if (closed || requestEpoch != resourceEpoch) {
                                // Stale before it even started (a refresh or reload happened since the
                                // request). Hand the release to the render thread, which owns the map.
                                resourceRegistryQueue.offer(() -> releaseGenerating(key, requestEpoch));
                                return;
                        }
                        try {
                                if (!loadFonts(requestEpoch)) {
                                        resourceRegistryQueue.offer(() -> releaseGenerating(key, requestEpoch));
                                        return;
                                }
                                RouteMapGenerator.setConstants();
                                // Pixel copying belongs on the generation worker, before GPU registration.
                                final NativeImage nativeImage = cropImage(supplier.get(), maximumImageSize);
                                synchronized (this) {
                                        if (closed || requestEpoch != resourceEpoch) {
                                                if (nativeImage != null) {
                                                        nativeImage.close();
                                                }
                                                // A refresh landed while this was rasterising: the result is
                                                // stale, and the key must not stay marked as generating — the
                                                // next request (the refresh flagged the old texture) has to be
                                                // able to schedule a fresh generation.
                                                resourceRegistryQueue.offer(() -> releaseGenerating(key, requestEpoch));
                                        } else {
                                                resourceRegistryQueue.offer(() -> registerResource(key, requestEpoch, nativeImage));
                                        }
                                }
                        } catch (Throwable e) {
                                // Throwable, not Exception: an Error (OOM while rasterising a huge
                                // sign, a linker error) used to leave the key stuck in
                                // generatingResources forever, so that texture never regenerated.
                                MTR.LOGGER.error("Failed to generate dynamic texture {}", key, e);
                                resourceRegistryQueue.offer(() -> releaseGenerating(key, requestEpoch));
                        }
                });
                if (accepted) {
                        generatingResources.put(key, requestEpoch);
                        if (dynamicResource != null) {
                                // Exactly one regeneration per refresh, like upstream: the old texture keeps
                                // drawing until the new one registers, and a generation that yields no
                                // image (or fails) must not be retried every frame until the next refresh.
                                dynamicResource.needsRefresh = false;
                        }
                }
                return dynamicResource == null ? defaultRenderingColor.dynamicResource : dynamicResource;
        }

        /**
         * Render-thread bookkeeping: drops an in-flight marker, unless a newer request has
         * taken the key over in the meantime (then that request owns the release).
         *
         * @param key          the cache key of the finished or abandoned generation
         * @param requestEpoch the {@link #resourceEpoch} the generation was requested in
         */
        private void releaseGenerating(String key, long requestEpoch) {
                if (generatingResources.getLong(key) == requestEpoch) {
                        generatingResources.remove(key);
                }
        }

        /**
         * CJK font order for the glyph lookup: Simplified (Noto Serif SC) before Traditional
         * by default — Simplified characters are shared codepoints in both fonts and the
         * SC forms are what a Simplified-Chinese client expects — and Traditional first when
         * the game language is a Traditional Chinese locale (zh_TW / zh_HK / zh_Hant).
         */
        private static String[] cjkFontPaths() {
                final boolean traditional = isTraditionalChineseClient();
                final String simplified = "font/noto-serif-sc-semibold.ttf";
                final String traditionalPath = "font/noto-serif-tc-semibold.ttf";
                final String sans = "font/noto-sans-tc-semibold.ttf";
                return traditional ? new String[]{traditionalPath, simplified, sans} : new String[]{simplified, traditionalPath, sans};
        }

        private static boolean isTraditionalChineseClient() {
                final String languageCode = Minecraft.getInstance().options.languageCode;
                final String lower = languageCode == null ? "" : languageCode.toLowerCase(java.util.Locale.ROOT);
                return lower.startsWith("zh") && (lower.contains("tw") || lower.contains("hk") || lower.contains("mo") || lower.contains("hant"));
        }

        /**
         * Starts loading the bundled fonts on a daemon background thread. Only one load runs at
         * a time; results from a superseded reload generation are discarded.
         */
        private void requestFontPreload() {
                final long generation;
                synchronized (fontPreloadLock) {
                        if (closed || fonts != null || preloadedFonts != null || fontPreloadRunning || System.currentTimeMillis() < nextFontLoadMillis) {
                                return;
                        }
                        fontPreloadRunning = true;
                        generation = fontPreloadGeneration;
                }
                final Thread thread = new Thread(() -> {
                        Font[] loaded = null;
                        try {
                                loaded = loadFontList();
                        } catch (Throwable t) {
                                MTR.LOGGER.error("Failed to preload dynamic text fonts", t);
                        }
                        synchronized (fontPreloadLock) {
                                if (generation == fontPreloadGeneration && loaded != null) {
                                        preloadedFonts = loaded;
                                        if (loaded.length == 0) {
                                                nextFontLoadMillis = System.currentTimeMillis() + FONT_LOAD_RETRY_DELAY_MILLIS;
                                        }
                                }
                                fontPreloadRunning = false;
                        }
                }, "MTR-FontPreload");
                thread.setDaemon(true);
                thread.start();
        }

        private Font[] loadFontList() {
                final ObjectArrayList<Font> list = new ObjectArrayList<>();
                final Font latinFont = loadBundledFont("font/noto-sans-semibold.ttf", "Noto Sans Semibold");
                if (latinFont != null) {
                        list.add(latinFont);
                }
                for (final String path : cjkFontPaths()) {
                        final Font cjkFont = loadBundledFont(path, path);
                        if (cjkFont != null) {
                                list.add(cjkFont);
                        }
                }
                return list.toArray(new Font[0]);
        }

        private boolean loadFonts(long requestEpoch) {
                Font[] loadedFonts = fonts;
                if (loadedFonts == null) {
                        final Font[] preloaded = preloadedFonts;
                        if (preloaded == null || preloaded.length == 0) {
                                if (preloaded != null) {
                                        // Last attempt failed: clear the empty marker once the retry delay
                                        // elapsed so requestFontPreload starts another attempt.
                                        if (System.currentTimeMillis() >= nextFontLoadMillis) {
                                                synchronized (fontPreloadLock) {
                                                        if (preloadedFonts == preloaded) {
                                                                preloadedFonts = null;
                                                        }
                                                }
                                        }
                                }
                                requestFontPreload();
                                return false;
                        }
                        loadedFonts = preloaded;
                }
                synchronized (this) {
                        if (closed || requestEpoch != resourceEpoch) {
                                return false;
                        }
                        if (fonts == null) {
                                fonts = loadedFonts;
                        }
                        return true;
                }
        }

        @Nullable
        private static NativeImage cropImage(@Nullable NativeImage image, int maximumSize) {
                if (image == null || image.getWidth() <= maximumSize && image.getHeight() <= maximumSize) {
                        return image;
                }
                NativeImage cropped = null;
                try {
                        cropped = new NativeImage(NativeImage.Format.RGBA, Math.min(maximumSize, image.getWidth()), Math.min(maximumSize, image.getHeight()), false);
                        for (int y = 0; y < cropped.getHeight(); y++) {
                                for (int x = 0; x < cropped.getWidth(); x++) {
                                        RouteMapGenerator.setPixel(cropped, x, y, RouteMapGenerator.getPixel(image, x, y));
                                }
                        }
                        return cropped;
                } catch (RuntimeException | Error e) {
                        if (cropped != null) {
                                cropped.close();
                        }
                        throw e;
                } finally {
                        image.close();
                }
        }

        private void registerResource(String key, long requestEpoch, @Nullable NativeImage image) {
                if (closed || requestEpoch != resourceEpoch) {
                        if (image != null) {
                                image.close();
                        }
                        releaseGenerating(key, requestEpoch);
                        return;
                }
                DynamicTexture texture = null;
                boolean registered = false;
                try {
                        if (image == null) {
                                return;
                        }
                        texture = new DynamicTexture(image);
                        final ResourceLocation identifier = ResourceLocation.fromNamespaceAndPath(MTR.MOD_ID, "id_" + MTR.randomString());
                        Minecraft.getInstance().getTextureManager().register(identifier, texture);
                        registered = true;
                        org.mtr.nativeobj.NativeTextureManager.INSTANCE.markDirty(identifier);
                        final DynamicResource oldResource = dynamicResources.put(key, new DynamicResource(identifier, texture));
                        if (oldResource != null) {
                                oldResource.remove();
                                deletedResources.put(oldResource.identifier, System.currentTimeMillis() + COOLDOWN_TIME);
                        }
                } catch (Exception e) {
                        MTR.LOGGER.error("Failed to register dynamic texture {}", key, e);
                } finally {
                        if (!registered && image != null) {
                                if (texture == null) {
                                        image.close();
                                } else {
                                        texture.close();
                                }
                        }
                        releaseGenerating(key, requestEpoch);
                }
        }

        /** Release textures and stale worker results when leaving a client session. */
        public synchronized void close() {
                closed = true;
                resourceEpoch++;
                synchronized (fontPreloadLock) {
                        fontPreloadGeneration++;
                        preloadedFonts = null;
                        fontPreloadRunning = false;
                }
                Runnable registration;
                while ((registration = resourceRegistryQueue.poll()) != null) {
                        registration.run();
                }
                dynamicResources.values().forEach(resource -> {
                        resource.remove();
                        Minecraft.getInstance().getTextureManager().release(resource.identifier);
                });
                deletedResources.keySet().forEach(identifier -> Minecraft.getInstance().getTextureManager().release(identifier));
                dynamicResources.clear();
                deletedResources.clear();
                generatingResources.clear();
        }

        /** Lazily initialised on the generation worker; includes negative glyph lookups. */
        private static final class SystemFontFallback {
                private static final Font[] FONTS = GraphicsEnvironment.getLocalGraphicsEnvironment().getAllFonts();
                /** Family names of Java's five logical (composite) fonts — never a real glyph source. */
                private static final java.util.Set<String> LOGICAL_FONT_NAMES = java.util.Set.of(Font.DIALOG, Font.DIALOG_INPUT, Font.MONOSPACED, Font.SERIF, Font.SANS_SERIF);
                private static final Font DEFAULT_FONT = Font.decode(FALLBACK_LOGICAL_FONT);
                private static final Map<Integer, Font> CACHE = new ConcurrentHashMap<>();
                private static final int MAX_CACHED_GLYPHS = 4096;

                private static Font find(int codePoint) {
                        final Font cached = CACHE.get(codePoint);
                        if (cached != null) {
                                return cached;
                        }
                        Font result = DEFAULT_FONT;
                        for (final Font candidate : FONTS) {
                                // Skip the logical (composite) fonts: canDisplay is true for every
                                // character on them, so they used to short-circuit the search and
                                // hand every uncovered code point to the platform's composite font.
                                if (!LOGICAL_FONT_NAMES.contains(candidate.getFamily()) && candidate.canDisplay(codePoint)) {
                                        result = candidate;
                                        break;
                                }
                        }
                        if (CACHE.size() < MAX_CACHED_GLYPHS) {
                                CACHE.put(codePoint, result);
                        }
                        return result;
                }
        }

        /**
         * Generated-texture handle returned by every {@code getXxx(...)} accessor.
         *
         * <p>Holds the GL {@link ResourceLocation} to bind plus the rendered pixel dimensions.
         * Instances are short-lived: a fresh one is allocated each time a texture is
         * regenerated, and {@link #remove()} cancels any in-flight scheduled renders and
         * evicts cached render-layer entries.</p>
         */
        public static class DynamicResource {

                private long expiryTime;
                private boolean needsRefresh;
                public final int width;
                public final int height;
                public final ResourceLocation identifier;

                private DynamicResource(ResourceLocation identifier, @Nullable DynamicTexture nativeImageBackedTexture) {
                        this.identifier = identifier;
                        expiryTime = System.currentTimeMillis() + COOLDOWN_TIME;
                        if (nativeImageBackedTexture != null) {
                                final NativeImage nativeImage = nativeImageBackedTexture.getPixels();
                                if (nativeImage != null) {
                                        width = nativeImage.getWidth();
                                        height = nativeImage.getHeight();
                                } else {
                                        width = 16;
                                        height = 16;
                                }
                        } else {
                                width = 16;
                                height = 16;
                        }
                }

                private void remove() {
                        MainRenderer.cancelRender(identifier);
                        MoreRenderLayers.removeFromCache(identifier);
                }
        }

        private enum DefaultRenderingColor {
                BLACK(DEFAULT_BLACK_RESOURCE),
                WHITE(DEFAULT_WHITE_RESOURCE),
                TRANSPARENT(DEFAULT_TRANSPARENT_RESOURCE);

                private final DynamicResource dynamicResource;

                DefaultRenderingColor(ResourceLocation identifier) {
                        dynamicResource = new DynamicResource(identifier, null);
                }
        }
}
