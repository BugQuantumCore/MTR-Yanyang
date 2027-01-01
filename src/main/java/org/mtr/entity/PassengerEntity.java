package org.mtr.entity;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.util.Mth;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.attributes.AttributeSupplier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

import java.util.UUID;

/**
 * The {@code mtr:passenger} entity: a real, server-spawned and client-tracked mob that represents
 * one Transport Simulation Core AI passenger.
 *
 * <p><b>Vanilla mob anatomy.</b> The entity extends {@link PathfinderMob}, uses the ordinary
 * {@code 0.6 x 1.8} standing dimensions (eye height {@code 1.62}, the same proportions as a
 * player), has a normal living-entity bounding box (so the player collides with it through the
 * vanilla entity-collision path instead of a custom block-shaped box), and registers no AI
 * goals. Its attributes declare a normal health pool and a walking-speed range plus the vanilla
 * {@code 0.6} step height.</p>
 *
 * <p><b>Movement and animation.</b> The server manager feeds the entity the TSC-derived target
 * pose each snapshot. On foot the entity walks there through vanilla physics: it turns toward
 * the target, drives {@code zza}/{@code speed} so {@code LivingEntity#travel} accelerates it
 * against block friction, gravity and collisions (and hops over a one-block ledge when blocked
 * and the target is above), and vanilla {@code calculateEntityAnimation} fills
 * {@code walkAnimation} from the <em>actual</em> per-tick displacement. The renderer consumes
 * that same {@code walkAnimation} through the player model's {@code setupAnim}, so limb swing,
 * arm counter-swing, body yaw and head pitch stay in lockstep with real movement and settle
 * smoothly when the passenger stops — the passenger never slides in a static pose.</p>
 *
 * <p><b>On-board passengers.</b> When riding a vehicle the target is a moving vehicle pose.
 * The entity disables gravity, follows the target (with the vehicle velocity passed in by the
 * manager for smooth per-tick interpolation), and suppresses walk animation via the synced
 * on-vehicle flag: a standing passenger inside a moving train keeps a standing pose rather than
 * running in place.</p>
 *
 * <p><b>Persistence.</b> Passengers are projections of the live simulator: they never despawn
 * (custom persistence, no distance removal), never take damage or fall damage, and are never
 * written to the level save ({@link #shouldBeSaved()} is {@code false}); the manager recreates
 * them from the simulator when the world loads again.</p>
 */
public class PassengerEntity extends PathfinderMob {

	/** Standing hit-box width in blocks (same as a player). */
	public static final float WIDTH = 0.6F;
	/** Standing hit-box height in blocks (same as a player). */
	public static final float HEIGHT = 1.8F;
	/** Eye height in blocks. */
	public static final float EYE_HEIGHT = 1.62F;
	/** Maximum on-foot walking speed in blocks per tick (about 4.3 blocks per second). */
	public static final double MAX_WALK_SPEED = 0.215D;

	private static final float MAX_TURN_PER_TICK = 14.0F;
	private static final float VEHICLE_TURN_PER_TICK = 30.0F;
	private static final double STOP_DISTANCE = 0.22D;
	private static final double SNAP_DISTANCE_SQUARED = 64.0D;
	/**
	 * Converts a desired ground speed (blocks/tick) into the {@code LivingEntity#setSpeed}
	 * acceleration input. With default block friction the ground terminal speed is about
	 * {@code 2.17 x} that input, so {@code 4.3 blocks/s} (0.215 blocks/tick) needs roughly 0.1.
	 */
	private static final double SPEED_SCALE = 0.46D;
	private static final double VEHICLE_CORRECTION = 0.25D;

	private static final EntityDataAccessor<Boolean> DATA_ON_VEHICLE = SynchedEntityData.defineId(PassengerEntity.class, EntityDataSerializers.BOOLEAN);

	private boolean hasTarget;
	private double targetX;
	private double targetY;
	private double targetZ;
	private float targetYaw;
	/** Desired ground speed in blocks per tick (0 when standing). */
	private double targetSpeed;
	private boolean targetOnVehicle;
	/** Foreign-vehicle velocity in blocks per tick, used to interpolate on-board passengers. */
	private double targetVelocityX;
	private double targetVelocityY;
	private double targetVelocityZ;

