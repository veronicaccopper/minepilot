package dev.minepilot.client.craft;

import dev.minepilot.MinePilot;
import dev.minepilot.client.nav.MovementController;
import dev.minepilot.client.world.BlockScanner;
import dev.minepilot.client.world.InteractionHelper;
import dev.minepilot.client.world.InventoryHelper;
import dev.minepilot.client.world.WorldMemory;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.CraftingScreen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.phys.BlockHitResult;

import java.util.List;
import java.util.Locale;

/**
 * Tick-driven deterministic mechanical crafting engine for Minecraft 1.21.1 (v0.7.0):
 * - Opens InventoryScreen for 2x2 recipes (or uses CraftingScreen if already open)
 * - Opens/places a Crafting Table for 3x3 recipes (checking WorldMemory first)
 * - Scans ALL 36 inventory slots (hotbar 0..8 selected OR unselected + main 9..35)
 * - Handles split stacks cleanly using per-step virtual counts
 * - WAITS for the server to populate the take-only ResultSlot (slot 0) via
 *   ClientboundContainerSetSlotPacket instead of checking slot 0 on the same tick!
 * - Verifies that taking from the take-only output slot actually increased inventory count;
 *   if QUICK_MOVE did not take it, falls back cleanly to PICKUP -> empty/matching slot!
 * - Zero fake mouse cursor simulation; hard movement/camera lock preserved while screen is open.
 */
public final class AutoCrafter {
	@FunctionalInterface
	public interface CraftCallback {
		void onComplete(boolean success, String message, String craftedItem, int craftedCount, String stationUsed);
	}

	private static final int[] SUBGRID_INV_2X2 = {1, 2, 3, 4};
	private static final int[] SUBGRID_TABLE_2X2 = {1, 2, 4, 5}; // top-left 2x2 inside 3x3 CraftingMenu
	private static final int MAX_WAIT_RESULT_TICKS = 20;   // 1.0s waiting for server slot-0 sync
	private static final int MAX_WAIT_TABLE_TICKS = 15;    // 0.75s waiting for server to open CraftingScreen
	private static final int MAX_TOTAL_STEPS = 48;         // safety cap against dependency loops

	private enum Phase {
		DECIDE_NEXT,
		ENSURE_SCREEN,
		WAIT_SCREEN_OPEN,
		CLEAR_GRID,
		PLACE_INGREDIENTS,
		WAIT_RESULT,
		WAIT_POST_TAKE,
		FINISH
	}

	private static final class CraftJob {
		final String requestedKey;
		final int targetBatches;
		final boolean autoPlaceTable;
		final CraftCallback callback;

		Phase phase = Phase.DECIDE_NEXT;
		String currentStep;
		boolean currentStepIsTarget;
		boolean currentStepNeedsTable;
		boolean placingTableToOpen;
		boolean openedByUs;
		String lastStation = "inventory_2x2";

		int batchesDone;
		int craftedItemsTotal;
		int stepsTaken;
		int waitTicks;
		int lastOutputCount;
		int lastMenuCid = -1;
		String expectedOutputId = "";
		int beforeTakeInvCount;
		boolean usedPickupFallback;

		boolean success;
		String resultMessage = "";

		CraftJob(String requestedKey, int targetBatches, boolean autoPlaceTable, CraftCallback callback) {
			this.requestedKey = requestedKey;
			this.targetBatches = Math.max(1, targetBatches);
			this.autoPlaceTable = autoPlaceTable;
			this.callback = callback;
		}
	}

	private static CraftJob activeJob;

	private AutoCrafter() {}

	public static boolean isBusy() {
		return activeJob != null;
	}

	/**
	 * Exact take-only output slot index for common Minecraft 1.21.1 container menus.
	 */
	public static int getOutputSlotIndex(String stationType) {
		return switch (stationType) {
			case "inventory", "inventory_2x2", "crafting_table", "crafting_table_3x3" -> 0;
			case "stonecutter" -> 1;
			case "furnace", "blast_furnace", "smoker", "anvil", "grindstone", "cartography_table" -> 2;
			case "smithing_table", "loom" -> 3;
			default -> -1;
		};
	}

	public static String normalizeItem(String raw) {
		String s = raw.trim().toLowerCase(Locale.ROOT);
		if (s.startsWith("minecraft:")) {
			s = s.substring("minecraft:".length());
		}
		if (s.endsWith("_planks") || s.equals("tabua") || s.equals("tabuas") || s.equals("plank") || s.equals("planks")) {
			return "planks";
		}
		return switch (s) {
			case "tabua", "tabuas", "planks", "plank", "oak_planks" -> "planks";
			case "graveto", "gravetos", "stick", "sticks" -> "stick";
			case "bancada", "crafting_table", "workbench", "table" -> "crafting_table";
			case "picareta_madeira", "wooden_pickaxe", "wood_pickaxe" -> "wooden_pickaxe";
			case "picareta_pedra", "stone_pickaxe" -> "stone_pickaxe";
			case "picareta_ferro", "iron_pickaxe" -> "iron_pickaxe";
			case "picareta", "pickaxe" -> "auto_pickaxe";
			case "machado_madeira", "wooden_axe", "wood_axe" -> "wooden_axe";
			case "machado_pedra", "stone_axe" -> "stone_axe";
			case "espada_madeira", "wooden_sword", "wood_sword" -> "wooden_sword";
			case "espada_pedra", "stone_sword" -> "stone_sword";
			case "fornalha", "furnace" -> "furnace";
			case "bau", "chest" -> "chest";
			case "tocha", "torch", "torches" -> "torch";
			case "porta", "door", "oak_door" -> "oak_door";
			default -> s;
		};
	}

