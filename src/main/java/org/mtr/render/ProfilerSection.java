package org.mtr.render;

/**
 * Spark / F3-pie-compatible profiler section around one MTR pipeline stage: use from the
 * render thread as
 * {@code try (final ProfilerSection ignored = ProfilerSection.push("mtr.stage")) { ... }}.
 *
 * <p>1.21.1 wraps {@code Minecraft#getProfiler()} push/pop, so sampling profilers and the
 * F3 pie chart see MTR's stages. 1.21.4 removed the global client frame profiler
 * entirely ({@code Minecraft#getProfiler()} is gone and no client class holds a
 * {@code ProfilerFiller} any more — the pie chart moved onto the metrics recorder), so on
 * that target there is no tree to attach to and the sections are inert; samplers like
 * Spark instrument 1.21.4 through their own engine instead.</p>
 */
//? if >= 1.21.4 {
public final class ProfilerSection implements AutoCloseable {

        private ProfilerSection() {
        }

        public static ProfilerSection push(String name) {
                return new ProfilerSection();
        }

        @Override
        public void close() {
        }
}
//? } else {
/*
public final class ProfilerSection implements AutoCloseable {

        private final net.minecraft.util.profiling.ProfilerFiller profiler;

        private ProfilerSection(net.minecraft.util.profiling.ProfilerFiller profiler) {
                this.profiler = profiler;
        }

        public static ProfilerSection push(String name) {
                final net.minecraft.util.profiling.ProfilerFiller profiler = net.minecraft.client.Minecraft.getInstance().getProfiler();
                profiler.push(name);
                return new ProfilerSection(profiler);
        }

        @Override
        public void close() {
                profiler.pop();
        }
}
*///? }
