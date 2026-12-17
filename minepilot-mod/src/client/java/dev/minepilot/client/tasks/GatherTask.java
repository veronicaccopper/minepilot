package dev.minepilot.client.tasks;

import com.google.gson.JsonObject;
import dev.minepilot.client.core.PilotTask;
import dev.minepilot.client.craft.AutoCrafter;
import dev.minepilot.client.nav.LocalPathfinder;
import dev.minepilot.client.nav.MovementController;
import dev.minepilot.client.world.BlockScanner;
import dev.minepilot.client.world.InteractionHelper;
import dev.minepilot.client.world.InventoryHelper;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Refined gathering task (0.4.0):
 * - Hard lock when any screen/crafting table is open (zero camera/movement)
 * - Tracks EXACT brokenCount & drop timestamps in memory — stops breaking once goalCount
 *   blocks are broken even if they are still lying on the ground!
 * - Batched drop sweep: ignores drops while mining and collects them cleanly at the end,
 *   OR proactively when the oldest uncollected drop hits 210s (90s safety margin before the
 *   5-minute / 6,000-tick Minecraft Java despawn timer!)
 * - True Line-of-Sight raycast & natural reach (<= 4.3 blocks) without unnecessary A*
 * - Tool-aware lava-safe obstacle clearing, surface swimming, real-time hostile evasion
 */
public final class GatherTask implements PilotTask {
	// Minecraft Java despawns dropped items after 6,000 ticks (5 minutes = 300,000 ms).
	// Sweep early at 210,000 ms (3m30s) so we have a comfortable 90-second safety margin.
	private static final long DROP_SWEEP_AGE_MS = 210_000L;

	private record DropSpot(BlockPos pos, long droppedAtMs) {}

	private final String target;
	private final int goalCount;
	private final int maxRadius;
	private final boolean autoCraftTools;
	private final boolean allowSprint;

	private final Set<BlockPos> unreachable = new HashSet<>();
	private final java.util.List<BlockPos> cachedCandidates = new java.util.ArrayList<>();
	private final Deque<DropSpot> pendingDrops = new ArrayDeque<>();

	private BlockPos currentBlock;
	private List<LocalPathfinder.Step> path;
	private int wpIndex;
	private int repathTicks;
	private int brokenCount;
	private int startInvCount = -1;
	private int breakTicks;
	private int sweepTicks;
	private int toolsCrafted;
	private int scaffoldPlaced;
	private boolean sweepingDrops;
	private boolean miningStarted;
	private BlockPos activeBlocker;
	private boolean waitingCraftPickaxe;
	private String lastCraftError;
	private boolean ok;
	private String error;

	public GatherTask(String target, int goalCount, int maxRadius, boolean autoCraftTools, boolean allowSprint) {
		this.target = target;
		this.goalCount = Math.max(1, Math.min(64, goalCount));
		this.maxRadius = maxRadius;
		this.autoCraftTools = autoCraftTools;
		this.allowSprint = allowSprint;
	}

	@Override
	public String name() { return "gather:" + target; }

	@Override
	public String describeProgress() {
		return "broken=" + brokenCount + "/" + goalCount
			+ " pendingDrops=" + pendingDrops.size()
			+ (sweepingDrops ? " (sweeping)" : "")
			+ (toolsCrafted > 0 ? " (toolsCrafted=" + toolsCrafted + ")" : "");
	}

