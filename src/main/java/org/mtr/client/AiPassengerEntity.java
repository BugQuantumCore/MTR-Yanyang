package org.mtr.client;

import com.mojang.authlib.GameProfile;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.RemotePlayer;
import net.minecraft.client.resources.PlayerSkin;
import net.minecraft.world.entity.Entity;
import org.mtr.render.PassengerSkinManager;

/**
 * A real client-side {@code minecraft:player} entity representing one AI passenger.
 *
 * <p>Unlike the old render-only {@code RemotePlayer} cached in PassengerRenderCache, this
 * entity is registered in the {@link ClientLevel} entity store (and therefore in
 * {@code ClientLevel#players()}) with the passenger's stable UUID ({@code new UUID(id, 0)})
 * and name, so other client mods (minimaps, entity renderers, interaction mods) can discover
 * and query it as a normal player entity. The MTR passenger renderer still owns the visual
 * presentation (walk cycle, phone pose, skin), and vanilla's automatic entity pass is
 * suppressed via {@link #shouldRenderAtSqrDistance(double)} so the passenger is never drawn
 * twice. Position / rotation / walk-animation state are refreshed by
 * {@link AiPassengerEntityManager} every render frame.</p>
 *
 * <p>No client-side player logic runs: {@link #tick()} is a no-op; the entity is driven
 * purely from the deterministic TSC simulation data.</p>
 */
public final class AiPassengerEntity extends RemotePlayer {

	private final long passengerId;

	public AiPassengerEntity(ClientLevel level, GameProfile profile, long passengerId) {
		super(level, profile);
		this.passengerId = passengerId;
		this.noPhysics = true;
		this.setInvulnerable(true);
	}

	public long getPassengerId() {
		return passengerId;
	}

	/** The passenger's skin is resolved directly from the pool, without a PlayerInfo entry. */
	@Override
	public PlayerSkin getSkin() {
		return PassengerSkinManager.getSkin(passengerId);
	}

	@Override
	public boolean isSpectator() {
		return false;
	}

	@Override
	public boolean isCreative() {
		return false;
	}

	/** Passengers keep their existing nameless presentation; mods can still read getName(). */
	@Override
	public boolean shouldShowName() {
		return false;
	}

	@Override
	public boolean isPushable() {
		return false;
	}

	@Override
	public boolean isPickable() {
		return false;
	}

	/**
	 * Suppresses vanilla's automatic entity pass: MTR draws the passenger through its own
	 * renderer and explicitly dispatches the entity when needed. Exposing this entity to other
	 * mods must not cause every AI passenger to be drawn a second time by the vanilla player
	 * renderer.
	 */
	@Override
	public boolean shouldRenderAtSqrDistance(double distance) {
		return false;
	}

	/** State is driven from the TSC snapshot, never from client-side player physics/input. */
	@Override
	public void tick() {
	}

	/**
	 * Applies the deterministic passenger pose.
	 *
	 * @param x           world X
	 * @param y           world Y (feet)
	 * @param z           world Z
	 * @param yawDegrees  entity yaw in vanilla degrees (already converted from the TSC heading)
	 * @param pitchDegrees head pitch in vanilla degrees
	 * @param walkingSpeed horizontal walking speed in blocks per second (0 when standing)
	 */
	public void syncState(double x, double y, double z, float yawDegrees, float pitchDegrees, double walkingSpeed) {
		setPos(x, y, z);
		setYRot(yawDegrees);
		setXRot(pitchDegrees);
		setYHeadRot(yawDegrees);
		setYBodyRot(yawDegrees);
		setOnGround(true);
		final float speed = (float) Math.max(0.0D, Math.min(1.0D, walkingSpeed / 20.0D * 4.0D));
		final float amount = walkingSpeed > 0.01D ? 1.0F : 0.0F;
//? if >= 1.21.4 {
		walkAnimation.update(speed, amount, 1.0F);
//? } else {
		/*walkAnimation.update(speed, amount);
//
*///? }
	}
}
