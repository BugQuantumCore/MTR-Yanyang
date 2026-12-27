package org.mtr.client;

import com.mojang.authlib.GameProfile;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.RemotePlayer;
import net.minecraft.client.resources.PlayerSkin;
import net.minecraft.world.phys.Vec3;
import org.mtr.render.PassengerSkinManager;

/**
 * A real client-side {@code minecraft:player} entity representing one AI passenger.
 *
 * <p>Unlike the old render-only {@code RemotePlayer} cached in PassengerRenderCache, this
 * entity is registered in the {@link ClientLevel} entity store (and therefore in
 * {@code ClientLevel#players()} and the client tick list, because {@code Player#isAlwaysTicking}
 * is {@code true}) with the passenger's stable UUID ({@code new UUID(id, 0)}) and name, so other
 * client mods (minimaps, entity renderers, interaction mods) can discover and query it as a
 * normal player entity. It is drawn by the vanilla {@code PlayerRenderer} with the ordinary
 * player model, skin (from {@link #getSkin()}), vanilla walk animation and name tag; MTR does
 * not schedule a second passenger model draw for it.</p>
 *
 * <p><b>Player-identical behaviour.</b> The entity uses the normal {@code RemotePlayer} tick,
 * bounding box, picking/pushing and name-display rules without overrides. The TSC-driven
 * passenger pose is handed in whenever the MTR renderer samples it (potentially several times
 * per tick during world rendering); the latest pose is applied <b>once per client tick</b> in
 * {@link #tick()} through vanilla's remote-player interpolation ({@link #lerpTo} /
 * {@link #lerpHeadTo}) and per-tick velocity. Vanilla's {@code RemotePlayer#tick} then runs
 * {@code calculateEntityAnimation} over the real per-tick displacement, filling
 * {@code walkAnimation} with the standard {@code min(distance * 4, 1)} speed and {@code 0.4}
 * smoothing — the same walk-animation state an ordinary remote player exposes to model
 * renderers and mods. Applying the target per render frame instead would consume several
 * {@code lerpTo} calls per tick, halve the effective displacement/velocity, and feed
 * per-frame (not per-tick) motion into the animation and velocity readers.</p>
 *
 * <p>The bounding box is the ordinary player 0.6 &times; 1.8 standing box, the entity is
 * pickable and pushable through the inherited {@code Player} behaviour (no overrides), and
 * its {@code deltaMovement} carries the interpolated per-tick velocity so velocity readers
 * (limb/cape/bob models and mods) see normal player motion.</p>
 */
public final class AiPassengerEntity extends RemotePlayer {

	/** Remote-player interpolation steps, matching vanilla's movement-packet handling. */
	private static final int INTERPOLATION_STEPS = 2;
	/** Target jumps beyond this distance (blocks) snap instead of gliding across the world. */
	private static final double TELEPORT_DISTANCE_SQUARED = 64.0D;
	/** Maximum per-axis velocity reported through {@code deltaMovement} (blocks/tick). */
	private static final double MAX_VELOCITY_PER_TICK = 1.0D;

	private final long passengerId;

	/** Latest pose supplied by the MTR renderer, consumed by the next client tick. */
	private boolean hasPendingPose;
	private boolean pendingSnap;
	private double pendingX;
	private double pendingY;
	private double pendingZ;
	private float pendingYaw;
	private float pendingPitch;

	/** Last applied target (kept for diagnostics and tests). */
	private double targetX;
	private double targetY;
	private double targetZ;
	private float targetYaw;
	private float targetPitch;

