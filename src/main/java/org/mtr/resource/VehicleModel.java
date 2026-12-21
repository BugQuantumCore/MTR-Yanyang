package org.mtr.resource;

import net.minecraft.resources.ResourceLocation;
import org.apache.commons.lang3.StringUtils;
import org.jspecify.annotations.Nullable;
import org.mtr.MTR;
import org.mtr.core.serializer.JsonReader;
import org.mtr.core.serializer.ReaderBase;
import org.mtr.core.tool.Utilities;
import org.mtr.generated.resource.VehicleModelSchema;
import org.mtr.libraries.com.google.gson.JsonObject;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArraySet;
import org.mtr.model.BlockbenchModelLoader;
import org.mtr.model.BuiltVehicleModelHolder;
import org.mtr.model.ModelLoaderBase;
import org.mtr.model.ObjModelLoader;

import java.util.function.Supplier;

/**
 * One model entry inside a {@link VehicleResource}: an OBJ or Blockbench mesh paired with
 * its texture, model-properties file and position-definitions file.
 *
 * <p>Each {@code VehicleModel} owns a {@link ModelLoaderBase} instance that parses the mesh
 * on construction (currently eagerly — see {@code docs/PERFORMANCE.md} §1.3 for the lazy
 * variant). The built result is exposed lazily through {@link #builtVehicleModelHolderSupplier}.</p>
 *
 * <p>The model-properties JSON declares the parts (body / door / display / floor / doorway),
 * while the position-definitions JSON declares the named anchor points the parts hang off.
 * Together they let one Blockbench file power many variants — see {@link ModelProperties}.</p>
 */
public final class VehicleModel extends VehicleModelSchema {

	final Supplier<@Nullable BuiltVehicleModelHolder> builtVehicleModelHolderSupplier;
	private final JsonReader modelPropertiesJsonReader;
	private final JsonReader positionDefinitionsJsonReader;
	private final ModelLoaderBase modelLoaderBase;

	public static final int MODEL_LIFESPAN = 60000;

	public VehicleModel(ReaderBase readerBase, ResourceProvider resourceProvider) {
		super(readerBase, resourceProvider);
		updateData(readerBase);
		modelPropertiesJsonReader = readJsonResource(modelPropertiesResource, "json", resourceProvider);
		positionDefinitionsJsonReader = readJsonResource(positionDefinitionsResource, "json", resourceProvider);
		modelLoaderBase = getModelLoaderBase(modelResource, textureResource, resourceProvider, flipTextureV);
		builtVehicleModelHolderSupplier = createModelSupplier(modelPropertiesJsonReader, positionDefinitionsJsonReader);
	}

	public VehicleModel(ReaderBase readerBase, JsonReader modelPropertiesJsonReader, JsonReader positionDefinitionsJsonReader, ResourceProvider resourceProvider) {
		super(readerBase, resourceProvider);
		updateData(readerBase);
		this.modelPropertiesJsonReader = modelPropertiesJsonReader;
		this.positionDefinitionsJsonReader = positionDefinitionsJsonReader;
		modelLoaderBase = getModelLoaderBase(modelResource, textureResource, resourceProvider, flipTextureV);
		builtVehicleModelHolderSupplier = createModelSupplier(modelPropertiesJsonReader, positionDefinitionsJsonReader);
	}

	VehicleModel(
		String modelResource,
		String textureResource,
		String modelPropertiesResource,
		String positionDefinitionsResource,
		boolean flipTextureV,
		ResourceProvider resourceProvider
	) {
		super(
			modelResource,
			textureResource,
			modelPropertiesResource,
			positionDefinitionsResource,
			flipTextureV,
			resourceProvider
		);
		modelPropertiesJsonReader = readJsonResource(modelPropertiesResource, "json", resourceProvider);
		positionDefinitionsJsonReader = readJsonResource(positionDefinitionsResource, "json", resourceProvider);
		modelLoaderBase = getModelLoaderBase(modelResource, textureResource, resourceProvider, flipTextureV);
		builtVehicleModelHolderSupplier = createModelSupplier(modelPropertiesJsonReader, positionDefinitionsJsonReader);
	}

