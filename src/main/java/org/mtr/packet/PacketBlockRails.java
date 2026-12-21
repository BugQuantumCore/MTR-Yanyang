package org.mtr.packet;

import net.minecraft.server.level.ServerPlayer;
import org.jspecify.annotations.Nullable;
import org.mtr.MTR;
import org.mtr.core.operation.BlockRails;
import org.mtr.libraries.com.google.gson.JsonObject;
import org.mtr.core.serializer.JsonReader;
import org.mtr.core.serializer.SerializedDataBase;
import org.mtr.core.servlet.OperationProcessor;
import org.mtr.core.tool.Utilities;

public final class PacketBlockRails extends PacketRequestResponseBase {

	public PacketBlockRails(PacketBufferReceiver packetBufferReceiver) {
		super(packetBufferReceiver);
	}

	public PacketBlockRails(BlockRails contentObject) {
		super(Utilities.getJsonObjectFromData(contentObject).toString());
	}

	private PacketBlockRails(String content) {
		super(content);
	}

	@Override
	protected boolean isValidServerRequest(JsonObject requestJson, @Nullable ServerPlayer serverPlayerEntity) {
		return serverPlayerEntity == null || MTR.canEdit(serverPlayerEntity);
	}

	@Override
	protected PacketRequestResponseBase getInstance(String content) {
		return new PacketBlockRails(content);
	}

	@Override
	protected SerializedDataBase getDataInstance(JsonReader jsonReader) {
		return new BlockRails(jsonReader);
	}

	@Override
	protected String getKey() {
		return OperationProcessor.BLOCK_RAILS;
	}

	@Override
	protected ResponseType responseType() {
		return ResponseType.NONE;
	}
}
