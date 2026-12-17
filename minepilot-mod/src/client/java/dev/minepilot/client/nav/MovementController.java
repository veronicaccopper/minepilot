package dev.minepilot.client.nav;

import dev.minepilot.client.world.InteractionHelper;
import dev.minepilot.client.world.InventoryHelper;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.List;

/**
 * Baritone-inspired movement & in-game input controller (v0.8.0):
 * - Presses/holds Minecraft's own keyAttack / keyUse KeyMappings ONLY while inside the game
 *   (guarded by client.screen == null — NEVER sends OS-level clicks to other windows/tabs!)
 * - Proper startDestroyBlock -> continueDestroyBlock state tracking so dirt/dirt_path/obstacles
 *   always break cleanly on the first attempt
 * - 8-direction cardinal + diagonal following with predictive early jump-up timing
 * - Lightweight stuck recovery (jump + lateral nudge if stalled while not breaking)
 * - Hard lock when any UI/crafting table/inventory is open
 */
public final class MovementController {
	private static int usePulseTicks;
	private static BlockPos activeBreakPos;
	private static double lastCheckX;
	private static double lastCheckZ;
	private static int stuckTicks;
	private static int recoveryTicks;
	private static boolean recoveryLeft;

	private MovementController() {}

	public static void holdAttack(Minecraft client, boolean down) {
		if (client == null || client.options == null) return;
		if (client.screen != null) {
			client.options.keyAttack.setDown(false);
			return;
		}
		client.options.keyAttack.setDown(down);
	}

	public static void pulseUse(Minecraft client) {
		if (client == null || client.options == null || client.screen != null) return;
		client.options.keyUse.setDown(true);
		usePulseTicks = 1;
	}

	public static void clearOneShotClicks(Minecraft client) {
		if (client == null || client.options == null) return;
		if (client.screen != null) {
			client.options.keyUse.setDown(false);
			client.options.keyAttack.setDown(false);
			usePulseTicks = 0;
			return;
		}
		if (usePulseTicks > 0) {
			usePulseTicks--;
			if (usePulseTicks == 0) {
				client.options.keyUse.setDown(false);
			}
		}
	}

	public static void aimAt(LocalPlayer player, Vec3 target) {
		Minecraft client = Minecraft.getInstance();
		if (client.screen != null || player == null || target == null) return;

		Vec3 eye = player.getEyePosition();
		double dx = target.x - eye.x;
		double dy = target.y - eye.y;
		double dz = target.z - eye.z;
		double horiz = Math.sqrt(dx * dx + dz * dz);

		float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
		float pitch = (float) Mth.clamp(-Math.toDegrees(Math.atan2(dy, horiz)), -90.0, 90.0);

		player.setYRot(yaw);
		player.setXRot(pitch);
	}

	public static void aimHorizontal(LocalPlayer player, double x, double z) {
		Minecraft client = Minecraft.getInstance();
		if (client.screen != null || player == null) return;

		double dx = x - player.getX();
		double dz = z - player.getZ();
		player.setYRot((float) Math.toDegrees(Math.atan2(-dx, dz)));
	}

	public static boolean evadeImmediateThreat(Minecraft client, boolean allowSprint) {
		if (client == null || client.screen != null) {
			releaseAllKeys(client);
			return false;
		}
		LocalPlayer player = client.player;
		if (player == null || client.level == null) return false;

		Entity threat = null;
		double threatDistSq = Double.MAX_VALUE;
		for (Entity e : client.level.entitiesForRendering()) {
			if (!(e instanceof Enemy) || !e.isAlive()) continue;
			double dSq = player.distanceToSqr(e);
			double triggerDist = (e instanceof Creeper c && c.getSwellDir() > 0) ? 6.5 : 3.5;
			if (dSq <= triggerDist * triggerDist && dSq < threatDistSq) {
				threatDistSq = dSq;
				threat = e;
			}
		}

		if (threat == null) return false;

		holdAttack(client, false);
		double awayX = player.getX() - (threat.getX() - player.getX());
		double awayZ = player.getZ() - (threat.getZ() - player.getZ());
		aimHorizontal(player, awayX, awayZ);
		client.options.keyUp.setDown(true);
		client.options.keyDown.setDown(false);
		boolean inWater = player.isInWater() || player.isUnderWater();
		client.options.keyJump.setDown(inWater || (player.horizontalCollision && player.onGround()));
		boolean sprint = allowSprint && player.getFoodData().getFoodLevel() > 6;
		client.options.keySprint.setDown(sprint);
		client.options.keyShift.setDown(false);
		player.setSprinting(sprint);
		return true;
	}

