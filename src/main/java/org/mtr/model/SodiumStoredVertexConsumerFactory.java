package org.mtr.model;

/**
 * Instantiates the optional Sodium {@code VertexBufferWriter} capture consumer only when
 * Sodium's API is actually present on the runtime classpath. Reflection keeps
 * {@link StoredVertexData} (and every non-Sodium installation) free of a hard link to the
 * Sodium classes; if loading or casting fails for any reason, the plain consumer is used.
 */
final class SodiumStoredVertexConsumerFactory {

	private static final String VERTEX_BUFFER_WRITER = "net.caffeinemc.mods.sodium.api.vertex.buffer.VertexBufferWriter";
	private static final String SODIUM_CONSUMER = "org.mtr.model.SodiumStoredVertexConsumer";
	private static volatile boolean sodiumProbed;
	private static volatile boolean sodiumAvailable;
	// Type-only reference (never read/initialised): keeps the optional consumer class from
	// being stripped by the shadow plugin's unused-class minimiser despite the reflective
	// Class.forName lookup, without forcing class loading on installations without Sodium.
	@SuppressWarnings("unused")
	private SodiumStoredVertexConsumer typeAnchor;

	private SodiumStoredVertexConsumerFactory() {
	}

	static StoredVertexData.StoredVertexConsumer create() {
		if (!sodiumProbed) {
			sodiumAvailable = probeSodium();
			sodiumProbed = true;
		}
		if (sodiumAvailable) {
			try {
				return (StoredVertexData.StoredVertexConsumer) Class.forName(SODIUM_CONSUMER, true, StoredVertexData.class.getClassLoader()).getDeclaredConstructor().newInstance();
			} catch (Throwable ignored) {
				sodiumAvailable = false;
			}
		}
		return new StoredVertexData.StoredVertexConsumer();
	}

	private static boolean probeSodium() {
		try {
			Class.forName(VERTEX_BUFFER_WRITER, false, StoredVertexData.class.getClassLoader());
			return true;
		} catch (Throwable ignored) {
			return false;
		}
	}
}
