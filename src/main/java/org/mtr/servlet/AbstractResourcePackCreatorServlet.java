package org.mtr.servlet;

import com.mojang.blaze3d.platform.NativeImage;
import gg.essential.universal.UMinecraft;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.ResourceLocation;
import org.jspecify.annotations.Nullable;
import org.mtr.MTR;
import org.mtr.client.CustomResourceLoader;
import org.mtr.core.serializer.JsonReader;
import org.mtr.core.servlet.HttpResponseStatus;
import org.mtr.core.servlet.ServletBase;
import org.mtr.core.tool.Utilities;
import org.mtr.libraries.com.google.gson.JsonObject;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2ObjectAVLTreeMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.libraries.jakarta.servlet.AsyncContext;
import org.mtr.libraries.jakarta.servlet.http.HttpServlet;
import org.mtr.libraries.jakarta.servlet.http.HttpServletRequest;
import org.mtr.libraries.jakarta.servlet.http.HttpServletResponse;
import org.mtr.model.ObjModelLoader;
import org.mtr.model.ModelLoaderBase;
import org.mtr.resource.*;
import org.mtr.screen.ReloadCustomResourcesScreen;

import java.nio.ByteBuffer;
import java.nio.file.Path;

public abstract class AbstractResourcePackCreatorServlet extends HttpServlet {

	protected static final Object2ObjectAVLTreeMap<String, String> MODELS = new Object2ObjectAVLTreeMap<>();
	protected static final Object2ObjectAVLTreeMap<String, byte[]> TEXTURES = new Object2ObjectAVLTreeMap<>();
	/**
	 * Names of the uploaded textures, readable from any thread: model validation (worker) asks
	 * whether a gangway / barrier panel texture exists — the uploads register in the texture
	 * manager only, never in the resource manager, so a resource-manager check dropped them.
	 */
	protected static final java.util.concurrent.ConcurrentHashMap<String, Boolean> UPLOADED_TEXTURE_NAMES = new java.util.concurrent.ConcurrentHashMap<>();

	/** @return whether a Resource Pack Creator upload currently provides this texture (as {@code namespace:path}) */
	public static boolean isUploadedTexture(String name) {
		return UPLOADED_TEXTURE_NAMES.containsKey(name);
	}

	@Nullable
	protected static ResourceWrapper resourceWrapper;

	protected static void returnStandardResponse(HttpServletResponse httpServletResponse, AsyncContext asyncContext, @Nullable String refreshVehicleId) {
		if (resourceWrapper == null) {
			ServletBase.sendResponse(httpServletResponse, asyncContext, String.valueOf((Object) null), "", HttpResponseStatus.OK);
		} else {
			resourceWrapper.updateMinecraftInfo();
			ServletBase.sendResponse(httpServletResponse, asyncContext, Utilities.getJsonObjectFromData(resourceWrapper).toString(), "", HttpResponseStatus.OK);
			if (refreshVehicleId != null) {
				final JsonObject vehiclesFlattened = resourceWrapper.flatten();
				final Minecraft minecraftClient = Minecraft.getInstance();
				minecraftClient.execute(() -> {
					if (refreshVehicleId.isEmpty()) {
						UMinecraft.setCurrentScreenObj(new ReloadCustomResourcesScreen(() -> refreshVehicles(refreshVehicleId, vehiclesFlattened)));
					} else {
						refreshVehicles(refreshVehicleId, vehiclesFlattened);
					}
				});
			}
		}
	}

	protected static void returnErrorResponse(HttpServletResponse httpServletResponse, AsyncContext asyncContext) {
		returnErrorResponse(httpServletResponse, asyncContext, "请求无法完成");
	}

	/**
	 * Sends a 400 JSON error body that the web UI can display verbatim instead of a bare
	 * empty object (which previously collapsed into a generic "连接失败" page).
	 */
	protected static void returnErrorResponse(HttpServletResponse httpServletResponse, AsyncContext asyncContext, String message) {
		final JsonObject errorObject = new JsonObject();
		errorObject.addProperty("error", message);
		ServletBase.sendResponse(httpServletResponse, asyncContext, errorObject.toString(), ServletBase.getMimeType("json"), HttpResponseStatus.BAD_REQUEST);
	}

