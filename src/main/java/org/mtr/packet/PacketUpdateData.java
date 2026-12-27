package org.mtr.packet;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.mtr.MTR;
import org.mtr.data.ServerAiPassengerManager;
import org.mtr.client.DynamicTextureCache;
import org.mtr.client.MinecraftClientData;
import org.mtr.core.data.PathData;
import org.mtr.core.data.Rail;
import org.mtr.core.data.SignalModification;
import org.mtr.core.operation.UpdateDataRequest;
import org.mtr.core.operation.UpdateDataResponse;
import org.mtr.core.serializer.JsonReader;
import org.mtr.core.serializer.SerializedDataBase;
import org.mtr.core.servlet.OperationProcessor;
import org.mtr.core.tool.Utilities;
import org.jspecify.annotations.Nullable;
import org.mtr.libraries.com.google.gson.JsonElement;
import org.mtr.libraries.com.google.gson.JsonObject;
import org.mtr.registry.RegistryServer;

public final class PacketUpdateData extends PacketRequestResponseBase {

        public PacketUpdateData(PacketBufferReceiver packetBufferReceiver) {
                super(packetBufferReceiver);
        }

        public PacketUpdateData(UpdateDataRequest updateDataRequest) {
                super(Utilities.getJsonObjectFromData(updateDataRequest).toString());
        }

        private PacketUpdateData(String content) {
                super(content);
        }

        @Override
        protected boolean isValidServerRequest(JsonObject requestJson, @Nullable ServerPlayer serverPlayerEntity) {
                // A null sender is the mod's own server-side forwarder (depot status, direct
                // rail/signal updates); real client requests need edit permission.
                return serverPlayerEntity == null || MTR.canEdit(serverPlayerEntity);
        }

        @Override
        protected void runClientInbound(JsonReader jsonReader) {
                update(jsonReader, true);
        }

        @Override
        protected void runClientInbound(JsonReader jsonReader, JsonObject rawJson) {
                update(jsonReader, affectsDynamicTextures(rawJson));
        }

        /**
         * Only updates that can change station names, route maps, platform strips or
         * signage need the dynamic texture cache refreshed. Depot generation status
         * pushes (frequently arriving while a depot generates) carry only depot entries
         * and used to invalidate and re-queue every visible texture each time.
         */
        private static boolean affectsDynamicTextures(JsonObject rawJson) {
                for (final String key : new String[]{"stations", "platforms", "routes", "simplifiedRoutes", "sidings"}) {
                        final JsonElement element = rawJson.get(key);
                        if (element != null && element.isJsonArray() && element.getAsJsonArray().size() > 0) {
                                return true;
                        }
                }
                return false;
        }

        @Override
        protected PacketRequestResponseBase getInstance(String content) {
                return new PacketUpdateData(content);
        }

        @Override
        protected SerializedDataBase getDataInstance(JsonReader jsonReader) {
                return new UpdateDataRequest(jsonReader, new MinecraftClientData());
        }

        @Override
        protected String getKey() {
                return OperationProcessor.UPDATE_DATA;
        }

        @Override
        protected ResponseType responseType() {
                return ResponseType.ALL;
        }

        public static void sendDirectlyToServerRail(ServerLevel serverWorld, Rail rail) {
                new PacketUpdateData(new UpdateDataRequest(new MinecraftClientData()).addRail(rail)).runServerOutbound(serverWorld, null);
        }

        public static void sendDirectlyToServerSignalModification(ServerLevel serverWorld, SignalModification signalModification) {
                new PacketUpdateData(new UpdateDataRequest(new MinecraftClientData()).addSignalModification(signalModification)).runServerOutbound(serverWorld, null);
        }

        public static void sendDirectlyToClientDepotUpdate(ServerLevel serverWorld, UpdateDataResponse updateDataResponse) {
                serverWorld.players().forEach(serverPlayerEntityNew -> {
			if (!ServerAiPassengerManager.isAiPassenger(serverPlayerEntityNew)) {
				RegistryServer.sendPacketToClient(serverPlayerEntityNew, new PacketUpdateData(Utilities.getJsonObjectFromData(updateDataResponse).toString()));
			}
		});
        }

        private static void update(JsonReader jsonReader, boolean refreshDynamicTextures) {
                if (refreshDynamicTextures) {
                        org.mtr.MTRClient.invalidateDepotCache();
                }
                final MinecraftClientData minecraftClientData = MinecraftClientData.getInstance();
                new UpdateDataResponse(jsonReader, minecraftClientData).write();
                new UpdateDataResponse(jsonReader, MinecraftClientData.getDashboardInstance()).write();
                // Resolve paths against the real (now updated) client data so segments map to actual
                // rails; a fresh empty data instance would make every segment fall back to a
                // synthesized rail and lose signal colours and speed limits.
                minecraftClientData.vehicles.forEach(vehicle -> PathData.writePathCache(vehicle.vehicleExtraData.immutablePath, minecraftClientData, vehicle.getTransportMode()));
                if (refreshDynamicTextures) {
                        DynamicTextureCache.instance.refreshCoalesced();
                }
        }
}