	/**
	 * Parse a referenced JSON resource, or fall back to an empty object.
	 *
	 * <p>The whole {@code custom_resources.json} entry is parsed as one object graph, so a
	 * {@link VehicleModel} constructor that throws (a missing or malformed model-properties /
	 * position-definitions file) used to abort the file's conversion: the vehicles registered
	 * before it stayed, and every sign, rail, object and lift of the same pack was skipped.
	 * The bad model slot now loads empty (logged); the rest of the pack loads.</p>
	 */
	private static JsonReader readJsonResource(String resource, String extension, ResourceProvider resourceProvider) {
		final ResourceLocation identifier = CustomResourceTools.formatIdentifierWithDefault(resource, extension);
		try {
			return new JsonReader(Utilities.parseJson(resourceProvider.get(identifier)));
		} catch (Exception e) {
			MTR.LOGGER.error("Failed to parse [{}] referenced by a vehicle model; the model slot loads empty", identifier, e);
			return new JsonReader(new JsonObject());
		}
	}

	/**
	 * Reset the underlying mesh build so the next call to
	 * {@link #builtVehicleModelHolderSupplier} re-parses. Called during resource reload.
	 */
	public void reset() {
		modelLoaderBase.reset();
	}

	/**
	 * @return a flattened wrapper suitable for handing to the resource-pack-creator over
	 * the wire — drops live loader state, keeps the addressing strings.
	 */
	public MinecraftModelResource getAsMinecraftResource() {
		return new MinecraftModelResource(modelResource, modelPropertiesResource, positionDefinitionsResource);
	}

	/**
	 * Collect every texture path referenced by this model into the given set (the body
	 * texture plus any gangway / barrier panel textures referenced by the model-properties
	 * JSON).
	 */
	public void addToTextureResource(ObjectArraySet<String> textureResources) {
		final ModelProperties modelProperties = new ModelProperties(modelPropertiesJsonReader);
		if (modelProperties.gangwayInnerSideTexture != null) {
			textureResources.add(modelProperties.gangwayInnerSideTexture.toString());
		}
		if (modelProperties.gangwayInnerTopTexture != null) {
			textureResources.add(modelProperties.gangwayInnerTopTexture.toString());
		}
		if (modelProperties.gangwayInnerBottomTexture != null) {
			textureResources.add(modelProperties.gangwayInnerBottomTexture.toString());
		}
		if (modelProperties.gangwayOuterSideTexture != null) {
			textureResources.add(modelProperties.gangwayOuterSideTexture.toString());
		}
		if (modelProperties.gangwayOuterTopTexture != null) {
			textureResources.add(modelProperties.gangwayOuterTopTexture.toString());
		}
		if (modelProperties.gangwayOuterBottomTexture != null) {
			textureResources.add(modelProperties.gangwayOuterBottomTexture.toString());
		}
		if (modelProperties.barrierInnerSideTexture != null) {
			textureResources.add(modelProperties.barrierInnerSideTexture.toString());
		}
		if (modelProperties.barrierInnerTopTexture != null) {
			textureResources.add(modelProperties.barrierInnerTopTexture.toString());
		}
		if (modelProperties.barrierInnerBottomTexture != null) {
			textureResources.add(modelProperties.barrierInnerBottomTexture.toString());
		}
		if (modelProperties.barrierOuterSideTexture != null) {
			textureResources.add(modelProperties.barrierOuterSideTexture.toString());
		}
		if (modelProperties.barrierOuterTopTexture != null) {
			textureResources.add(modelProperties.barrierOuterTopTexture.toString());
		}
		if (modelProperties.barrierOuterBottomTexture != null) {
			textureResources.add(modelProperties.barrierOuterBottomTexture.toString());
		}
		textureResources.add(textureResource);
	}

	VehicleModelWrapper toVehicleModelWrapper() {
		final ModelProperties modelProperties = new ModelProperties(modelPropertiesJsonReader);
		final PositionDefinitions positionDefinitions = new PositionDefinitions(positionDefinitionsJsonReader);
		final ObjectArrayList<ModelPropertiesPartWrapper> parts = new ObjectArrayList<>();
		modelProperties.iterateParts(modelPropertiesPart -> modelPropertiesPart.addToModelPropertiesPartWrapperMap(positionDefinitions, parts));
		return modelProperties.toVehicleModelWrapper(modelResource, textureResource, modelPropertiesResource, positionDefinitionsResource, flipTextureV, parts);
	}

