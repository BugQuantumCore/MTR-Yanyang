package org.mtr.packet;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.jspecify.annotations.Nullable;
import org.mtr.MTR;
import org.mtr.data.ServerAiPassengerManager;
import org.mtr.core.serializer.JsonReader;
import org.mtr.core.serializer.SerializedDataBase;
import org.mtr.core.tool.Utilities;
import org.mtr.libraries.com.google.gson.JsonObject;
import org.mtr.registry.RegistryServer;

/**
 * Sends a round trip request/response. This is meant to be used on the Minecraft client only.
 * <p>
 * Minecraft client -> Minecraft server -> Transport Simulation Core -> Minecraft server -> Minecraft client
 */
public abstract class PacketRequestResponseBase extends PacketHandler {

	private final String content;

	public PacketRequestResponseBase(PacketBufferReceiver packetBufferReceiver) {
		content = packetBufferReceiver.readString();
	}

	public PacketRequestResponseBase(String content) {
		this.content = content;
	}

	@Override
	public void write(PacketBufferSender packetBufferSender) {
		packetBufferSender.writeString(content);
	}

	@Override
	public final void runServer(MinecraftServer minecraftServer, ServerPlayer serverPlayerEntity) {
		runServerOutbound(serverPlayerEntity.serverLevel(), serverPlayerEntity);
	}

	@Override
	public final void runClient() {
		final JsonObject rawJson = Utilities.parseJson(content);
		runClientInbound(new JsonReader(rawJson), rawJson);
	}

	/** Variant that also exposes the raw JSON object so handlers can inspect top-level keys. */
	protected void runClientInbound(JsonReader jsonReader, JsonObject rawJson) {
		runClientInbound(jsonReader);
	}

	protected void runServerOutbound(ServerLevel serverWorld, @Nullable ServerPlayer serverPlayerEntity) {
		final JsonObject requestJson = Utilities.parseJson(content);
		if (!isValidServerRequest(requestJson, serverPlayerEntity)) {
			return;
		}
		MTR.sendMessageC2S(getKey(), serverWorld.getServer(), serverWorld, getDataInstance(new JsonReader(requestJson)), responseType() == ResponseType.NONE ? null : responseData -> {
			final JsonObject responseJson = Utilities.getJsonObjectFromData(responseData);
			if (responseType() == ResponseType.PLAYER) {
				if (serverPlayerEntity != null) {
					RegistryServer.sendPacketToClient(serverPlayerEntity, getInstance(responseJson.toString()));
				}
			} else {
				serverWorld.players().forEach(serverPlayerEntityNew -> {
			if (!ServerAiPassengerManager.isAiPassenger(serverPlayerEntityNew)) {
				RegistryServer.sendPacketToClient(serverPlayerEntityNew, getInstance(responseJson.toString()));
			}
		});
			}
			runServerInbound(serverWorld, responseJson);
		}, SerializedDataBase.class);
		onServerRequestForwarded(serverWorld, serverPlayerEntity);
	}

	/** Validates client-controlled data before deserialization and any server-side effects. */
	protected boolean isValidServerRequest(JsonObject requestJson, @Nullable ServerPlayer serverPlayerEntity) {
		return true;
	}

	/** Runs only after a valid request has been submitted to the simulation. */
	protected void onServerRequestForwarded(ServerLevel serverWorld, @Nullable ServerPlayer serverPlayerEntity) {
	}

	protected void runServerInbound(ServerLevel serverWorld, JsonObject jsonObject) {
	}

	protected void runClientInbound(JsonReader jsonReader) {
	}

	/**
	 * @param content the content being sent from the Minecraft server to the Minecraft client
	 * @return an instance of the packet (should be constructed using {@link #PacketRequestResponseBase(String)})
	 */
	protected abstract PacketRequestResponseBase getInstance(String content);

	protected abstract SerializedDataBase getDataInstance(JsonReader jsonReader);

	protected abstract String getKey();

	/**
	 * If a response is needed, override {@link #runClient()}.
	 *
	 * @return whether this request expects a response from the POST request
	 */
	protected abstract ResponseType responseType();

	/**
	 * Sealed type hierarchy for response handling.
	 * Enables exhaustive pattern matching in Java 21+
	 */
	protected sealed interface ResponseType permits ResponseType.None, ResponseType.Player, ResponseType.All {
		/**
		 * No response expected from the server
		 */
		final class None implements ResponseType {
		}

		/**
		 * Response sent only to the requesting player
		 */
		final class Player implements ResponseType {
		}

		/**
		 * Response sent to all players on the server
		 */
		final class All implements ResponseType {
		}

		// Singleton instances
		ResponseType NONE = new None();
		ResponseType PLAYER = new Player();
		ResponseType ALL = new All();
	}
}
