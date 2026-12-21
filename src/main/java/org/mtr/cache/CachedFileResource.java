package org.mtr.cache;

import org.jspecify.annotations.Nullable;
import org.mtr.MTR;
import org.mtr.libraries.it.unimi.dsi.fastutil.bytes.ByteArrayList;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BiConsumer;

/**
 * Represents a resource that is cached in the filesystem. The data is represented as a {@code byte} array.
 * <br/>
 * The resource also has a lifespan. After the timeout, the resource is regenerated when next requested and rewritten to the filesystem.
 */
public abstract class CachedFileResource implements AutoCloseable {


	private byte @Nullable [] data;
	private long regenerateTimeout;
	private long fetchTimeout;

	protected final Path path;
	private final int lifespan;

	private static long nextGenerationTime;

	protected CachedFileResource(Path path, int lifespan) {
		this.path = path;
		this.lifespan = lifespan;
		final long currentTime = System.currentTimeMillis();
		fetchTimeout = currentTime + lifespan + getRandomTimeoutOffset();

		if (Files.exists(path)) {
			try {
				data = Files.readAllBytes(path);
				dataUpdated(data);
				regenerateTimeout = currentTime + getRegenerateDelayMillis();
			} catch (Exception e) {
				MTR.LOGGER.error("", e);
			}
		}
	}

	/**
	 * Generate the data as necessary. If generation fails or is queued, the data can still be null.
	 */
	public final void get() {
		final long currentTime = System.currentTimeMillis();
		fetchTimeout = currentTime + lifespan + getRandomTimeoutOffset();
		// A multi-step generator (map tiles advance a few columns per call so the render
		// thread never runs 66k world queries in one frame) is allowed to continue
		// immediately; ordinary bulk generators keep the 100 ms global spacing.
		if (currentTime > regenerateTimeout && (currentTime > nextGenerationTime || isGenerationPending())) {
			generateAndWrite(data);
			if (!isGenerationPending()) {
				nextGenerationTime = currentTime + 100;
			}
		}
	}

	/**
	 * Whether {@link #generate(byte[])} is in the middle of an incremental generation and
	 * should be called again on the next {@link #get()} without waiting for the lifespan.
	 * The default implementation is one-shot.
	 */
	protected boolean isGenerationPending() {
		return false;
	}

	/** Delay before this resource regenerates again after a generation attempt. */
	protected long getRegenerateDelayMillis() {
		return lifespan + getRandomTimeoutOffset();
	}

	/**
	 * @return if this {@link CachedFileResource} hasn't been fetched in a while and can be destroyed
	 */
	public final boolean canBeRemoved() {
		return System.currentTimeMillis() > fetchTimeout;
	}

	/**
	 * Generates the main data. If the previous value is returned, nothing will be changed and nothing will be written to file.
	 *
	 * @param oldData the data that was there previously or {@code null} if nothing was previously set
	 * @return new data or the same object if nothing needs to be changed or {@code null} if the file should be deleted
	 */
	protected abstract byte @Nullable [] generate(byte @Nullable [] oldData);

	/**
	 * Called whenever the data has been updated (loaded from a file or regenerated).
	 *
	 * @param data the new data
	 */
	protected abstract void dataUpdated(byte @Nullable [] data);

	/** Releases resources on the same owner thread used by {@link #get()}. */
	@Override
	public void close() {
	}

	private void generateAndWrite(byte @Nullable [] oldData) {
		final byte[] newData = generate(oldData);

		if (newData != oldData) {
			data = newData;
			dataUpdated(data);
			try {
				if (data == null) {
					Files.deleteIfExists(path);
				} else {
					Files.write(path, data, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
				}
			} catch (Exception e) {
				MTR.LOGGER.error("", e);
			}
		}

		regenerateTimeout = System.currentTimeMillis() + getRegenerateDelayMillis();
	}

	/**
	 * Helper method to get an {@code int} value from four {@code byte} values from the array.
	 *
	 * @param data  the {@code byte} array
	 * @param index the starting index of the four values to read
	 * @return the converted {@code int} value
	 */
	public static int getInt(byte[] data, int index) {
		return (data[index] & 0xFF) << 24 | (data[index + 1] & 0xFF) << 16 | (data[index + 2] & 0xFF) << 8 | data[index + 3] & 0xFF;
	}

	/**
	 * Helper method to write an {@code int} value to four {@code byte} values in a {@link ByteArrayList}.
	 *
	 * @param byteArrayList the list to write to
	 * @param value         the {@code int} value
	 */
	protected static void writeInt(ByteArrayList byteArrayList, int value) {
		byteArrayList.add((byte) (value >>> 24));
		byteArrayList.add((byte) (value >>> 16));
		byteArrayList.add((byte) (value >>> 8));
		byteArrayList.add((byte) value);
	}

	/**
	 * Helper method to write an image pixel array to colour and repeated pixel count.
	 *
	 * @param pixels   image pixel array
	 * @param callback a {@link BiConsumer} for the colour and repeated pixel count
	 */
	protected static void writeImage(int[] pixels, BiConsumer<Integer, Byte> callback) {
		int currentColor = 0;
		int count = 0;
		for (int i = 0; i <= pixels.length; i++) {
			final int color = i == pixels.length ? currentColor + 1 : pixels[i];
			if (color != currentColor && count > 0 || count > 0xFF) {
				callback.accept(currentColor, (byte) (count - 1));
				count = 0;
			}
			currentColor = color;
			count++;
		}
	}

	private static int getRandomTimeoutOffset() {
		return ThreadLocalRandom.current().nextInt(500);
	}
}
