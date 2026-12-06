package org.mtr.packet;

import net.minecraft.client.Minecraft;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.mtr.data.SimulationConflicts;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.registry.RegistryServer;
import org.mtr.screen.ConflictsScreen;

/**
 * Client-requested snapshot of the live timetable conflicts
 * ({@link SimulationConflicts}); the response opens {@link ConflictsScreen} on the
 * requesting client.
 */
public final class PacketFetchConflicts extends PacketHandler {

	private final ObjectArrayList<SimulationConflicts.Conflict> conflicts;

	public PacketFetchConflicts(PacketBufferReceiver packetBufferReceiver) {
		conflicts = new ObjectArrayList<>();
		final int count = packetBufferReceiver.readInt();
		for (int i = 0; i < count; i++) {
			conflicts.add(new SimulationConflicts.Conflict(
					packetBufferReceiver.readLong(),
					packetBufferReceiver.readString(),
					packetBufferReceiver.readInt(),
					packetBufferReceiver.readLong(),
					packetBufferReceiver.readString(),
					packetBufferReceiver.readDouble(),
					packetBufferReceiver.readDouble(),
					packetBufferReceiver.readDouble(),
					packetBufferReceiver.readLong()
			));
		}
	}

	public PacketFetchConflicts(ObjectArrayList<SimulationConflicts.Conflict> conflicts) {
		this.conflicts = conflicts;
	}

	@Override
	public void write(PacketBufferSender packetBufferSender) {
		packetBufferSender.writeInt(conflicts.size());
		conflicts.forEach(conflict -> {
			packetBufferSender.writeLong(conflict.routeId);
			packetBufferSender.writeString(conflict.routeName);
			packetBufferSender.writeInt(conflict.routeColor);
			packetBufferSender.writeLong(conflict.vehicleId);
			packetBufferSender.writeString(conflict.vehicleName);
			packetBufferSender.writeDouble(conflict.x);
			packetBufferSender.writeDouble(conflict.y);
			packetBufferSender.writeDouble(conflict.z);
			packetBufferSender.writeLong(conflict.stoppedMillis);
		});
	}

	@Override
	public void runServer(MinecraftServer minecraftServer, ServerPlayer serverPlayerEntity) {
		RegistryServer.sendPacketToClient(serverPlayerEntity, new PacketFetchConflicts(SimulationConflicts.getSnapshot()));
	}

	@Override
	public void runClient() {
		Minecraft.getInstance().setScreen(new ConflictsScreen(conflicts));
	}
}
