package dev.minepilot.client.tasks;

import com.google.gson.JsonObject;
import dev.minepilot.client.core.PilotTask;
import dev.minepilot.client.nav.LocalPathfinder;
import dev.minepilot.client.nav.MovementController;
import dev.minepilot.client.world.InteractionHelper;
import dev.minepilot.client.world.InventoryHelper;
import dev.minepilot.client.world.WorldMemory;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Procedural structure builder using real LOS raycasts and hostile threat evasion.
 */
public final class BuildTask implements PilotTask {
	private final String blueprint;
	private final String materialFilter;
	private final int size;
	private final boolean allowSprint;

	private List<BlockPos> plan;
	private int index;
	private int placed;
	private List<LocalPathfinder.Step> path;
	private int wpIndex;
	private int waitTicks;
	private boolean ok;
	private String error;

	public BuildTask(String blueprint, String materialFilter, int size, boolean allowSprint) {
		this.blueprint = blueprint.trim().toLowerCase(Locale.ROOT);
		this.materialFilter = materialFilter != null ? materialFilter.trim().toLowerCase(Locale.ROOT) : "";
		this.size = Math.max(3, Math.min(9, size));
		this.allowSprint = allowSprint;
	}

	@Override
	public String name() { return "build:" + blueprint; }

	@Override
	public String describeProgress() {
		return plan == null ? "Planning " + blueprint : "Placed " + placed + "/" + plan.size() + " blocks";
	}

	@Override
	public boolean tick(Minecraft client) {
		LocalPlayer player = client.player;
		if (player == null || client.level == null || client.gameMode == null) {
			error = "No active player.";
			return true;
		}

		if (MovementController.evadeImmediateThreat(client, allowSprint)) {
			path = null;
			return false;
		}

		if (plan == null) {
			BlockPos origin = player.blockPosition().offset(3, 0, 0);
			plan = generateBlueprint(origin, blueprint, size);
			if (plan.isEmpty()) {
				error = "Unknown blueprint: " + blueprint + ". Use house, shelter, tower, wall, floor, or bridge.";
				return true;
			}
		}

		while (index < plan.size() && !client.level.getBlockState(plan.get(index)).isAir()) {
			index++;
		}

		if (index >= plan.size()) {
			ok = true;
			return true;
		}

		int blockSlot = InventoryHelper.findAnyBuildingBlockHotbarSlot(client, materialFilter);
		if (blockSlot < 0) {
			error = "Ran out of building blocks" + (materialFilter.isEmpty() ? "." : " matching '" + materialFilter + "'.");
			return true;
		}

		BlockPos target = plan.get(index);
		double dist = player.getEyePosition().distanceTo(Vec3.atCenterOf(target));
		if (dist > 4.5) {
			if (path == null || wpIndex >= path.size()) {
				path = LocalPathfinder.findPath(client.level, player.blockPosition(), target, 3.6, true, true, allowSprint, client);
				wpIndex = 0;
				if (path == null) {
					index++;
					return false;
				}
			}
			wpIndex = MovementController.followSteps(client, path, wpIndex, allowSprint);
			return false;
		}

		MovementController.releaseAllKeys(client);
		InventoryHelper.selectHotbarSlot(player, blockSlot);

		BlockPos support = findSupport(client, target);
		if (support == null) {
			support = target.below();
		}
		Direction face = faceToward(support, target);
		InteractionHelper.LosResult los = InteractionHelper.raycastBlock(client, support, 4.5);
		Vec3 hitVec = los.clear()
			? los.hitVec()
			: Vec3.atCenterOf(support).add(face.getStepX() * 0.5, face.getStepY() * 0.5, face.getStepZ() * 0.5);

		if (InteractionHelper.smoothAimAt(player, hitVec, 30.0f, 12.0f)) {
			MovementController.pulseUse(client);
			client.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, new BlockHitResult(hitVec, face, support, false));
		}

		if (!client.level.getBlockState(target).isAir()) {
			String placedId = BuiltInRegistries.BLOCK.getKey(client.level.getBlockState(target).getBlock()).toString();
			if (WorldMemory.isTrackedBlock(placedId)) {
				WorldMemory.remember(client, target, placedId, "placed", blueprint);
			}
			placed++;
			index++;
			waitTicks = 0;
			path = null;
		} else if (++waitTicks > 16) {
			index++;
			waitTicks = 0;
			path = null;
		}
		return false;
	}

	private static BlockPos findSupport(Minecraft client, BlockPos target) {
		for (Direction d : Direction.values()) {
			BlockPos n = target.relative(d);
			if (!client.level.getBlockState(n).isAir() && client.level.getBlockState(n).blocksMotion()) {
				return n;
			}
		}
		return null;
	}

	private static Direction faceToward(BlockPos from, BlockPos to) {
		int dx = to.getX() - from.getX();
		int dy = to.getY() - from.getY();
		int dz = to.getZ() - from.getZ();
		if (dy > 0) return Direction.UP;
		if (dy < 0) return Direction.DOWN;
		if (dx > 0) return Direction.EAST;
		if (dx < 0) return Direction.WEST;
		if (dz > 0) return Direction.SOUTH;
		return Direction.NORTH;
	}

	private static List<BlockPos> generateBlueprint(BlockPos origin, String type, int size) {
		List<BlockPos> list = new ArrayList<>();
		switch (type) {
			case "house", "casa", "shelter", "abrigo" -> {
				int w = Math.max(4, size);
				int h = 3;
				int doorX = w / 2;
				for (int y = 0; y < h; y++) {
					for (int x = 0; x < w; x++) {
						for (int z = 0; z < w; z++) {
							boolean edge = (x == 0 || x == w - 1 || z == 0 || z == w - 1);
							if (!edge) continue;
							if (z == 0 && x == doorX && y < 2) continue;
							list.add(origin.offset(x, y, z));
						}
					}
				}
				for (int x = 0; x < w; x++) {
					for (int z = 0; z < w; z++) {
						list.add(origin.offset(x, h, z));
					}
				}
			}
			case "wall", "muro" -> {
				for (int y = 0; y < 3; y++) {
					for (int x = 0; x < size; x++) {
						list.add(origin.offset(x, y, 0));
					}
				}
			}
			case "floor", "piso" -> {
				for (int x = 0; x < size; x++) {
					for (int z = 0; z < size; z++) {
						list.add(origin.offset(x, -1, z));
					}
				}
			}
			case "tower", "torre" -> {
				for (int y = 0; y < size + 2; y++) {
					list.add(origin.offset(0, y, 0));
				}
			}
			case "bridge", "ponte" -> {
				for (int x = 0; x < size + 2; x++) {
					list.add(origin.offset(x, -1, 0));
				}
			}
			default -> {}
		}
		return list;
	}

	@Override
	public boolean succeeded() { return ok; }

	@Override
	public JsonObject buildResult() {
		JsonObject o = new JsonObject();
		o.addProperty("blueprint", blueprint);
		o.addProperty("placed", placed);
		o.addProperty("totalPlanned", plan != null ? plan.size() : 0);
		o.addProperty("completed", ok);
		return o;
	}

	@Override
	public String errorMessage() { return error; }

	@Override
	public void onCancel(Minecraft client) { MovementController.releaseAllKeys(client); }
}
