pluginManagement {
	repositories {
		// Stonecutter 0.10-alpha.8 is vendored (Maven repository layout, matching
		// the published artifact checksums) so CI does not depend on
		// maven.kikugie.dev, which intermittently times out and failed every
		// build target during the yanyang.30 build. The remote repositories
		// remain below for any other plugin or future version bump.
		maven {
			url = uri(rootDir.resolve("gradle/vendor-maven"))
		}
		// maven.kikugie.dev is omitted: Stonecutter is vendored above and the
		// host currently times out, which stalled or failed plugin resolution
		// for the other build plugins. Re-add it only for a future Stonecutter
		// version bump.
		gradlePluginPortal()
		maven("https://maven.fabricmc.net/")
		maven("https://maven.neoforged.net/releases/")
	}
}

plugins {
	id("dev.kikugie.stonecutter") version "0.10-alpha.8"
	id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
	// pinned: the dynamic "+" resolution needs a full portal metadata
	// listing, which intermittently fails (and red CI runs proved it)
	//(adoption): revisit when a newer resolver is required
}

stonecutter {
	create(rootProject) {
		mapBuilds { _, node ->
			"build-${node.project.substringAfter('-')}.gradle.kts"
		}

		versions(
			"1.21.1-fabric" to "1.21.1",
			"1.21.1-neoforge" to "1.21.1",
			"1.21.4-fabric" to "1.21.4",
			"1.21.4-neoforge" to "1.21.4",
		)

		vcsVersion = "1.21.4-fabric"
	}
}

rootProject.name = "Minecraft-Transit-Railway"
