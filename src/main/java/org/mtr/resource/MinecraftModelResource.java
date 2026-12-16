package org.mtr.resource;

import org.mtr.core.serializer.ReaderBase;
import org.mtr.generated.resource.MinecraftModelResourceSchema;

public final class MinecraftModelResource extends MinecraftModelResourceSchema {

	public MinecraftModelResource(String modelResource, String modelPropertiesResource, String positionDefinitionsResource) {
		super(modelResource, modelPropertiesResource, positionDefinitionsResource);
	}

	public MinecraftModelResource(ReaderBase readerBase) {
		super(readerBase);
		updateData(readerBase);
	}

	public boolean matchesModelResource(String modelResource) {
		return this.modelResource.equals(modelResource);
	}

	@Override
	public boolean equals(Object object) {
		if (object instanceof MinecraftModelResource minecraftModelResource) {
			return modelResource.equals(minecraftModelResource.modelResource) && modelPropertiesResource.equals(minecraftModelResource.modelPropertiesResource) && positionDefinitionsResource.equals(minecraftModelResource.positionDefinitionsResource);
		} else {
			return false;
		}
	}

	@Override
	public int hashCode() {
		// equals without hashCode in an ObjectArraySet (CustomResourceLoader#MINECRAFT_MODEL_RESOURCES)
		// made lookups fall back to identity: the same model listed twice was stored twice.
		return 31 * (31 * (31 + modelResource.hashCode()) + modelPropertiesResource.hashCode()) + positionDefinitionsResource.hashCode();
	}
}
