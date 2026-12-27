package org.mtr.model;

import com.mojang.blaze3d.vertex.VertexConsumer;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * Capture consumer used by {@link StoredVertexData#write}. On installations with Sodium
 * present, it returns a dynamic proxy implementing both Minecraft's {@code VertexConsumer}
 * and Sodium's {@code VertexBufferWriter} (looked up by name so there is no compile-time
 * Sodium dependency and no {@code NoClassDefFoundError} without Sodium). This satisfies
 * Sodium's {@code CubeMixin} optimized cube path: instead of logging "does not support
 * optimized vertex writing" and falling back to per-vertex calls, Sodium pushes the finished
 * entity-format vertex buffer and the proxy decodes it into the same capture lists.
 *
 * <p>The Sodium API method was renamed between the 0.8 line used on 1.21.1
 * ({@code sodium$push}) and the 0.6 line used on 1.21.4 ({@code push}); the handler accepts
 * both names without referencing either in bytecode. The buffer layout is Sodium's
 * {@code EntityVertex.FORMAT} (stride 36): position floats at 0/4/8, texture floats at
 * 16/20, packed 3-byte signed normal at 32 (divided by 127, matching vanilla NORMAL).</p>
 */
final class StoredVertexCapture {

	private static final String VERTEX_BUFFER_WRITER = "net.caffeinemc.mods.sodium.api.vertex.buffer.VertexBufferWriter";

	private final VertexConsumer consumer;
	private final StoredVertexData.StoredVertexConsumer sink;

	private StoredVertexCapture(VertexConsumer consumer, StoredVertexData.StoredVertexConsumer sink) {
		this.consumer = consumer;
		this.sink = sink;
	}

	static StoredVertexCapture create() {
		final StoredVertexData.StoredVertexConsumer sink = new StoredVertexData.StoredVertexConsumer();
		try {
			final Class<?> writerInterface = Class.forName(VERTEX_BUFFER_WRITER, false, StoredVertexData.class.getClassLoader());
			final ClassLoader loader = writerInterface.getClassLoader() == null ? StoredVertexData.class.getClassLoader() : writerInterface.getClassLoader();
			final InvocationHandler handler = new Handler(sink);
			final VertexConsumer proxy = (VertexConsumer) Proxy.newProxyInstance(loader, new Class<?>[]{VertexConsumer.class, writerInterface}, handler);
			return new StoredVertexCapture(proxy, sink);
		} catch (Throwable ignored) {
			// Sodium not installed (or an incompatible API): plain capture consumer.
			return new StoredVertexCapture(sink, sink);
		}
	}

	VertexConsumer consumer() {
		return consumer;
	}

	StoredVertexData.StoredVertexConsumer sink() {
		return sink;
	}

	private static final class Handler implements InvocationHandler {
		private final StoredVertexData.StoredVertexConsumer sink;

		private Handler(StoredVertexData.StoredVertexConsumer sink) {
			this.sink = sink;
		}

		@Override
		public Object invoke(Object proxy, Method method, @Nullable Object @Nullable [] args) throws Throwable {
			final String name = method.getName();
			if (("sodium$push".equals(name) || "push".equals(name)) && args != null && args.length >= 4) {
				handlePush(args, sink);
				return null;
			}
			if ("sodium$canUseIntrinsics".equals(name) || "canUseIntrinsics".equals(name)) {
				return Boolean.TRUE;
			}
			if ("equals".equals(name)) {
				return proxy == (args == null || args.length == 0 ? null : args[0]);
			}
			if ("hashCode".equals(name)) {
				return System.identityHashCode(proxy);
			}
			if ("toString".equals(name)) {
				return "MTRStoredVertexCapture";
			}
			try {
				final Method target = StoredVertexData.StoredVertexConsumer.class.getMethod(name, method.getParameterTypes());
				final Object result = target.invoke(sink, args);
				return result == sink ? proxy : result;
			} catch (NoSuchMethodException e) {
				// Default VertexConsumer helper method (e.g. setLight): invoke the interface default.
				if (method.isDefault()) {
					return InvocationHandler.invokeDefault(proxy, method, args == null ? new Object[0] : args);
				}
				return method.getReturnType().isInstance(proxy) ? proxy : null;
			} catch (InvocationTargetException e) {
				throw e.getCause() == null ? e : e.getCause();
			}
		}

		private static void handlePush(Object[] args, StoredVertexData.StoredVertexConsumer sink) {
			long ptr = 0L;
			int count = 0;
			Object format = null;
			for (final Object arg : args) {
				if (arg instanceof Long value && ptr == 0L) {
					ptr = value;
				} else if (arg instanceof Integer value && count == 0) {
					count = value;
				} else if (arg instanceof com.mojang.blaze3d.vertex.VertexFormat value) {
					format = value;
				}
			}
			if (ptr == 0L || count <= 0) {
				return;
			}
			int stride = 36;
			if (format instanceof com.mojang.blaze3d.vertex.VertexFormat vertexFormat && vertexFormat.getVertexSize() > 0) {
				stride = vertexFormat.getVertexSize();
			}
			for (int i = 0; i < count; i++) {
				final long base = ptr + (long) i * stride;
				final float x = MemoryUtil.memGetFloat(base);
				final float y = MemoryUtil.memGetFloat(base + 4);
				final float z = MemoryUtil.memGetFloat(base + 8);
				final float u = MemoryUtil.memGetFloat(base + 16);
				final float v = MemoryUtil.memGetFloat(base + 20);
				final int packedNormal = MemoryUtil.memGetInt(base + 32);
				final float normalX = (byte) packedNormal / 127.0F;
				final float normalY = (byte) (packedNormal >> 8) / 127.0F;
				final float normalZ = (byte) (packedNormal >> 16) / 127.0F;
				sink.appendCapturedVertex(x, y, z, u, v, normalX, normalY, normalZ);
			}
		}
	}
}
