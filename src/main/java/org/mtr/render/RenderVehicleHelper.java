package org.mtr.render;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.mtr.block.BlockPSDAPGDoorBase;
import org.mtr.block.PlatformHelper;
import org.mtr.client.IDrawing;
import org.mtr.core.tool.Utilities;
import org.mtr.core.tool.Vector;
import org.mtr.registry.Items;

import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2ObjectLinkedOpenHashMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;

import java.util.function.Consumer;

public class RenderVehicleHelper {

	public static final float HALF_PLAYER_WIDTH = 0.3F;
	private static final int CHECK_DOOR_RADIUS_XZ = 1;
	private static final int CHECK_DOOR_RADIUS_Y = 2;
	private static final double RIDE_STEP_THRESHOLD = 0.75;
	/**
	 * Vertical bounds of the "sheltered" band of a {@code WEATHER_COVER} box relative to the
	 * queried position's feet: the cover's underside must be at least this far above them ...
	 */
	private static final double WEATHER_COVER_MIN_Y_OFFSET = 0.5;
	private static final double WEATHER_COVER_HEAD_Y_OFFSET = 1.5;
	/**
	 * Memoised doorway scans for {@link #checkAndOpenNearbyDoors}. The scan walks ~45 block
	 * states per doorway (platform blocks, unlocked PSD/APG doors) and used to run for every
	 * doorway of every stopped car on every frame: a train waiting at a platform with its
	 * doors open repeats a bit-identical scan tens of times per frame, and a busy terminal
	 * with several trains in view made that tens of thousands of block lookups per frame.
	 * The scan is a pure function of the doorway box and the car pose (both bit-stable while
	 * a vehicle stands still), so the result is cached per exact input and refreshed at most
	 * every {@value #DOOR_SCAN_TTL_MILLIS} ms to pick up world edits and door lock changes.
	 * The door value itself is still pushed to every cached door block entity on every frame:
	 * platform doors close themselves shortly after their last refresh.
	 */
	private static final Object2ObjectLinkedOpenHashMap<DoorScanKey, DoorScan> DOOR_SCAN_CACHE = new Object2ObjectLinkedOpenHashMap<>();
	private static final long DOOR_SCAN_TTL_MILLIS = 500;
	private static final int DOOR_SCAN_CACHE_LIMIT = 4096;

	/**
	 * Value-typed scan key. The old key held the {@link AABB} instance: AABB overrides equals
	 * but not hashCode, so the identity hash of the freshly allocated per-frame doorway boxes
	 * never matched the cached entry and the ~45-block scan re-ran every frame. Primitive
	 * bounds give the record stable equals/hashCode.
	 */
	private record DoorScanKey(double minX, double minY, double minZ, double maxX, double maxY, double maxZ, double x, double y, double z, double yaw, double pitch, double roll) {
	}

	private record DoorScan(boolean canOpen, ObjectArrayList<BlockPos> doorPositions, long expiryTime) {
	}

