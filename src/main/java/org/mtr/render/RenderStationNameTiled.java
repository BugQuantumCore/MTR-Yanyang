package org.mtr.render;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import org.jspecify.annotations.Nullable;
import org.mtr.block.BlockStationNameBase;
import org.mtr.libraries.it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import org.mtr.block.BlockStationNameEntrance;
import org.mtr.block.IBlock;
import org.mtr.client.DynamicTextureCache;
import org.mtr.client.IDrawing;
import org.mtr.data.IGui;
import org.mtr.generated.lang.TranslationProvider;

public class RenderStationNameTiled<T extends BlockStationNameBase.BlockEntityBase> extends RenderStationNameBase<T> {

	private final boolean showLogo;
	private static final Long2ObjectOpenHashMap<CachedLengths> LENGTH_CACHE = new Long2ObjectOpenHashMap<>();
	private static final long LENGTH_CACHE_MILLIS = 1000;

	private record CachedLengths(int left, int right, long expiresAt) {
	}

	public static void clearCache() {
		LENGTH_CACHE.clear();
	}

	public RenderStationNameTiled(boolean showLogo) {
		this.showLogo = showLogo;
	}

	@Override
	protected void drawStationName(Level world, BlockPos pos, BlockState state, Direction facing, StoredMatrixTransformations storedMatrixTransformations, String stationName, int stationColor, int color, int light) {
		final int[] lengths = getLengths(world, pos);
		final int lengthLeft = lengths[0];
		final int lengthRight = lengths[1];

		final int totalLength = lengthLeft + lengthRight - 1;
		if (showLogo) {
			final int propagateProperty = IBlock.getStatePropertySafe(world, pos, BlockStationNameEntrance.STYLE);
			final float logoSize = propagateProperty % 2 == 0 ? 0.5F : 1;
			MainRenderer.scheduleRender(DynamicTextureCache.instance.getStationNameEntrance(propagateProperty < 2 || propagateProperty >= 4 ? ARGB_WHITE : ARGB_BLACK, IGui.insertTranslation(TranslationProvider.GUI_MTR_STATION_CJK, TranslationProvider.GUI_MTR_STATION, 1, stationName), totalLength / logoSize).identifier, false, QueuedRenderLayer.INTERIOR, (matrixStack, vertexConsumer, offset) -> {
				storedMatrixTransformations.transform(matrixStack, offset);
				IDrawing.drawTexture(matrixStack, vertexConsumer, -0.5F, -logoSize / 2, 1, logoSize, (float) (lengthLeft - 1) / totalLength, 0, (float) lengthLeft / totalLength, 1, facing, color, light);
				matrixStack.popPose();
			});
		} else {
			MainRenderer.scheduleRender(DynamicTextureCache.instance.getStationName(stationName, totalLength).identifier, false, QueuedRenderLayer.EXTERIOR, (matrixStack, vertexConsumer, offset) -> {
				storedMatrixTransformations.transform(matrixStack, offset);
				IDrawing.drawTexture(matrixStack, vertexConsumer, -0.5F, -0.5F, 1, 1, (float) (lengthLeft - 1) / totalLength, 0, (float) lengthLeft / totalLength, 1, facing, color, light);
				matrixStack.popPose();
			});
		}
	}

	private int[] getLengths(@Nullable Level world, BlockPos pos) {
		if (world == null) {
			return new int[]{1, 1};
		}
		final long key = pos.asLong();
		final long now = System.currentTimeMillis();
		final Direction facing = IBlock.getStatePropertySafe(world, pos, BlockStateProperties.HORIZONTAL_FACING);
		final Block thisBlock = world.getBlockState(pos).getBlock();
		final CachedLengths cached = LENGTH_CACHE.get(key);
		if (cached != null && now < cached.expiresAt() && isLengthValid(world, pos, thisBlock, facing, false, cached.left()) && isLengthValid(world, pos, thisBlock, facing, true, cached.right())) {
			return new int[]{cached.left(), cached.right()};
		}
		final int left = getLength(world, pos, thisBlock, facing, false);
		final int right = getLength(world, pos, thisBlock, facing, true);
		if (LENGTH_CACHE.size() > 512) {
			LENGTH_CACHE.clear();
		}
		LENGTH_CACHE.put(key, new CachedLengths(left, right, now + LENGTH_CACHE_MILLIS));
		return new int[]{left, right};
	}

	/**
	 * O(1) boundary check for a cached chain length: the last cell counted must still be
	 * the same block and the next cell must still be something else. Any adjacent placement
	 * or removal therefore invalidates the cache immediately instead of leaving a stale
	 * length for up to {@value #LENGTH_CACHE_MILLIS} ms.
	 */
	private static boolean isLengthValid(Level world, BlockPos pos, Block thisBlock, Direction facing, boolean lookRight, int length) {
		if (length < 1 || world.getBlockState(pos).getBlock() != thisBlock) {
			return false;
		}
		final Direction direction = lookRight ? facing.getClockWise() : facing.getCounterClockWise();
		return world.getBlockState(pos.relative(direction, length - 1)).getBlock() == thisBlock
				&& world.getBlockState(pos.relative(direction, length)).getBlock() != thisBlock;
	}

	private int getLength(Level world, BlockPos pos, Block thisBlock, Direction facing, boolean lookRight) {
		int length = 1;
		while (true) {
			final Block checkBlock = world.getBlockState(pos.relative(lookRight ? facing.getClockWise() : facing.getCounterClockWise(), length)).getBlock();
			if (checkBlock instanceof BlockStationNameBase && checkBlock == thisBlock) {
				length++;
			} else {
				break;
			}
		}

		return length;
	}
}