	protected static void uploadResource(String name, byte[] bytes, String content) {
		if (resourceWrapper != null) {
			if (name.endsWith(".png")) {
				resourceWrapper.addTextureResource(name);
				TEXTURES.put(name, bytes);
				UPLOADED_TEXTURE_NAMES.put(name, Boolean.TRUE);
				try {
					final ResourceLocation identifier = ResourceLocation.parse(name);
					final ByteBuffer byteBuffer = ByteBuffer.allocateDirect(bytes.length);
					byteBuffer.put(bytes);
					byteBuffer.rewind();
					final AbstractTexture abstractTexture = new DynamicTexture(NativeImage.read(byteBuffer));
					final Minecraft minecraftClient = Minecraft.getInstance();
					minecraftClient.execute(() -> {
						minecraftClient.getTextureManager().register(identifier, abstractTexture);
						MTR.LOGGER.info("Registered temporary texture [{}]", identifier.toString());
					});
				} catch (Exception e) {
					MTR.LOGGER.error("", e);
				}
			} else if (name.endsWith(".bbmodel")) {
				final String[] nameSplit = name.split("[^a-z0-9_]");
				final ObjectArrayList<String> modelParts = new ObjectArrayList<>();
				final JsonObject modelObject = Utilities.parseJson(content);
				BlockbenchModelValidator.validate(modelObject, nameSplit[Math.max(0, nameSplit.length - 2)], null);
				new BlockbenchModel(new JsonReader(modelObject)).getOutlines().forEach(blockbenchOutline -> modelParts.add(blockbenchOutline.getName()));
				resourceWrapper.addModelResource(new ModelWrapper(name, modelParts));
				MODELS.put(name, modelObject.toString());
			} else if (name.endsWith(".obj")) {
				final ObjModelLoader objModelLoader = new ObjModelLoader(ResourceLocation.parse(""));
				objModelLoader.loadModel(content, mtlString -> "", textureString -> ResourceLocation.parse(""), true, false);
				// The loader parses on the render worker: the group names used to be read before
				// that task ran, so every OBJ upload arrived in the web UI with no model parts.
				// Wait (bounded) for the parse to publish them.
				if (!ModelLoaderBase.awaitParsing(15000)) {
					MTR.LOGGER.warn("Timed out waiting for the OBJ model [{}] to parse; its model parts may be incomplete", name);
				}
				resourceWrapper.addModelResource(new ModelWrapper(name, objModelLoader.getNames()));
				MODELS.put(name, content);
			} else if (name.endsWith(".mtl")) {
				MODELS.put(name, content);
			}
		}
	}

	protected static Path getBackupFile() {
		return Minecraft.getInstance().gameDirectory.toPath().resolve("config/mtr-resource-pack-creator-backup.json");
	}

	protected static void setEncoding(HttpServletRequest httpServletRequest, HttpServletResponse httpServletResponse) {
		try {
			httpServletRequest.setCharacterEncoding("UTF-8");
			httpServletResponse.setCharacterEncoding("UTF-8");
		} catch (Exception e) {
			MTR.LOGGER.error("", e);
		}
	}

	private static void refreshVehicles(String refreshVehicleId, JsonObject vehiclesFlattened) {
		CustomResourceLoader.clearCustomVehicles(refreshVehicleId);
		new ResourceWrapper(new JsonReader(vehiclesFlattened), new ObjectArrayList<>(), new ObjectArrayList<>()).iterateVehicles(vehicleResourceWrapper -> {
			if (refreshVehicleId.isEmpty() || vehicleResourceWrapper.getId().equals(refreshVehicleId)) {
				CustomResourceLoader.registerVehicle(vehicleResourceWrapper.toVehicleResource(identifier -> {
					final String modelString = ResourcePackCreatorUploadServlet.getModel(identifier.toString());
					return modelString == null ? ResourceManagerHelper.readResource(identifier) : modelString;
				}, null, null));
			}
		});
	}
}