	/**
	 * Checks whether the doorway is near platform blocks, unlocked PSDs, or unlocked APGs.
	 * If a callback is provided, it is invoked for each matching door block entity (e.g. to set the door value).
	 *
	 * @param doorway                  the doorway bounding box in local vehicle coordinates
	 * @param positionAndRotation      the vehicle's absolute position and rotation
	 * @param doorBlockEntityCallback  optional callback invoked for each matching door block entity
	 * @return whether the doorway is close to platform blocks, unlocked platform screen doors, or unlocked automatic platform gates
	 */
	public static boolean canOpenDoors(AABB doorway, PositionAndRotation positionAndRotation, @Nullable Consumer<BlockPSDAPGDoorBase.BlockEntityBase> doorBlockEntityCallback) {
		final Minecraft minecraftClient = Minecraft.getInstance();
		final ClientLevel clientWorld = minecraftClient.level;
		if (clientWorld == null) {
			return false;
		}

		// Render-distance gate, cheapest check first: the scan below walks a ~100-block box
		// per doorway per car per frame while a vehicle is stopped, but a car beyond the
		// render distance — and the platform doors it would refresh — can't be seen. This
		// deliberately uses the plain orthogonal distance (no behind-camera test, unlike
		// CullingHelper.getDistanceFromCamera): door state must keep updating for every
		// in-range car whether or not it is on screen, and door block entities close
		// themselves shortly after their last refresh (BlockPSDAPGDoorBase.tick), so
		// skipping the scan never leaves a door stuck open.
		final Vector vehiclePosition = positionAndRotation.position;
		final Vec3 cameraPosition = minecraftClient.gameRenderer.getMainCamera().getPosition();
		final double renderDistance = minecraftClient.levelRenderer.getLastViewDistance() * 16;
		if (Math.abs(vehiclePosition.x() - cameraPosition.x) + Math.abs(vehiclePosition.y() - cameraPosition.y) + Math.abs(vehiclePosition.z() - cameraPosition.z) > renderDistance) {
			return false;
		}

		final Vec3 doorwayPosition1 = positionAndRotation.transformForwards(new Vec3(doorway.minX, doorway.maxY, doorway.minZ), Vec3::xRot, Vec3::yRot, Vec3::zRot, Vec3::add);
		final Vec3 doorwayPosition2 = positionAndRotation.transformForwards(new Vec3(doorway.maxX, doorway.maxY, doorway.minZ), Vec3::xRot, Vec3::yRot, Vec3::zRot, Vec3::add);
		final Vec3 doorwayPosition3 = positionAndRotation.transformForwards(new Vec3(doorway.maxX, doorway.maxY, doorway.maxZ), Vec3::xRot, Vec3::yRot, Vec3::zRot, Vec3::add);
		final Vec3 doorwayPosition4 = positionAndRotation.transformForwards(new Vec3(doorway.minX, doorway.maxY, doorway.maxZ), Vec3::xRot, Vec3::yRot, Vec3::zRot, Vec3::add);
		final double minX = Math.min(Math.min(doorwayPosition1.x, doorwayPosition2.x), Math.min(doorwayPosition3.x, doorwayPosition4.x));
		final double maxX = Math.max(Math.max(doorwayPosition1.x, doorwayPosition2.x), Math.max(doorwayPosition3.x, doorwayPosition4.x));
		final double minY = Math.min(Math.min(doorwayPosition1.y, doorwayPosition2.y), Math.min(doorwayPosition3.y, doorwayPosition4.y));
		final double maxY = Math.max(Math.max(doorwayPosition1.y, doorwayPosition2.y), Math.max(doorwayPosition3.y, doorwayPosition4.y));
		final double minZ = Math.min(Math.min(doorwayPosition1.z, doorwayPosition2.z), Math.min(doorwayPosition3.z, doorwayPosition4.z));
		final double maxZ = Math.max(Math.max(doorwayPosition1.z, doorwayPosition2.z), Math.max(doorwayPosition3.z, doorwayPosition4.z));
		boolean canOpenDoors = false;

		for (double checkX = minX - CHECK_DOOR_RADIUS_XZ; checkX <= maxX + CHECK_DOOR_RADIUS_XZ; checkX++) {
			for (double checkY = minY - CHECK_DOOR_RADIUS_Y; checkY <= maxY + CHECK_DOOR_RADIUS_Y; checkY++) {
				for (double checkZ = minZ - CHECK_DOOR_RADIUS_XZ; checkZ <= maxZ + CHECK_DOOR_RADIUS_XZ; checkZ++) {
					final BlockPos checkPos = BlockPos.containing(checkX, checkY, checkZ);
					final BlockState blockState = clientWorld.getBlockState(checkPos);
					final Block block = blockState.getBlock();
					if (block instanceof PlatformHelper) {
						canOpenDoors = true;
					} else if (block instanceof BlockPSDAPGDoorBase && blockState.getValue(BlockPSDAPGDoorBase.UNLOCKED)) {
						canOpenDoors = true;
						if (doorBlockEntityCallback == null) {
							break;
						}

						final BlockEntity blockEntity = clientWorld.getBlockEntity(checkPos);
						if (blockEntity instanceof BlockPSDAPGDoorBase.BlockEntityBase doorBlockEntity) {
							doorBlockEntityCallback.accept(doorBlockEntity);
						}
					}
				}
			}
		}

		return canOpenDoors;
	}