	public AiPassengerEntity(ClientLevel level, GameProfile profile, long passengerId) {
		super(level, profile);
		this.passengerId = passengerId;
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

	/**
	 * Records the deterministic passenger pose for the next client tick. May be called several
	 * times per tick (once per render frame); only the latest pose is applied, and only once
	 * per tick, so vanilla remote-player interpolation and {@code calculateEntityAnimation}
	 * see normal per-tick motion.
	 *
	 * @param x           world X
	 * @param y           world Y (feet)
	 * @param z           world Z
	 * @param yawDegrees  entity yaw in vanilla degrees (already converted from the TSC heading)
	 * @param pitchDegrees head pitch in vanilla degrees
	 */
	public void syncState(double x, double y, double z, float yawDegrees, float pitchDegrees) {
		if (!hasPendingPose) {
			// First sighting: place immediately so the entity is never rendered at the origin
			// and its first tick has no stale interpolation state to consume.
			applySnap(x, y, z, yawDegrees, pitchDegrees);
			pendingSnap = true;
		}
		pendingX = x;
		pendingY = y;
		pendingZ = z;
		pendingYaw = yawDegrees;
		pendingPitch = pitchDegrees;
		hasPendingPose = true;
	}

	@Override
	public void tick() {
		if (hasPendingPose) {
			hasPendingPose = false;
			applyPendingPose();
		}
		// AbstractClientPlayer#tick -> Player#tick (RemotePlayer#aiStep consumes the lerp
		// steps and updates player bob/swing/pushing) and then RemotePlayer's
		// calculateEntityAnimation, which derives walkAnimation from this tick's movement.
		super.tick();
	}

	/**
	 * Applies the pose recorded since the previous tick exactly like a movement packet:
	 * genuine teleports / first sightings place the entity; normal updates feed vanilla's
	 * remote-player interpolation ({@link #lerpTo} / {@link #lerpHeadTo}) and per-tick
	 * velocity. The following {@code super.tick()} consumes one interpolation step.
	 */
	private void applyPendingPose() {
		final double dx = pendingX - getX();
		final double dy = pendingY - getY();
		final double dz = pendingZ - getZ();
		final double distanceSquared = dx * dx + dy * dy + dz * dz;
		final boolean snap = pendingSnap || !Double.isFinite(distanceSquared) || distanceSquared > TELEPORT_DISTANCE_SQUARED;
		pendingSnap = false;
		if (snap) {
			applySnap(pendingX, pendingY, pendingZ, pendingYaw, pendingPitch);
		} else {
			lerpTo(pendingX, pendingY, pendingZ, pendingYaw, pendingPitch, INTERPOLATION_STEPS);
			lerpHeadTo(pendingYaw, INTERPOLATION_STEPS);
			setYBodyRot(pendingYaw);
			// Per-tick velocity (blocks/tick) for bob / limb / velocity readers, clamped so
			// a render stall or long frame cannot shove nearby entities across the world.
			setDeltaMovement(
					clampVelocity(dx),
					clampVelocity(dy),
					clampVelocity(dz)
			);
			setOnGround(true);
		}
		targetX = pendingX;
		targetY = pendingY;
		targetZ = pendingZ;
		targetYaw = pendingYaw;
		targetPitch = pendingPitch;
	}

	private void applySnap(double x, double y, double z, float yawDegrees, float pitchDegrees) {
		setPos(x, y, z);
		setRot(yawDegrees, pitchDegrees);
		setYHeadRot(yawDegrees);
		setYBodyRot(yawDegrees);
		setOldPosAndRot();
		// Clear any remaining interpolation from earlier targets (steps = 0).
		lerpTo(x, y, z, yawDegrees, pitchDegrees, 0);
		lerpHeadTo(yawDegrees, 0);
		setDeltaMovement(Vec3.ZERO);
		setOnGround(true);
	}

	private static double clampVelocity(double value) {
		if (!Double.isFinite(value)) {
			return 0;
		}
		return Math.max(-MAX_VELOCITY_PER_TICK, Math.min(MAX_VELOCITY_PER_TICK, value));
	}

	public double getTargetX() {
		return targetX;
	}

	public double getTargetY() {
		return targetY;
	}

	public double getTargetZ() {
		return targetZ;
	}

	public float getTargetYaw() {
		return targetYaw;
	}

	public float getTargetPitch() {
		return targetPitch;
	}

	/** Current walking speed reported by the vanilla walk animation (0..1), for renderers/tests. */
	public float getWalkAnimationAmount() {
		return Math.min(walkAnimation.speed(), 1.0F);
	}
}
