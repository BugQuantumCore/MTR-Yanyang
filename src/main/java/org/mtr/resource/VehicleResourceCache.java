package org.mtr.resource;

import net.minecraft.world.phys.AABB;
import org.mtr.core.tool.ConditionalList;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectDoubleImmutablePair;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectImmutableList;
import org.jspecify.annotations.Nullable;
import org.mtr.model.BuiltVehicleModelHolder;
import org.mtr.model.NewOptimizedModel;
import org.mtr.nativeobj.NativeModel;
import org.mtr.nativeobj.NativeRuntime;

import java.util.function.Consumer;

public final class VehicleResourceCache {

	private final ObjectArrayList<BuiltVehicleModelHolder> builtModels;
	public final ObjectArrayList<BuiltVehicleModelHolder> builtBogie1Models;
	public final ObjectArrayList<BuiltVehicleModelHolder> builtBogie2Models;
	public final ObjectImmutableList<AABB> floors;
	public final ObjectImmutableList<AABB> doorways;
	/**
	 * Car-space boxes under which the weather is sheltered ({@code WEATHER_COVER} parts of the
	 * car's models) — see {@code org.mtr.client.VehicleWeatherCover}.
	 */
	public final ObjectImmutableList<AABB> weatherCoverBoxes;
	public final ObjectImmutableList<FloorWithNormalizedArea> floorsWithNormalizedArea;
	/**
	 * Car-space bounds of the body geometry of every model of the car (clamped to the
	 * vehicle's declared envelope), or {@code null} when no model has geometry. The
	 * collision hull of the car is fitted to it — see
	 * {@code RenderVehicles#registerCarCollisionBoxes}.
	 */
	@Nullable
	public final AABB bodyBounds;

	public VehicleResourceCache(
		ObjectArrayList<BuiltVehicleModelHolder> builtModels,
		ObjectArrayList<BuiltVehicleModelHolder> builtBogie1Models,
		ObjectArrayList<BuiltVehicleModelHolder> builtBogie2Models,
		ObjectImmutableList<AABB> floors,
		ObjectImmutableList<AABB> doorways,
		ObjectImmutableList<AABB> weatherCoverBoxes,
		@Nullable AABB bodyBounds
	) {
		this.builtModels = builtModels;
		this.builtBogie1Models = builtBogie1Models;
		this.builtBogie2Models = builtBogie2Models;
		this.floors = floors;
		this.doorways = doorways;
		this.weatherCoverBoxes = weatherCoverBoxes;
		this.bodyBounds = bodyBounds;

		double totalArea = 0;
		final ObjectArrayList<ObjectDoubleImmutablePair<AABB>> floorsWithArea = new ObjectArrayList<>();
		for (final AABB floor : floors) {
			final double area = floor.getXsize() * floor.getZsize();
			totalArea += area;
			floorsWithArea.add(new ObjectDoubleImmutablePair<>(floor, area));
		}

		double totalNormalizedArea = 0;
		final ObjectArrayList<FloorWithNormalizedArea> floorsWithNormalizedArea = new ObjectArrayList<>();
		if (totalArea > 0) {
			for (final ObjectDoubleImmutablePair<AABB> floorWithArea : floorsWithArea) {
				floorsWithNormalizedArea.add(new FloorWithNormalizedArea(floorWithArea.left(), totalNormalizedArea));
				totalNormalizedArea += floorWithArea.rightDouble() / totalArea;
			}
		}
		this.floorsWithNormalizedArea = new ObjectImmutableList<>(floorsWithNormalizedArea);
	}

	/**
	 * Close every GL buffer (and its light variants) and free every native mesh this cache
	 * holds. Render thread only. Called when the resource that owns these models is
	 * discarded (resource-pack-creator preview refresh): until this existed the removed
	 * vehicles' models stayed registered in the live-model registry with their VAO/VBO and
	 * in the native pool until the next full resource reload.
	 */
	public void releaseBuiltModels() {
		final ObjectArrayList<Integer> nativeModelIds = new ObjectArrayList<>();
		final Consumer<NewOptimizedModel> release = model -> {
			final NativeModel nativeModel = model.getNativeModel();
			if (nativeModel != null) {
				nativeModelIds.add(nativeModel.modelId);
			}
			model.close();
		};
		builtModels.forEach(holder -> holder.forEachModel(release));
		builtBogie1Models.forEach(holder -> holder.forEachModel(release));
		builtBogie2Models.forEach(holder -> holder.forEachModel(release));
		if (!nativeModelIds.isEmpty()) {
			NativeRuntime.freeModels(nativeModelIds);
		}
	}

	public void iterateModels(ModelConsumer modelConsumer) {
		for (int i = 0; i < builtModels.size(); i++) {
			modelConsumer.accept(i, builtModels.get(i));
		}
	}

	public static class FloorWithNormalizedArea implements ConditionalList {

		public final AABB floor;
		private final double normalizedArea;

		private FloorWithNormalizedArea(AABB floor, double normalizedArea) {
			this.floor = floor;
			this.normalizedArea = normalizedArea;
		}

		@Override
		public boolean matchesCondition(double value) {
			return value >= normalizedArea;
		}
	}

	@FunctionalInterface
	public interface ModelConsumer {
		void accept(int index, BuiltVehicleModelHolder builtVehicleModelHolder);
	}
}
