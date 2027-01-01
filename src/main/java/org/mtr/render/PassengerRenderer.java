package org.mtr.render;

import net.minecraft.client.model.PlayerModel;
import net.minecraft.client.model.geom.ModelLayers;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.client.renderer.entity.MobRenderer;
import net.minecraft.resources.ResourceLocation;
import org.mtr.entity.PassengerEntity;

//? if >= 1.21.4 {
import net.minecraft.client.renderer.entity.state.PlayerRenderState;

public final class PassengerRenderer extends MobRenderer<PassengerEntity, PassengerRenderer.PassengerRenderState, PlayerModel> {

	public PassengerRenderer(EntityRendererProvider.Context context) {
		super(context, new PlayerModel(context.bakeLayer(ModelLayers.PLAYER), false), 0.5F);
	}

	@Override
	public PassengerRenderState createRenderState() {
		return new PassengerRenderState();
	}

	@Override
	public void extractRenderState(PassengerEntity entity, PassengerRenderState state, float partialTick) {
		super.extractRenderState(entity, state, partialTick);
		state.passengerId = entity.getPassengerId();
		state.skin = PassengerSkinManager.getSkin(state.passengerId);
		// Match a normally rendered player: skin model parts and overlay layers all enabled.
		state.showHat = true;
		state.showJacket = true;
		state.showLeftPants = true;
		state.showRightPants = true;
		state.showLeftSleeve = true;
		state.showRightSleeve = true;
		state.showCape = false;
	}

	@Override
	public ResourceLocation getTextureLocation(PassengerRenderState state) {
		return PassengerSkinManager.getSkin(state.passengerId).texture();
	}

	/**
	 * Vanilla {@link PlayerRenderState} extended with the stable passenger id so the texture
	 * lookup can resolve the deterministic skin from {@link PassengerSkinManager}.
	 */
	public static final class PassengerRenderState extends PlayerRenderState {
		public long passengerId;
	}
}
//? } else {
/*public final class PassengerRenderer extends MobRenderer<PassengerEntity, PlayerModel<PassengerEntity>> {

	public PassengerRenderer(EntityRendererProvider.Context context) {
		super(context, new PlayerModel<>(context.bakeLayer(ModelLayers.PLAYER), false), 0.5F);
	}

	@Override
	public ResourceLocation getTextureLocation(PassengerEntity entity) {
		return PassengerSkinManager.getSkin(entity.getPassengerId()).texture();
	}
}
*///? }
