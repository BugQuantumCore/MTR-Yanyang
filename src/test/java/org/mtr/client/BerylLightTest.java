package org.mtr.client;

import net.minecraft.client.renderer.LightTexture;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class BerylLightTest {

	@Test
	void encodingMatchesMinecraftLightTextureForEveryNibblePair() {
		for (int block = 0; block <= 15; block++) {
			for (int sky = 0; sky <= 15; sky++) {
				final int vanilla = LightTexture.pack(block, sky);
				final int helper = BerylLight.pack(block, sky);
				assertEquals(vanilla, helper, "pack(" + block + ", " + sky + ")");
				assertEquals(block, BerylLight.block(vanilla), "block of pack(" + block + ", " + sky + ")");
				assertEquals(sky, BerylLight.sky(vanilla), "sky of pack(" + block + ", " + sky + ")");
				assertEquals(LightTexture.block(vanilla), BerylLight.block(vanilla));
				assertEquals(LightTexture.sky(vanilla), BerylLight.sky(vanilla));
			}
		}
	}

	@Test
	void canonicalConstantsDecodeAsDocumented() {
		// LightTexture.FULL_BRIGHT = pack(15, 15).
		assertEquals(0xF000F0, LightTexture.pack(15, 15));
		// Block light is the low nibble (bits 4-7); sky light is the high nibble (bits 20-23).
		assertEquals(0xF0, LightTexture.pack(15, 0));
		assertEquals(0xF00000, LightTexture.pack(0, 15));
		assertEquals(3, BerylLight.block(0xB00030));
		assertEquals(11, BerylLight.sky(0xB00030));
	}

	@Test
	void blockCapClampsOnlyBlockNibbleAndPreservesSkyAndOtherBits() {
		for (int block = 0; block <= 15; block++) {
			for (int sky = 0; sky <= 15; sky++) {
				final int packed = LightTexture.pack(block, sky);
				final int capped = BerylLight.capBlockLight(packed, 4);
				assertEquals(Math.min(block, 4), BerylLight.block(capped), "block " + block + "/" + sky);
				assertEquals(sky, BerylLight.sky(capped), "sky must survive " + block + "/" + sky);
			}
		}
		// A packed value that has block <= cap must pass through bit-for-bit.
		assertEquals(0xB00030, BerylLight.capBlockLight(0xB00030, 4));
		// Full bright platform light: block 15 -> 4, sky stays 15.
		assertEquals(LightTexture.pack(4, 15), BerylLight.capBlockLight(LightTexture.FULL_BRIGHT, 4));
		// Bits outside the two lightmap nibbles are preserved untouched.
		final int unrelatedBits = 0x000F0F0A;
		assertEquals(LightTexture.pack(4, 15) | unrelatedBits, BerylLight.capBlockLight(LightTexture.FULL_BRIGHT | unrelatedBits, 4));
	}

	@Test
	void overlayClampCapsBlockAtEightAndSkyAtEleven() {
		for (int block = 0; block <= 15; block++) {
			for (int sky = 0; sky <= 15; sky++) {
				final int packed = LightTexture.pack(block, sky);
				final int clamped = BerylLight.clampLight(packed, 8, 11);
				assertEquals(Math.min(block, 8), BerylLight.block(clamped), "block " + block + "/" + sky);
				assertEquals(Math.min(sky, 11), BerylLight.sky(clamped), "sky " + block + "/" + sky);
			}
		}
		assertEquals(LightTexture.pack(8, 11), BerylLight.clampLight(LightTexture.FULL_BRIGHT, 8, 11));
	}

	@Test
	void staticExteriorBakeUsesLowBlockAndFullSky() {
		final int baked = BerylLight.staticExteriorLight();
		assertEquals(LightTexture.pack(4, 15), baked);
		// Beryl's sun gate uses the sky nibble: it must stay at 15 so shading/shadows work.
		assertEquals(15, BerylLight.sky(baked));
		// Beryl's warm emission factor 2*(block/16)^2 is kept small rather than 1.76x at block 15.
		final double emission = 2.0 * Math.pow(BerylLight.block(baked) / 16.0, 2);
		assertTrue(emission < 0.13, "emission factor " + emission);
	}
}
