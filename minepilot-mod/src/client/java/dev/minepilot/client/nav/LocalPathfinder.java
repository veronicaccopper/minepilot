package dev.minepilot.client.nav;

import dev.minepilot.client.world.InteractionHelper;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * Baritone-inspired 8-direction 3D A* pathfinder for Minecraft 1.21.1 (v0.8.0):
 * - Tick-based ActionCosts (real walk/sprint/water/fall/mining tick formulas)
 * - Packed long BlockPos keys for low GC overhead
 * - Multi-coefficient bestSoFar fallback array (1.5, 2.0, 2.5, 3.0, 4.0, 5.0, 10.0)
 *   so partial paths progress smartly when hitting MAX_NODES
 * - Cardinal + Diagonal movement (strict corner-cutting prevention)
 * - Proper dirt / dirt_path / grass / soft obstacle clearing priced by exact mining ticks
 * - Sprint-parkour up to 4 blocks flat / 3 blocks safe drop / 2 blocks +1 Y
 * - Surface-only water swimming (blocks deep submerged nodes)
 * - Real-time hostile mob danger zones + lava flow safety
 */
public final class LocalPathfinder {
	private static final int MAX_NODES = 4800;
	private static final double[] COEFFICIENTS = {1.5, 2.0, 2.5, 3.0, 4.0, 5.0, 10.0};
	private static final int[][] DIRECTIONS = {
		{1, 0}, {-1, 0}, {0, 1}, {0, -1},
		{1, 1}, {1, -1}, {-1, 1}, {-1, -1}
	};

	public enum StepKind {
		WALK,
		DIAGONAL,
		JUMP_UP,
		PARKOUR_GAP,
		DROP_DOWN,
		SWIM,
		BREAK_OBSTACLE
	}

	public record Step(BlockPos pos, StepKind kind, BlockPos breakPos) {}

	private static final class Node {
		final long key;
		final BlockPos pos;
		final StepKind kind;
		final BlockPos breakPos;
		final double g;
		final double h;
		final double f;

		Node(BlockPos pos, StepKind kind, BlockPos breakPos, double g, double h, double f) {
			this.key = pos.asLong();
			this.pos = pos;
			this.kind = kind;
			this.breakPos = breakPos;
			this.g = g;
			this.h = h;
			this.f = f;
		}
	}

	private LocalPathfinder() {}

	public static List<Step> findPath(
		Level level,
		BlockPos start,
		BlockPos goal,
		double reachDistance,
		boolean allowParkour,
		boolean allowBreakObstacles
	) {
		return findPath(level, start, goal, reachDistance, allowParkour, allowBreakObstacles, true, null);
	}

	public static List<Step> findPath(
		Level level,
		BlockPos start,
		BlockPos goal,
		double reachDistance,
		boolean allowParkour,
		boolean allowBreakObstacles,
		boolean allowSprint
	) {
		return findPath(level, start, goal, reachDistance, allowParkour, allowBreakObstacles, allowSprint, null);
	}