	/** Last walking input applied on the server (blocks per tick), exposed for diagnostics. */
	private double lastWalkSpeed;

	public PassengerEntity(EntityType<? extends PassengerEntity> entityType, Level level) {
		super(entityType, level);
		setPersistenceRequired();
		setInvulnerable(true);
	}

	/**
	 * Attribute supplier for {@code mtr:passenger}. The movement speed is a normal mob value;
	 * walking speed is driven per tick through {@code setSpeed} from the TSC target.
	 */
	public static AttributeSupplier.Builder createAttributes() {
		return Mob.createMobAttributes()
				.add(Attributes.MAX_HEALTH, 20.0D)
				.add(Attributes.MOVEMENT_SPEED, 0.12D)
				.add(Attributes.STEP_HEIGHT, 0.6D)
				.add(Attributes.SAFE_FALL_DISTANCE, 1024.0D)
				.add(Attributes.FALL_DAMAGE_MULTIPLIER, 0.0D);
	}

	@Override
	protected void registerGoals() {
		// Passenger motion is driven by the TSC target; no vanilla AI goals are needed.
	}

	@Override
	protected void defineSynchedData(SynchedEntityData.Builder builder) {
		super.defineSynchedData(builder);
		builder.define(DATA_ON_VEHICLE, false);
	}

	/**
	 * Stable passenger id encoded in the entity UUID ({@code new UUID(passengerId, 0)}), so the
	 * client can resolve the same deterministic skin without an extra sync packet.
	 */
	public long getPassengerId() {
		final UUID uuid = getUUID();
		return uuid == null ? 0L : uuid.getMostSignificantBits();
	}

	/** @return whether this passenger is currently being carried by a vehicle */
	public boolean isOnVehiclePassenger() {
		return entityData.get(DATA_ON_VEHICLE);
	}

	/** @return the walking input last applied on the server, in blocks per tick */
	public double getLastWalkSpeed() {
		return lastWalkSpeed;
	}

	/**
	 * Sets the next movement target. Called on the server thread by the passenger manager.
	 *
	 * @param x        target feet X
	 * @param y        target feet Y
	 * @param z        target feet Z
	 * @param yaw      entity yaw in vanilla degrees
	 * @param speed    desired walking speed in blocks per tick (0 while standing)
	 * @param onVehicle whether the target is a moving vehicle pose
	 * @param vx       per-tick vehicle velocity X (only used when {@code onVehicle})
	 * @param vy       per-tick vehicle velocity Y
	 * @param vz       per-tick vehicle velocity Z
	 */
	public void setPassengerTarget(double x, double y, double z, float yaw, double speed, boolean onVehicle, double vx, double vy, double vz) {
		targetX = x;
		targetY = y;
		targetZ = z;
		targetYaw = yaw;
		targetSpeed = speed;
		targetOnVehicle = onVehicle;
		targetVelocityX = vx;
		targetVelocityY = vy;
		targetVelocityZ = vz;
		hasTarget = true;
		if (entityData.get(DATA_ON_VEHICLE) != onVehicle) {
			entityData.set(DATA_ON_VEHICLE, onVehicle);
		}
	}

	@Override
	public void aiStep() {
		if (!level().isClientSide && hasTarget) {
			applyServerMovement();
		}
		super.aiStep();
	}

	private void applyServerMovement() {
		if (targetOnVehicle) {
			applyVehicleMovement();
			return;
		}
		applyWalkingMovement();
	}

	private void applyVehicleMovement() {
		setNoGravity(true);
		zza = 0.0F;
		setSpeed(0.0F);
		lastWalkSpeed = 0.0D;

		final double errorX = targetX - getX();
		final double errorY = targetY - getY();
		final double errorZ = targetZ - getZ();
		if (errorX * errorX + errorY * errorY + errorZ * errorZ > SNAP_DISTANCE_SQUARED) {
			setPos(targetX, targetY, targetZ);
		} else {
			setPos(
					getX() + targetVelocityX + errorX * VEHICLE_CORRECTION,
					getY() + targetVelocityY + errorY * VEHICLE_CORRECTION,
					getZ() + targetVelocityZ + errorZ * VEHICLE_CORRECTION
			);
		}
		setDeltaMovement(Vec3.ZERO);
		final float yaw = rotateTowards(getYRot(), targetYaw, VEHICLE_TURN_PER_TICK);
		setYRot(yaw);
		setYBodyRot(yaw);
		setYHeadRot(yaw);
	}

