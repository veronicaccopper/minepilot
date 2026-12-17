package dev.minepilot.client.world;

import dev.minepilot.client.nav.LocalPathfinder;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Enforces realistic world interaction:
 * - True Line-of-Sight raycasts (never break/place through another block)
 * - Smooth crosshair aiming
 * - Lava-flow hazard detection (never break a block with lava behind/above it)
 * - Submerged block protection (never mine underwater blocks)
 * - Tool-aware obstacle clearing (soft obstacles OR solid blocks with a proper tool)
 */
public final class InteractionHelper {
	public record LosResult(boolean clear, BlockPos hitPos, Direction hitFace, Vec3 hitVec) {}

	private InteractionHelper() {}

	/**
	 * Performs real raycasts from the player's eye position to the center and visible faces of target.
	 * Returns clear=true ONLY if a ray hits target directly without any other block obstructing it.
	 */
	public static LosResult raycastBlock(Minecraft client, BlockPos target, double maxReach) {
		LocalPlayer player = client.player;
		Level level = client.level;
		if (player == null || level == null || target == null) {
			return new LosResult(false, null, Direction.UP, Vec3.ZERO);
		}

		Vec3 eye = player.getEyePosition();
		Vec3 center = Vec3.atCenterOf(target);
		if (eye.distanceTo(center) > maxReach + 0.6) {
			return new LosResult(false, null, Direction.UP, center);
		}

		// Candidate points: center plus inset points on each face toward player
		Vec3[] candidates = new Vec3[]{
			center,
			center.add(0, 0.42, 0),
			center.add(0, -0.42, 0),
			center.add(0.42, 0, 0),
			center.add(-0.42, 0, 0),
			center.add(0, 0, 0.42),
			center.add(0, 0, -0.42)
		};

		BlockHitResult firstBlocker = null;
		for (Vec3 pt : candidates) {
			if (eye.distanceTo(pt) > maxReach) continue;
			BlockHitResult hit = level.clip(new ClipContext(
				eye, pt, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player
			));
			if (hit.getType() == HitResult.Type.BLOCK) {
				if (hit.getBlockPos().equals(target)) {
					return new LosResult(true, target, hit.getDirection(), hit.getLocation());
				}
				if (firstBlocker == null) {
					firstBlocker = hit;
				}
			}
		}

		if (firstBlocker != null) {
			return new LosResult(false, firstBlocker.getBlockPos(), firstBlocker.getDirection(), firstBlocker.getLocation());
		}
		return new LosResult(false, null, Direction.UP, center);
	}

	/**
	 * Smoothly rotates player yaw/pitch toward targetVec (human-like aim speed).
	 * Returns true when aligned within toleranceDeg.
	 */
	public static boolean smoothAimAt(LocalPlayer player, Vec3 targetVec, float maxStepDeg, float toleranceDeg) {
		if (Minecraft.getInstance().screen != null) return false;
		Vec3 eye = player.getEyePosition();
		double dx = targetVec.x - eye.x;
		double dy = targetVec.y - eye.y;
		double dz = targetVec.z - eye.z;
		double horiz = Math.sqrt(dx * dx + dz * dz);

		float desiredYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
		float desiredPitch = (float) Mth.clamp(-Math.toDegrees(Math.atan2(dy, horiz)), -90.0, 90.0);

		float yawDiff = Mth.wrapDegrees(desiredYaw - player.getYRot());
		float pitchDiff = desiredPitch - player.getXRot();

		float nextYaw = player.getYRot() + Mth.clamp(yawDiff, -maxStepDeg, maxStepDeg);
		float nextPitch = Mth.clamp(player.getXRot() + Mth.clamp(pitchDiff, -maxStepDeg, maxStepDeg), -90.0f, 90.0f);

		player.setYRot(nextYaw);
		player.setXRot(nextPitch);

		return Math.abs(yawDiff) <= toleranceDeg && Math.abs(pitchDiff) <= toleranceDeg;
	}

	/**
	 * Detects if breaking pos could release adjacent lava (source or flowing) into the player.
	 */
	public static boolean isUnsafeToBreakDueToLava(Level level, BlockPos pos) {
		if (level == null || pos == null) return false;
		// Check all 6 direct neighbors
		for (Direction d : Direction.values()) {
			BlockPos n = pos.relative(d);
			BlockState s = level.getBlockState(n);
			if (s.is(Blocks.LAVA) || s.getFluidState().is(FluidTags.LAVA)) {
				return true;
			}
		}
		// Check diagonal above (lava sitting 1 block up & 1 block out can flow down immediately)
		BlockPos up = pos.above();
		for (Direction d : Direction.Plane.HORIZONTAL) {
			BlockState s = level.getBlockState(up.relative(d));
			if (s.is(Blocks.LAVA) || s.getFluidState().is(FluidTags.LAVA)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Returns true if the block is underwater or directly covered by water.
	 */
	public static boolean isSubmergedBlock(Level level, BlockPos pos) {
		if (level == null || pos == null) return false;
		if (isWaterState(level.getBlockState(pos))) return true;
		if (isWaterState(level.getBlockState(pos.above()))) return true;
		// If at least 2 horizontal neighbors are water, it's effectively underwater / submerged cavity
		int waterSides = 0;
		for (Direction d : Direction.Plane.HORIZONTAL) {
			if (isWaterState(level.getBlockState(pos.relative(d)))) {
				waterSides++;
			}
		}
		return waterSides >= 2;
	}

	private static boolean isWaterState(BlockState s) {
		return s.is(Blocks.WATER) || s.getFluidState().is(FluidTags.WATER);
	}

	/**
	 * True if an obstructing block can safely be cleared:
	 * - Never if lava could flow out when broken
	 * - Never bedrock / unbreakable
	 * - Allowed if soft obstacle (leaves/grass/etc.) OR player has a proper tool for it
	 */
	public static boolean canBreakObstacle(Minecraft client, BlockPos pos) {
		if (client == null || client.level == null || client.player == null || pos == null) return false;
		BlockState state = client.level.getBlockState(pos);
		if (state.isAir()) return false;
		if (state.getDestroySpeed(client.level, pos) < 0.0f) return false; // bedrock, etc.
		if (isUnsafeToBreakDueToLava(client.level, pos)) return false;
		if (isSubmergedBlock(client.level, pos)) return false;
		if (LocalPathfinder.isSoftObstacle(state) || LocalPathfinder.isEasySoilObstacle(state)) return true;
		return InventoryHelper.hasProperToolForBlock(client.player, state);
	}
}