	public static int followSteps(
		Minecraft client,
		List<LocalPathfinder.Step> path,
		int currentIndex,
		boolean allowSprint
	) {
		return followSteps(client, path, currentIndex, allowSprint, false);
	}

	public static int followSteps(
		Minecraft client,
		List<LocalPathfinder.Step> path,
		int currentIndex,
		boolean allowSprint,
		boolean sneak
	) {
		if (client == null || client.screen != null) {
			releaseAllKeys(client);
			return currentIndex;
		}

		LocalPlayer player = client.player;
		if (player == null || client.level == null || client.gameMode == null
			|| path == null || path.isEmpty() || currentIndex >= path.size()) {
			releaseAllKeys(client);
			return path == null ? 0 : path.size();
		}

		// Skip ahead cleanly if already past current waypoint
		while (currentIndex + 1 < path.size()) {
			BlockPos curWp = path.get(currentIndex).pos();
			BlockPos nextWp = path.get(currentIndex + 1).pos();
			double dCur = player.blockPosition().distSqr(curWp);
			double dNext = player.blockPosition().distSqr(nextWp);
			if (dCur <= 1.2 || dNext + 0.5 < dCur) {
				currentIndex++;
			} else {
				break;
			}
		}

		LocalPathfinder.Step step = path.get(currentIndex);
		BlockPos wp = step.pos();

		// Clear obstacle safely using REAL LOS raycast + lava check + best tool + held keyAttack!
		if (step.breakPos() != null) {
			BlockState blockerState = client.level.getBlockState(step.breakPos());
			if (!blockerState.isAir() && InteractionHelper.canBreakObstacle(client, step.breakPos())) {
				releaseMoveKeysOnly(client);
				InteractionHelper.LosResult los = InteractionHelper.raycastBlock(client, step.breakPos(), 4.5);
				if (los.clear()) {
					InventoryHelper.selectBestToolForBlock(client, blockerState);
					aimAt(player, los.hitVec());
					breakBlockWithRealKey(client, player, step.breakPos(), los.hitFace());
					stuckTicks = 0;
					return currentIndex;
				}
			}
		}

		// Proactively clear a soft leaf directly above head if jumping up
		if (wp.getY() > player.getY() + 0.4) {
			BlockPos headLeaf = player.blockPosition().above(2);
			BlockState headState = client.level.getBlockState(headLeaf);
			if (!headState.isAir() && LocalPathfinder.isSoftObstacle(headState)
				&& !InteractionHelper.isUnsafeToBreakDueToLava(client.level, headLeaf)) {
				InteractionHelper.LosResult los = InteractionHelper.raycastBlock(client, headLeaf, 4.5);
				if (los.clear()) {
					releaseMoveKeysOnly(client);
					aimAt(player, los.hitVec());
					breakBlockWithRealKey(client, player, headLeaf, los.hitFace());
					stuckTicks = 0;
					return currentIndex;
				}
			}
		}

		// Not breaking anything right now -> release keyAttack
		activeBreakPos = null;
		holdAttack(client, false);

		double tx = wp.getX() + 0.5;
		double ty = wp.getY();
		double tz = wp.getZ() + 0.5;

		double dx = tx - player.getX();
		double dz = tz - player.getZ();
		double horizDist = Math.sqrt(dx * dx + dz * dz);

		if (horizDist < 0.92 && Math.abs(ty - player.getY()) <= 1.25) {
			stuckTicks = 0;
			return currentIndex + 1;
		}

		// Lightweight Baritone-style stuck detector (while walking, not breaking)
		double moved = Math.hypot(player.getX() - lastCheckX, player.getZ() - lastCheckZ);
		lastCheckX = player.getX();
		lastCheckZ = player.getZ();
		if (moved < 0.04) {
			if (++stuckTicks >= 16) {
				stuckTicks = 0;
				recoveryTicks = 6;
				recoveryLeft = !recoveryLeft;
			}
		} else {
			stuckTicks = 0;
		}

		aimHorizontal(player, tx, tz);
		client.options.keyUp.setDown(true);
		client.options.keyDown.setDown(false);
		if (recoveryTicks > 0) {
			recoveryTicks--;
			client.options.keyLeft.setDown(recoveryLeft);
			client.options.keyRight.setDown(!recoveryLeft);
		} else {
			client.options.keyLeft.setDown(false);
			client.options.keyRight.setDown(false);
		}

		boolean inWater = player.isInWater() || player.isUnderWater()
			|| LocalPathfinder.isWater(client.level, player.blockPosition());

		boolean canSprint = !sneak
			&& allowSprint
			&& player.getFoodData().getFoodLevel() > 6
			&& (horizDist > 1.0 || step.kind() == LocalPathfinder.StepKind.PARKOUR_GAP);

		double jumpLeadCenterDist = sneak ? 1.05 : (canSprint ? 1.65 : 1.35);
		boolean goingUp = step.kind() == LocalPathfinder.StepKind.JUMP_UP || (ty > player.getY() + 0.45);
		boolean ceilingFree = LocalPathfinder.isPassable(client.level, player.blockPosition().above(2), false);

		boolean needJump;
		if (inWater) {
			needJump = true;
		} else if (recoveryTicks > 0 && player.onGround()) {
			needJump = true;
		} else if (step.kind() == LocalPathfinder.StepKind.PARKOUR_GAP) {
			boolean edgeAhead = isDropEdgeAhead(client, player, dx, dz);
			needJump = (player.onGround() && edgeAhead)
				|| (player.horizontalCollision && player.onGround());
		} else if (goingUp && ceilingFree) {
			needJump = (player.onGround() && horizDist <= jumpLeadCenterDist)
				|| (player.horizontalCollision && player.onGround());
		} else {
			needJump = player.horizontalCollision && player.onGround();
		}

		client.options.keyJump.setDown(needJump);
		client.options.keyShift.setDown(sneak && !inWater);
		client.options.keySprint.setDown(canSprint);
		player.setSprinting(canSprint);
		return currentIndex;
	}

