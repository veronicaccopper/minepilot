package dev.minepilot.client.bridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.minepilot.MinePilot;
import dev.minepilot.client.core.TaskExecutor;
import dev.minepilot.client.craft.AutoCrafter;
import dev.minepilot.client.craft.StationRegistry;
import dev.minepilot.client.nav.MovementController;
import dev.minepilot.client.nav.SafetyController;
import dev.minepilot.client.tasks.BuildTask;
import dev.minepilot.client.tasks.GatherTask;
import dev.minepilot.client.tasks.GoToTask;
import dev.minepilot.client.tasks.HuntMobTask;
import dev.minepilot.client.world.BlockScanner;
import dev.minepilot.client.world.InventoryHelper;
import dev.minepilot.client.world.WorldMemory;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.item.ItemEntity;
import org.java_websocket.WebSocket;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.WebSocketServer;

import java.net.InetSocketAddress;
import java.util.List;

public final class MinePilotWebSocketServer extends WebSocketServer {
	private static final String HOST = "127.0.0.1";
	private static final int PORT = 8766;
	private static final String MOD_VERSION = "0.8.0";
	private static final String MINECRAFT_VERSION = "1.21.1";
	private static final int PROTOCOL_VERSION = 1;

	private static volatile MinePilotWebSocketServer instance;
	private final SafetyController safety = new SafetyController();
	private final TaskExecutor executor = new TaskExecutor((conn, reqId, ok, payload, err) -> {
		if (ok) {
			sendSuccess(conn, reqId, payload);
		} else {
			sendError(conn, reqId, err);
		}
	});

	private MinePilotWebSocketServer() {
		super(new InetSocketAddress(HOST, PORT), 2);
		setReuseAddr(true);
		setConnectionLostTimeout(30);
	}

	public static synchronized void startServer() {
		if (instance != null) return;
		instance = new MinePilotWebSocketServer();
		instance.start();
	}