	public static List<Step> findPath(
		Level level,
		BlockPos start,
		BlockPos goal,
		double reachDistance,
		boolean allowParkour,
		boolean allowBreakObstacles,
		boolean allowSprint,
		Minecraft clientForSafety
	) {
		if (level == null || start == null || goal == null) {
			return null;
		}

		double reachSq = reachDistance * reachDistance;
		if (start.distSqr(goal) <= reachSq) {
			return List.of(new Step(start, StepKind.WALK, null));
		}

		LocalPlayer player = clientForSafety != null ? clientForSafety.player : null;
		List<BlockPos> hostiles = new ArrayList<>();
		if (clientForSafety != null && player != null && clientForSafety.level != null) {
			for (Entity e : clientForSafety.level.entitiesForRendering()) {
				if (e instanceof Enemy && e.isAlive() && e.distanceToSqr(player) <= 22.0 * 22.0) {
					hostiles.add(e.blockPosition());
				}
			}
		}

		double baseMoveCost = allowSprint ? ActionCosts.SPRINT_ONE_BLOCK_COST : ActionCosts.WALK_ONE_BLOCK_COST;

		PriorityQueue<Node> open = new PriorityQueue<>(Comparator.comparingDouble(n -> n.f));
		Map<Long, Double> gScore = new HashMap<>(1024);
		Map<Long, Node> cameFrom = new HashMap<>(1024);
		Set<Long> closed = new HashSet<>(1024);

		double startH = heuristic(start, goal, baseMoveCost);
		Node startNode = new Node(start, StepKind.WALK, null, 0.0, startH, startH);
		gScore.put(startNode.key, 0.0);
		open.add(startNode);

		// Baritone multi-coefficient bestSoFar array for smart progressive partial paths
		Node[] bestSoFar = new Node[COEFFICIENTS.length];
		double[] bestHeuristicSoFar = new double[COEFFICIENTS.length];
		for (int i = 0; i < COEFFICIENTS.length; i++) {
			bestSoFar[i] = startNode;
			bestHeuristicSoFar[i] = startH;
		}

		int visited = 0;
		while (!open.isEmpty() && visited < MAX_NODES) {
			Node cur = open.poll();
			if (closed.contains(cur.key)) continue;
			closed.add(cur.key);
			visited++;

			double dSq = cur.pos.distSqr(goal);
			if (dSq <= reachSq) {
				return reconstruct(cameFrom, cur);
			}

			// Update Baritone bestSoFar candidates
			for (int i = 0; i < COEFFICIENTS.length; i++) {
				double combined = cur.g + cur.h * COEFFICIENTS[i];
				if (combined < bestHeuristicSoFar[i] + bestSoFar[i].g * (1.0 / COEFFICIENTS[i])) {
					double curH = cur.h;
					if (curH < bestHeuristicSoFar[i]) {
						bestHeuristicSoFar[i] = curH;
						bestSoFar[i] = cur;
					}
				}
			}

			for (int[] dir : DIRECTIONS) {
				int dx = dir[0];
				int dz = dir[1];
				boolean isDiag = (dx != 0 && dz != 0);
				int nx = cur.pos.getX() + dx;
				int nz = cur.pos.getZ() + dz;
				int ny = cur.pos.getY();

				if (!level.hasChunkAt(new BlockPos(nx, ny, nz))) continue;

				// Prevent diagonal corner clipping: both flanking cardinal columns must be passable & safe
				if (isDiag && !isDiagonalClear(level, cur.pos, dx, dz)) continue;

				double moveMult = isDiag ? ActionCosts.SQRT_2 : 1.0;

				// 1. Standard Baritone-style moves: Traverse, Diagonal, Ascend, Descend, Swim, Break
				Step standard = resolveStandardStep(level, cur.pos, nx, ny, nz, !isDiag && allowBreakObstacles, clientForSafety, isDiag);
				if (standard != null && !closed.contains(standard.pos().asLong())) {
					double cost = switch (standard.kind()) {
						case WALK -> baseMoveCost;
						case DIAGONAL -> baseMoveCost * ActionCosts.SQRT_2;
						case SWIM -> ActionCosts.WALK_ONE_IN_WATER_COST * moveMult;
						case JUMP_UP -> (baseMoveCost + ActionCosts.JUMP_ONE_BLOCK_COST) * moveMult;
						case DROP_DOWN -> (ActionCosts.WALK_OFF_BLOCK_COST * moveMult)
							+ ActionCosts.fallCost(Math.abs(ny - standard.pos().getY()))
							+ ActionCosts.CENTER_AFTER_FALL_COST;
						case BREAK_OBSTACLE -> {
							BlockPos bp = standard.breakPos();
							double breakCost = bp != null
								? ActionCosts.miningTicksCost(level, player, bp, level.getBlockState(bp))
								: 20.0;
							yield baseMoveCost + breakCost + (standard.pos().getY() > ny ? ActionCosts.JUMP_ONE_BLOCK_COST : 0.0);
						}
						default -> baseMoveCost * moveMult;
					};
					if (cost >= ActionCosts.COST_INF) continue;
					cost += hostilePenaltyTicks(standard.pos(), hostiles);
					relax(open, gScore, cameFrom, cur, standard, cur.g + cost, goal, baseMoveCost);
				}

				// 2. Baritone MovementParkour (cardinal 1..4 flat / 1..2 +1Y when sprinting; diagonal 1-block gap)
				if (allowParkour) {
					boolean takeoffClear = isPassable(level, cur.pos.above(2), false);
					if (!takeoffClear || isHazard(level, cur.pos) || isWater(level, cur.pos)) {
						continue;
					}

					int maxGap = isDiag ? (allowSprint ? 1 : 0) : (allowSprint ? 4 : 1);
					for (int gap = 1; gap <= maxGap; gap++) {
						int landX = cur.pos.getX() + dx * (gap + 1);
						int landZ = cur.pos.getZ() + dz * (gap + 1);
						BlockPos probeBase = new BlockPos(landX, ny, landZ);
						if (!level.hasChunkAt(probeBase)) break;

						boolean arcClear = true;
						for (int k = 1; k <= gap; k++) {
							BlockPos mid = new BlockPos(cur.pos.getX() + dx * k, ny, cur.pos.getZ() + dz * k);
							if (!level.hasChunkAt(mid)
								|| !isPassable(level, mid, false)
								|| !isPassable(level, mid.above(), false)
								|| !isPassable(level, mid.above(2), false)
								|| isHazard(level, mid)
								|| isHazard(level, mid.above())) {
								arcClear = false;
								break;
							}
						}
						if (!arcClear) break;

						int[] dyOptions = isDiag ? new int[]{0, -1} : (allowSprint ? new int[]{0, -1, -2, -3, 1} : new int[]{0, -1});
						for (int dy : dyOptions) {
							if (!isDiag && gap == 4 && dy >= 0) continue;
							if (!isDiag && dy == 1 && (!allowSprint || gap > 2)) continue;

							BlockPos land = new BlockPos(landX, ny + dy, landZ);
							if (closed.contains(land.asLong())) continue;
							if (!isStandable(level, land, false, null)) continue;
							if (dy >= 0 && !isPassable(level, land.above(2), false)) continue;
							if (isHazard(level, land.below()) || isHazard(level, land)) continue;

							if (dy > 0) {
								boolean highClear = true;
								for (int k = 1; k <= gap; k++) {
									BlockPos highMid = new BlockPos(cur.pos.getX() + dx * k, ny + 2, cur.pos.getZ() + dz * k);
									if (!isPassable(level, highMid, false)) {
										highClear = false;
										break;
									}
								}
								if (!highClear) continue;
							}

							double cost = (ActionCosts.JUMP_ONE_BLOCK_COST + baseMoveCost * (gap + 1) * 1.15) * moveMult
								+ (dy > 0 ? 3.5 : ActionCosts.fallCost(Math.max(0, -dy)))
								+ hostilePenaltyTicks(land, hostiles);
							Step parkour = new Step(land, StepKind.PARKOUR_GAP, null);
							relax(open, gScore, cameFrom, cur, parkour, cur.g + cost, goal, baseMoveCost);
						}
					}
				}
			}
		}

		// Pick best progressive partial path (Baritone coefficient order)
		for (int i = COEFFICIENTS.length - 1; i >= 0; i--) {
			Node best = bestSoFar[i];
			if (best != null && best.key != startNode.key && best.pos.distSqr(goal) < start.distSqr(goal) - 4.0) {
				return reconstruct(cameFrom, best);
			}
		}
		return null;
	}

