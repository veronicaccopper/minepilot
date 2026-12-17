package dev.minepilot.client.world;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class InventoryHelper {
	private static final Set<String> DISPOSABLE_BLOCKS = Set.of(
		"minecraft:dirt",
		"minecraft:coarse_dirt",
		"minecraft:cobblestone",
		"minecraft:cobbled_deepslate",
		"minecraft:netherrack",
		"minecraft:gravel",
		"minecraft:andesite",
		"minecraft:diorite",
		"minecraft:granite",
		"minecraft:tuff",
		"minecraft:sand"
	);

	private InventoryHelper() {}

	public static int countItem(LocalPlayer player, Item item) {
		int total = 0;
		for (ItemStack stack : player.getInventory().items) {
			if (!stack.isEmpty() && stack.is(item)) {
				total += stack.getCount();
			}
		}
		return total;
	}

	public static int countMatching(LocalPlayer player, String query) {
		String q = query.trim().toLowerCase(Locale.ROOT);
		int total = 0;
		for (ItemStack stack : player.getInventory().items) {
			if (stack.isEmpty()) continue;
			String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().toLowerCase(Locale.ROOT);
			if (id.equals(q) || id.equals("minecraft:" + q)
				|| (q.equals("planks") && id.endsWith("_planks"))
				|| (q.equals("log") && (id.endsWith("_log") || id.endsWith("_wood")))
				|| (q.equals("pickaxe") && id.endsWith("_pickaxe"))
				|| id.contains(q)) {
				total += stack.getCount();
			}
		}
		return total;
	}

	public static int findSlot(LocalPlayer player, Item item) {
		Inventory inv = player.getInventory();
		for (int i = 0; i < 36; i++) {
			ItemStack s = inv.items.get(i);
			if (!s.isEmpty() && s.is(item)) return i;
		}
		return -1;
	}

	public static int findSlotEndingWith(LocalPlayer player, String suffix) {
		Inventory inv = player.getInventory();
		for (int i = 0; i < 36; i++) {
			ItemStack s = inv.items.get(i);
			if (s.isEmpty()) continue;
			String id = BuiltInRegistries.ITEM.getKey(s.getItem()).toString();
			if (id.endsWith(suffix)) return i;
		}
		return -1;
	}

	public static boolean hasPickaxe(LocalPlayer player) {
		return findSlotEndingWith(player, "_pickaxe") >= 0;
	}

	/**
	 * True if the player holds (in hotbar OR main inventory) a tool that mines state faster than bare hands
	 * (and satisfies requiresCorrectToolForDrops when applicable).
	 */
	public static boolean hasProperToolForBlock(LocalPlayer player, BlockState state) {
		if (player == null || state == null) return false;
		if (!state.requiresCorrectToolForDrops() && state.getDestroySpeed(player.level(), player.blockPosition()) <= 1.2f) {
			return true;
		}
		Inventory inv = player.getInventory();
		for (int i = 0; i < 36; i++) {
			ItemStack s = inv.items.get(i);
			if (s.isEmpty()) continue;
			if (s.getDestroySpeed(state) > 1.0f) {
				if (!state.requiresCorrectToolForDrops() || s.isCorrectToolForDrops(state)) {
					return true;
				}
			}
		}
		return false;
	}

	public static int toMenuSlot(int mainInvIndex) {
		return mainInvIndex < 9 ? 36 + mainInvIndex : mainInvIndex;
	}

	public static void selectHotbarSlot(LocalPlayer player, int slot) {
		if (slot < 0 || slot > 8) return;
		Inventory inv = player.getInventory();
		if (inv.selected != slot) {
			inv.selected = slot;
			if (player.connection != null) {
				player.connection.send(new ServerboundSetCarriedItemPacket(slot));
			}
		}
	}

	public static int ensureItemInHotbar(Minecraft client, Item item) {
		LocalPlayer player = client.player;
		if (player == null || client.gameMode == null) return -1;
		Inventory inv = player.getInventory();
		for (int i = 0; i < 9; i++) {
			ItemStack s = inv.items.get(i);
			if (!s.isEmpty() && s.is(item)) return i;
		}
		int invSlot = findSlot(player, item);
		if (invSlot < 0) return -1;
		int destHotbar = findEmptyHotbarSlot(inv, 8);
		moveInventorySlot(client, toMenuSlot(invSlot), toMenuSlot(destHotbar), true);
		return destHotbar;
	}

	/**
	 * Scaffolding rule:
	 * 1) NEVER use a block matching excludedTarget (e.g. coal while mining coal).
	 * 2) Prefer disposable blocks already in the HOTBAR (0..8).
	 * 3) ONLY pull from main inventory (9..35) if ZERO disposable blocks exist in the hotbar.
	 */
	public static int findDisposableBlockHotbarSlot(Minecraft client, String excludedTarget) {
		LocalPlayer player = client.player;
		if (player == null || client.gameMode == null) return -1;
		Inventory inv = player.getInventory();

		for (int i = 0; i < 9; i++) {
			if (isValidDisposable(inv.items.get(i), excludedTarget)) {
				return i;
			}
		}

		for (int i = 9; i < 36; i++) {
			if (isValidDisposable(inv.items.get(i), excludedTarget)) {
				int destHotbar = findEmptyHotbarSlot(inv, 8);
				moveInventorySlot(client, toMenuSlot(i), toMenuSlot(destHotbar), true);
				return destHotbar;
			}
		}
		return -1;
	}

	public static int findAnyBuildingBlockHotbarSlot(Minecraft client, String preferredMat) {
		LocalPlayer player = client.player;
		if (player == null || client.gameMode == null) return -1;
		Inventory inv = player.getInventory();

		String pref = preferredMat != null ? preferredMat.toLowerCase(Locale.ROOT) : "";
		for (int i = 0; i < 9; i++) {
			ItemStack s = inv.items.get(i);
			if (!s.isEmpty() && s.getItem() instanceof BlockItem) {
				String id = BuiltInRegistries.ITEM.getKey(s.getItem()).toString().toLowerCase(Locale.ROOT);
				if (pref.isEmpty() || id.contains(pref)) return i;
			}
		}
		for (int i = 9; i < 36; i++) {
			ItemStack s = inv.items.get(i);
			if (!s.isEmpty() && s.getItem() instanceof BlockItem) {
				String id = BuiltInRegistries.ITEM.getKey(s.getItem()).toString().toLowerCase(Locale.ROOT);
				if (pref.isEmpty() || id.contains(pref)) {
					int dest = findEmptyHotbarSlot(inv, 7);
					moveInventorySlot(client, toMenuSlot(i), toMenuSlot(dest), true);
					return dest;
				}
			}
		}
		return -1;
	}

	private static boolean isValidDisposable(ItemStack stack, String excludedTarget) {
		if (stack.isEmpty() || !(stack.getItem() instanceof BlockItem)) return false;
		String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
		if (!DISPOSABLE_BLOCKS.contains(id)) return false;
		if (excludedTarget != null && !excludedTarget.isBlank() && BlockScanner.matchesTarget(id, excludedTarget)) {
			return false;
		}
		return true;
	}

	private static int findEmptyHotbarSlot(Inventory inv, int fallback) {
		for (int i = 8; i >= 0; i--) {
			if (inv.items.get(i).isEmpty()) return i;
		}
		return fallback;
	}

	public static void moveInventorySlot(Minecraft client, int fromMenuSlot, int toMenuSlot, boolean swap) {
		LocalPlayer player = client.player;
		if (player == null || client.gameMode == null) return;
		int cid = player.containerMenu.containerId;
		client.gameMode.handleInventoryMouseClick(cid, fromMenuSlot, 0, ClickType.PICKUP, player);
		client.gameMode.handleInventoryMouseClick(cid, toMenuSlot, 0, ClickType.PICKUP, player);
		if (swap && !player.containerMenu.getCarried().isEmpty()) {
			client.gameMode.handleInventoryMouseClick(cid, fromMenuSlot, 0, ClickType.PICKUP, player);
		}
	}

	public static boolean selectBestToolForBlock(Minecraft client, BlockState state) {
		LocalPlayer player = client.player;
		if (player == null) return false;
		Inventory inv = player.getInventory();

		int bestSlot = inv.selected;
		float bestSpeed = 1.0f;
		for (int i = 0; i < 9; i++) {
			ItemStack stack = inv.items.get(i);
			float speed = stack.isEmpty() ? 1.0f : stack.getDestroySpeed(state);
			if (speed > bestSpeed) {
				bestSpeed = speed;
				bestSlot = i;
			}
		}

		// Check main inventory for a faster tool if hotbar has none
		if (bestSpeed <= 1.0f) {
			int invBest = -1;
			float invBestSpeed = 1.0f;
			for (int i = 9; i < 36; i++) {
				ItemStack stack = inv.items.get(i);
				float speed = stack.isEmpty() ? 1.0f : stack.getDestroySpeed(state);
				if (speed > invBestSpeed) {
					invBestSpeed = speed;
					invBest = i;
				}
			}
			if (invBest >= 9) {
				int dest = findEmptyHotbarSlot(inv, 0);
				moveInventorySlot(client, toMenuSlot(invBest), toMenuSlot(dest), true);
				bestSlot = dest;
				bestSpeed = invBestSpeed;
			}
		}

		selectHotbarSlot(player, bestSlot);
		return bestSpeed > 1.0f;
	}

	public static boolean selectBestWeapon(LocalPlayer player) {
		int bestSlot = player.getInventory().selected;
		int bestScore = 0;
		for (int i = 0; i < 9; i++) {
			ItemStack stack = player.getInventory().items.get(i);
			if (stack.isEmpty()) continue;
			String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
			int score = 0;
			if (id.contains("netherite_sword")) score = 100;
			else if (id.contains("diamond_sword")) score = 90;
			else if (id.contains("iron_sword")) score = 80;
			else if (id.contains("stone_sword")) score = 70;
			else if (id.contains("wooden_sword")) score = 60;
			else if (id.endsWith("_axe")) score = 50;
			if (score > bestScore) {
				bestScore = score;
				bestSlot = i;
			}
		}
		selectHotbarSlot(player, bestSlot);
		return bestScore > 0;
	}

	public static JsonObject buildSummary(LocalPlayer player) {
		Inventory inv = player.getInventory();
		Map<String, Integer> totals = new HashMap<>();
		JsonArray hotbar = new JsonArray();

		for (int i = 0; i < 36; i++) {
			ItemStack stack = inv.items.get(i);
			if (!stack.isEmpty()) {
				String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
				totals.merge(id, stack.getCount(), Integer::sum);
			}
			if (i < 9) {
				JsonObject slotObj = serializeStack(stack);
				slotObj.addProperty("slot", i);
				slotObj.addProperty("selected", i == inv.selected);
				hotbar.add(slotObj);
			}
		}

		JsonObject counts = new JsonObject();
		totals.entrySet().stream()
			.sorted(Map.Entry.comparingByKey())
			.forEach(e -> counts.addProperty(e.getKey(), e.getValue()));

		JsonObject armor = new JsonObject();
		armor.add("helmet", serializeStack(inv.armor.get(3)));
		armor.add("chestplate", serializeStack(inv.armor.get(2)));
		armor.add("leggings", serializeStack(inv.armor.get(1)));
		armor.add("boots", serializeStack(inv.armor.get(0)));

		JsonObject result = new JsonObject();
		result.addProperty("selectedSlot", inv.selected);
		result.add("totals", counts);
		result.add("hotbar", hotbar);
		result.add("armor", armor);
		result.add("offhand", serializeStack(inv.offhand.isEmpty() ? ItemStack.EMPTY : inv.offhand.get(0)));
		return result;
	}

	public static JsonObject serializeStack(ItemStack stack) {
		JsonObject o = new JsonObject();
		if (stack == null || stack.isEmpty()) {
			o.addProperty("empty", true);
			o.add("itemId", JsonNull.INSTANCE);
			o.addProperty("count", 0);
			o.add("durability", JsonNull.INSTANCE);
			return o;
		}
		o.addProperty("empty", false);
		o.addProperty("itemId", BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
		o.addProperty("displayName", stack.getHoverName().getString());
		o.addProperty("count", stack.getCount());
		if (stack.isDamageableItem() && stack.getMaxDamage() > 0) {
			JsonObject d = new JsonObject();
			int dmg = stack.getDamageValue();
			int max = stack.getMaxDamage();
			d.addProperty("damage", dmg);
			d.addProperty("maxDamage", max);
			d.addProperty("remaining", Math.max(0, max - dmg));
			o.add("durability", d);
		} else {
			o.add("durability", JsonNull.INSTANCE);
		}
		return o;
	}
}