	@Override
	public boolean tick(Minecraft client) {
		// HARD LOCK: never move or rotate camera while a screen/crafting table/inventory is open
		if (client.screen != null) {
			MovementController.releaseAllKeys(client);
			return false;
		}

		LocalPlayer player = client.player;
		if (player == null || client.level == null || client.gameMode == null) {
			error = "No active player or world.";
			return true;
		}

		if (startInvCount < 0) {
			startInvCount = InventoryHelper.countMatching(player, target);
		}
		int gained = Math.max(0, InventoryHelper.countMatching(player, target) - startInvCount);
		if (gained >= goalCount) {
			MovementController.releaseAllKeys(client);
			ok = true;
			return true;
		}

		// Real-time hostile threat evasion
		if (player.getHealth() <= 6.0f && MovementController.evadeImmediateThreat(client, allowSprint)) {
			error = "Retreated from hostile mob due to low health (" + player.getHealth() + ").";
			return true;
		}
		if (MovementController.evadeImmediateThreat(client, allowSprint)) {
			if (miningStarted) {
				client.gameMode.stopDestroyBlock();
				miningStarted = false;
			}
			return false;
		}

		// Check if oldest uncollected drop is approaching despawn safety threshold (3m30s / 210s)
		long now = System.currentTimeMillis();
		boolean despawnUrgent = !pendingDrops.isEmpty()
			&& (now - pendingDrops.peekFirst().droppedAtMs()) >= DROP_SWEEP_AGE_MS;

		if (!sweepingDrops && (brokenCount >= goalCount || despawnUrgent)) {
			if (miningStarted) {
				client.gameMode.stopDestroyBlock();
				miningStarted = false;
			}
			sweepingDrops = true;
			sweepTicks = 0;
			path = null;
			currentBlock = null;
		}

		// Phase A: Batch-collect dropped items at the end (or before despawn threshold)
		if (sweepingDrops) {
			return tickDropSweep(client, player, gained, despawnUrgent);
		}

		// Tool protection (never mine stone/ores bare-handed if autoCraftTools is enabled)
		if (needsPickaxe(target) && !InventoryHelper.hasPickaxe(player)) {
			if (!autoCraftTools) {
				error = "A pickaxe is required to mine '" + target + "' (autoCraftTools is disabled).";
				return true;
			}
			if (waitingCraftPickaxe) {
				if (AutoCrafter.isBusy()) return false;
				waitingCraftPickaxe = false;
				if (InventoryHelper.hasPickaxe(player)) {
					toolsCrafted++;
					return false;
				}
				error = "No pickaxe and could not auto-craft one: " + (lastCraftError != null ? lastCraftError : "unknown error");
				return true;
			}
			if (AutoCrafter.isBusy()) return false;
			waitingCraftPickaxe = true;
			lastCraftError = null;
			AutoCrafter.startCraft(client, "auto_pickaxe", 1, true, (ok, msg, item, cnt, station) -> {
				if (!ok) lastCraftError = msg;
			});
			return false;
		}

		// Phase B: Select next safe block to break
		if (currentBlock == null || client.level.getBlockState(currentBlock).isAir()
			|| InteractionHelper.isSubmergedBlock(client.level, currentBlock)
			|| InteractionHelper.isUnsafeToBreakDueToLava(client.level, currentBlock)) {

			// Zero-stutter candidate cache: pop valid cached blocks in O(1) instead of rescanning chunks on every break!
			cachedCandidates.removeIf(p -> unreachable.contains(p)
				|| !client.level.hasChunkAt(p)
				|| client.level.getBlockState(p).isAir()
				|| InteractionHelper.isSubmergedBlock(client.level, p)
				|| InteractionHelper.isUnsafeToBreakDueToLava(client.level, p));
			if (cachedCandidates.isEmpty()) {
				cachedCandidates.addAll(BlockScanner.findClosest(client, target, maxRadius, 48, unreachable, true));
			}
			List<BlockPos> candidates = cachedCandidates;
			if (candidates.isEmpty()) {
				if (!pendingDrops.isEmpty()) {
					sweepingDrops = true;
					sweepTicks = 0;
					path = null;
					return false;
				}
				if (brokenCount > 0 || gained > 0) {
					ok = true;
					return true;
				}
				error = "No safe '" + target + "' blocks found in loaded chunks.";
				return true;
			}

			currentBlock = null;
			path = null;

			// Sort candidates: direct visible (clear LOS) FIRST, occluded behind obstacles SECOND
			List<BlockPos> visible = new java.util.ArrayList<>();
			List<BlockPos> occluded = new java.util.ArrayList<>();
			int checked = 0;
			for (BlockPos candidate : candidates) {
				if (checked++ >= 12) break;
				boolean hasLos = InteractionHelper.raycastBlock(client, candidate, 24.0).clear();
				if (hasLos) visible.add(candidate);
				else occluded.add(candidate);
			}
			List<BlockPos> ordered = new java.util.ArrayList<>(visible);
			ordered.addAll(occluded);

			// FIRST check natural reach with clear LOS — no pathfinder needed!
			for (BlockPos candidate : visible) {
				double dist = player.getEyePosition().distanceTo(Vec3.atCenterOf(candidate));
				if (dist <= 4.3 && InteractionHelper.raycastBlock(client, candidate, 4.5).clear()) {
					currentBlock = candidate;
					miningStarted = false;
					breakTicks = 0;
					break;
				}
			}

			// Otherwise spin up A* pathfinder (visible candidates first!)
			if (currentBlock == null) {
				for (BlockPos candidate : ordered) {
					List<LocalPathfinder.Step> p = LocalPathfinder.findPath(
						client.level, player.blockPosition(), candidate, 4.0, true, true, allowSprint, client
					);
					if (p != null && !p.isEmpty()) {
						currentBlock = candidate;
						path = p;
						wpIndex = 0;
						repathTicks = 0;
						miningStarted = false;
						breakTicks = 0;
						break;
					}
					unreachable.add(candidate);
				}
			}

			if (currentBlock == null) {
				if (!pendingDrops.isEmpty()) {
					sweepingDrops = true;
					sweepTicks = 0;
					path = null;
					return false;
				}
				error = "Found '" + target + "' blocks, but none were safely reachable.";
				return true;
			}
		}

		// Phase C: Within natural reach -> verify REAL Line-of-Sight raycast and mine
		Vec3 targetCenter = Vec3.atCenterOf(currentBlock);
		double dist = player.getEyePosition().distanceTo(targetCenter);
		if (dist <= 4.5) {
			InteractionHelper.LosResult los = InteractionHelper.raycastBlock(client, currentBlock, 4.5);
			if (los.clear()) {
				MovementController.releaseAllKeys(client);
				BlockState state = client.level.getBlockState(currentBlock);
				if (state.isAir()) {
					recordBlockBroken(client, currentBlock);
					return false;
				}
				InventoryHelper.selectBestToolForBlock(client, state);
				MovementController.aimAt(player, los.hitVec());
				mineTick(client, currentBlock, los.hitFace());
				return false;
			} else if (los.hitPos() != null && InteractionHelper.canBreakObstacle(client, los.hitPos())) {
				MovementController.releaseAllKeys(client);
				BlockPos blocker = los.hitPos();
				InventoryHelper.selectBestToolForBlock(client, client.level.getBlockState(blocker));
				MovementController.aimAt(player, los.hitVec());
				MovementController.holdAttack(client, true);
				if (activeBlocker == null || !activeBlocker.equals(blocker)) {
					client.gameMode.startDestroyBlock(blocker, los.hitFace());
					activeBlocker = blocker.immutable();
				} else {
					client.gameMode.continueDestroyBlock(blocker, los.hitFace());
				}
				player.swing(InteractionHand.MAIN_HAND);
				if (client.level.getBlockState(blocker).isAir()) {
					activeBlocker = null;
					MovementController.holdAttack(client, false);
				}
				return false;
			}
		}

		// Phase D: Move closer via pathfinder
		if (miningStarted) {
			client.gameMode.stopDestroyBlock();
			miningStarted = false;
		}

		double horizDist = Math.hypot(targetCenter.x - player.getX(), targetCenter.z - player.getZ());
		if (horizDist <= 3.5 && currentBlock.getY() > player.getY() + 3.0 && scaffoldPlaced < 8) {
			if (tryPillarUp(client)) {
				scaffoldPlaced++;
				return false;
			}
		}

		if (path == null || wpIndex >= path.size() || ++repathTicks >= 20) {
			repathTicks = 0;
			path = LocalPathfinder.findPath(
				client.level, player.blockPosition(), currentBlock, 4.0, true, true, allowSprint, client
			);
			wpIndex = 0;
			if (path == null || path.isEmpty()) {
				unreachable.add(currentBlock);
				currentBlock = null;
				return false;
			}
		}

		wpIndex = MovementController.followSteps(client, path, wpIndex, allowSprint);
		return false;
	}