	private static boolean isDiagonalClear(Level level, BlockPos from, int dx, int dz) {
		BlockPos sideA = from.offset(dx, 0, 0);
		BlockPos sideB = from.offset(0, 0, dz);
		return isPassable(level, sideA, false) && isPassable(level, sideA.above(), false)
			&& isPassable(level, sideB, false) && isPassable(level, sideB.above(), false)
			&& !isHazard(level, sideA) && !isHazard(level, sideB)
			&& !isHazard(level, sideA.below()) && !isHazard(level, sideB.below());
	}

	private static double hostilePenaltyTicks(BlockPos pos, List<BlockPos> hostiles) {
		if (hostiles.isEmpty()) return 0.0;
		double penalty = 0.0;
		for (BlockPos h : hostiles) {
			double dSq = pos.distSqr(h);
			if (dSq < 9.0) penalty += 60.0;
			else if (dSq < 25.0) penalty += 22.0;
			else if (dSq < 49.0) penalty += 6.0;
		}
		return penalty;
	}

	public static BlockPos findSurfaceY(Level level, int x, int z, int referenceY) {
		BlockPos probe = new BlockPos(x, referenceY, z);
		if (!level.hasChunkAt(probe)) return probe;
		int maxY = Math.min(level.getMaxBuildHeight() - 2, referenceY + 48);
		int minY = Math.max(level.getMinBuildHeight() + 1, referenceY - 48);
		for (int y = maxY; y >= minY; y--) {
			BlockPos feet = new BlockPos(x, y, z);
			if (isStandable(level, feet, false, null)) return feet;
		}
		return probe;
	}

