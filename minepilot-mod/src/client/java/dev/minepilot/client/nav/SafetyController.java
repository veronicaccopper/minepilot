package dev.minepilot.client.nav;

import dev.minepilot.client.world.InventoryHelper;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Handles reactive survival checks on every tick:
 * - Emergency swim-up when underwater so the bot never drowns
 * - MLG water bucket placement during dangerous falls (>= 4 blocks)
 * - Automatic pickup of placed MLG water once landed safely
 */
public final class SafetyController {
	private BlockPos pendingPickupPos;
	private int pickupDelayTicks;

	public void tick(Minecraft client) {
		LocalPlayer player = client.player;
		if (player == null || client.level == null || client.gameMode == null) {
			pendingPickupPos = null;
			return;
		}

		// Emergency swim-up: if underwater or losing air, force jump to surface immediately
		if (player.isUnderWater() || player.getAirSupply() < player.getMaxAirSupply() - 20) {
			client.options.keyJump.setDown(true);
		}

		// Collect back our MLG water after landing safely
		if (pendingPickupPos != null) {
			if (--pickupDelayTicks <= 0 && player.onGround()) {
				int emptySlot = InventoryHelper.findSlot(player, Items.BUCKET);
				if (emptySlot >= 0 && emptySlot < 9) {
					InventoryHelper.selectHotbarSlot(player, emptySlot);
					MovementController.aimAt(player, Vec3.atCenterOf(pendingPickupPos));
					client.gameMode.useItem(player, InteractionHand.MAIN_HAND);
				}
				pendingPickupPos = null;
			}
			return;
		}

		// Detect high fall and attempt MLG water bucket placement
		if (!player.onGround()
			&& !player.isInWater()
			&& player.fallDistance >= 4.0f
			&& player.getDeltaMovement().y < -0.55) {

			BlockPos below1 = player.blockPosition().below();
			BlockPos below2 = player.blockPosition().below(2);
			boolean groundNear = client.level.getBlockState(below1).blocksMotion()
				|| client.level.getBlockState(below2).blocksMotion();

			if (groundNear) {
				int waterHotbarSlot = InventoryHelper.ensureItemInHotbar(client, Items.WATER_BUCKET);
				if (waterHotbarSlot >= 0) {
					InventoryHelper.selectHotbarSlot(player, waterHotbarSlot);
					BlockPos targetGround = client.level.getBlockState(below1).blocksMotion() ? below1 : below2;
					Vec3 hit = Vec3.atCenterOf(targetGround).add(0, 0.5, 0);
					MovementController.aimAt(player, hit);
					BlockHitResult hitRes = new BlockHitResult(hit, Direction.UP, targetGround, false);
					client.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hitRes);
					pendingPickupPos = targetGround.above();
					pickupDelayTicks = 6;
				}
			}
		}
	}
}
