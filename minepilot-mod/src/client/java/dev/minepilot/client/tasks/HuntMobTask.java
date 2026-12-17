package dev.minepilot.client.tasks;

import com.google.gson.JsonObject;
import dev.minepilot.client.core.PilotTask;
import dev.minepilot.client.nav.LocalPathfinder;
import dev.minepilot.client.nav.MovementController;
import dev.minepilot.client.world.InteractionHelper;
import dev.minepilot.client.world.InventoryHelper;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.phys.Vec3;

import java.util.List;
import java.util.Locale;

/**
 * Supports 'hunt' (smart cooldown combat, smooth aim, creeper spacing, low-HP retreat)
 * and 'follow' (chase/follow mob without attacking), respecting surface swimming & sprint toggle.
 */
public final class HuntMobTask implements PilotTask {
	private final String entityQuery;
	private final String mode;
	private final boolean allowSprint;

	private LivingEntity target;
	private List<LocalPathfinder.Step> path;
	private int wpIndex;
	private int repathTicks;
	private int hits;
	private boolean retreated;
	private boolean ok;
	private String error;

	public HuntMobTask(String entityQuery, String mode, boolean allowSprint) {
		this.entityQuery = entityQuery.trim().toLowerCase(Locale.ROOT);
		this.mode = "follow".equalsIgnoreCase(mode) ? "follow" : "hunt";
		this.allowSprint = allowSprint;
	}

	@Override
	public String name() { return mode + ":" + entityQuery; }

	@Override
	public String describeProgress() {
		return retreated ? "Retreating (low health)"
			: (target != null ? mode + " " + entityQuery + " (hits=" + hits + ")" : "Searching for " + entityQuery);
	}

	@Override
	public boolean tick(Minecraft client) {
		LocalPlayer player = client.player;
		if (player == null || client.level == null || client.gameMode == null) {
			error = "No active player or world.";
			return true;
		}

		if ("hunt".equals(mode) && player.getHealth() <= 6.0f) {
			retreated = true;
			MovementController.evadeImmediateThreat(client, allowSprint);
			error = "Retreated because health is low (" + player.getHealth() + ").";
			return true;
		}

		if (target == null) {
			target = findNearestMob(client);
			if (target == null) {
				error = "No entity matching '" + entityQuery + "' found in loaded chunks.";
				return true;
			}
		}

		if (!target.isAlive() || target.isRemoved()) {
			ok = true;
			return true;
		}

		Vec3 targetPos = target.position().add(0, target.getBbHeight() * 0.5, 0);
		double dist = player.getEyePosition().distanceTo(targetPos);

		if ("follow".equals(mode)) {
			if (dist <= 2.8) {
				MovementController.releaseAllKeys(client);
				InteractionHelper.smoothAimAt(player, targetPos, 24.0f, 10.0f);
				return false;
			}
		} else {
			InventoryHelper.selectBestWeapon(player);

			if (target instanceof Creeper creeper && creeper.getSwellDir() > 0 && dist < 6.0) {
				MovementController.aimHorizontal(player, player.getX() - (target.getX() - player.getX()), player.getZ() - (target.getZ() - player.getZ()));
				client.options.keyUp.setDown(true);
				client.options.keyJump.setDown(player.isInWater());
				client.options.keySprint.setDown(allowSprint && !player.isInWater());
				return false;
			}

			if (dist <= 3.1) {
				MovementController.releaseAllKeys(client);
				boolean aimed = InteractionHelper.smoothAimAt(player, targetPos, 30.0f, 12.0f);
				if (aimed && player.getAttackStrengthScale(0.5f) >= 0.9f) {
					client.gameMode.attack(player, target);
					player.swing(InteractionHand.MAIN_HAND);
					hits++;
				}
				return false;
			}
		}

		if (path == null || wpIndex >= path.size() || ++repathTicks >= 15) {
			repathTicks = 0;
			path = LocalPathfinder.findPath(client.level, player.blockPosition(), target.blockPosition(), 2.2, true, true, allowSprint, null);
			wpIndex = 0;
		}

		if (path != null && !path.isEmpty()) {
			wpIndex = MovementController.followSteps(client, path, wpIndex, allowSprint);
		} else {
			MovementController.aimHorizontal(player, target.getX(), target.getZ());
			client.options.keyUp.setDown(true);
			client.options.keyJump.setDown(player.isInWater());
			client.options.keySprint.setDown(allowSprint && !player.isInWater());
		}
		return false;
	}

	private LivingEntity findNearestMob(Minecraft client) {
		LocalPlayer player = client.player;
		LivingEntity best = null;
		double bestDistSq = Double.MAX_VALUE;

		for (Entity e : client.level.entitiesForRendering()) {
			if (!(e instanceof LivingEntity living) || e == player || !living.isAlive()) continue;
			String id = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString().toLowerCase(Locale.ROOT);
			if (!id.equals(entityQuery) && !id.equals("minecraft:" + entityQuery) && !id.contains(entityQuery)) continue;
			double d = player.distanceToSqr(e);
			if (d < bestDistSq) {
				bestDistSq = d;
				best = living;
			}
		}
		return best;
	}

	@Override
	public boolean succeeded() { return ok; }

	@Override
	public JsonObject buildResult() {
		JsonObject o = new JsonObject();
		o.addProperty("mode", mode);
		o.addProperty("completed", ok);
		o.addProperty("query", entityQuery);
		o.addProperty("hits", hits);
		o.addProperty("retreated", retreated);
		return o;
	}

	@Override
	public String errorMessage() { return error; }

	@Override
	public void onCancel(Minecraft client) { MovementController.releaseAllKeys(client); }
}