	private boolean tickDropSweep(Minecraft client, LocalPlayer player, int gained, boolean wasDespawnUrgent) {
		sweepTicks++;

		// Prefer live matching ItemEntity drops first (ignores rotten flesh / unrelated items!)
		List<ItemEntity> drops = BlockScanner.findMatchingDrops(client, target, 28.0);
		if (!drops.isEmpty()) {
			ItemEntity drop = drops.get(0);
			if (player.distanceTo(drop) <= 1.35) {
				MovementController.releaseAllKeys(client);
				pendingDrops.removeIf(d -> d.pos().distSqr(drop.blockPosition()) <= 4.0);
			} else if (path == null || wpIndex >= path.size() || sweepTicks % 20 == 0) {
				path = LocalPathfinder.findPath(
					client.level, player.blockPosition(), drop.blockPosition(), 1.2, true, true, allowSprint, client
				);
				wpIndex = 0;
			}
			if (path != null && wpIndex < path.size()) {
				wpIndex = MovementController.followSteps(client, path, wpIndex, allowSprint);
			} else {
				MovementController.aimHorizontal(player, drop.getX(), drop.getZ());
				client.options.keyUp.setDown(true);
				boolean inWater = player.isInWater() || player.isUnderWater();
				client.options.keyJump.setDown(inWater || (player.horizontalCollision && player.onGround()));
				client.options.keySprint.setDown(allowSprint && !inWater && player.getFoodData().getFoodLevel() > 6);
			}
			return false;
		}

		// If no live drops are in render range, visit any remaining remembered drop spots briefly
		if (!pendingDrops.isEmpty() && sweepTicks < 220) {
			DropSpot spot = pendingDrops.peekFirst();
			if (player.blockPosition().distSqr(spot.pos()) <= 4.0) {
				pendingDrops.pollFirst();
				path = null;
				return false;
			}
			if (path == null || wpIndex >= path.size()) {
				path = LocalPathfinder.findPath(
					client.level, player.blockPosition(), spot.pos(), 1.5, true, true, allowSprint, client
				);
				wpIndex = 0;
				if (path == null) {
					pendingDrops.pollFirst();
					return false;
				}
			}
			wpIndex = MovementController.followSteps(client, path, wpIndex, allowSprint);
			return false;
		}

		// Sweep finished!
		MovementController.releaseAllKeys(client);
		pendingDrops.clear();
		sweepingDrops = false;
		path = null;

		if (gained >= goalCount || brokenCount >= goalCount) {
			ok = true;
			return true;
		}
		// Resume mining if we swept early due to despawn timer and still need more blocks
		return false;
	}

