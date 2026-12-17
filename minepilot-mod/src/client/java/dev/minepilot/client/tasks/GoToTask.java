package dev.minepilot.client.tasks;

import com.google.gson.JsonObject;
import dev.minepilot.client.core.PilotTask;
import dev.minepilot.client.nav.LocalPathfinder;
import dev.minepilot.client.nav.MovementController;
import dev.minepilot.client.world.WorldMemory;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;

import java.util.List;

/**
 * Supports XYZ, XZ-only, AND WorldMemory block lookup (e.g. "crafting_table" / "bancada"),
 * with real-time hostile avoidance and explicit sprint toggle.
 */
public final class GoToTask implements PilotTask {
	private final int targetX;
	private final Integer targetY;
	private final int targetZ;
	private final String memoryQuery;
	private final double reach;
	private final boolean allowSprint;
	private final boolean allowParkour;
	private final boolean allowSneak;

	private BlockPos resolvedGoal;
	private List<LocalPathfinder.Step> path;
	private int wpIndex;
	private int repathTicks;
	private boolean ok;
	private String error;

	public GoToTask(int x, Integer y, int z, double reach, boolean allowSprint, boolean allowParkour) {
		this(x, y, z, null, reach, allowSprint, allowParkour);
	}

	public GoToTask(int x, Integer y, int z, String memoryQuery, double reach, boolean allowSprint, boolean allowParkour) {
		this(x, y, z, memoryQuery, reach, allowSprint, allowParkour, false);
	}

	public GoToTask(int x, Integer y, int z, String memoryQuery, double reach, boolean allowSprint, boolean allowParkour, boolean allowSneak) {
		this.targetX = x;
		this.targetY = y;
		this.targetZ = z;
		this.memoryQuery = memoryQuery != null && !memoryQuery.isBlank() ? memoryQuery.trim() : null;
		this.reach = Math.max(1.0, reach);
		this.allowSprint = allowSprint;
		this.allowParkour = allowParkour;
		this.allowSneak = allowSneak;
	}

	@Override
	public String name() {
		return memoryQuery != null ? "go_to_memory:" + memoryQuery : "go_to";
	}

	@Override
	public String describeProgress() {
		String yStr = resolvedGoal != null ? String.valueOf(resolvedGoal.getY()) : "?";
		return "Moving to " + (resolvedGoal != null ? resolvedGoal.getX() + "," + yStr + "," + resolvedGoal.getZ() : memoryQuery)
			+ (allowSprint ? " (sprint)" : " (walk)");
	}

	@Override
	public boolean tick(Minecraft client) {
		if (client.player == null || client.level == null) {
			error = "No active player.";
			return true;
		}

		if (MovementController.evadeImmediateThreat(client, allowSprint)) {
			path = null;
			return false;
		}

		BlockPos pos = client.player.blockPosition();
		if (resolvedGoal == null) {
			if (memoryQuery != null) {
				WorldMemory.MemoryEntry entry = WorldMemory.findNearest(client, memoryQuery);
				if (entry == null) {
					error = "No remembered location found for '" + memoryQuery + "'.";
					return true;
				}
				resolvedGoal = entry.toPos();
			} else {
				resolvedGoal = targetY != null
					? new BlockPos(targetX, targetY, targetZ)
					: LocalPathfinder.findSurfaceY(client.level, targetX, targetZ, pos.getY());
			}
		}

		double dx = resolvedGoal.getX() - pos.getX();
		double dz = resolvedGoal.getZ() - pos.getZ();
		boolean reached = (memoryQuery == null && targetY == null)
			? (dx * dx + dz * dz) <= reach * reach
			: pos.distSqr(resolvedGoal) <= reach * reach;

		if (reached) {
			MovementController.releaseAllKeys(client);
			ok = true;
			return true;
		}

		if (path == null || wpIndex >= path.size() || ++repathTicks >= 20) {
			repathTicks = 0;
			path = LocalPathfinder.findPath(client.level, pos, resolvedGoal, reach, allowParkour, true, allowSprint, client);
			wpIndex = 0;
			if (path == null || path.isEmpty()) {
				error = "No safe path found to " + resolvedGoal.toShortString();
				return true;
			}
		}

		wpIndex = MovementController.followSteps(client, path, wpIndex, allowSprint, allowSneak);
		return false;
	}

	@Override
	public boolean succeeded() { return ok; }

	@Override
	public JsonObject buildResult() {
		JsonObject o = new JsonObject();
		o.addProperty("reached", ok);
		o.addProperty("sprint", allowSprint);
		if (memoryQuery != null) o.addProperty("memoryQuery", memoryQuery);
		if (resolvedGoal != null) {
			o.addProperty("targetX", resolvedGoal.getX());
			o.addProperty("targetY", resolvedGoal.getY());
			o.addProperty("targetZ", resolvedGoal.getZ());
		}
		return o;
	}

	@Override
	public String errorMessage() { return error; }

	@Override
	public void onCancel(Minecraft client) { MovementController.releaseAllKeys(client); }
}
