package org.mtr.packet;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.mtr.core.operation.ArrivalResponse;
import org.mtr.core.serializer.JsonReader;
import org.mtr.core.tool.Utilities;
import org.mtr.data.ArrivalsCacheServer;
import org.mtr.libraries.it.unimi.dsi.fastutil.longs.Long2ObjectAVLTreeMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.longs.LongAVLTreeSet;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectList;
import org.mtr.registry.RegistryServer;

import java.util.stream.Collectors;

public final class PacketFetchArrivals extends PacketHandler {

	private final LongAVLTreeSet platformIds;
	private final long responseTime;
	private final ObjectArrayList<String> responses = new ObjectArrayList<>();
	private final long callbackId;

	private static final Long2ObjectAVLTreeMap<PendingCallback> CALLBACKS = new Long2ObjectAVLTreeMap<>();
	private static final long CALLBACK_EXPIRY_MILLIS = 60_000;

	private record PendingCallback(Callback callback, long createdAtMillis) {
	}

	public PacketFetchArrivals(PacketBufferReceiver packetBufferReceiver) {
		platformIds = new LongAVLTreeSet();
		final int platformIdCount = packetBufferReceiver.readCount(Long.BYTES);
		for (int i = 0; i < platformIdCount; i++) {
			platformIds.add(packetBufferReceiver.readLong());
		}

		responseTime = packetBufferReceiver.readLong();

		final int responseCount = packetBufferReceiver.readCount(Integer.BYTES);
		for (int i = 0; i < responseCount; i++) {
			responses.add(packetBufferReceiver.readString());
		}

		callbackId = packetBufferReceiver.readLong();
	}

	public PacketFetchArrivals(LongAVLTreeSet platformIds, Callback callback) {
		this.platformIds = platformIds;
		responseTime = 0;
		callbackId = java.util.concurrent.ThreadLocalRandom.current().nextLong();
		final long now = System.currentTimeMillis();
		synchronized (CALLBACKS) {
			final var iterator = CALLBACKS.long2ObjectEntrySet().iterator();
			while (iterator.hasNext()) {
				if (now - iterator.next().getValue().createdAtMillis() > CALLBACK_EXPIRY_MILLIS) {
					iterator.remove();
				}
			}
			CALLBACKS.put(callbackId, new PendingCallback(callback, now));
		}
	}

	/** Drop unanswered callbacks when the connection ends so they cannot accumulate across sessions. */
	public static void clearCallbacks() {
		synchronized (CALLBACKS) {
			CALLBACKS.clear();
		}
	}

	private PacketFetchArrivals(long responseTime, ObjectArrayList<ArrivalResponse> arrivalResponses, long callbackId) {
		platformIds = new LongAVLTreeSet();
		this.responseTime = responseTime;
		arrivalResponses.forEach(arrivalResponse -> responses.add(Utilities.getJsonObjectFromData(arrivalResponse).toString()));
		this.callbackId = callbackId;
	}

	@Override
	public void write(PacketBufferSender packetBufferSender) {
		packetBufferSender.writeInt(platformIds.size());
		platformIds.forEach(packetBufferSender::writeLong);
		packetBufferSender.writeLong(responseTime);
		packetBufferSender.writeInt(responses.size());
		responses.forEach(packetBufferSender::writeString);
		packetBufferSender.writeLong(callbackId);
	}

	@Override
	public void runServer(MinecraftServer minecraftServer, ServerPlayer serverPlayerEntity) {
		final ArrivalsCacheServer instance = ArrivalsCacheServer.getInstance(serverPlayerEntity.serverLevel());
		RegistryServer.sendPacketToClient(serverPlayerEntity, new PacketFetchArrivals(instance.getMillisOffset() + System.currentTimeMillis(), instance.requestArrivals(platformIds), callbackId));
	}

	@Override
	public void runClient() {
		final PendingCallback pending;
		synchronized (CALLBACKS) {
			pending = CALLBACKS.remove(callbackId);
		}
		if (pending != null) {
			pending.callback().accept(responseTime, responses.stream().map(response -> new ArrivalResponse(new JsonReader(Utilities.parseJson(response)))).collect(Collectors.toCollection(ObjectArrayList::new)));
		}
	}

	@FunctionalInterface
	public interface Callback {
		void accept(long responseTime, ObjectList<ArrivalResponse> arrivalResponseList);
	}
}
