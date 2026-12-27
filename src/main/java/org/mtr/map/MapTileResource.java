package org.mtr.map;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.MapColor;
import org.jspecify.annotations.Nullable;
import org.mtr.cache.CachedFileResource;
import org.mtr.libraries.it.unimi.dsi.fastutil.bytes.ByteArrayList;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.model.NewOptimizedModel;
import org.mtr.tool.Drawing;

import java.awt.*;
import java.nio.file.Path;

public final class MapTileResource extends CachedFileResource {

	@Nullable
	private VertexBuffer vertexBuffer;

	private final Level world;
	private final MapTileProvider.MapType mapType;
	private final int chunkX;
	private final int y;
	private final int chunkZ;

	private static final int LIFESPAN = 3000;
	private static final int WATER_DEPTH_CHECK = 16;
	/**
	 * Time budget for one incremental column slice. A 256×256 tile needs 66k world
	 * queries; the map UI calls {@code getTile} once per visible tile every frame, so
	 * bounding each call to ~1.5 ms of work (at least one column, at most eight) keeps
	 * frame pacing stable on both fast and slow CPUs instead of assuming a fixed
	 * column count. The tile finishes over successive frames and is persisted once
	 * complete.
	 */
	private static final long STEP_BUDGET_NANOS = 1_500_000L;
	private static final int MAX_COLUMNS_PER_STEP = 8;

	@Nullable
	private ImageConverter pendingConverter;
	private int pendingColumn;
	private boolean generating;
	private final BlockPos.MutableBlockPos scanPos = new BlockPos.MutableBlockPos();
	private final BlockPos.MutableBlockPos waterScanPos = new BlockPos.MutableBlockPos();

	// See https://github.com/jpenilla/squaremap/blob/master/common/src/main/java/xyz/jpenilla/squaremap/common/data/BiomeColors.java
	private static final ObjectArrayList<Block> GRASS_COLOR_BLOCKS = ObjectArrayList.of(
		Blocks.GRASS_BLOCK,
		Blocks.SHORT_GRASS,
		Blocks.TALL_GRASS,
		Blocks.FERN,
		Blocks.LARGE_FERN,
		Blocks.POTTED_FERN,
		Blocks.SUGAR_CANE
	);
	private static final ObjectArrayList<Block> FOLIAGE_COLOR_BLOCKS = ObjectArrayList.of(
		Blocks.VINE,
		Blocks.OAK_LEAVES,
		Blocks.JUNGLE_LEAVES,
		Blocks.ACACIA_LEAVES,
		Blocks.DARK_OAK_LEAVES,
		Blocks.MANGROVE_LEAVES
	);

	public MapTileResource(Level world, MapTileProvider.MapType mapType, int chunkX, int y, int chunkZ, Path path) {
		super(path, LIFESPAN);
		this.world = world;
		this.mapType = mapType;
		this.chunkX = chunkX;
		this.y = y;
		this.chunkZ = chunkZ;
	}

	@Override
	protected byte @Nullable [] generate(byte @Nullable [] oldData) {
		if (pendingConverter == null) {
			pendingConverter = new ImageConverter(oldData);
			pendingColumn = 0;
		}
		final int startColumn = pendingColumn;
		final long deadline = System.nanoTime() + STEP_BUDGET_NANOS;
		while (pendingColumn < MapTileProvider.TILE_SIZE && pendingColumn - startColumn < MAX_COLUMNS_PER_STEP) {
			renderColumn(pendingConverter, pendingColumn);
			pendingColumn++;
			if (System.nanoTime() >= deadline) {
				break;
			}
		}
		if (pendingColumn < MapTileProvider.TILE_SIZE) {
			generating = true;
			return oldData;
		}
		final ImageConverter converter = pendingConverter;
		pendingConverter = null;
		pendingColumn = 0;
		generating = false;
		return converter.modified ? converter.convert() : oldData;
	}

	@Override
	protected boolean isGenerationPending() {
		return generating;
	}

	@Override
	protected long getRegenerateDelayMillis() {
		return generating ? 0L : super.getRegenerateDelayMillis();
	}