	public static boolean needsTable(Minecraft client, String key) {
		if (key.equals("planks") || key.equals("stick") || key.equals("crafting_table") || key.equals("torch")) {
			return false;
		}
		return !StationRegistry.fitsIn2x2(client, key);
	}

	public static void cancelActive(Minecraft client, String reason) {
		CraftJob job = activeJob;
		if (job == null) return;
		activeJob = null;
		clearLeftoverCarried(client);
		if (job.openedByUs && client != null && client.screen != null) {
			closeCurrentScreen(client);
		}
		MinePilot.LOGGER.info("[MinePilot Craft] Cancelled active job '{}': {}", job.requestedKey, reason);
		if (job.callback != null) {
			job.callback.onComplete(false, reason, job.requestedKey, job.craftedItemsTotal, job.lastStation);
		}
	}

	public static void startCraft(Minecraft client, String rawItem, int amount, boolean autoPlaceTable, CraftCallback callback) {
		LocalPlayer player = client.player;
		if (player == null || client.level == null || client.gameMode == null) {
			if (callback != null) callback.onComplete(false, "No active player or world.", rawItem, 0, "none");
			return;
		}
		if (activeJob != null) {
			if (callback != null) callback.onComplete(false, "Another craft job is already running (" + activeJob.requestedKey + ").", rawItem, 0, activeJob.lastStation);
			return;
		}

		MovementController.releaseAllKeys(client);

		String key = normalizeItem(rawItem);
		if (key.equals("auto_pickaxe")) {
			if (InventoryHelper.countItem(player, Items.IRON_INGOT) >= 3) key = "iron_pickaxe";
			else if (InventoryHelper.countItem(player, Items.COBBLESTONE) >= 3) key = "stone_pickaxe";
			else key = "wooden_pickaxe";
		}

		MinePilot.LOGGER.info("[MinePilot Craft] Starting job: item='{}' (normalized='{}') batches={} autoPlaceTable={} screen={}",
			rawItem, key, amount, autoPlaceTable, client.screen == null ? "none" : client.screen.getClass().getSimpleName());

		activeJob = new CraftJob(key, amount, autoPlaceTable, callback);
		tick(client);
	}

	/**
	 * MUST be called every client tick BEFORE the screen-open early return,
	 * while MovementController.releaseAllKeys(client) keeps the player completely locked.
	 */
	public static void tick(Minecraft client) {
		CraftJob job = activeJob;
		if (job == null) return;

		LocalPlayer player = client.player;
		if (player == null || client.level == null || client.gameMode == null) {
			finishJob(client, job, false, "Player or world lost during crafting.");
			return;
		}

		switch (job.phase) {
			case DECIDE_NEXT -> tickDecideNext(client, player, job);
			case ENSURE_SCREEN -> tickEnsureScreen(client, player, job);
			case WAIT_SCREEN_OPEN -> tickWaitScreenOpen(client, player, job);
			case CLEAR_GRID -> tickClearGrid(client, player, job);
			case PLACE_INGREDIENTS -> tickPlaceIngredients(client, player, job);
			case WAIT_RESULT -> tickWaitResult(client, player, job);
			case WAIT_POST_TAKE -> tickWaitPostTake(client, player, job);
			case FINISH -> finishJob(client, job, job.success, job.resultMessage);
		}
	}

