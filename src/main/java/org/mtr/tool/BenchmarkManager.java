package org.mtr.tool;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import org.mtr.Keys;
import org.mtr.MTR;
import org.mtr.client.MinecraftClientData;
import org.mtr.client.VulkanCompat;
import org.mtr.libraries.it.unimi.dsi.fastutil.floats.FloatArrayList;
import org.mtr.render.BakedRailRenderer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Reproducible client-side frame-time benchmark.
 *
 * <p>Started with {@code /mtr benchmark start <seconds>} (or {@code /mtr benchmark orbit
 * <seconds>} for a slow turntable camera sweep, which keeps the view changing without
 * requiring a scripted world). While running it records the interval between consecutive
 * rendered frames, then writes a JSON report with the frame-time percentiles, the
 * environment classification and the rail/vehicle counts into {@code mtr-benchmarks/}
 * under the game directory.</p>
 *
 * <p>Two reports — one captured on the baseline build and one on the candidate build, with
 * the same save, position, render distance and (ideally) vsync off / unlimited FPS — are
 * compared by {@code tools/benchmark_compare.py}, which exits non-zero when a percentile
 * regresses beyond a threshold. That turns "does this build run slower than the previous
 * one" into a machine-decidable gate instead of a code-reading opinion.</p>
 *
 * <p>All numbers are measurements of this machine at this moment; they are only comparable
 * with each other, never absolute.</p>
 */
public final class BenchmarkManager {

	private static final DateTimeFormatter FILE_TIMESTAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
	/**
	 * Camera yaw advance per frame in orbit mode — a full turn in roughly 24 seconds at
	 * 60 FPS, slow enough to keep culling stable between frames.
	 */
	private static final float ORBIT_DEGREES_PER_FRAME = 0.25F;

	private static boolean running;
	private static boolean orbit;
	private static long endNanos;
	private static long lastFrameNanos;
	private static final FloatArrayList frameTimesMillis = new FloatArrayList();

	private BenchmarkManager() {
	}

	public static boolean isRunning() {
		return running;
	}

	public static void start(int seconds, boolean orbit) {
		frameTimesMillis.clear();
		lastFrameNanos = 0;
		BenchmarkManager.orbit = orbit;
		endNanos = System.nanoTime() + seconds * 1_000_000_000L;
		running = true;
		announce(String.format("Benchmark started: %d seconds%s. Keep the same position and render distance as the baseline run; disable vsync for meaningful frame times.", seconds, orbit ? " (orbiting camera)" : ""));
	}

	public static void stop() {
		if (running) {
			finish();
		}
	}

	/**
	 * Records one rendered frame. Called from {@code MainRenderer#render} at the start of
	 * every frame; cheap enough to be a no-op call when not benchmarking.
	 */
	public static void frame() {
		if (!running) {
			return;
		}
		final long now = System.nanoTime();
		if (lastFrameNanos != 0) {
			frameTimesMillis.add((now - lastFrameNanos) / 1_000_000F);
		}
		lastFrameNanos = now;
		if (orbit) {
			final LocalPlayer player = Minecraft.getInstance().player;
			if (player != null) {
				player.setYRot(player.getYRot() + ORBIT_DEGREES_PER_FRAME);
			}
		}
		if (now >= endNanos) {
			finish();
		}
	}

