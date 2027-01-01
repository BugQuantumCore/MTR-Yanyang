package org.mtr.client;

/**
 * Bit-exact helpers for Minecraft's packed lightmap value ({@code LightTexture.pack(block, sky)}).
 *
 * <p>In Minecraft 1.21.1 and 1.21.4, {@code LightTexture.pack(blockLight, skyLight)} is
 * {@code blockLight << 4 | skyLight << 20}: the <b>block</b> light nibble lives in bits 4-7
 * (the low 16-bit half) and the <b>sky</b> light nibble lives in bits 20-23 (the high 16-bit
 * half). {@code LightTexture.block(packed)} reads {@code (packed >> 4) & 0xF} and
 * {@code LightTexture.sky(packed)} reads {@code (packed >> 20) & 0xF}; the entity vertex
 * attribute {@code UV2} receives {@code x = block * 16} and {@code y = sky * 16}, which is
 * why Beryl's entity/block vertex shaders derive their ambient/sun gate from {@code UV2.y}
 * and their additive warm emission from {@code UV2.x}.</p>
 *
 * <p>All the Beryl compatibility adjustments operate on these two nibbles. Keeping the bit
 * arithmetic here (free of Minecraft and Beryl class loads) makes the encoding directly
 * testable against {@code LightTexture.pack/block/sky}; an inverted nibble order here would
 * cap the wrong component while leaving the emissive one at 15, which is exactly the
 * long-standing "rails / models glow or lose their colour under VulkanMod+Beryl" defect.</p>
 */
final class BerylLight {

	/** Block-light nibble mask: bits 4-7 of the packed lightmap int. */
	private static final int BLOCK_MASK = 0xF << 4;
	/** Sky-light nibble mask: bits 20-23 of the packed lightmap int. */
	private static final int SKY_MASK = 0xF << 20;

	/** Block-light ceiling for MTR-rendered humanoids (AI passengers and riding players). */
	static final int HUMANOID_BLOCK_LIGHT_CAP = 4;
	/** Block-light ceiling for brush overlays (rail previews, arrows, signal lines, markers, text). */
	static final int OVERLAY_BLOCK_LIGHT_CAP = 8;
	/** Sky-light ceiling for brush overlays: keeps Beryl's GGX sun gate closed at day. */
	static final int OVERLAY_SKY_LIGHT_CAP = 11;
	/** Block-light component baked into EXTERIOR static models while Beryl drives the frame. */
	static final int STATIC_EXTERIOR_BLOCK_LIGHT = 4;

	private BerylLight() {
	}

	/** @return the block-light nibble (0-15) of a packed lightmap value, matching {@code LightTexture.block} */
	static int block(int packedLight) {
		return packedLight >> 4 & 0xF;
	}

	/** @return the sky-light nibble (0-15) of a packed lightmap value, matching {@code LightTexture.sky} */
	static int sky(int packedLight) {
		return packedLight >> 20 & 0xF;
	}

	/** @return the packed lightmap value for the given block and sky nibbles, matching {@code LightTexture.pack} */
	static int pack(int blockLight, int skyLight) {
		return (blockLight & 0xF) << 4 | (skyLight & 0xF) << 20;
	}

	/**
	 * Caps only the block-light nibble, preserving the sky nibble and every other bit.
	 * Values whose block light is already at or below {@code blockCap} pass through unchanged.
	 */
	static int capBlockLight(int packedLight, int blockCap) {
		if (block(packedLight) <= blockCap) {
			return packedLight;
		}
		return packedLight & ~BLOCK_MASK | (blockCap & 0xF) << 4;
	}

	/**
	 * Clamps both lightmap nibbles independently, preserving every other bit: the block nibble
	 * is capped to {@code blockCap} and the sky nibble to {@code skyCap}.
	 */
	static int clampLight(int packedLight, int blockCap, int skyCap) {
		final int block = Math.min(block(packedLight), blockCap);
		final int sky = Math.min(sky(packedLight), skyCap);
		return packedLight & ~(BLOCK_MASK | SKY_MASK) | (block & 0xF) << 4 | (sky & 0xF) << 20;
	}

	/**
	 * @return the lightmap baked into EXTERIOR static models under Beryl: a restrained block
	 *         component for a faint lamp-lit warmth plus full sky light so Beryl's ambient,
	 *         GGX sun/shadow and fog terms stay fully functional.
	 */
	static int staticExteriorLight() {
		return pack(STATIC_EXTERIOR_BLOCK_LIGHT, 15);
	}
}
