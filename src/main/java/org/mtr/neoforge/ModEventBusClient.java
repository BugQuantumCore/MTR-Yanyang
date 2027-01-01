package org.mtr.neoforge;

//? if neoforge {

/*import net.minecraft.client.KeyMapping;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent;
import net.neoforged.neoforge.client.event.EntityRenderersEvent;
import net.neoforged.neoforge.client.event.RegisterColorHandlersEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.event.TextureAtlasStitchedEvent;
import net.neoforged.neoforge.event.level.ChunkEvent;
import org.mtr.MTR;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;

import java.util.function.BiConsumer;
import java.util.function.Consumer;

@EventBusSubscriber(modid = MTR.MOD_ID, bus = EventBusSubscriber.Bus.MOD, value = Dist.CLIENT)
public final class ModEventBusClient {

	public static BiConsumer<ClientLevel, ChunkAccess> chunkLoadConsumer = null;
	public static BiConsumer<ClientLevel, ChunkAccess> chunkUnloadConsumer = null;
	public static Runnable resourceReloadRunnable = null;
	public static final ObjectArrayList<Runnable> CLIENT_OBJECTS_TO_REGISTER = new ObjectArrayList<>();
	public static final ObjectArrayList<Consumer<EntityRenderersEvent.RegisterRenderers>> BLOCK_ENTITY_RENDERERS = new ObjectArrayList<>();
	public static final ObjectArrayList<Consumer<EntityRenderersEvent.RegisterRenderers>> ENTITY_RENDERERS = new ObjectArrayList<>();
	public static final ObjectArrayList<KeyMapping> KEY_BINDINGS = new ObjectArrayList<>();
	public static final ObjectArrayList<Consumer<RegisterColorHandlersEvent.Block>> BLOCK_COLORS = new ObjectArrayList<>();

	@SubscribeEvent
	public static void registerClient(FMLClientSetupEvent event) {
		CLIENT_OBJECTS_TO_REGISTER.forEach(Runnable::run);
	}

	@SubscribeEvent
	public static void chunkLoad(ChunkEvent.Load event) {
		if (chunkLoadConsumer != null && event.getLevel() instanceof ClientLevel clientWorld) {
			chunkLoadConsumer.accept(clientWorld, event.getChunk());
		}
	}

	@SubscribeEvent
	public static void chunkUnload(ChunkEvent.Unload event) {
		if (chunkUnloadConsumer != null && event.getLevel() instanceof ClientLevel clientWorld) {
			chunkUnloadConsumer.accept(clientWorld, event.getChunk());
		}
	}

	@SubscribeEvent
	public static void registerBlockEntityRenderers(EntityRenderersEvent.RegisterRenderers event) {
		BLOCK_ENTITY_RENDERERS.forEach(consumer -> consumer.accept(event));
		ENTITY_RENDERERS.forEach(consumer -> consumer.accept(event));
	}

	@SubscribeEvent
	public static void registerKeyMappings(RegisterKeyMappingsEvent event) {
		KEY_BINDINGS.forEach(event::register);
	}

	@SubscribeEvent
	public static void registerBlockColors(RegisterColorHandlersEvent.Block event) {
		BLOCK_COLORS.forEach(consumer -> consumer.accept(event));
	}

	// The custom-resource reload runs once the block atlas has been stitched. The atlas
	// was renamed from textures/atlas/blocks.png to textures/atlas/block_textures.png in
	// 1.21.2, so a literal blocks.png suffix never matched on 1.21.4 and
	// CustomResourceLoader.reload() never ran: no vehicles, signs or rails loaded at all.
	// Both names are accepted: the constants that hold them differ per version
	// (InventoryMenu.BLOCK_ATLAS before 1.21.2, TextureAtlas.LOCATION_BLOCKS after) and
	// this file cannot carry a Stonecutter directive of its own. (Line comments only: the
	// whole file sits inside a Stonecutter comment scope, which a block comment's closer
	// would end early.)
	@SubscribeEvent
	public static void resourceReload(TextureAtlasStitchedEvent event) {
		final String atlasPath = event.getAtlas().location().getPath();
		if (resourceReloadRunnable != null && (atlasPath.endsWith("/blocks.png") || atlasPath.endsWith("/block_textures.png"))) {
			resourceReloadRunnable.run();
		}
	}
}

*///? }