	private static void finish() {
		running = false;
		if (frameTimesMillis.isEmpty()) {
			announce("Benchmark finished with no recorded frames.");
			return;
		}

		final float[] sorted = frameTimesMillis.toFloatArray();
		java.util.Arrays.sort(sorted);
		double sum = 0;
		int over50 = 0;
		int over100 = 0;
		for (int i = 0; i < sorted.length; i++) {
			sum += sorted[i];
			if (sorted[i] > 50) {
				over50++;
			}
			if (sorted[i] > 100) {
				over100++;
			}
		}

		final String report = buildReport(sorted, sum / sorted.length, over50, over100);
		Path written = null;
		try {
			final Path directory = Minecraft.getInstance().gameDirectory.toPath().resolve("mtr-benchmarks");
			Files.createDirectories(directory);
			written = directory.resolve(String.format("benchmark-%s.json", LocalDateTime.now().format(FILE_TIMESTAMP)));
			Files.writeString(written, report, StandardCharsets.UTF_8);
		} catch (IOException e) {
			MTR.LOGGER.error("Failed to write the benchmark report", e);
		}

		announce(String.format("Benchmark finished: %d frames, mean %.1f ms, p95 %.1f ms, p99 %.1f ms, %d frames over 50 ms. Report: %s",
			sorted.length, sum / sorted.length, percentile(sorted, 95), percentile(sorted, 99), over50, written == null ? "(write failed, see log)" : written));
	}

	private static String buildReport(float[] sorted, double mean, int over50, int over100) {
		final StringBuilder builder = new StringBuilder();
		builder.append("{\n");
		builder.append("  \"schema\": 1,\n");
		builder.append("  \"modVersion\": \"").append(Keys.MOD_VERSION).append("\",\n");
		builder.append("  \"timestamp\": \"").append(LocalDateTime.now().toString()).append("\",\n");
		builder.append("  \"environment\": \"").append(environmentDescription()).append("\",\n");
		builder.append("  \"orbit\": ").append(orbit).append(",\n");
		builder.append("  \"frames\": ").append(sorted.length).append(",\n");
		builder.append("  \"frameMillis\": {\n");
		builder.append("    \"min\": ").append(sorted[0]).append(",\n");
		builder.append("    \"mean\": ").append(String.format(java.util.Locale.ROOT, "%.3f", mean)).append(",\n");
		builder.append("    \"p50\": ").append(String.format(java.util.Locale.ROOT, "%.3f", percentile(sorted, 50))).append(",\n");
		builder.append("    \"p95\": ").append(String.format(java.util.Locale.ROOT, "%.3f", percentile(sorted, 95))).append(",\n");
		builder.append("    \"p99\": ").append(String.format(java.util.Locale.ROOT, "%.3f", percentile(sorted, 99))).append(",\n");
		builder.append("    \"max\": ").append(sorted[sorted.length - 1]).append("\n");
		builder.append("  },\n");
		builder.append("  \"droppedFrames\": { \"over50ms\": ").append(over50).append(", \"over100ms\": ").append(over100).append(" },\n");
		builder.append("  \"world\": {\n");
		builder.append("    \"rails\": ").append(MinecraftClientData.getInstance().railWrapperList.size()).append(",\n");
		builder.append("    \"vehicles\": ").append(MinecraftClientData.getInstance().vehicles.size()).append(",\n");
		builder.append("    \"railBatches\": ").append(BakedRailRenderer.getBatchCount()).append(",\n");
		builder.append("    \"bakedVertices\": ").append(BakedRailRenderer.getTotalBakedVertices()).append("\n");
		builder.append("  }\n");
		builder.append("}\n");
		return builder.toString();
	}

	private static double percentile(float[] sorted, double percentile) {
		final int index = (int) Math.ceil(percentile / 100 * sorted.length) - 1;
		return sorted[Math.max(0, Math.min(sorted.length - 1, index))];
	}

	private static String environmentDescription() {
		if (VulkanCompat.isRadianceActive()) {
			return "radiance-capture";
		}
		if (org.mtr.nativeobj.NativeRuntime.isActive()) {
			return "vulkanmod-native";
		}
		if (VulkanCompat.isVulkanModActive()) {
			return VulkanCompat.isBerylActive() ? "vulkanmod-beryl" : "vulkanmod-java";
		}
		return "plain-opengl";
	}

	private static void announce(String message) {
		final LocalPlayer player = Minecraft.getInstance().player;
		if (player != null) {
			player.displayClientMessage(Component.literal("[MTR Benchmark] " + message), false);
		}
		MTR.LOGGER.info("[benchmark] {}", message);
	}
}