	/**
	 * Attempts to open platform doors nearby the doorway by the given doorValue.
	 *
	 * @return whether the doorway is close to platform blocks, unlocked platform screen doors, or unlocked automatic platform gates
	 */
	public static boolean checkAndOpenNearbyDoors(AABB doorway, PositionAndRotation positionAndRotation, double doorValue) {
		final ClientLevel clientWorld = Minecraft.getInstance().level;
		if (clientWorld == null) {
			return false;
		}

		final DoorScanKey key = new DoorScanKey(doorway.minX, doorway.minY, doorway.minZ, doorway.maxX, doorway.maxY, doorway.maxZ, positionAndRotation.position.x(), positionAndRotation.position.y(), positionAndRotation.position.z(), positionAndRotation.yaw, positionAndRotation.pitch, positionAndRotation.roll);
		final long currentTimeMillis = System.currentTimeMillis();
		DoorScan doorScan = DOOR_SCAN_CACHE.getAndMoveToFirst(key);
		if (doorScan == null || currentTimeMillis >= doorScan.expiryTime()) {
			final ObjectArrayList<BlockPos> doorPositions = new ObjectArrayList<>();
			final boolean canOpen = canOpenDoors(doorway, positionAndRotation, blockEntity -> doorPositions.add(blockEntity.getBlockPos()));
			doorScan = new DoorScan(canOpen, doorPositions, currentTimeMillis + DOOR_SCAN_TTL_MILLIS);
			DOOR_SCAN_CACHE.putAndMoveToFirst(key, doorScan);
			while (DOOR_SCAN_CACHE.size() > DOOR_SCAN_CACHE_LIMIT) {
				DOOR_SCAN_CACHE.removeLast();
			}
		}

		// Refresh every door found by the scan, hit or miss: a platform door closes itself
		// shortly after its last refresh, so the value must keep flowing every frame. A door
		// removed in the meantime simply fails the block entity lookup until the next scan.
		for (int i = 0; i < doorScan.doorPositions().size(); i++) {
			if (clientWorld.getBlockEntity(doorScan.doorPositions().get(i)) instanceof BlockPSDAPGDoorBase.BlockEntityBase doorBlockEntity) {
				doorBlockEntity.setDoorValue(doorValue);
			}
		}
		return doorScan.canOpen();
	}

	public static double getDoorBlockedAmount(AABB doorway, double playerX, double playerY, double playerZ) {
		if (playerX > doorway.minX - HALF_PLAYER_WIDTH && playerX < doorway.maxX + HALF_PLAYER_WIDTH && Utilities.isBetween(playerY, doorway.minY, doorway.maxY) && playerZ > doorway.minZ - HALF_PLAYER_WIDTH && playerZ < doorway.maxZ + HALF_PLAYER_WIDTH) {
			final double halfWidth = (doorway.maxZ - doorway.minZ) / 2;
			final double distance = Math.min(playerZ - HALF_PLAYER_WIDTH - doorway.minZ, doorway.maxZ - HALF_PLAYER_WIDTH - playerZ);
			return Math.clamp((halfWidth - distance) / halfWidth, 0, 1);
		} else {
			return 0;
		}
	}

	public static void renderFloorOrDoorway(AABB floorOrDoorway, int color, Vec3 playerPosition, PositionAndRotation positionAndRotation, boolean useOffset) {
		final LocalPlayer clientPlayerEntity = Minecraft.getInstance().player;
		if (clientPlayerEntity != null && clientPlayerEntity.isHolding(Items.BRUSH.get())) {
			final int newColor = boxContains(floorOrDoorway,
				playerPosition.x - HALF_PLAYER_WIDTH,
				playerPosition.y,
				playerPosition.z - HALF_PLAYER_WIDTH
			) || boxContains(floorOrDoorway,
				playerPosition.x + HALF_PLAYER_WIDTH,
				playerPosition.y,
				playerPosition.z - HALF_PLAYER_WIDTH
			) || boxContains(floorOrDoorway,
				playerPosition.x + HALF_PLAYER_WIDTH,
				playerPosition.y,
				playerPosition.z + HALF_PLAYER_WIDTH
			) || boxContains(floorOrDoorway,
				playerPosition.x - HALF_PLAYER_WIDTH,
				playerPosition.y,
				playerPosition.z + HALF_PLAYER_WIDTH
			) ? 0xFF00FF00 : color;
			renderBoxPlane(floorOrDoorway, floorOrDoorway.maxY, newColor, positionAndRotation, useOffset);
		}
	}

