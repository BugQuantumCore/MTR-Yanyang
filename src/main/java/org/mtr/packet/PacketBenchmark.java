package org.mtr.packet;

/**
 * Server-to-client packet telling the requesting client to start or stop a frame-time
 * benchmark ({@link org.mtr.tool.BenchmarkManager}). Sent by the {@code /mtr benchmark}
 * command family; the server never reads one.
 */
public final class PacketBenchmark extends PacketHandler {

	private final boolean start;
	private final int seconds;
	private final boolean orbit;

	public PacketBenchmark(PacketBufferReceiver packetBufferReceiver) {
		start = packetBufferReceiver.readBoolean();
		seconds = packetBufferReceiver.readInt();
		orbit = packetBufferReceiver.readBoolean();
	}

	public PacketBenchmark(boolean start, int seconds, boolean orbit) {
		this.start = start;
		this.seconds = seconds;
		this.orbit = orbit;
	}

	@Override
	public void write(PacketBufferSender packetBufferSender) {
		packetBufferSender.writeBoolean(start);
		packetBufferSender.writeInt(seconds);
		packetBufferSender.writeBoolean(orbit);
	}

	@Override
	public void runClient() {
		if (start) {
			org.mtr.tool.BenchmarkManager.start(seconds, orbit);
		} else {
			org.mtr.tool.BenchmarkManager.stop();
		}
	}
}
