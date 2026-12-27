package org.mtr.servlet;

import gg.essential.universal.UMinecraft;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceLocation;
import org.apache.commons.io.IOUtils;
import org.jspecify.annotations.Nullable;
import org.mtr.MTR;
import org.mtr.client.CustomResourceLoader;
import org.mtr.core.serializer.JsonReader;
import org.mtr.core.tool.Utilities;
import org.mtr.legacy.resource.CustomResourcesConverter;
import org.mtr.libraries.com.google.gson.JsonObject;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2ObjectAVLTreeMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2ObjectArrayMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2ObjectMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.libraries.jakarta.servlet.AsyncContext;
import org.mtr.libraries.jakarta.servlet.http.HttpServletRequest;
import org.mtr.libraries.jakarta.servlet.http.HttpServletResponse;
import org.mtr.libraries.jakarta.servlet.http.Part;
import org.mtr.resource.*;
import org.mtr.screen.ReloadCustomResourcesScreen;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

public final class ResourcePackCreatorUploadServlet extends AbstractResourcePackCreatorServlet {

	public static final long MAX_UPLOAD_FILE_BYTES = 64L * 1024 * 1024;
	public static final long MAX_UPLOAD_BYTES = 256L * 1024 * 1024;
	private static final int MAX_UPLOAD_ENTRIES = 4096;

	@Override
	protected void doGet(HttpServletRequest httpServletRequest, HttpServletResponse httpServletResponse) {
		final AsyncContext asyncContext = httpServletRequest.startAsync();
		asyncContext.setTimeout(0);
		setEncoding(httpServletRequest, httpServletResponse);

		switch (httpServletRequest.getPathInfo()) {
			case "/reset":
				reset();
				final Minecraft minecraftClient = Minecraft.getInstance();
				minecraftClient.execute(() -> UMinecraft.setCurrentScreenObj(new ReloadCustomResourcesScreen(() -> {
					CustomResourceLoader.reload();
					returnStandardResponse(httpServletResponse, asyncContext, null);
				})));
				break;
			case "/export":
				export(httpServletRequest, httpServletResponse, asyncContext);
				break;
			default:
				returnErrorResponse(httpServletResponse, asyncContext, "未知的创建器请求");
				break;
		}
	}

	@Override
	protected void doPost(HttpServletRequest httpServletRequest, HttpServletResponse httpServletResponse) {
		final AsyncContext asyncContext = httpServletRequest.startAsync();
		asyncContext.setTimeout(0);
		setEncoding(httpServletRequest, httpServletResponse);

		switch (httpServletRequest.getPathInfo()) {
			case "/zip":
				// uploadZip validates the archive first and only resets the current session
				// once a valid creator pack has been parsed, so an invalid zip no longer
				// wipes unsaved progress and backups.
				uploadZip(httpServletRequest, httpServletResponse, asyncContext);
				break;
			case "/resources":
				uploadResource(httpServletRequest, httpServletResponse, asyncContext);
				break;
			default:
				returnErrorResponse(httpServletResponse, asyncContext, "未知的创建器请求");
				break;
		}
	}

	@Nullable
	static String getModel(String name) {
		return MODELS.get(name);
	}

	private static void reset() {
		final ObjectArrayList<String> texturesToDestroy = new ObjectArrayList<>(TEXTURES.keySet());
		resourceWrapper = null;
		MODELS.clear();
		TEXTURES.clear();
		UPLOADED_TEXTURE_NAMES.clear();

		try {
			Files.deleteIfExists(getBackupFile());
		} catch (Exception e) {
			MTR.LOGGER.error("", e);
		}

		final Minecraft minecraftClient = Minecraft.getInstance();
		minecraftClient.execute(() -> texturesToDestroy.forEach(texture -> {
			try {
				minecraftClient.getTextureManager().release(ResourceLocation.parse(texture));
			} catch (Exception e) {
				MTR.LOGGER.error("", e);
			}
		}));
	}

