package dev.minepilot.client.bridge;

import com.google.gson.JsonObject;
import dev.minepilot.client.nav.MovementController;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.DeathScreen;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.AnvilScreen;
import net.minecraft.client.gui.screens.inventory.BlastFurnaceScreen;
import net.minecraft.client.gui.screens.inventory.BrewingStandScreen;
import net.minecraft.client.gui.screens.inventory.ContainerScreen;
import net.minecraft.client.gui.screens.inventory.CraftingScreen;
import net.minecraft.client.gui.screens.inventory.DispenserScreen;
import net.minecraft.client.gui.screens.inventory.EnchantmentScreen;
import net.minecraft.client.gui.screens.inventory.FurnaceScreen;
import net.minecraft.client.gui.screens.inventory.HopperScreen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.gui.screens.inventory.ShulkerBoxScreen;
import net.minecraft.client.gui.screens.inventory.SmithingScreen;
import net.minecraft.client.gui.screens.inventory.SmokerScreen;

/**
 * Reports the EXACT open UI / container screen (chest, furnace, blast furnace,
 * smoker, crafting table, inventory, anvil, enchanting table, pause, death, none)
 * and cleanly closes any open screen without toggle-looping.
 */
public final class ScreenHelper {
	private ScreenHelper() {}

	public static JsonObject getScreenState(Minecraft client) {
		JsonObject o = new JsonObject();
		if (client == null || client.screen == null) {
			o.addProperty("screenOpen", false);
			o.addProperty("isContainer", false);
			o.addProperty("screenType", "none");
			o.addProperty("title", "");
			o.addProperty("canRespawn", false);
			return o;
		}

		String type;
		if (client.screen instanceof DeathScreen) type = "death";
		else if (client.screen instanceof PauseScreen) type = "pause";
		else if (client.screen instanceof InventoryScreen) type = "inventory";
		else if (client.screen instanceof CraftingScreen) type = "crafting_table";
		else if (client.screen instanceof FurnaceScreen) type = "furnace";
		else if (client.screen instanceof BlastFurnaceScreen) type = "blast_furnace";
		else if (client.screen instanceof SmokerScreen) type = "smoker";
		else if (client.screen instanceof ContainerScreen) type = "chest";
		else if (client.screen instanceof ShulkerBoxScreen) type = "shulker_box";
		else if (client.screen instanceof HopperScreen) type = "hopper";
		else if (client.screen instanceof DispenserScreen) type = "dispenser";
		else if (client.screen instanceof AnvilScreen) type = "anvil";
		else if (client.screen instanceof EnchantmentScreen) type = "enchanting_table";
		else if (client.screen instanceof SmithingScreen) type = "smithing_table";
		else if (client.screen instanceof BrewingStandScreen) type = "brewing_stand";
		else if (client.screen instanceof AbstractContainerScreen<?>) type = "container";
		else type = client.screen.getClass().getSimpleName();

		boolean isContainer = client.screen instanceof AbstractContainerScreen<?>;

		o.addProperty("screenOpen", true);
		o.addProperty("isContainer", isContainer);
		o.addProperty("screenType", type);
		o.addProperty("title", client.screen.getTitle().getString());
		o.addProperty("canRespawn", client.screen instanceof DeathScreen || (client.player != null && !client.player.isAlive()));
		if (isContainer && client.player != null) {
			o.addProperty("containerId", client.player.containerMenu.containerId);
			o.addProperty("slotCount", client.player.containerMenu.slots.size());
			int outSlot = dev.minepilot.client.craft.AutoCrafter.getOutputSlotIndex(type);
			if (outSlot >= 0) {
				o.addProperty("outputSlot", outSlot);
			}
		}
		return o;
	}

	public static JsonObject respawn(Minecraft client) {
		JsonObject o = new JsonObject();
		if (client.player == null) {
			o.addProperty("respawned", false);
			o.addProperty("reason", "no_player");
			return o;
		}
		if (!(client.screen instanceof DeathScreen) && client.player.isAlive()) {
			o.addProperty("respawned", false);
			o.addProperty("reason", "player_alive");
			return o;
		}
		client.player.respawn();
		client.setScreen(null);
		o.addProperty("respawned", true);
		return o;
	}

	/**
	 * Safely closes ANY open screen or container (idempotent — safe to call even if already closed).
	 */
	public static JsonObject closeScreen(Minecraft client) {
		JsonObject o = new JsonObject();
		String previousType = getScreenState(client).get("screenType").getAsString();
		boolean wasOpen = client != null && client.screen != null;
		MovementController.releaseAllKeys(client);
		if (wasOpen) {
			if (client.player != null && client.screen instanceof AbstractContainerScreen<?>) {
				client.player.closeContainer();
			}
			client.setScreen(null);
		}
		o.addProperty("closed", true);
		o.addProperty("wasOpen", wasOpen);
		o.addProperty("previousScreenType", previousType);
		o.addProperty("currentScreenType", "none");
		return o;
	}

	public static JsonObject openInventory(Minecraft client) {
		JsonObject o = new JsonObject();
		if (client.player == null) {
			o.addProperty("opened", false);
			return o;
		}
		// Avoid toggle-looping if inventory is already open
		if (client.screen instanceof InventoryScreen) {
			o.addProperty("opened", true);
			o.addProperty("alreadyOpen", true);
			return o;
		}
		// Close any other container cleanly first
		if (client.screen instanceof AbstractContainerScreen<?>) {
			client.player.closeContainer();
		}
		MovementController.releaseAllKeys(client);
		client.setScreen(new InventoryScreen(client.player));
		o.addProperty("opened", true);
		o.addProperty("alreadyOpen", false);
		return o;
	}
}
