package org.mtr.mod.render;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mtr.core.serializer.JsonReader;
import org.mtr.libraries.com.google.gson.JsonObject;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2ObjectAVLTreeMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import org.mtr.mod.client.CustomResourceLoader;
import org.mtr.mod.resource.LiftResource;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers {@link RenderLifts#getLiftResource(String)} fallback behavior for lifts whose style is
 * not registered. This is the state a server ends up in when an add-on that provides custom lift
 * styles (for example FangSu custom lifts) fails to load its resources: the elevator must fall
 * back to the built-in default lift with a deterministic look instead of an arbitrary resource
 * pack's first lift, and the missing style must be reported once.
 */
class RenderLiftsFallbackTest {

	private List<LiftResource> originalLifts;
	private Map<String, LiftResource> originalLiftCache;

	@BeforeEach
	void backupLiftRegistry() throws Exception {
		originalLifts = new ArrayList<>(lifts());
		originalLiftCache = new Object2ObjectAVLTreeMap<>(liftsCache());
		missingLiftStyles().clear();
	}

	@AfterEach
	void restoreLiftRegistry() throws Exception {
		final ObjectArrayList<LiftResource> lifts = lifts();
		lifts.clear();
		lifts.addAll(originalLifts);
		final Object2ObjectAVLTreeMap<String, LiftResource> cache = liftsCache();
		cache.clear();
		cache.putAll(originalLiftCache);
		missingLiftStyles().clear();
	}

	@Test
	void missingStyleFallsBackToBuiltInDefaultInsteadOfArbitraryPackLift() throws Exception {
		replaceLifts(lift("pack_look", "pack lift"), lift(CustomResourceLoader.DEFAULT_LIFT_TRANSPARENT_ID, "built-in default"));

		// Registered styles still resolve directly.
		assertEquals("pack_look", RenderLifts.getLiftResource("pack_look").getId());
		// An unset style keeps the legacy first-lift behavior, letting packs provide a default look.
		assertEquals("pack_look", RenderLifts.getLiftResource(null).getId());
		assertEquals("pack_look", RenderLifts.getLiftResource("").getId());
		// A configured style that is no longer registered (for example a custom lift whose add-on
		// failed to load) falls back to the built-in default lift, not the pack's first lift.
		assertEquals(CustomResourceLoader.DEFAULT_LIFT_TRANSPARENT_ID, RenderLifts.getLiftResource("fangsu_custom_lift").getId());
	}

	@Test
	void defaultFallsBackToFirstLiftWhenBuiltInDefaultIsMissing() throws Exception {
		replaceLifts(lift("pack_look", "pack lift"));

		assertEquals("pack_look", RenderLifts.getLiftResource("fangsu_custom_lift").getId());
	}

	@Test
	void missingStyleIsReportedOncePerStyle() throws Exception {
		replaceLifts(lift(CustomResourceLoader.DEFAULT_LIFT_TRANSPARENT_ID, "built-in default"));

		RenderLifts.getLiftResource("missing_a");
		RenderLifts.getLiftResource("missing_a");
		RenderLifts.getLiftResource("missing_b");
		RenderLifts.getLiftResource(null);
		RenderLifts.getLiftResource("");

		final ObjectOpenHashSet<String> reported = missingLiftStyles();
		assertEquals(2, reported.size());
		assertTrue(reported.contains("missing_a"));
		assertTrue(reported.contains("missing_b"));
	}

	private static void replaceLifts(LiftResource... resources) throws Exception {
		final ObjectArrayList<LiftResource> lifts = lifts();
		lifts.clear();
		final Object2ObjectAVLTreeMap<String, LiftResource> cache = liftsCache();
		cache.clear();
		for (final LiftResource resource : resources) {
			lifts.add(resource);
			cache.put(resource.getId(), resource);
		}
	}

	private static ObjectArrayList<LiftResource> lifts() throws Exception {
		final Field field = CustomResourceLoader.class.getDeclaredField("LIFTS");
		field.setAccessible(true);
		return (ObjectArrayList<LiftResource>) field.get(null);
	}

	@SuppressWarnings("unchecked")
	private static Object2ObjectAVLTreeMap<String, LiftResource> liftsCache() throws Exception {
		final Field field = CustomResourceLoader.class.getDeclaredField("LIFTS_CACHE");
		field.setAccessible(true);
		return (Object2ObjectAVLTreeMap<String, LiftResource>) field.get(null);
	}

	private static ObjectOpenHashSet<String> missingLiftStyles() throws Exception {
		final Field field = RenderLifts.class.getDeclaredField("MISSING_LIFT_STYLES");
		field.setAccessible(true);
		return (ObjectOpenHashSet<String>) field.get(null);
	}

	private static LiftResource lift(String id, String name) {
		final JsonObject jsonObject = new JsonObject();
		jsonObject.addProperty("id", id);
		jsonObject.addProperty("name", name);
		jsonObject.addProperty("color", "CCCCCC");
		jsonObject.addProperty("textureResource", "mtr:textures/vehicle/lift_1.png");
		return new LiftResource(new JsonReader(jsonObject));
	}
}