	private static void tickDecideNext(Minecraft client, LocalPlayer player, CraftJob job) {
		if (job.batchesDone >= job.targetBatches) {
			job.success = true;
			job.resultMessage = "Crafted " + job.craftedItemsTotal + "x " + job.requestedKey + " using " + job.lastStation;
			job.phase = Phase.FINISH;
			finishJob(client, job, job.success, job.resultMessage);
			return;
		}
		if (++job.stepsTaken > MAX_TOTAL_STEPS) {
			finishJob(client, job, false, "Crafting aborted after " + MAX_TOTAL_STEPS + " steps (possible missing ingredient loop) for " + job.requestedKey);
			return;
		}

		String req = job.requestedKey;
		String step = req;
		boolean isTarget = true;

		int planks = InventoryHelper.countMatching(player, "planks");
		int logs = countAnyLogs(player);
		int sticks = InventoryHelper.countItem(player, Items.STICK);
		int cobble = InventoryHelper.countItem(player, Items.COBBLESTONE);
		int iron = InventoryHelper.countItem(player, Items.IRON_INGOT);
		int coal = InventoryHelper.countItem(player, Items.COAL) + InventoryHelper.countItem(player, Items.CHARCOAL);

		if (req.equals("planks")) {
			if (logs <= 0) {
				finishJob(client, job, job.craftedItemsTotal > 0, job.craftedItemsTotal > 0
					? "Crafted " + job.craftedItemsTotal + "x planks before running out of logs."
					: "No logs available to craft planks.");
				return;
			}
		} else if (req.equals("stick")) {
			if (planks < 2) {
				if (logs <= 0) { finishJob(client, job, false, "Need at least 2 planks (or 1 log) for sticks."); return; }
				step = "planks"; isTarget = false;
			}
		} else if (req.equals("crafting_table")) {
			if (planks < 4) {
				if (logs <= 0) { finishJob(client, job, false, "Need at least 4 planks (or 1 log) for crafting_table."); return; }
				step = "planks"; isTarget = false;
			}
		} else if (req.equals("torch")) {
			if (coal <= 0) { finishJob(client, job, false, "Need coal or charcoal for torches."); return; }
			if (sticks < 1) {
				if (planks < 2) {
					if (logs <= 0) { finishJob(client, job, false, "Need 1 stick (or 2 planks / 1 log) for torches."); return; }
					step = "planks"; isTarget = false;
				} else {
					step = "stick"; isTarget = false;
				}
			}
		} else if (req.equals("wooden_pickaxe") || req.equals("wooden_axe")) {
			if (planks < 3) {
				if (logs <= 0) { finishJob(client, job, false, "Need 3 planks (or 1 log) for " + req + "."); return; }
				step = "planks"; isTarget = false;
			} else if (sticks < 2) {
				if (planks < 2) {
					if (logs <= 0) { finishJob(client, job, false, "Need 2 sticks (or 2 planks) for " + req + "."); return; }
					step = "planks"; isTarget = false;
				} else {
					step = "stick"; isTarget = false;
				}
			}
		} else if (req.equals("stone_pickaxe") || req.equals("stone_axe")) {
			if (cobble < 3) { finishJob(client, job, false, "Missing 3x cobblestone for " + req + "."); return; }
			if (sticks < 2) {
				if (planks < 2) {
					if (logs <= 0) { finishJob(client, job, false, "Need 2 sticks (or 2 planks / 1 log) for " + req + "."); return; }
					step = "planks"; isTarget = false;
				} else {
					step = "stick"; isTarget = false;
				}
			}
		} else if (req.equals("iron_pickaxe")) {
			if (iron < 3) { finishJob(client, job, false, "Missing 3x iron_ingot for iron_pickaxe."); return; }
			if (sticks < 2) {
				if (planks < 2) {
					if (logs <= 0) { finishJob(client, job, false, "Need 2 sticks (or 2 planks / 1 log) for iron_pickaxe."); return; }
					step = "planks"; isTarget = false;
				} else {
					step = "stick"; isTarget = false;
				}
			}
		} else if (req.equals("wooden_sword")) {
			if (planks < 2) {
				if (logs <= 0) { finishJob(client, job, false, "Need 2 planks (or 1 log) for wooden_sword."); return; }
				step = "planks"; isTarget = false;
			} else if (sticks < 1) {
				if (planks < 2) {
					if (logs <= 0) { finishJob(client, job, false, "Need 1 stick for wooden_sword."); return; }
					step = "planks"; isTarget = false;
				} else {
					step = "stick"; isTarget = false;
				}
			}
		} else if (req.equals("stone_sword")) {
			if (cobble < 2) { finishJob(client, job, false, "Missing 2x cobblestone for stone_sword."); return; }
			if (sticks < 1) {
				if (planks < 2) {
					if (logs <= 0) { finishJob(client, job, false, "Need 1 stick for stone_sword."); return; }
					step = "planks"; isTarget = false;
				} else {
					step = "stick"; isTarget = false;
				}
			}
		} else if (req.equals("furnace")) {
			if (cobble < 8) { finishJob(client, job, false, "Missing 8x cobblestone for furnace."); return; }
		} else if (req.equals("chest")) {
			if (planks < 8) {
				if (logs <= 0) { finishJob(client, job, false, "Missing 8x planks for chest."); return; }
				step = "planks"; isTarget = false;
			}
		} else if (req.equals("oak_door")) {
			if (planks < 6) {
				if (logs <= 0) { finishJob(client, job, false, "Missing 6x planks for oak_door."); return; }
				step = "planks"; isTarget = false;
			}
		}

		job.currentStep = step;
		job.currentStepIsTarget = isTarget;
		job.currentStepNeedsTable = needsTable(client, step);
		job.placingTableToOpen = false;
		job.usedPickupFallback = false;
		job.waitTicks = 0;
		job.phase = Phase.ENSURE_SCREEN;
		MinePilot.LOGGER.info("[MinePilot Craft] Next step='{}' (isTarget={}, needsTable={}) | inv: logs={} planks={} sticks={} cobble={} iron={} coal={}",
			step, isTarget, job.currentStepNeedsTable, logs, planks, sticks, cobble, iron, coal);
		tickEnsureScreen(client, player, job);
	}

