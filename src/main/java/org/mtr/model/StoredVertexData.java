package org.mtr.model;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.texture.OverlayTexture;
import org.joml.Vector2f;
import org.joml.Vector3f;
import org.mtr.data.IGui;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;

import java.awt.*;

public record StoredVertexData(
	float x, float y, float z,
	Color color,
	float u, float v,
	float normalX, float normalY, float normalZ
) {

	public StoredVertexData modify(double translateX, double translateY, double translateZ, boolean flip) {
		final int multiplier = flip ? -1 : 1;
		return new StoredVertexData(
			x * multiplier + (float) translateX, y + (float) translateY, z * multiplier + (float) translateZ,
			color,
			u, v,
			normalX * multiplier, normalY, normalZ * multiplier
		);
	}

	/**
	 * Captures a baked {@link ModelPart}'s vertices with the plain vertex consumer.
	 *
	 * <p>This runs on the model-loader worker threads (several {@link ModelPart#render}
	 * calls may execute concurrently). It deliberately does <b>not</b> expose Sodium's
	 * {@code VertexBufferWriter} fast path: Sodium's optimized entity-cube path
	 * ({@code CubeMixin} / {@code EntityRenderer#renderCuboid}) stages vertices in
	 * <b>static shared scratch arrays</b> ({@code CUBE_VERTEX_XY} / {@code CUBE_VERTEX_ZW}),
	 * which Sodium only ever touches on the single render thread. Handing the capture
	 * consumer to that path from concurrent loader workers raced on those arrays and
	 * corrupted positions, producing the misaligned, stretched train model faces reported
	 * under Sodium. It also coupled the capture to Sodium's 36-byte EntityVertex layout
	 * across Sodium versions. The vanilla per-vertex path is local to each call, matches
	 * every renderer, and is a one-time model-load cost; correctness wins.</p>
	 */
	public static void write(ModelPart modelPart, ObjectArrayList<StoredVertexData> storedVertexDataList) {
		final StoredVertexConsumer storedVertexConsumer = new StoredVertexConsumer();
		modelPart.render(new PoseStack(), storedVertexConsumer, IGui.MAX_LIGHT_INTERIOR, OverlayTexture.NO_OVERLAY);
		for (int i = 0; i < storedVertexConsumer.vertexEntries.size(); i++) {
			storedVertexDataList.add(new StoredVertexData(
				storedVertexConsumer.vertexEntries.get(i).x,
				-storedVertexConsumer.vertexEntries.get(i).y,
				-storedVertexConsumer.vertexEntries.get(i).z,
				new Color(0xFF, 0xFF, 0xFF, 0xFF),
				storedVertexConsumer.textureEntries.get(i).x,
				storedVertexConsumer.textureEntries.get(i).y,
				storedVertexConsumer.normalEntries.get(i).x,
				-storedVertexConsumer.normalEntries.get(i).y,
				-storedVertexConsumer.normalEntries.get(i).z
			));
		}
	}

	public static void apply(ObjectArrayList<StoredVertexData> storedVertexDataList, VertexConsumer vertexConsumer, int bakedLight) {
		storedVertexDataList.forEach(storedVertexData -> vertexConsumer.addVertex(
			storedVertexData.x,
			storedVertexData.y,
			storedVertexData.z,
			storedVertexData.color.getRGB(),
			storedVertexData.u,
			storedVertexData.v,
			OverlayTexture.NO_OVERLAY,
			// The baked lightmap coordinate is chosen per render stage by the caller
			// (NewOptimizedModelGroup#build → VulkanCompat#staticModelBakedLight):
			// full-brightness stages keep the full-bright constant — their warm glow
			// under Beryl's squared-emission shader is the feature — while EXTERIOR
			// meshes get the Beryl-safe pack(4, 15) and never bloom like the yanyang.8
			// swapped-halves regression did.
			bakedLight,
			storedVertexData.normalX,
			storedVertexData.normalY,
			storedVertexData.normalZ
		));
	}

	/** Per-call capture consumer used by {@link StoredVertexData#write}; no shared state. */
	private static final class StoredVertexConsumer implements VertexConsumer {

		final ObjectArrayList<Vector3f> vertexEntries = new ObjectArrayList<>();
		final ObjectArrayList<Vector2f> textureEntries = new ObjectArrayList<>();
		final ObjectArrayList<Vector3f> normalEntries = new ObjectArrayList<>();

		@Override
		public VertexConsumer addVertex(float x, float y, float z) {
			vertexEntries.add(new Vector3f(x, y, z));
			return this;
		}

		@Override
		public VertexConsumer setColor(int red, int green, int blue, int alpha) {
			return this;
		}

		@Override
		public VertexConsumer setUv(float u, float v) {
			textureEntries.add(new Vector2f(u, v));
			return this;
		}

		@Override
		public VertexConsumer setUv1(int u, int v) {
			return this;
		}

		@Override
		public VertexConsumer setUv2(int u, int v) {
			return this;
		}

		@Override
		public VertexConsumer setNormal(float x, float y, float z) {
			normalEntries.add(new Vector3f(x, y, z));
			return this;
		}
	}
}