	private static void relax(
		PriorityQueue<Node> open,
		Map<Long, Double> gScore,
		Map<Long, Node> cameFrom,
		Node parent,
		Step step,
		double tentativeG,
		BlockPos goal,
		double baseMoveCost
	) {
		long key = step.pos().asLong();
		Double known = gScore.get(key);
		if (known == null || tentativeG < known) {
			double h = heuristic(step.pos(), goal, baseMoveCost);
			Node next = new Node(step.pos(), step.kind(), step.breakPos(), tentativeG, h, tentativeG + h);
			cameFrom.put(key, parent);
			gScore.put(key, tentativeG);
			open.add(next);
		}
	}

	private static Step resolveStandardStep(
		Level level,
		BlockPos from,
		int x,
		int baseY,
		int z,
		boolean allowBreakObstacles,
		Minecraft client,
		boolean isDiag
	) {
		BlockPos same = new BlockPos(x, baseY, z);
		if (isStandable(level, same, false, null)) {
			return new Step(same, isWater(level, same) ? StepKind.SWIM : (isDiag ? StepKind.DIAGONAL : StepKind.WALK), null);
		}
		if (allowBreakObstacles && isStandable(level, same, true, client)) {
			BlockPos breakTarget = findBreakableBlocker(level, same, client);
			if (breakTarget != null) {
				return new Step(same, StepKind.BREAK_OBSTACLE, breakTarget);
			}
		}

		// MovementAscend (+1 Y)
		BlockPos up = new BlockPos(x, baseY + 1, z);
		boolean ceilingClear = isPassable(level, from.above(2), false);
		boolean diagUpClear = !isDiag || (
			isPassable(level, new BlockPos(x, baseY + 2, from.getZ()), false)
			&& isPassable(level, new BlockPos(from.getX(), baseY + 2, z), false)
		);
		boolean ceilingBreakable = !isDiag && allowBreakObstacles && canClearBlock(level, from.above(2), client);
		if (ceilingClear && diagUpClear && isStandable(level, up, false, null)) {
			return new Step(up, StepKind.JUMP_UP, null);
		}
		if ((ceilingClear || ceilingBreakable) && diagUpClear && isStandable(level, up, allowBreakObstacles, client)) {
			BlockPos breakTarget = !ceilingClear ? from.above(2) : findBreakableBlocker(level, up, client);
			if (breakTarget != null) {
				return new Step(up, StepKind.BREAK_OBSTACLE, breakTarget);
			}
		}

		// MovementDescend (safe drop 1..3 blocks)
		for (int drop = 1; drop <= 3; drop++) {
			BlockPos down = new BlockPos(x, baseY - drop, z);
			if (!isPassable(level, new BlockPos(x, baseY - drop + 1, z), false)) {
				return null;
			}
			if (isStandable(level, down, false, null)) {
				return new Step(down, StepKind.DROP_DOWN, null);
			}
		}
		return null;
	}

	private static BlockPos findBreakableBlocker(Level level, BlockPos feet, Minecraft client) {
		if (!isPassable(level, feet, false) && canClearBlock(level, feet, client)) return feet;
		if (!isPassable(level, feet.above(), false) && canClearBlock(level, feet.above(), client)) return feet.above();
		return null;
	}

	private static boolean canClearBlock(Level level, BlockPos pos, Minecraft client) {
		BlockState s = level.getBlockState(pos);
		if (s.isAir()) return false;
		if (InteractionHelper.isUnsafeToBreakDueToLava(level, pos)) return false;
		if (isSoftObstacle(s)) return true;
		return client != null && InteractionHelper.canBreakObstacle(client, pos);
	}