	private void renderColumn(ImageConverter imageConverter, int x) {
		Integer previousY = null;
		final int blockX = chunkX * MapTileProvider.TILE_SIZE + x;
		for (int z = -1; z < MapTileProvider.TILE_SIZE; z++) {
			final int blockZ = chunkZ * MapTileProvider.TILE_SIZE + z;

			// Only draw for loaded chunks
			if (world.getChunkSource().hasChunk(SectionPos.posToSectionCoord(blockX), SectionPos.posToSectionCoord(blockZ))) {
				// Find appropriate Y level
				final int topY = world.getHeight(Heightmap.Types.MOTION_BLOCKING, blockX, blockZ) - 1;
				final int blockY;
				if (mapType == MapTileProvider.MapType.DYNAMIC && y < topY) {
					int currentY = y;
					while (true) {
//? if >= 1.21.4 {
						final int minY = world.getMinY();
//? } else {
						/*final int minY = world.getMinBuildHeight();
//
*///? }
						if (currentY < minY || !world.isEmptyBlock(scanPos.set(blockX, currentY, blockZ))) {
							break;
						} else {
							currentY--;
						}
					}
					blockY = currentY;
				} else {
					blockY = topY;
				}

				// Shade or highlight based on the previous row's elevation
				final float elevationShadow = previousY == null ? 0 : (blockY > previousY ? 1 : (blockY < previousY ? 0.8F : 0.9F));
				previousY = blockY;

				// If there is no elevation data of the row above, don't draw
				if (elevationShadow == 0 && (z < 0 || imageConverter.hasPixel(x, z))) {
					continue;
				}

				final float newElevationShadow = elevationShadow == 0 ? 0.9F : elevationShadow;
				scanPos.set(blockX, blockY, blockZ);

				// Figure out light level
				final float lightLevel;
				if (mapType == MapTileProvider.MapType.DYNAMIC) {
					scanPos.setY(blockY + 1);
					lightLevel = (Math.max(world.getBrightness(LightLayer.BLOCK, scanPos), world.getBrightness(LightLayer.SKY, scanPos)) + 5) / 20F;
					scanPos.setY(blockY);
				} else {
					lightLevel = 1;
				}

				// Blend and draw pixel using primitive colours (no Color allocation per pixel)
				final int rgb = getBlockColorRgb(scanPos);
				final int r = Math.round(((rgb >> 16) & 0xFF) * newElevationShadow * lightLevel);
				final int g = Math.round(((rgb >> 8) & 0xFF) * newElevationShadow * lightLevel);
				final int b = Math.round((rgb & 0xFF) * newElevationShadow * lightLevel);
				imageConverter.setPixel(x, z, 0xFF000000 | (r << 16) | (g << 8) | b);
			} else {
				previousY = null;
			}
		}
	}

	@Override
	protected void dataUpdated(byte @Nullable [] data) {
		if (data == null) {
			close();
		} else {
			final boolean[] noVertices = {true};

			final VertexBuffer vertexBuffer = NewOptimizedModel.createVertexBuffer(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR, vertexConsumer -> {
				final Drawing drawing = new Drawing(vertexConsumer);
				int pixelOffsetX = 0;
				int pixelOffsetY = 0;

				for (int i = 0; i < data.length; i += 5) {
					final Color color = new Color(
						data[i + 1] & 0xFF,
						data[i + 2] & 0xFF,
						data[i + 3] & 0xFF,
						data[i] & 0xFF
					);
					int count = (data[i + 4] & 0xFF) + 1;

					while (count > 0) {
						final int length = Math.min(MapTileProvider.TILE_SIZE - pixelOffsetX, count);

						if (color.getAlpha() > 0) {
							drawing.setVerticesWH(pixelOffsetX, pixelOffsetY, length, 1).setColor(color).draw();
							noVertices[0] = false;
						}

						pixelOffsetX += length;
						count -= length;

						if (pixelOffsetX == MapTileProvider.TILE_SIZE) {
							pixelOffsetX = 0;
							pixelOffsetY++;
						}
					}
				}

				if (noVertices[0]) {
					drawing.setVertices(0, 0, 1, 1).setColor(0).draw();
				}
			});

			if (noVertices[0]) {
				vertexBuffer.close();
				close();
			} else {
				close();
				this.vertexBuffer = vertexBuffer;
			}
		}
	}

	@Override
	public void close() {
		if (vertexBuffer != null) {
			vertexBuffer.close();
			vertexBuffer = null;
		}
		pendingConverter = null;
		pendingColumn = 0;
		generating = false;
	}

	@Nullable
	public VertexBuffer getVertexBuffer() {
		return vertexBuffer;
	}