	public static synchronized void stopServer() {
		MinePilotWebSocketServer server = instance;
		if (server == null) return;
		Minecraft client = Minecraft.getInstance();
		server.executor.cancel(client, "Minecraft client shutting down.");
		instance = null;
		try {
			server.stop(1000);
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
	}

	public static void onClientTickEnd(Minecraft client) {
		MinePilotWebSocketServer server = instance;
		if (server != null) {
			WorldMemory.ensureLoaded(client);
			MovementController.clearOneShotClicks(client);
			// Tick async mechanical crafting even while InventoryScreen / CraftingScreen is open
			AutoCrafter.tick(client);
			// HARD LOCK: release all movement keys while ANY UI/crafting table/inventory is open
			if (client.screen != null) {
				MovementController.releaseAllKeys(client);
				return;
			}
			server.safety.tick(client);
			server.executor.tick(client);
		}
	}

	@Override
	public void onStart() {
		MinePilot.LOGGER.info("MinePilot WebSocket v{} listening on {}:{}", MOD_VERSION, HOST, PORT);
	}

	@Override
	public void onOpen(WebSocket conn, ClientHandshake handshake) {
		JsonObject hello = new JsonObject();
		hello.addProperty("type", "hello");
		hello.addProperty("mod", "minepilot");
		hello.addProperty("protocolVersion", PROTOCOL_VERSION);
		hello.addProperty("modVersion", MOD_VERSION);
		hello.addProperty("minecraftVersion", MINECRAFT_VERSION);
		conn.send(hello.toString());
	}

	@Override
	public void onClose(WebSocket conn, int code, String reason, boolean remote) {
		Minecraft.getInstance().execute(() -> { AutoCrafter.cancelActive(Minecraft.getInstance(), "MCP client disconnected."); executor.cancel(Minecraft.getInstance(), "MCP client disconnected."); });
	}

	@Override
	public void onMessage(WebSocket conn, String raw) {
		try {
			JsonObject req = JsonParser.parseString(raw).getAsJsonObject();
			if (!req.has("type") || !"request".equals(req.get("type").getAsString())) return;
			if (!req.has("id") || !req.has("method")) return;

			String id = req.get("id").getAsString();
			String method = req.get("method").getAsString();
			JsonObject params = req.has("params") && req.get("params").isJsonObject()
				? req.getAsJsonObject("params")
				: new JsonObject();

			Minecraft client = Minecraft.getInstance();

			switch (method) {
				case "pilot.state" -> client.execute(() -> sendState(client, conn, id));
				case "pilot.inventory" -> client.execute(() -> {
					LocalPlayer p = client.player;
					if (p == null) sendError(conn, id, "No active player.");
					else sendSuccess(conn, id, InventoryHelper.buildSummary(p));
				});
				case "pilot.task_status" -> client.execute(() -> sendSuccess(conn, id, executor.getStatus()));
				case "pilot.cancel" -> client.execute(() -> { AutoCrafter.cancelActive(client, "Cancelled by MCP client."); sendSuccess(conn, id, executor.cancel(client, "Cancelled by MCP client.")); });

				case "pilot.memory" -> client.execute(() -> sendSuccess(conn, id, WorldMemory.toJson(client)));
				case "pilot.remember" -> {
					String blockId = getString(params, "blockId", "");
					String label = getString(params, "label", "");
					boolean hasCoords = params.has("x") && params.has("y") && params.has("z");
					int x = getInt(params, "x", 0);
					int y = getInt(params, "y", 64);
					int z = getInt(params, "z", 0);
					client.execute(() -> {
						if (client.player == null || client.level == null) {
							sendError(conn, id, "No active player.");
							return;
						}
						BlockPos pos = hasCoords ? new BlockPos(x, y, z) : client.player.blockPosition();
						String resolvedId = blockId.isEmpty()
							? BuiltInRegistries.BLOCK.getKey(client.level.getBlockState(pos).getBlock()).toString()
							: blockId;
						WorldMemory.remember(client, pos, resolvedId, "manual", label);
						JsonObject res = new JsonObject();
						res.addProperty("saved", true);
						res.addProperty("blockId", resolvedId);
						res.addProperty("x", pos.getX());
						res.addProperty("y", pos.getY());
						res.addProperty("z", pos.getZ());
						res.addProperty("label", label);
						sendSuccess(conn, id, res);
					});
				}
				case "pilot.forget" -> {
					int x = getInt(params, "x", 0);
					int y = getInt(params, "y", 64);
					int z = getInt(params, "z", 0);
					client.execute(() -> {
						boolean removed = WorldMemory.forgetAt(client, new BlockPos(x, y, z));
						JsonObject res = new JsonObject();
						res.addProperty("removed", removed);
						sendSuccess(conn, id, res);
					});
				}

				case "pilot.find_drops" -> {
					String target = getString(params, "target", "log");
					double maxDistance = getDouble(params, "maxDistance", 16.0);
					client.execute(() -> {
						if (client.player == null || client.level == null) {
							sendError(conn, id, "No active player.");
							return;
						}
						List<ItemEntity> drops = BlockScanner.findMatchingDrops(client, target, maxDistance);
						JsonArray arr = new JsonArray();
						for (ItemEntity e : drops) {
							JsonObject o = new JsonObject();
							o.addProperty("itemId", BuiltInRegistries.ITEM.getKey(e.getItem().getItem()).toString());
							o.addProperty("count", e.getItem().getCount());
							o.addProperty("x", e.getX());
							o.addProperty("y", e.getY());
							o.addProperty("z", e.getZ());
							o.addProperty("distance", client.player.distanceTo(e));
							arr.add(o);
						}
						JsonObject res = new JsonObject();
						res.addProperty("target", target);
						res.addProperty("count", arr.size());
						res.add("drops", arr);
						sendSuccess(conn, id, res);
					});
				}

				case "pilot.recipe_info" -> {
					String item = getString(params, "item", "planks");
					client.execute(() -> sendSuccess(conn, id, StationRegistry.inspectRecipe(client, item)));
				}

				case "pilot.screen" -> client.execute(() -> sendSuccess(conn, id, ScreenHelper.getScreenState(client)));
				case "pilot.respawn" -> client.execute(() -> sendSuccess(conn, id, ScreenHelper.respawn(client)));
				case "pilot.close_screen" -> client.execute(() -> sendSuccess(conn, id, ScreenHelper.closeScreen(client)));
				case "pilot.open_inventory" -> client.execute(() -> sendSuccess(conn, id, ScreenHelper.openInventory(client)));

				case "pilot.move_slot" -> {
					int fromSlot = getInt(params, "fromSlot", -1);
					int toSlot = getInt(params, "toSlot", -1);
					boolean swap = getBoolean(params, "swap", true);
					client.execute(() -> {
						LocalPlayer p = client.player;
						if (p == null || client.gameMode == null) {
							sendError(conn, id, "No active player.");
							return;
						}
						if (fromSlot < 0 || toSlot < 0) {
							sendError(conn, id, "Invalid slot indices.");
							return;
						}
						InventoryHelper.moveInventorySlot(client, fromSlot, toSlot, swap);
						JsonObject res = new JsonObject();
						res.addProperty("moved", true);
						res.addProperty("fromSlot", fromSlot);
						res.addProperty("toSlot", toSlot);
						res.addProperty("swap", swap);
						sendSuccess(conn, id, res);
					});
				}

				case "pilot.find_blocks" -> {
					String target = getString(params, "target", "oak_log");
					int radius = getInt(params, "radius", 0);
					int limit = getInt(params, "limit", 16);
					client.execute(() -> {
						if (client.player == null || client.level == null) {
							sendError(conn, id, "No active player or world.");
							return;
						}
						List<BlockPos> blocks = BlockScanner.findClosest(client, target, radius, limit, null, true);
						JsonArray arr = new JsonArray();
						BlockPos origin = client.player.blockPosition();
						for (BlockPos bp : blocks) {
							JsonObject o = new JsonObject();
							o.addProperty("blockId", BuiltInRegistries.BLOCK.getKey(client.level.getBlockState(bp).getBlock()).toString());
							o.addProperty("x", bp.getX());
							o.addProperty("y", bp.getY());
							o.addProperty("z", bp.getZ());
							o.addProperty("distance", Math.sqrt(bp.distSqr(origin)));
							arr.add(o);
						}
						JsonObject res = new JsonObject();
						res.addProperty("target", target);
						res.addProperty("loadedChunksScan", radius <= 0);
						res.addProperty("count", arr.size());
						res.add("blocks", arr);
						sendSuccess(conn, id, res);
					});
				}

				case "pilot.go_to" -> {
					int x = getInt(params, "x", 0);
					Integer y = params.has("y") && !params.get("y").isJsonNull() ? params.get("y").getAsInt() : null;
					int z = getInt(params, "z", 0);
					String targetMemory = getString(params, "targetMemory", "");
					double reach = getDouble(params, "reach", 1.8);
					boolean sprint = getBoolean(params, "sprint", true);
					boolean allowParkour = getBoolean(params, "allowParkour", true);
					boolean sneak = getBoolean(params, "sneak", false);
					long timeoutMs = getLong(params, "timeoutMs", 60000L);
					client.execute(() -> executor.start(client, conn, id, new GoToTask(x, y, z, targetMemory, reach, sprint, allowParkour, sneak), timeoutMs));
				}

				case "pilot.gather" -> {
					String target = getString(params, "target", "log");
					int count = getInt(params, "count", 1);
					int maxRadius = getInt(params, "maxRadius", 0);
					boolean autoCraftTools = getBoolean(params, "autoCraftTools", true);
					boolean sprint = getBoolean(params, "sprint", true);
					long timeoutMs = getLong(params, "timeoutMs", 180000L);
					client.execute(() -> executor.start(client, conn, id, new GatherTask(target, count, maxRadius, autoCraftTools, sprint), timeoutMs));
				}

				case "pilot.craft" -> {
					String item = getString(params, "item", "planks");
					int count = getInt(params, "count", 1);
					boolean autoPlaceTable = getBoolean(params, "autoPlaceTable", true);
					client.execute(() -> {
						if (executor.isBusy()) {
							sendError(conn, id, "Cannot start crafting: task '" + executor.getActiveTaskName() + "' is currently running. Wait or call pilot_cancel first.");
							return;
						}
						AutoCrafter.startCraft(client, item, count, autoPlaceTable,

						(ok, message, craftedItem, craftedCount, stationUsed) -> {
							JsonObject r = new JsonObject();
							r.addProperty("success", ok);
							r.addProperty("item", craftedItem);
							r.addProperty("count", craftedCount);
							r.addProperty("stationUsed", stationUsed);
							r.addProperty("message", message);
							if (ok) sendSuccess(conn, id, r);
							else sendError(conn, id, message);
						}
					);
					});
				}

				case "pilot.hunt_mob" -> {
					String entityType = getString(params, "entityType", "zombie");
					String mode = getString(params, "mode", "hunt");
					boolean sprint = getBoolean(params, "sprint", true);
					long timeoutMs = getLong(params, "timeoutMs", 60000L);
					client.execute(() -> executor.start(client, conn, id, new HuntMobTask(entityType, mode, sprint), timeoutMs));
				}

				case "pilot.build" -> {
					String blueprint = getString(params, "blueprint", "house");
					String material = getString(params, "material", "");
					int size = getInt(params, "size", 5);
					boolean sprint = getBoolean(params, "sprint", true);
					long timeoutMs = getLong(params, "timeoutMs", 180000L);
					client.execute(() -> executor.start(client, conn, id, new BuildTask(blueprint, material, size, sprint), timeoutMs));
				}

				case "pilot.vision" -> {
					int maxWidth = getInt(params, "maxWidth", 480);
					int maxHeight = getInt(params, "maxHeight", 270);
					float quality = (float) getDouble(params, "quality", 0.65);
					client.execute(() -> {
						JsonObject frame = VisionCapture.captureJpeg(client, maxWidth, maxHeight, quality);
						if (frame == null) sendError(conn, id, "Failed to capture framebuffer.");
						else sendSuccess(conn, id, frame);
					});
				}

				default -> sendError(conn, id, "Unknown method: " + method);
			}
		} catch (RuntimeException ex) {
			MinePilot.LOGGER.warn("Invalid request received by MinePilot.", ex);
		}
	}

	private void sendState(Minecraft client, WebSocket conn, String id) {
		LocalPlayer p = client.player;
		if (p == null || client.level == null) {
			sendError(conn, id, "No active player. Join a world first.");
			return;
		}
		JsonObject state = new JsonObject();
		JsonObject pos = new JsonObject();
		pos.addProperty("x", p.getX());
		pos.addProperty("y", p.getY());
		pos.addProperty("z", p.getZ());
		state.add("position", pos);
		state.addProperty("yaw", ((p.getYRot() % 360.0f) + 360.0f) % 360.0f);
		state.addProperty("pitch", p.getXRot());
		state.addProperty("health", p.getHealth());
		state.addProperty("food", p.getFoodData().getFoodLevel());
		state.addProperty("dimension", p.level().dimension().location().toString());
		state.addProperty("alive", p.isAlive());
		state.addProperty("underwater", p.isUnderWater());
		state.addProperty("airSupply", p.getAirSupply());
		state.addProperty("craftingBusy", AutoCrafter.isBusy());
		state.addProperty("memoryCount", WorldMemory.count(client));
		state.add("screen", ScreenHelper.getScreenState(client));
		state.add("activeTask", executor.getStatus());
		state.add("inventorySummary", InventoryHelper.buildSummary(p));
		sendSuccess(conn, id, state);
	}

	private void sendSuccess(WebSocket conn, String id, JsonObject result) {
		if (!conn.isOpen()) return;
		JsonObject res = new JsonObject();
		res.addProperty("type", "response");
		res.addProperty("id", id);
		res.addProperty("success", true);
		res.add("result", result);
		conn.send(res.toString());
	}

	private void sendError(WebSocket conn, String id, String error) {
		if (!conn.isOpen()) return;
		JsonObject res = new JsonObject();
		res.addProperty("type", "response");
		res.addProperty("id", id);
		res.addProperty("success", false);
		res.addProperty("error", error);
		conn.send(res.toString());
	}

	private static String getString(JsonObject o, String k, String def) {
		return o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsString() : def;
	}

	private static int getInt(JsonObject o, String k, int def) {
		return o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsInt() : def;
	}

	private static long getLong(JsonObject o, String k, long def) {
		return o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsLong() : def;
	}

	private static double getDouble(JsonObject o, String k, double def) {
		return o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsDouble() : def;
	}

	private static boolean getBoolean(JsonObject o, String k, boolean def) {
		return o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsBoolean() : def;
	}

	@Override
	public void onError(WebSocket conn, Exception ex) {
		MinePilot.LOGGER.error("MinePilot WebSocket error.", ex);
	}
}