	private static boolean isStandable(Level level, BlockPos feet, boolean allowBreak, Minecraft client) {
		if (!isPassableOrBreakable(level, feet, allowBreak, client)
			|| !isPassableOrBreakable(level, feet.above(), allowBreak, client)) {
			return false;
		}
		if (isHazard(level, feet) || isHazard(level, feet.above())) return false;
		if (isWater(level, feet.above())) return false;
		BlockPos below = feet.below();
		BlockState belowState = level.getBlockState(below);
		if (isHazard(level, below)) return false;
		if (isWater(level, feet) || isWater(level, below)) return !isWater(level, feet.above());
		return belowState.blocksMotion();
	}

	private static boolean isPassableOrBreakable(Level level, BlockPos pos, boolean allowBreak, Minecraft client) {
		if (isPassable(level, pos, false)) return true;
		return allowBreak && canClearBlock(level, pos, client);
	}

	public static boolean isPassable(Level level, BlockPos pos, boolean allowSoft) {
		BlockState state = level.getBlockState(pos);
		if (state.isAir()) return true;
		if (!state.getFluidState().isEmpty()) return !state.is(Blocks.LAVA);
		if (!state.blocksMotion()) return true;
		return allowSoft && isSoftObstacle(state);
	}

	public static boolean isSoftObstacle(BlockState state) {
		String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
		return id.endsWith("_leaves")
			|| id.equals("minecraft:short_grass")
			|| id.equals("minecraft:tall_grass")
			|| id.equals("minecraft:fern")
			|| id.equals("minecraft:large_fern")
			|| id.equals("minecraft:vine")
			|| id.equals("minecraft:snow")
			|| id.equals("minecraft:cobweb")
			|| id.equals("minecraft:azalea")
			|| id.equals("minecraft:flowering_azalea");
	}

	public static boolean isEasySoilObstacle(BlockState state) {
		String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
		return id.equals("minecraft:dirt")
			|| id.equals("minecraft:dirt_path")
			|| id.equals("minecraft:grass_block")
			|| id.equals("minecraft:coarse_dirt")
			|| id.equals("minecraft:rooted_dirt")
			|| id.equals("minecraft:podzol")
			|| id.equals("minecraft:mycelium")
			|| id.equals("minecraft:sand")
			|| id.equals("minecraft:red_sand")
			|| id.equals("minecraft:gravel")
			|| id.equals("minecraft:mud")
			|| id.equals("minecraft:clay")
			|| id.equals("minecraft:soul_sand")
			|| id.equals("minecraft:soul_soil");
	}

	public static boolean isWater(Level level, BlockPos pos) {
		return level.getBlockState(pos).is(Blocks.WATER);
	}

	public static boolean isHazard(Level level, BlockPos pos) {
		BlockState state = level.getBlockState(pos);
		return state.is(Blocks.LAVA)
			|| state.is(Blocks.FIRE)
			|| state.is(Blocks.SOUL_FIRE)
			|| state.is(Blocks.CACTUS)
			|| state.is(Blocks.MAGMA_BLOCK)
			|| state.is(Blocks.SWEET_BERRY_BUSH)
			|| state.is(Blocks.WITHER_ROSE);
	}

	/**
	 * Baritone octile horizontal + vertical tick heuristic.
	 */
	private static double heuristic(BlockPos a, BlockPos b, double baseMoveCost) {
		double dx = Math.abs(a.getX() - b.getX());
		double dz = Math.abs(a.getZ() - b.getZ());
		double dy = a.getY() - b.getY();
		double minXZ = Math.min(dx, dz);
		double maxXZ = Math.max(dx, dz);
		double horiz = (maxXZ - minXZ) * baseMoveCost + minXZ * baseMoveCost * ActionCosts.SQRT_2;
		double vert = dy > 0 ? ActionCosts.fallCost((int) Math.ceil(dy)) : (-dy) * (baseMoveCost + ActionCosts.JUMP_ONE_BLOCK_COST);
		return horiz + vert * 0.5;
	}

	private static List<Step> reconstruct(Map<Long, Node> cameFrom, Node end) {
		List<Step> path = new ArrayList<>();
		Node cur = end;
		while (cur != null) {
			path.add(new Step(cur.pos, cur.kind, cur.breakPos));
			cur = cameFrom.get(cur.key);
		}
		Collections.reverse(path);
		return path;
	}
}