	private void mineTick(Minecraft client, BlockPos pos, Direction face) {
		LocalPlayer player = client.player;
		if (player == null || client.gameMode == null || client.level == null) return;

		activeBlocker = null;
		MovementController.holdAttack(client, true);
		if (!miningStarted) {
			client.gameMode.startDestroyBlock(pos, face);
			player.swing(InteractionHand.MAIN_HAND);
			miningStarted = true;
			breakTicks = 0;
		} else {
			breakTicks++;
			client.gameMode.continueDestroyBlock(pos, face);
			player.swing(InteractionHand.MAIN_HAND);
			if (breakTicks > 240) {
				MovementController.holdAttack(client, false);
				client.gameMode.stopDestroyBlock();
				unreachable.add(pos);
				currentBlock = null;
				miningStarted = false;
			}
		}

		if (currentBlock != null && client.level.getBlockState(currentBlock).isAir()) {
			recordBlockBroken(client, currentBlock);
		}
	}

	private void recordBlockBroken(Minecraft client, BlockPos pos) {
		brokenCount++;
		pendingDrops.addLast(new DropSpot(pos.immutable(), System.currentTimeMillis()));
		currentBlock = null;
		path = null;
		miningStarted = false;
		activeBlocker = null;
		MovementController.holdAttack(client, false);
		if (client.gameMode != null) client.gameMode.stopDestroyBlock();
	}

	private boolean tryPillarUp(Minecraft client) {
		LocalPlayer player = client.player;
		if (player == null || client.level == null || client.gameMode == null) return false;

		int slot = InventoryHelper.findDisposableBlockHotbarSlot(client, target);
		if (slot < 0) return false;

		BlockPos feet = player.blockPosition();
		BlockPos headClear = feet.above(2);
		if (!client.level.getBlockState(headClear).isAir()
			&& !LocalPathfinder.isSoftObstacle(client.level.getBlockState(headClear))) {
			return false;
		}

		InventoryHelper.selectHotbarSlot(player, slot);
		if (player.onGround()) {
			player.jumpFromGround();
		}
		BlockPos floor = feet.below();
		Vec3 hitVec = Vec3.atCenterOf(floor).add(0, 0.5, 0);
		MovementController.aimAt(player, hitVec);
		MovementController.pulseUse(client);
		client.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, new BlockHitResult(hitVec, Direction.UP, floor, false));
		return true;
	}

	private static boolean needsPickaxe(String query) {
		String q = query.toLowerCase();
		return q.contains("stone") || q.contains("ore") || q.contains("coal")
			|| q.contains("iron") || q.contains("diamond") || q.contains("deepslate") || q.contains("obsidian");
	}

	@Override
	public boolean succeeded() { return ok; }

	@Override
	public JsonObject buildResult() {
		JsonObject o = new JsonObject();
		o.addProperty("target", target);
		o.addProperty("brokenCount", brokenCount);
		o.addProperty("requested", goalCount);
		o.addProperty("toolsAutoCrafted", toolsCrafted);
		o.addProperty("scaffoldPlaced", scaffoldPlaced);
		o.addProperty("completed", ok);
		return o;
	}

	@Override
	public String errorMessage() { return error; }

	@Override
	public void onCancel(Minecraft client) {
		MovementController.releaseAllKeys(client);
		if (client != null && client.gameMode != null) client.gameMode.stopDestroyBlock();
	}
}