	private static void uploadZip(HttpServletRequest httpServletRequest, HttpServletResponse httpServletResponse, AsyncContext asyncContext) {
		try {
			for (final Part part : httpServletRequest.getParts()) {
				MTR.LOGGER.info("Processing {} uploaded from the Resource Pack Creator", part.getSubmittedFileName());
				JsonObject customResourcesObject = null;
				final Object2ObjectAVLTreeMap<String, String> jsonCache = new Object2ObjectAVLTreeMap<>();
				final ObjectArrayList<PendingResource> pendingResources = new ObjectArrayList<>();
				String lastNameRead = "";
				long uploadedBytes = 0;
				int uploadedEntries = 0;

				try (final ZipInputStream zipInputStream = new ZipInputStream(part.getInputStream())) {
					ZipEntry zipEntry;

					while ((zipEntry = zipInputStream.getNextEntry()) != null) {
						if (++uploadedEntries > MAX_UPLOAD_ENTRIES) {
							throw new IOException("资源包条目数量超过上限（" + MAX_UPLOAD_ENTRIES + "）");
						}
						final String name = pathToIdentifier(zipEntry.getName());
						lastNameRead = name;
						MTR.LOGGER.debug("Reading {}", name);
						final long remaining = MAX_UPLOAD_BYTES - uploadedBytes;
						if (remaining <= 0) {
							throw new IOException("资源包解压后大小超过上限（" + MAX_UPLOAD_BYTES + " 字节）");
						}
						final byte[] bytes = ResourcePackFileHelper.readBounded(zipInputStream, Math.min(MAX_UPLOAD_FILE_BYTES, remaining));
						uploadedBytes += bytes.length;
						final String content = name.endsWith(".png") ? "" : new String(bytes, StandardCharsets.UTF_8);

						if (name.equals(String.format("%s:%s.json", MTR.MOD_ID, CustomResourceLoader.CUSTOM_RESOURCES_ID))) {
							customResourcesObject = Utilities.parseJson(content);
						} else if (name.endsWith(".png") || name.endsWith(".bbmodel") || name.endsWith(".obj") || name.endsWith(".mtl")) {
							pendingResources.add(new PendingResource(name, bytes, content));
						} else if (name.endsWith(".json")) {
							jsonCache.put(name, content);
						}

						zipInputStream.closeEntry();
					}
				} catch (Exception e) {
					MTR.LOGGER.error("Processing {} failed; last successful file read was {}", part.getSubmittedFileName(), lastNameRead);
					MTR.LOGGER.error("", e);
					returnErrorResponse(httpServletResponse, asyncContext, "无法读取上传的压缩包：" + e.getMessage());
					return;
				}

				if (customResourcesObject == null) {
					// No reset here: an archive that is not a creator export must leave the
					// current session (and its backup) completely untouched.
					returnErrorResponse(httpServletResponse, asyncContext, "压缩包中缺少资源包创建器导出文件 " + MTR.MOD_ID + ":" + CustomResourceLoader.CUSTOM_RESOURCES_ID + ".json");
					return;
				}

				final JsonObject newCustomResourcesObject = customResourcesObject;
				final Minecraft minecraftClient = Minecraft.getInstance();
				minecraftClient.execute(() -> {
					// Convert/build the replacement wrapper BEFORE clearing the current session.
					// A malformed but parseable export used to reach reset() first and then
					// throw during conversion, discarding all unsaved work.
					final ObjectArrayList<VehicleResourceWrapper> vehicles = new ObjectArrayList<>();
					try {
						CustomResourcesConverter.convert(newCustomResourcesObject, identifier -> jsonCache.getOrDefault(identifier.toString(), ResourceManagerHelper.readResource(identifier))).iterateVehicles(vehicleResource -> vehicles.add(vehicleResource.toVehicleResourceWrapper()));
					} catch (Throwable t) {
						MTR.LOGGER.error("Failed to convert uploaded resource pack", t);
						returnErrorResponse(httpServletResponse, asyncContext, "资源包内容格式无效，当前会话已保留");
						return;
					}
					reset();
					resourceWrapper = new ResourceWrapper(vehicles, new ObjectArrayList<>(), new ObjectArrayList<>(), CustomResourceLoader.getMinecraftModelResources(), CustomResourceLoader.getTextureResources());
					pendingResources.forEach(resource -> uploadResource(resource.name(), resource.bytes(), resource.content()));
					returnStandardResponse(httpServletResponse, asyncContext, "");
				});
				return;
			}
		} catch (Exception e) {
			MTR.LOGGER.error("", e);
		}

		returnErrorResponse(httpServletResponse, asyncContext, "没有收到有效的压缩包上传");
	}

