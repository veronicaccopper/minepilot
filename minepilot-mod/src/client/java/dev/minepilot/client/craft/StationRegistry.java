package dev.minepilot.client.craft;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.item.crafting.RecipeType;

import java.util.List;
import java.util.Locale;

/**
 * Queries Minecraft 1.21.1's live RecipeManager to classify EXACTLY which
 * station(s) can craft any item:
 * - inventory_2x2_or_table (fits in 2x2 inventory grid AND 3x3 crafting table)
 * - crafting_table_3x3 (strictly requires 3x3 crafting table)
 * - furnace / blast_furnace / smoker
 * - stonecutter / smithing_table
 */
public final class StationRegistry {
	private StationRegistry() {}

	public static boolean fitsIn2x2(Minecraft client, String rawItem) {
		if (client == null || client.level == null) return false;
		String key = AutoCrafter.normalizeItem(rawItem);
		if (key.equals("planks") || key.endsWith("_planks") || key.equals("stick") || key.equals("crafting_table") || key.equals("torch") || key.endsWith("_button")) {
			return true;
		}
		String wantedId = key.contains(":") ? key : "minecraft:" + key;
		RecipeManager rm = client.level.getRecipeManager();
		for (RecipeHolder<CraftingRecipe> h : rm.getAllRecipesFor(RecipeType.CRAFTING)) {
			ItemStack out = h.value().getResultItem(client.level.registryAccess());
			if (out.isEmpty()) continue;
			String id = BuiltInRegistries.ITEM.getKey(out.getItem()).toString();
			if (id.equals(wantedId) || id.endsWith(":" + key)) {
				if (h.value().canCraftInDimensions(2, 2)) {
					return true;
				}
			}
		}
		return false;
	}

	public static JsonObject inspectRecipe(Minecraft client, String rawItem) {
		JsonObject res = new JsonObject();
		if (client == null || client.level == null) {
			res.addProperty("found", false);
			res.addProperty("error", "No active world.");
			return res;
		}

		String key = AutoCrafter.normalizeItem(rawItem).toLowerCase(Locale.ROOT);
		String wantedId = key.contains(":") ? key : "minecraft:" + key;
		var reg = client.level.registryAccess();
		RecipeManager rm = client.level.getRecipeManager();

		JsonArray stations = new JsonArray();
		boolean in2x2 = (key.equals("planks") || key.endsWith("_planks") || key.equals("stick") || key.equals("crafting_table") || key.equals("torch") || key.endsWith("_button"));
		boolean in3x3 = false;
		int outputCount = 1;
		String matchedId = wantedId;

		for (RecipeHolder<CraftingRecipe> h : rm.getAllRecipesFor(RecipeType.CRAFTING)) {
			ItemStack out = h.value().getResultItem(reg);
			if (out.isEmpty()) continue;
			String id = BuiltInRegistries.ITEM.getKey(out.getItem()).toString();
			if (matches(id, key, wantedId)) {
				matchedId = id;
				outputCount = Math.max(outputCount, out.getCount());
				if (h.value().canCraftInDimensions(2, 2)) in2x2 = true;
				else in3x3 = true;
			}
		}

		if (in2x2) {
			stations.add("inventory_2x2");
			stations.add("crafting_table_3x3");
		} else if (in3x3) {
			stations.add("crafting_table_3x3");
		}

		checkOtherType(rm, RecipeType.SMELTING, reg, key, wantedId, "furnace", stations);
		checkOtherType(rm, RecipeType.BLASTING, reg, key, wantedId, "blast_furnace", stations);
		checkOtherType(rm, RecipeType.SMOKING, reg, key, wantedId, "smoker", stations);
		checkOtherType(rm, RecipeType.STONECUTTING, reg, key, wantedId, "stonecutter", stations);
		checkOtherType(rm, RecipeType.SMITHING, reg, key, wantedId, "smithing_table", stations);

		// Special non-RecipeManager utility workstations
		if (key.contains("enchant") && stations.isEmpty()) stations.add("enchanting_table");
		if (key.contains("potion") && stations.isEmpty()) stations.add("brewing_stand");

		res.addProperty("query", rawItem);
		res.addProperty("normalized", key);
		res.addProperty("itemId", matchedId);
		res.addProperty("found", !stations.isEmpty());
		res.addProperty("canCraftInInventory2x2", in2x2);
		res.addProperty("requiresCraftingTable3x3", !in2x2 && in3x3);
		res.addProperty("outputCount", outputCount);
		res.add("stations", stations);
		return res;
	}

	private static <I extends net.minecraft.world.item.crafting.RecipeInput, T extends net.minecraft.world.item.crafting.Recipe<I>> void checkOtherType(
		RecipeManager rm,
		RecipeType<T> type,
		net.minecraft.core.RegistryAccess reg,
		String key,
		String wantedId,
		String stationName,
		JsonArray stations
	) {
		for (RecipeHolder<T> h : rm.getAllRecipesFor(type)) {
			ItemStack out = h.value().getResultItem(reg);
			if (out.isEmpty()) continue;
			String id = BuiltInRegistries.ITEM.getKey(out.getItem()).toString();
			if (matches(id, key, wantedId)) {
				stations.add(stationName);
				return;
			}
		}
	}

	private static boolean matches(String id, String key, String wantedId) {
		if (id.equals(wantedId) || id.endsWith(":" + key)) return true;
		if (key.equals("planks") && id.endsWith("_planks")) return true;
		if (key.equals("auto_pickaxe") && id.endsWith("_pickaxe")) return true;
		return false;
	}
}