	private static void tickEnsureScreen(Minecraft client, LocalPlayer player, CraftJob job) {
		MovementController.releaseAllKeys(client);

		if (!job.currentStepNeedsTable) {
			if (client.screen instanceof InventoryScreen || client.screen instanceof CraftingScreen) {
				job.lastStation = (player.containerMenu instanceof CraftingMenu) ? "crafting_table_3x3" : "inventory_2x2";
				job.phase = Phase.CLEAR_GRID;
				tickClearGrid(client, player, job);
				return;
			}
			if (client.screen != null) {
				closeCurrentScreen(client);
				job.waitTicks = 0;
				job.phase = Phase.WAIT_SCREEN_OPEN;
				return;
			}
			client.setScreen(new InventoryScreen(player));
			job.openedByUs = true;
			job.lastStation = "inventory_2x2";
			job.waitTicks = 0;
			job.phase = Phase.WAIT_SCREEN_OPEN;
			MinePilot.LOGGER.info("[MinePilot Craft] Opened InventoryScreen for 2x2 step '{}'.", job.currentStep);
			return;
		}

		if (player.containerMenu instanceof CraftingMenu && client.screen instanceof CraftingScreen) {
			job.lastStation = "crafting_table_3x3";
			job.phase = Phase.CLEAR_GRID;
			tickClearGrid(client, player, job);
			return;
		}

		if (client.screen != null) {
			closeCurrentScreen(client);
			job.waitTicks = 0;
			job.phase = Phase.WAIT_SCREEN_OPEN;
			return;
		}

		List<BlockPos> tables = BlockScanner.findClosest(client, "minecraft:crafting_table", 5, 3, null, false);
		for (BlockPos tablePos : tables) {
			InteractionHelper.LosResult los = InteractionHelper.raycastBlock(client, tablePos, 4.5);
			if (los.clear()) {
				WorldMemory.remember(client, tablePos, "minecraft:crafting_table", "seen", "bancada");
				MovementController.aimAt(player, los.hitVec());
				MovementController.pulseUse(client);
				client.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, new BlockHitResult(los.hitVec(), los.hitFace(), tablePos, false));
				job.openedByUs = true;
				job.waitTicks = 0;
				job.phase = Phase.WAIT_SCREEN_OPEN;
				MinePilot.LOGGER.info("[MinePilot Craft] Interacted with nearby crafting_table at {}", tablePos);
				return;
			}
		}

		WorldMemory.MemoryEntry memTable = WorldMemory.findNearest(client, "crafting_table");
		if (memTable != null && memTable.toPos().distSqr(player.blockPosition()) > 5.0 * 5.0) {
			finishJob(client, job, false, "TABLE_AT_MEMORY:" + memTable.x() + "," + memTable.y() + "," + memTable.z());
			return;
		}

		if (!job.autoPlaceTable) {
			finishJob(client, job, false, "3x3 Crafting table required to craft '" + job.currentStep + "'.");
			return;
		}

		if (InventoryHelper.countItem(player, Items.CRAFTING_TABLE) <= 0) {
			if (InventoryHelper.countMatching(player, "planks") < 4) {
				if (countAnyLogs(player) <= 0) {
					finishJob(client, job, false, "3x3 Crafting table required for '" + job.currentStep + "', and no planks/logs to craft one.");
					return;
				}
				job.currentStep = "planks";
			} else {
				job.currentStep = "crafting_table";
			}
			job.currentStepIsTarget = false;
			job.currentStepNeedsTable = false;
			job.waitTicks = 0;
			job.phase = Phase.ENSURE_SCREEN;
			return;
		}