	private Supplier<@Nullable BuiltVehicleModelHolder> createModelSupplier(JsonReader modelPropertiesJsonReader, JsonReader positionDefinitionsJsonReader) {
		final ModelProperties modelProperties = new ModelProperties(modelPropertiesJsonReader);
		final PositionDefinitions positionDefinitions = new PositionDefinitions(positionDefinitionsJsonReader);
		return () -> modelLoaderBase.get(modelProperties, positionDefinitions);
	}

	/**
	 * Build a concrete {@link ModelLoaderBase} for a given model resource path. Dispatches
	 * on the file extension:
	 * <ul>
	 *   <li>{@code .bbmodel} → {@link BlockbenchModelLoader}</li>
	 *   <li>{@code .obj}     → {@link ObjModelLoader}</li>
	 *   <li>anything else    → an empty Blockbench loader, with an error logged</li>
	 * </ul>
	 *
	 * <p>This logic is duplicated in {@link StoredModelResourceBase#load(String, String, boolean, double, ResourceProvider)};
	 * see {@code docs/MIGRATIONS.md} §6 for the consolidation plan.</p>
	 */
	public static ModelLoaderBase getModelLoaderBase(String modelResource, String textureResource, ResourceProvider resourceProvider, boolean flipTextureV) {
		final ResourceLocation texture = CustomResourceTools.formatIdentifierWithDefault(textureResource, "png");
		final ModelLoaderBase modelLoaderBase;

		if (modelResource.endsWith(".bbmodel")) {
			final BlockbenchModelLoader blockbenchModelLoader = new BlockbenchModelLoader(texture);
			// Defer both the resource fetch (cached) and the JSON parse to the worker
			// thread — see docs/PERFORMANCE.md §1.2.
			blockbenchModelLoader.loadModel(() -> new BlockbenchModel(new JsonReader(Utilities.parseJson(resourceProvider.get(CustomResourceTools.formatIdentifierWithDefault(modelResource, "bbmodel"))))));
			modelLoaderBase = blockbenchModelLoader;
		} else if (modelResource.endsWith(".obj")) {
			final ObjModelLoader objModelLoader = new ObjModelLoader(texture);
			// The OBJ text itself is read on the worker thread (zip decompression during a
			// reload used to happen synchronously on the render thread); the ObjReader /
			// MtlReader / face walk run there as well — see docs/PERFORMANCE.md §1.2.
			objModelLoader.loadModel(
				() -> resourceProvider.get(CustomResourceTools.formatIdentifierWithDefault(modelResource, "obj")),
				mtlString -> resourceProvider.get(CustomResourceTools.getResourceFromSamePath(modelResource, mtlString, "mtl")),
				textureString -> StringUtils.isEmpty(textureString) ? ResourceLocation.fromNamespaceAndPath(MTR.MOD_ID, "textures/block/white.png") : StringUtils.equals(textureString, "default.png") ? texture : CustomResourceTools.getResourceFromSamePath(modelResource, textureString, "png"),
				true, flipTextureV
			);
			// TODO transform object if needed
			modelLoaderBase = objModelLoader;
		} else {
			// A genuinely empty model resource is not an error: the Resource Pack Creator and
			// hand-written packs legitimately create placeholder model slots (texture only,
			// model to be picked later), and the fallback below already renders them as an
			// empty Blockbench model. Log at debug so a placeholder doesn't look like a broken
			// pack in the user's log. A NON-empty path with a wrong extension is a real
			// mistake worth an error — keep that at error level with the offending path.
			if (modelResource.isEmpty()) {
				MTR.LOGGER.debug("[{}] Model resource is empty, rendering an empty placeholder model (texture {})", texture.toString(), textureResource);
			} else {
				// Log the model path, not just the texture - a bare texture identifier gives no
				// clue which custom resource entry has the bad model reference.
				MTR.LOGGER.error("[{}] Invalid model type for model resource \"{}\" (expected .bbmodel or .obj)!", texture.toString(), modelResource);
			}
			final BlockbenchModelLoader blockbenchModelLoader = new BlockbenchModelLoader(texture);
			blockbenchModelLoader.loadModel(() -> new BlockbenchModel(new JsonReader(new JsonObject())));
			modelLoaderBase = blockbenchModelLoader;
		}

		return modelLoaderBase;
	}
}
