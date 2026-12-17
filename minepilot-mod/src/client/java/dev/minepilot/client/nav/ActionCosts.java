package dev.minepilot.client.nav;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Baritone-inspired tick-based movement and mining cost constants for Minecraft 1.21.1.
 * Every cost is expressed in game ticks (20 ticks = 1.0 second) so A* naturally compares
 * walking around a dirt_path vs breaking it, sprinting vs swimming, and jumping vs falling.
 */
public final class ActionCosts {
	public static final double WALK_ONE_BLOCK_COST = 20.0 / 4.317;      // ~4.633 ticks
	public static final double WALK_ONE_IN_WATER_COST = 20.0 / 2.2;     // ~9.091 ticks
	public static final double SPRINT_ONE_BLOCK_COST = 20.0 / 5.612;    // ~3.564 ticks
	public static final double SNEAK_ONE_BLOCK_COST = 20.0 / 1.3;       // ~15.385 ticks
	public static final double SPRINT_MULTIPLIER = SPRINT_ONE_BLOCK_COST / WALK_ONE_BLOCK_COST;
	public static final double WALK_OFF_BLOCK_COST = WALK_ONE_BLOCK_COST * 0.8;
	public static final double CENTER_AFTER_FALL_COST = WALK_ONE_BLOCK_COST - WALK_OFF_BLOCK_COST;
	public static final double JUMP_ONE_BLOCK_COST = 1.563;             // jump launch overhead in ticks
	public static final double PLACE_BLOCK_COST = 20.0;                 // conservative pillar/place penalty
	public static final double BREAK_PENALTY_TICKS = 4.0;               // aiming + swing transition overhead
	public static final double SQRT_2 = 1.4142135623730951;
	public static final double COST_INF = 1_000_000.0;

	public static final double[] FALL_N_BLOCKS_COST = generateFallNBlocksCost();

	private ActionCosts() {}

	/**
	 * Exact Minecraft vertical velocity recurrence: v_next = (v - 0.08) * 0.98.
	 * Computes how many ticks it takes to fall N full blocks from rest.
	 */
	private static double[] generateFallNBlocksCost() {
		double[] costs = new double[64];
		costs[0] = 0.0;
		for (int i = 1; i < costs.length; i++) {
			costs[i] = distanceToTicks(i);
		}
		return costs;
	}

	private static double distanceToTicks(double distance) {
		if (distance <= 0.0) return 0.0;
		double tmpDistance = distance;
		int tickCount = 0;
		double vel = 0.0;
		while (tickCount < 200) {
			vel = (vel - 0.08) * 0.98;
			double step = -vel;
			if (tmpDistance <= step) {
				return tickCount + (tmpDistance / step);
			}
			tmpDistance -= step;
			tickCount++;
		}
		return tickCount;
	}

	public static double fallCost(int blocks) {
		if (blocks <= 0) return 0.0;
		if (blocks < FALL_N_BLOCKS_COST.length) return FALL_N_BLOCKS_COST[blocks];
		return distanceToTicks(blocks);
	}

	/**
	 * Computes Baritone-style tick cost to break a block using the player's BEST available tool
	 * across all 36 inventory slots.
	 */
	public static double miningTicksCost(Level level, LocalPlayer player, BlockPos pos, BlockState state) {
		if (state == null || state.isAir()) return 0.0;
		float hardness = state.getDestroySpeed(level, pos);
		if (hardness < 0.0f) return COST_INF; // bedrock / unbreakable
		if (hardness == 0.0f) return 1.0;

		float bestSpeed = 1.0f;
		boolean canHarvest = !state.requiresCorrectToolForDrops();

		if (player != null) {
			Inventory inv = player.getInventory();
			for (int i = 0; i < 36; i++) {
				ItemStack stack = inv.items.get(i);
				if (stack.isEmpty()) continue;
				float speed = stack.getDestroySpeed(state);
				if (speed > bestSpeed) {
					bestSpeed = speed;
				}
				if (!canHarvest && stack.isCorrectToolForDrops(state)) {
					canHarvest = true;
				}
			}
		}

		float divisor = canHarvest ? 30.0f : 100.0f;
		float progressPerTick = bestSpeed / (hardness * divisor);
		if (progressPerTick <= 0.0f) return COST_INF;

		double ticks = Math.ceil(1.0 / progressPerTick);
		// Slight penalty for non-harvestable blocks unless they are soft/easy dirt/grass obstacles
		if (!canHarvest && hardness > 1.2f) {
			ticks *= 1.8;
		}
		return ticks + BREAK_PENALTY_TICKS;
	}
}