		int tableSlot = InventoryHelper.ensureItemInHotbar(client, Items.CRAFTING_TABLE);
		if (tableSlot < 0) {
			finishJob(client, job, false, "Failed to move crafting_table to hotbar.");
			return;
		}
		InventoryHelper.selectHotbarSlot(player, tableSlot);
		BlockPos origin = player.blockPosition();
		for (Direction dir : Direction.Plane.HORIZONTAL) {
			BlockPos spot = origin.relative(dir);
			BlockPos floor = spot.below();
			if (client.level.getBlockState(spot).isAir() && client.level.getBlockState(floor).blocksMotion()) {
				InteractionHelper.LosResult los = InteractionHelper.raycastBlock(client, floor, 4.5);
				if (!los.clear()) continue;
				MovementController.aimAt(player, los.hitVec());
				MovementController.pulseUse(client);
				client.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, new BlockHitResult(los.hitVec(), Direction.UP, floor, false));
				WorldMemory.remember(client, spot, "minecraft:crafting_table", "placed", "bancada");
				job.placingTableToOpen = true;
				job.waitTicks = 0;
				job.phase = Phase.WAIT_SCREEN_OPEN;
				MinePilot.LOGGER.info("[MinePilot Craft] Placed crafting_table at {}", spot);
				return;
			}
		}
		finishJob(client, job, false, "No valid flat adjacent block to place crafting_table.");
	}

	private static void tickWaitScreenOpen(Minecraft client, LocalPlayer player, CraftJob job) {
		MovementController.releaseAllKeys(client);
		job.waitTicks++;

		if (!job.currentStepNeedsTable) {
			if (client.screen == null && job.waitTicks >= 2) {
				job.phase = Phase.ENSURE_SCREEN;
				return;
			}
			if ((client.screen instanceof InventoryScreen || client.screen instanceof CraftingScreen) && job.waitTicks >= 2) {
				job.lastStation = (player.containerMenu instanceof CraftingMenu) ? "crafting_table_3x3" : "inventory_2x2";
				job.phase = Phase.CLEAR_GRID;
			}
			return;
		}

		if (player.containerMenu instanceof CraftingMenu && client.screen instanceof CraftingScreen) {
			job.lastStation = "crafting_table_3x3";
			job.phase = Phase.CLEAR_GRID;
			return;
		}
		if (job.placingTableToOpen && job.waitTicks >= 3) {
			job.placingTableToOpen = false;
			job.phase = Phase.ENSURE_SCREEN;
			return;
		}
		if (job.waitTicks >= MAX_WAIT_TABLE_TICKS) {
			finishJob(client, job, false, "Timed out waiting for crafting_table screen to open from server.");
		}
	}

	private static void tickClearGrid(Minecraft client, LocalPlayer player, CraftJob job) {
		AbstractContainerMenu menu = player.containerMenu;
		boolean isTable = menu instanceof CraftingMenu;
		int totalGrid = isTable ? 9 : 4;
		int cid = menu.containerId;

		clearLeftoverCarried(client);

		boolean clearedAny = false;
		for (int g = 0; g < totalGrid; g++) {
			if (!menu.getSlot(1 + g).getItem().isEmpty()) {
				clickMenu(client, cid, 1 + g, 0, ClickType.QUICK_MOVE);
				clearedAny = true;
			}
		}

		job.lastMenuCid = cid;
		job.phase = Phase.PLACE_INGREDIENTS;
		if (!clearedAny) {
			tickPlaceIngredients(client, player, job);
		}
	}

	private static void tickPlaceIngredients(Minecraft client, LocalPlayer player, CraftJob job) {
		AbstractContainerMenu menu = player.containerMenu;
		boolean isTable = menu instanceof CraftingMenu;
		String station = isTable ? "crafting_table_3x3" : "inventory_2x2";
		job.lastStation = station;
		String step = job.currentStep;
		int cid = menu.containerId;
		int[] subgrid2x2 = isTable ? SUBGRID_TABLE_2X2 : SUBGRID_INV_2X2;

		boolean placed;
		switch (step) {
			case "planks" -> placed = placePattern(client, player, menu, step,
				new String[]{"log"}, new int[]{subgrid2x2[0]}, station);
			case "stick" -> placed = placePattern(client, player, menu, step,
				new String[]{"planks", "planks"}, new int[]{subgrid2x2[0], subgrid2x2[2]}, station);
			case "crafting_table" -> placed = placePattern(client, player, menu, step,
				new String[]{"planks", "planks", "planks", "planks"},
				new int[]{subgrid2x2[0], subgrid2x2[1], subgrid2x2[2], subgrid2x2[3]}, station);
			case "torch" -> placed = placePattern(client, player, menu, step,
				new String[]{"coal_or_charcoal", "stick"}, new int[]{subgrid2x2[0], subgrid2x2[2]}, station);
			case "wooden_pickaxe" -> placed = placePattern(client, player, menu, step,
				new String[]{"planks", "planks", "planks", "stick", "stick"},
				new int[]{1, 2, 3, 5, 8}, station);
			case "stone_pickaxe" -> placed = placePattern(client, player, menu, step,
				new String[]{"cobblestone", "cobblestone", "cobblestone", "stick", "stick"},
				new int[]{1, 2, 3, 5, 8}, station);
			case "iron_pickaxe" -> placed = placePattern(client, player, menu, step,
				new String[]{"iron_ingot", "iron_ingot", "iron_ingot", "stick", "stick"},
				new int[]{1, 2, 3, 5, 8}, station);
			case "wooden_axe" -> placed = placePattern(client, player, menu, step,
				new String[]{"planks", "planks", "planks", "stick", "stick"},
				new int[]{1, 2, 4, 5, 8}, station);
			case "stone_axe" -> placed = placePattern(client, player, menu, step,
				new String[]{"cobblestone", "cobblestone", "cobblestone", "stick", "stick"},
				new int[]{1, 2, 4, 5, 8}, station);
			case "wooden_sword" -> placed = placePattern(client, player, menu, step,
				new String[]{"planks", "planks", "stick"},
				new int[]{2, 5, 8}, station);
			case "stone_sword" -> placed = placePattern(client, player, menu, step,
				new String[]{"cobblestone", "cobblestone", "stick"},
				new int[]{2, 5, 8}, station);
			case "furnace" -> placed = placePattern(client, player, menu, step,
				new String[]{"cobblestone", "cobblestone", "cobblestone", "cobblestone", "cobblestone", "cobblestone", "cobblestone", "cobblestone"},
				new int[]{1, 2, 3, 4, 6, 7, 8, 9}, station);
			case "chest" -> placed = placePattern(client, player, menu, step,
				new String[]{"planks", "planks", "planks", "planks", "planks", "planks", "planks", "planks"},
				new int[]{1, 2, 3, 4, 6, 7, 8, 9}, station);
			case "oak_door" -> placed = placePattern(client, player, menu, step,
				new String[]{"planks", "planks", "planks", "planks", "planks", "planks"},
				new int[]{1, 2, 4, 5, 7, 8}, station);
			default -> placed = placeViaRecipeManager(client, menu, step, isTable, station);
		}

		if (!placed) {
			clearLeftoverCarried(client);
			finishJob(client, job, false, "Missing or unmappable ingredients for '" + step + "' in " + station);
			return;
		}

		job.lastMenuCid = cid;
		job.waitTicks = 0;
		job.phase = Phase.WAIT_RESULT;
		MinePilot.LOGGER.info("[MinePilot Craft] Placed ingredients for '{}' in {} (cid={}); waiting for server take-only ResultSlot (slot 0)...",
			step, station, cid);
	}

	private static boolean placePattern(
		Minecraft client,
		LocalPlayer player,
		AbstractContainerMenu menu,
		String label,
		String[] materials,
		int[] targetMenuGridSlots,
		String station
	) {
		Inventory inv = player.getInventory();
		int cid = menu.containerId;
		int[] virtualCounts = new int[36];
		for (int i = 0; i < 36; i++) {
			virtualCounts[i] = inv.items.get(i).getCount();
		}

		for (int idx = 0; idx < materials.length; idx++) {
			String mat = materials[idx];
			int gridSlot = targetMenuGridSlots[idx];
			int invSlot = findMatchingInvSlotWithVirtualCount(inv, virtualCounts, mat);
			if (invSlot < 0) {
				MinePilot.LOGGER.warn("[MinePilot Craft] Could not find material '{}' for step '{}' (checked all 36 slots 0..35).", mat, label);
				return false;
			}
			int menuSlot = mapInvToCurrentMenu(menu, inv, invSlot);
			if (menuSlot < 0 || menu.getSlot(menuSlot).getItem().isEmpty()) {
				MinePilot.LOGGER.warn("[MinePilot Craft] Slot mapping failed for invSlot={} -> menuSlot={} (mat='{}').", invSlot, menuSlot, mat);
				return false;
			}

			ItemStack src = menu.getSlot(menuSlot).getItem();
			String itemId = BuiltInRegistries.ITEM.getKey(src.getItem()).toString();
			boolean isHotbar = invSlot < 9;
			boolean isSelected = isHotbar && invSlot == inv.selected;
			MinePilot.LOGGER.info("[MinePilot Craft] Step={} station={} invSlot={} (menu={}, hotbar={}, selected={}) item={} count={} -> gridMenuSlot={}",
				label, station, invSlot, menuSlot, isHotbar, isSelected, itemId, src.getCount(), gridSlot);

			clickMenu(client, cid, menuSlot, 0, ClickType.PICKUP);
			clickMenu(client, cid, gridSlot, 1, ClickType.PICKUP);
			if (!menu.getCarried().isEmpty()) {
				clickMenu(client, cid, menuSlot, 0, ClickType.PICKUP);
			}
			virtualCounts[invSlot]--;
		}
		return true;
	}

	private static boolean placeViaRecipeManager(
		Minecraft client,
		AbstractContainerMenu menu,
		String targetKey,
		boolean isTable,
		String station
	) {
		if (client.level == null || client.gameMode == null) return false;
		String wantedId = targetKey.contains(":") ? targetKey : "minecraft:" + targetKey;

		List<RecipeHolder<CraftingRecipe>> recipes = client.level.getRecipeManager().getAllRecipesFor(RecipeType.CRAFTING);
		RecipeHolder<CraftingRecipe> match = null;
		for (RecipeHolder<CraftingRecipe> holder : recipes) {
			ItemStack out = holder.value().getResultItem(client.level.registryAccess());
			if (out.isEmpty()) continue;
			String id = BuiltInRegistries.ITEM.getKey(out.getItem()).toString();
			if (id.equals(wantedId) || id.endsWith(":" + targetKey)) {
				if (isTable || holder.value().canCraftInDimensions(2, 2)) {
					match = holder;
					break;
				}
			}
		}
		if (match == null) {
			MinePilot.LOGGER.warn("[MinePilot Craft] No RecipeManager match for '{}' in {}", targetKey, station);
			return false;
		}
		client.gameMode.handlePlaceRecipe(menu.containerId, match, false);
		return true;
	}

	private static void tickWaitResult(Minecraft client, LocalPlayer player, CraftJob job) {
		AbstractContainerMenu menu = player.containerMenu;
		int outSlot = getOutputSlotIndex(job.lastStation);
		if (outSlot < 0) outSlot = 0;

		ItemStack out = menu.getSlot(outSlot).getItem();
		job.waitTicks++;

		if (out.isEmpty()) {
			if (job.waitTicks < MAX_WAIT_RESULT_TICKS) {
				return; // wait for server ClientboundContainerSetSlotPacket for ResultSlot!
			}
			boolean isTable = menu instanceof CraftingMenu;
			int totalGrid = isTable ? 9 : 4;
			StringBuilder gridDump = new StringBuilder();
			for (int g = 1; g <= totalGrid; g++) {
				ItemStack gs = menu.getSlot(g).getItem();
				if (!gs.isEmpty()) {
					gridDump.append("slot").append(g).append("=")
						.append(BuiltInRegistries.ITEM.getKey(gs.getItem())).append("x").append(gs.getCount()).append(" ");
				}
			}
			MinePilot.LOGGER.warn("[MinePilot Craft] Take-only output slot {} stayed empty after {} ticks for '{}' in {}. Grid=[{}]",
				outSlot, job.waitTicks, job.currentStep, job.lastStation, gridDump.toString().trim());
			for (int g = 1; g <= totalGrid; g++) {
				if (!menu.getSlot(g).getItem().isEmpty()) {
					clickMenu(client, menu.containerId, g, 0, ClickType.QUICK_MOVE);
				}
			}
			finishJob(client, job, false, "Recipe did not produce an output for " + job.currentStep
				+ " in " + job.lastStation + " after waiting " + job.waitTicks + " ticks. Grid: [" + gridDump.toString().trim() + "]");
			return;
		}

		job.expectedOutputId = BuiltInRegistries.ITEM.getKey(out.getItem()).toString();
		job.lastOutputCount = Math.max(1, out.getCount());
		job.beforeTakeInvCount = countById(player, job.expectedOutputId);

		MinePilot.LOGGER.info("[MinePilot Craft] Server ResultSlot {} ready after {} tick(s): {} x{} (invBefore={}). Taking via QUICK_MOVE.",
			outSlot, job.waitTicks, job.expectedOutputId, job.lastOutputCount, job.beforeTakeInvCount);

		clickMenu(client, menu.containerId, outSlot, 0, ClickType.QUICK_MOVE);
		job.waitTicks = 0;
		job.phase = Phase.WAIT_POST_TAKE;
	}

	private static void tickWaitPostTake(Minecraft client, LocalPlayer player, CraftJob job) {
		job.waitTicks++;
		if (job.waitTicks < 2) {
			return; // let server update inventory counts & clear ResultSlot
		}

		AbstractContainerMenu menu = player.containerMenu;
		int outSlot = Math.max(0, getOutputSlotIndex(job.lastStation));
		int afterCount = countById(player, job.expectedOutputId);
		int gained = afterCount - job.beforeTakeInvCount;

		// If QUICK_MOVE did not take the item from the take-only output slot, try ONE mechanical PICKUP fallback!
		if (gained <= 0 && !menu.getSlot(outSlot).getItem().isEmpty() && !job.usedPickupFallback) {
			int destInvSlot = findDestinationSlotForItem(player.getInventory(), job.expectedOutputId, job.lastOutputCount);
			if (destInvSlot < 0) {
				finishJob(client, job, false, "Output slot " + outSlot + " has " + job.expectedOutputId
					+ " x" + job.lastOutputCount + " but inventory has no free space to take it.");
				return;
			}
			int destMenuSlot = mapInvToCurrentMenu(menu, player.getInventory(), destInvSlot);
			MinePilot.LOGGER.warn("[MinePilot Craft] QUICK_MOVE left {} in take-only slot {}; retrying with PICKUP -> invSlot={} (menu={}).",
				job.expectedOutputId, outSlot, destInvSlot, destMenuSlot);
			clickMenu(client, menu.containerId, outSlot, 0, ClickType.PICKUP);
			if (destMenuSlot >= 0 && !menu.getCarried().isEmpty()) {
				clickMenu(client, menu.containerId, destMenuSlot, 0, ClickType.PICKUP);
			}
			job.usedPickupFallback = true;
			job.waitTicks = 0;
			return;
		}

		clearLeftoverCarried(client);

		if (gained <= 0) {
			MinePilot.LOGGER.warn("[MinePilot Craft] Failed to take {} from output slot {} (before={}, after={}, slotEmpty={}).",
				job.expectedOutputId, outSlot, job.beforeTakeInvCount, afterCount, menu.getSlot(outSlot).getItem().isEmpty());
			finishJob(client, job, false, "Could not take " + job.expectedOutputId
				+ " from take-only output slot " + outSlot + " in " + job.lastStation
				+ " (invBefore=" + job.beforeTakeInvCount + ", invAfter=" + afterCount + ").");
			return;
		}

		MinePilot.LOGGER.info("[MinePilot Craft] Verified take from output slot {}: +{}x {} (inv {} -> {}).",
			outSlot, gained, job.expectedOutputId, job.beforeTakeInvCount, afterCount);

		if (job.currentStepIsTarget) {
			job.batchesDone++;
			job.craftedItemsTotal += gained;
		}
		job.phase = Phase.DECIDE_NEXT;
	}

	private static void finishJob(Minecraft client, CraftJob job, boolean success, String message) {
		activeJob = null;
		clearLeftoverCarried(client);
		if (job.openedByUs && client != null && client.screen != null) {
			closeCurrentScreen(client);
		}
		MinePilot.LOGGER.info("[MinePilot Craft] Job finished: success={} item='{}' crafted={} station={} msg='{}'",
			success, job.requestedKey, job.craftedItemsTotal, job.lastStation, message);
		if (job.callback != null) {
			job.callback.onComplete(success, message, job.requestedKey, job.craftedItemsTotal, job.lastStation);
		}
	}

	private static void closeCurrentScreen(Minecraft client) {
		MovementController.releaseAllKeys(client);
		if (client.player != null && client.screen instanceof AbstractContainerScreen<?>) {
			client.player.closeContainer();
		}
		client.setScreen(null);
	}

	private static void clearLeftoverCarried(Minecraft client) {
		if (client == null || client.player == null || client.gameMode == null) return;
		LocalPlayer player = client.player;
		AbstractContainerMenu menu = player.containerMenu;
		if (menu.getCarried().isEmpty()) return;
		Inventory inv = player.getInventory();
		for (int i = 0; i < 36; i++) {
			if (inv.items.get(i).isEmpty()) {
				int ms = mapInvToCurrentMenu(menu, inv, i);
				if (ms >= 0) {
					clickMenu(client, menu.containerId, ms, 0, ClickType.PICKUP);
					return;
				}
			}
		}
	}

	private static int findDestinationSlotForItem(Inventory inv, String itemId, int amount) {
		for (int i = 0; i < 36; i++) {
			ItemStack s = inv.items.get(i);
			if (!s.isEmpty()
				&& BuiltInRegistries.ITEM.getKey(s.getItem()).toString().equals(itemId)
				&& s.getCount() + amount <= s.getMaxStackSize()) {
				return i;
			}
		}
		for (int i = 0; i < 36; i++) {
			if (inv.items.get(i).isEmpty()) return i;
		}
		return -1;
	}

	private static int countById(LocalPlayer player, String itemId) {
		int total = 0;
		for (int i = 0; i < 36; i++) {
			ItemStack s = player.getInventory().items.get(i);
			if (!s.isEmpty() && BuiltInRegistries.ITEM.getKey(s.getItem()).toString().equals(itemId)) {
				total += s.getCount();
			}
		}
		return total;
	}

	private static int mapInvToCurrentMenu(AbstractContainerMenu menu, Inventory inv, int invIndex) {
		for (int i = 0; i < menu.slots.size(); i++) {
			var s = menu.slots.get(i);
			if (s.container == inv && s.getContainerSlot() == invIndex) return i;
		}
		return -1;
	}

	private static void clickMenu(Minecraft client, int cid, int slot, int button, ClickType type) {
		if (client.player != null && client.gameMode != null) {
			client.gameMode.handleInventoryMouseClick(cid, slot, button, type, client.player);
		}
	}

	private static int countAnyLogs(LocalPlayer player) {
		int total = 0;
		for (int i = 0; i < 36; i++) {
			ItemStack s = player.getInventory().items.get(i);
			if (s.isEmpty()) continue;
			String id = BuiltInRegistries.ITEM.getKey(s.getItem()).toString();
			if (id.endsWith("_log") || id.endsWith("_wood")) total += s.getCount();
		}
		return total;
	}

	private static int findMatchingInvSlotWithVirtualCount(Inventory inv, int[] virtualCounts, String mat) {
		for (int i = 0; i < 36; i++) {
			if (virtualCounts[i] <= 0) continue;
			ItemStack s = inv.items.get(i);
			if (s.isEmpty()) continue;
			String id = BuiltInRegistries.ITEM.getKey(s.getItem()).toString();
			boolean match = switch (mat) {
				case "log" -> id.endsWith("_log") || id.endsWith("_wood");
				case "planks" -> id.endsWith("_planks");
				case "stick" -> s.is(Items.STICK);
				case "coal_or_charcoal" -> s.is(Items.COAL) || s.is(Items.CHARCOAL);
				case "cobblestone" -> s.is(Items.COBBLESTONE);
				case "iron_ingot" -> s.is(Items.IRON_INGOT);
				default -> id.equals(mat) || id.equals("minecraft:" + mat);
			};
			if (match) return i;
		}
		return -1;
	}
}