	private void applyWalkingMovement() {
		setNoGravity(false);
		final double differenceX = targetX - getX();
		final double differenceZ = targetZ - getZ();
		final double horizontalDistance = Math.sqrt(differenceX * differenceX + differenceZ * differenceZ);
		final float desiredYaw = horizontalDistance > 1.0E-4D ? (float) (Math.toDegrees(Math.atan2(differenceZ, differenceX)) - 90.0D) : getYRot();
		final float yaw = rotateTowards(getYRot(), desiredYaw, MAX_TURN_PER_TICK);
		setYRot(yaw);
		setYBodyRot(yaw);
		setYHeadRot(yaw);

		final boolean wantsToMove = targetSpeed > 1.0E-4D || horizontalDistance > STOP_DISTANCE;
		if (wantsToMove && horizontalDistance > 1.0E-4D) {
			final double pace = targetSpeed > 0 ? Math.min(targetSpeed, MAX_WALK_SPEED) : 0.0D;
			// Chase a continuously moving TSC target at its pace, speeding up when lagging
			// behind, and ease down to a stop over the last fraction of a block.
			final double catchUp = Math.min(MAX_WALK_SPEED, Math.max(pace, horizontalDistance * 0.30D));
			final double yawError = Math.abs(Mth.wrapDegrees(desiredYaw - yaw));
			final double turnFactor = Math.max(0.25D, Math.cos(Math.toRadians(Math.min(90.0D, yawError))));
			zza = 1.0F;
			setSpeed((float) (Math.max(catchUp, 0.035D) * turnFactor * SPEED_SCALE));
			lastWalkSpeed = catchUp;
		} else {
			zza = 0.0F;
			setSpeed(0.0F);
			lastWalkSpeed = 0.0D;
		}

		// Natural step-up: jump when blocked by a one-block ledge while the target is above.
		if (horizontalCollision && onGround() && targetY > getY() + 0.45D) {
			final Vec3 velocity = getDeltaMovement();
			setDeltaMovement(velocity.x, 0.42D, velocity.z);
		}
	}

	@Override
	protected void updateWalkAnimation(float distance) {
		if (isOnVehiclePassenger()) {
			// A passenger carried by a vehicle is standing still relative to the vehicle;
			// without this the vehicle's world-space motion would drive a running-in-place cycle.
//? if >= 1.21.4 {
			walkAnimation.update(0.0F, 0.4F, 1.0F);
//? } else {
			/*walkAnimation.update(0.0F, 0.4F);
*///? }
		} else {
			super.updateWalkAnimation(distance);
		}
	}

	/** Rotates an angle toward a target by at most {@code maxStep} degrees, taking the short way around. */
	private static float rotateTowards(float current, float target, float maxStep) {
		final float difference = Mth.wrapDegrees(target - current);
		if (Math.abs(difference) <= maxStep) {
			return target;
		}
		return current + Math.copySign(maxStep, difference);
	}

	@Override
	public boolean removeWhenFarAway(double distanceToClosestPlayer) {
		return false;
	}

	@Override
	public boolean requiresCustomPersistence() {
		return true;
	}

	@Override
	public void checkDespawn() {
		// Lifetime is owned by the passenger manager, never by vanilla distance despawn rules.
	}

	@Override
	public boolean shouldBeSaved() {
		return false;
	}

	@Override
	public boolean causeFallDamage(float fallDistance, float damageMultiplier, DamageSource damageSource) {
		return false;
	}

	@Override
	public void addAdditionalSaveData(CompoundTag compoundTag) {
		// Never persisted (shouldBeSaved() is false); no extra passenger state is serialized.
	}

	@Override
	public void readAdditionalSaveData(CompoundTag compoundTag) {
	}
}