	private static void uploadResource(HttpServletRequest httpServletRequest, HttpServletResponse httpServletResponse, AsyncContext asyncContext) {
		if (resourceWrapper != null) {
			try {
				long uploadedBytes = 0;
				int uploadedEntries = 0;
				for (final Part part : httpServletRequest.getParts()) {
					if (++uploadedEntries > MAX_UPLOAD_ENTRIES) {
						throw new IOException("Resource pack contains too many entries");
					}
					try (final InputStream inputStream = part.getInputStream()) {
						final String name = String.format("%s:%s", MTR.MOD_ID, part.getSubmittedFileName());
						ResourcePackFileHelper.zipEntryPath(name);
						final byte[] bytes = ResourcePackFileHelper.readBounded(inputStream, Math.min(MAX_UPLOAD_FILE_BYTES, MAX_UPLOAD_BYTES - uploadedBytes));
						uploadedBytes += bytes.length;
						uploadResource(name, bytes, name.endsWith(".png") ? "" : new String(bytes, StandardCharsets.UTF_8));
					}
				}
				returnStandardResponse(httpServletResponse, asyncContext, null);
				return;
			} catch (Exception e) {
				MTR.LOGGER.error("", e);
				returnErrorResponse(httpServletResponse, asyncContext, "资源上传失败：" + e.getMessage());
				return;
			}
		}

		returnErrorResponse(httpServletResponse, asyncContext, "创建器尚未加载资源包，无法上传资源");
	}