	private static void breakBlockWithRealKey(Minecraft client, LocalPlayer player, BlockPos pos, net.minecraft.core.Direction face) {
		holdAttack(client, true);
		if (activeBreakPos == null || !activeBreakPos.equals(pos)) {
			client.gameMode.startDestroyBlock(pos, face);
			activeBreakPos = pos.immutable();
		} else {
			client.gameMode.continueDestroyBlock(pos, face);
		}
		player.swing(InteractionHand.MAIN_HAND);
		if (client.level.getBlockState(pos).isAir()) {
			activeBreakPos = null;
			holdAttack(client, false);
		}
	}

	private static boolean isDropEdgeAhead(Minecraft client, LocalPlayer player, double dx, double dz) {
		double len = Math.sqrt(dx * dx + dz * dz);
		if (len < 1e-4) return false;
		double ux = dx / len;
		double uz = dz / len;
		BlockPos aheadBelow = BlockPos.containing(
			player.getX() + ux * 0.48,
			player.getY() - 0.5,
			player.getZ() + uz * 0.48
		);
		return !client.level.getBlockState(aheadBelow).blocksMotion();
	}

	private static void releaseMoveKeysOnly(Minecraft client) {
		if (client == null || client.options == null) return;
		client.options.keyUp.setDown(false);
		client.options.keyDown.setDown(false);
		client.options.keyLeft.setDown(false);
		client.options.keyRight.setDown(false);
		client.options.keyJump.setDown(false);
		client.options.keySprint.setDown(false);
		client.options.keyShift.setDown(false);
		if (client.player != null) client.player.setSprinting(false);
	}

	public static void releaseAllKeys(Minecraft client) {
		releaseMoveKeysOnly(client);
		if (client != null && client.options != null) {
			client.options.keyAttack.setDown(false);
			client.options.keyUse.setDown(false);
		}
		activeBreakPos = null;
		usePulseTicks = 0;
		stuckTicks = 0;
		recoveryTicks = 0;
	}
}
