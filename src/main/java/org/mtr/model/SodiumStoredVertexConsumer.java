package org.mtr.model;

import com.mojang.blaze3d.vertex.VertexFormat;
import net.caffeinemc.mods.sodium.api.vertex.buffer.VertexBufferWriter;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

/**
 * Optional Sodium accelerated capture for {@link StoredVertexData#write}. Sodium's cube
 * mixin bypasses the per-vertex {@code VertexConsumer} calls for {@code ModelPart} cubes and
 * instead pushes the finished vertex buffer in one call; implementing its
 * {@link VertexBufferWriter} contract removes Sodium's "does not support optimized vertex
 * writing" warning and the slow fallback for Blockbench model baking.
 *
 * <p>The Sodium API renamed the push method between the 0.8 line (used on 1.21.1:
 * {@code sodium$push}) and the 0.6 line (used on 1.21.4: {@code push}). Both methods are
 * implemented without {@code @Override}, so the class compiles against either API version
 * and the interface simply picks its own abstract method at runtime.</p>
 *
 * <p>Both Sodium versions push the entity vertex format: stride 36, position at 0 (3 floats),
 * colour at 12 (4 bytes), texture at 16 (2 floats), overlay at 24, light at 28, packed
 * 3-byte normal at 32 (three signed bytes divided by 127 as in vanilla's {@code NORMAL}
 * vertex element). The decoded vertices are appended directly to the capture lists in
 * arrival order, preserving the exact vertex stream the vanilla per-vertex path produced.</p>
 */
final class SodiumStoredVertexConsumer extends StoredVertexData.StoredVertexConsumer implements VertexBufferWriter {

	private static final int VERTEX_POSITION = 0;
	private static final int VERTEX_TEXTURE = 16;
	private static final int VERTEX_NORMAL = 32;

	@SuppressWarnings("unused") // selected when compiled/running against Sodium 0.8.x (1.21.1)
	public void sodium$push(@Nullable MemoryStack stack, long ptr, int count, VertexFormat format) {
		pushVertices(ptr, count, format);
	}

	@SuppressWarnings("unused") // selected when compiled/running against Sodium 0.6.x (1.21.4)
	public void push(@Nullable MemoryStack stack, long ptr, int count, VertexFormat format) {
		pushVertices(ptr, count, format);
	}

	private void pushVertices(long ptr, int count, @Nullable VertexFormat format) {
		if (ptr == 0L || count <= 0) {
			return;
		}
		final int stride = format != null && format.getVertexSize() > 0 ? format.getVertexSize() : 36;
		for (int i = 0; i < count; i++) {
			final long base = ptr + (long) i * stride;
			final float x = MemoryUtil.memGetFloat(base + VERTEX_POSITION);
			final float y = MemoryUtil.memGetFloat(base + VERTEX_POSITION + 4);
			final float z = MemoryUtil.memGetFloat(base + VERTEX_POSITION + 8);
			final float u = MemoryUtil.memGetFloat(base + VERTEX_TEXTURE);
			final float v = MemoryUtil.memGetFloat(base + VERTEX_TEXTURE + 4);
			final int packedNormal = MemoryUtil.memGetInt(base + VERTEX_NORMAL);
			final float normalX = (byte) packedNormal / 127.0F;
			final float normalY = (byte) (packedNormal >> 8) / 127.0F;
			final float normalZ = (byte) (packedNormal >> 16) / 127.0F;
			appendCapturedVertex(x, y, z, u, v, normalX, normalY, normalZ);
		}
	}
}