	private static void export(HttpServletRequest httpServletRequest, HttpServletResponse httpServletResponse, AsyncContext asyncContext) {
		final String name = httpServletRequest.getParameter("name");
		final String description = httpServletRequest.getParameter("description");

		if (resourceWrapper != null && name != null && description != null) {
			final Path resourcePackFolder = Minecraft.getInstance().gameDirectory.toPath().resolve("resourcepacks");
			final Path filePath;
			try {
				filePath = ResourcePackFileHelper.exportPath(resourcePackFolder, name, DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").format(LocalDateTime.now()));
			} catch (IllegalArgumentException e) {
				returnErrorResponse(httpServletResponse, asyncContext, "导出名称或描述无效：" + e.getMessage());
				return;
			}
			final JsonObject vehiclesFlattened = resourceWrapper.flatten();
			Minecraft.getInstance().execute(() -> {
				final ObjectArrayList<VehicleResource> vehicles = new ObjectArrayList<>();
				final Object2ObjectArrayMap<String, ModelProperties> modelPropertiesMap = new Object2ObjectArrayMap<>();
				final Object2ObjectArrayMap<String, PositionDefinitions> positionDefinitionsMap = new Object2ObjectArrayMap<>();
				new ResourceWrapper(new JsonReader(vehiclesFlattened), new ObjectArrayList<>(), new ObjectArrayList<>()).iterateVehicles(vehicleResourceWrapper -> vehicles.add(vehicleResourceWrapper.toVehicleResource(identifier -> {
					final String modelString = ResourcePackCreatorUploadServlet.getModel(identifier.toString());
					return modelString == null ? ResourceManagerHelper.readResource(identifier) : modelString;
				}, modelPropertiesMap, positionDefinitionsMap)));
				final CustomResources customResources = new CustomResources(vehicles, new ObjectArrayList<>());
				MTR.LOGGER.info("Exporting Resource Pack at {}", filePath);

				try (
					final FileOutputStream fileOutputStream = new FileOutputStream(filePath.toFile());
					final ZipOutputStream zipOutputStream = new ZipOutputStream(fileOutputStream)
				) {
					writeToZipOutputStream(modelPropertiesMap, zipOutputStream, modelProperties -> IOUtils.write(Utilities.getJsonObjectFromData(modelProperties).toString(), zipOutputStream, StandardCharsets.UTF_8));
					writeToZipOutputStream(positionDefinitionsMap, zipOutputStream, positionDefinitions -> IOUtils.write(Utilities.getJsonObjectFromData(positionDefinitions).toString(), zipOutputStream, StandardCharsets.UTF_8));
					writeToZipOutputStream(MODELS, zipOutputStream, modelString -> IOUtils.write(modelString, zipOutputStream, StandardCharsets.UTF_8));
					writeToZipOutputStream(TEXTURES, zipOutputStream, textureBytes -> IOUtils.write(textureBytes, zipOutputStream));

					zipOutputStream.putNextEntry(new ZipEntry(String.format("assets/%s/%s.json", MTR.MOD_ID, CustomResourceLoader.CUSTOM_RESOURCES_ID)));
					IOUtils.write(Utilities.getJsonObjectFromData(customResources).toString(), zipOutputStream, StandardCharsets.UTF_8);

					zipOutputStream.putNextEntry(new ZipEntry("pack.mcmeta"));
					final JsonObject packInfoObject = new JsonObject();
					packInfoObject.addProperty("pack_format", ResourceManagerHelper.getResourcePackVersion());
					packInfoObject.addProperty("description", description);
					final JsonObject packObject = new JsonObject();
					packObject.add("pack", packInfoObject);
					IOUtils.write(Utilities.prettyPrint(packObject), zipOutputStream, StandardCharsets.UTF_8);

					ResourceManagerHelper.readResource(ResourceLocation.fromNamespaceAndPath(MTR.MOD_ID, "textures/block/sign/logo_grayscale.png"), inputStream -> {
						try {
							zipOutputStream.putNextEntry(new ZipEntry("pack.png"));
							IOUtils.write(IOUtils.toByteArray(inputStream), zipOutputStream);
						} catch (Exception e) {
							MTR.LOGGER.error("", e);
						}
					});
				} catch (Exception e) {
					MTR.LOGGER.error("", e);
				}

				Util.getPlatform().openFile(resourcePackFolder.toFile());
			});

			returnStandardResponse(httpServletResponse, asyncContext, null);
		} else {
			returnErrorResponse(httpServletResponse, asyncContext, "当前没有可导出的资源包或缺少名称/描述");
		}
	}

	private static <T> void writeToZipOutputStream(Object2ObjectMap<String, T> dataMap, ZipOutputStream zipOutputStream, DataConsumer<T> writeData) {
		dataMap.forEach((name, data) -> {
			try {
				zipOutputStream.putNextEntry(new ZipEntry(ResourcePackFileHelper.zipEntryPath(name)));
				writeData.accept(data);
			} catch (Exception e) {
				MTR.LOGGER.error("", e);
			}
		});
	}

	private static String pathToIdentifier(String name) {
		final String[] nameSplit = name.split("/");
		if (nameSplit.length >= 3) {
			final String[] newNameSplit = new String[nameSplit.length - 2];
			System.arraycopy(nameSplit, 2, newNameSplit, 0, newNameSplit.length);
			return String.format("%s:%s", nameSplit[1], String.join("/", newNameSplit));
		} else {
			return "";
		}
	}

	private record PendingResource(String name, byte[] bytes, String content) {
	}

	@FunctionalInterface
	private interface DataConsumer<T> {
		void accept(T data) throws Exception;
	}
}