	/**
	 * Brush-in-hand visualisation of a {@code WEATHER_COVER} box: its underside is outlined in
	 * cyan, turning green while the player stands under it.
	 */
	public static void renderWeatherCover(AABB weatherCoverBox, Vec3 playerPosition, PositionAndRotation positionAndRotation, boolean useOffset) {
		final LocalPlayer clientPlayerEntity = Minecraft.getInstance().player;
		if (clientPlayerEntity != null && clientPlayerEntity.isHolding(Items.BRUSH.get())) {
			final int color = isBelowWeatherCover(weatherCoverBox, playerPosition.x, playerPosition.y, playerPosition.z) ? 0xFF00FF00 : 0xFF00FFFF;
			renderBoxPlane(weatherCoverBox, weatherCoverBox.minY, color, positionAndRotation, useOffset);
		}
	}

	/**
	 * @return whether a position (feet level {@code y}) in car space stands under a weather
	 *         cover box: within its X/Z footprint (with half a player width of slack) and with
	 *         the cover's underside above the feet and its top above the head
	 */
	public static boolean isBelowWeatherCover(AABB weatherCoverBox, double playerX, double playerY, double playerZ) {
		return playerX + HALF_PLAYER_WIDTH >= weatherCoverBox.minX
			&& playerX - HALF_PLAYER_WIDTH <= weatherCoverBox.maxX
			&& playerZ + HALF_PLAYER_WIDTH >= weatherCoverBox.minZ
			&& playerZ - HALF_PLAYER_WIDTH <= weatherCoverBox.maxZ
			&& weatherCoverBox.minY >= playerY + WEATHER_COVER_MIN_Y_OFFSET
			&& weatherCoverBox.maxY >= playerY + WEATHER_COVER_HEAD_Y_OFFSET;
	}

	private static void renderBoxPlane(AABB box, double y, int color, PositionAndRotation positionAndRotation, boolean useOffset) {
		final Vec3 corner1 = positionAndRotation.transformForwards(new Vec3(box.minX, y, box.minZ), Vec3::xRot, Vec3::yRot, Vec3::zRot, Vec3::add);
		final Vec3 corner2 = positionAndRotation.transformForwards(new Vec3(box.maxX, y, box.minZ), Vec3::xRot, Vec3::yRot, Vec3::zRot, Vec3::add);
		final Vec3 corner3 = positionAndRotation.transformForwards(new Vec3(box.maxX, y, box.maxZ), Vec3::xRot, Vec3::yRot, Vec3::zRot, Vec3::add);
		final Vec3 corner4 = positionAndRotation.transformForwards(new Vec3(box.minX, y, box.maxZ), Vec3::xRot, Vec3::yRot, Vec3::zRot, Vec3::add);
		MainRenderer.scheduleRender(QueuedRenderLayer.LINES, (matrixStack, vertexConsumer, offset) -> {
			drawLine(matrixStack, vertexConsumer, corner1, corner2, useOffset ? offset : Vec3.ZERO, color);
			drawLine(matrixStack, vertexConsumer, corner2, corner3, useOffset ? offset : Vec3.ZERO, color);
			drawLine(matrixStack, vertexConsumer, corner3, corner4, useOffset ? offset : Vec3.ZERO, color);
			drawLine(matrixStack, vertexConsumer, corner4, corner1, useOffset ? offset : Vec3.ZERO, color);
		});
	}

	public static boolean boxContains(AABB box, double x, double y, double z) {
		return Utilities.isBetween(
			x,
			box.minX,
			box.maxX
		) && Utilities.isBetween(
			y,
			box.minY,
			box.maxY,
			RIDE_STEP_THRESHOLD
		) && Utilities.isBetween(
			z,
			box.minZ,
			box.maxZ
		);
	}

	private static void drawLine(PoseStack matrixStack, VertexConsumer vertexConsumer, Vec3 corner1, Vec3 corner2, Vec3 offset, int color) {
		IDrawing.drawLineInWorld(
			matrixStack, vertexConsumer,
			(float) (corner1.x - offset.x), (float) (corner1.y - offset.y), (float) (corner1.z - offset.z),
			(float) (corner2.x - offset.x), (float) (corner2.y - offset.y), (float) (corner2.z - offset.z),
			color
		);
	}
}