	/**
	 * Get the block colour at the specified position, taking into account grass, foliage, and water colours.
	 * For water, draw some underwater blocks as well.
	 *
	 * @param blockPos the position to get the colour (mutable scratch position)
	 * @return the packed RGB colour (no alpha)
	 */
	private int getBlockColorRgb(BlockPos.MutableBlockPos blockPos) {
		final BlockState blockState = world.getBlockState(blockPos);
		final Block block = blockState.getBlock();
		final int defaultColor = blockState.getMapColor(world, blockPos).col;
		final BiomeSpecialEffects biomeEffects = world.getBiome(blockPos).value().getSpecialEffects();

		if (GRASS_COLOR_BLOCKS.contains(block)) {
			return biomeEffects.getGrassColorOverride().orElse(defaultColor) & 0xFFFFFF;
		} else if (FOLIAGE_COLOR_BLOCKS.contains(block)) {
			return biomeEffects.getFoliageColorOverride().orElse(defaultColor) & 0xFFFFFF;
		} else if (block.defaultMapColor() == MapColor.WATER) {
			final int baseX = blockPos.getX();
			final int baseY = blockPos.getY();
			final int baseZ = blockPos.getZ();
			for (int i = 1; i < WATER_DEPTH_CHECK; i++) {
				waterScanPos.set(baseX, baseY - i, baseZ);
				if (world.getBlockState(waterScanPos).getMapColor(world, waterScanPos) != MapColor.WATER) {
					return blendColors(getBlockColorRgb(waterScanPos), WATER_DEPTH_CHECK - i, biomeEffects.getWaterColor(), i + WATER_DEPTH_CHECK);
				}
			}
			// Restore the caller's scratch position for the recursive call chain.
			blockPos.set(baseX, baseY, baseZ);
			return biomeEffects.getWaterColor() & 0xFFFFFF;
		} else {
			return defaultColor & 0xFFFFFF;
		}
	}

	private static int blendColors(int rgb1, int weight1, int rgb2, int weight2) {
		final int r1 = (rgb1 >> 16) & 0xFF;
		final int g1 = (rgb1 >> 8) & 0xFF;
		final int b1 = rgb1 & 0xFF;
		final int r2 = (rgb2 >> 16) & 0xFF;
		final int g2 = (rgb2 >> 8) & 0xFF;
		final int b2 = rgb2 & 0xFF;
		final int totalWeight = weight1 + weight2;
		return (((r1 * weight1 + r2 * weight2) / totalWeight) << 16) | (((g1 * weight1 + g2 * weight2) / totalWeight) << 8) | ((b1 * weight1 + b2 * weight2) / totalWeight);
	}

	/**
	 * Converts an image to and from a {@code byte} and {@code int} array.
	 * <br/>
	 * Images are mapped to the {@code byte} array as follows:
	 * <br/>
	 * {@code byte[a1, r1, g1, b1, count1, a2, r2, g2, b2, count2, ...]}
	 * <br/>
	 * where {@code count} is how many pixels in a row the colour stretches for.
	 */
	private static class ImageConverter {

		private boolean modified = false;
		private final int[] pixels;

		private ImageConverter(byte @Nullable [] data) {
			pixels = new int[MapTileProvider.TILE_SIZE * MapTileProvider.TILE_SIZE];
			if (data != null) {
				int pixelIndex = 0;
				for (int sourceIndex = 0; sourceIndex < data.length; sourceIndex += 5) {
					final int color = getInt(data, sourceIndex);
					for (int count = 0; count <= (data[sourceIndex + 4] & 0xFF); count++) {
						pixels[pixelIndex++] = color;
					}
				}
			}
		}

		private boolean hasPixel(int x, int y) {
			final int index = x + y * MapTileProvider.TILE_SIZE;
			return pixels[index] != 0;
		}

		private void setPixel(int x, int y, int color) {
			final int index = x + y * MapTileProvider.TILE_SIZE;
			if (color != pixels[index]) {
				pixels[index] = color;
				modified = true;
			}
		}

		private byte[] convert() {
			final ByteArrayList byteArrayList = new ByteArrayList();
			writeImage(pixels, (color, count) -> {
				writeInt(byteArrayList, color);
				byteArrayList.add((byte) count);
			});
			return byteArrayList.toByteArray();
		}
	}
}
