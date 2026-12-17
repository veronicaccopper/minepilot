package dev.minepilot.client.world;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.minepilot.MinePilot;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.state.BlockState;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Persistent memory of blocks the bot placed or saw (crafting tables, furnaces,
 * chests, beds, etc.) so it returns to existing ones instead of blindly crafting duplicates.
 */
public final class WorldMemory {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final Set<String> TRACKED_KEYWORDS = Set.of(
		"crafting_table", "furnace", "blast_furnace", "smoker",
		"chest", "barrel", "ender_chest", "bed", "anvil",
		"enchanting_table", "smithing_table", "stonecutter", "grindstone",
		"brewing_stand", "loom", "cartography_table", "beacon"
	);

	public record MemoryEntry(
		String dimension,
		String blockId,
		int x,
		int y,
		int z,
		String label,
		String source,
		long timestampMs
	) {
		public BlockPos toPos() {
			return new BlockPos(x, y, z);
		}
	}

	private static final List<MemoryEntry> ENTRIES = new ArrayList<>();
	private static boolean loaded = false;

	private WorldMemory() {}

	private static Path memoryFile(Minecraft client) {
		Path cfg = client.gameDirectory.toPath().resolve("config");
		return cfg.resolve("minepilot_memory.json");
	}

	public static synchronized void ensureLoaded(Minecraft client) {
		if (loaded || client == null) return;
		loaded = true;
		Path file = memoryFile(client);
		if (!Files.exists(file)) return;
		try {
			String raw = Files.readString(file, StandardCharsets.UTF_8);
			JsonArray arr = JsonParser.parseString(raw).getAsJsonArray();
			ENTRIES.clear();
			for (JsonElement el : arr) {
				if (!el.isJsonObject()) continue;
				JsonObject o = el.getAsJsonObject();
				ENTRIES.add(new MemoryEntry(
					o.has("dimension") ? o.get("dimension").getAsString() : "minecraft:overworld",
					o.has("blockId") ? o.get("blockId").getAsString() : "",
					o.has("x") ? o.get("x").getAsInt() : 0,
					o.has("y") ? o.get("y").getAsInt() : 64,
					o.has("z") ? o.get("z").getAsInt() : 0,
					o.has("label") ? o.get("label").getAsString() : "",
					o.has("source") ? o.get("source").getAsString() : "seen",
					o.has("timestampMs") ? o.get("timestampMs").getAsLong() : 0L
				));
			}
		} catch (Exception ex) {
			MinePilot.LOGGER.warn("Failed to load MinePilot memory file.", ex);
		}
	}

	public static synchronized void save(Minecraft client) {
		if (client == null) return;
		try {
			Path file = memoryFile(client);
			Files.createDirectories(file.getParent());
			JsonArray arr = new JsonArray();
			for (MemoryEntry e : ENTRIES) {
				JsonObject o = new JsonObject();
				o.addProperty("dimension", e.dimension());
				o.addProperty("blockId", e.blockId());
				o.addProperty("x", e.x());
				o.addProperty("y", e.y());
				o.addProperty("z", e.z());
				o.addProperty("label", e.label());
				o.addProperty("source", e.source());
				o.addProperty("timestampMs", e.timestampMs());
				arr.add(o);
			}
			Files.writeString(file, GSON.toJson(arr), StandardCharsets.UTF_8);
		} catch (IOException ex) {
			MinePilot.LOGGER.warn("Failed to save MinePilot memory file.", ex);
		}
	}

	public static boolean isTrackedBlock(String blockId) {
		String id = blockId.toLowerCase(Locale.ROOT);
		for (String kw : TRACKED_KEYWORDS) {
			if (id.contains(kw)) return true;
		}
		return false;
	}

	public static synchronized void remember(Minecraft client, BlockPos pos, String blockId, String source, String label) {
		if (client == null || client.level == null || pos == null) return;
		ensureLoaded(client);
		String dim = client.level.dimension().location().toString();
		String id = blockId != null ? blockId.toLowerCase(Locale.ROOT) : "";
		String lbl = label != null ? label : "";
		String src = source != null ? source : "seen";

		ENTRIES.removeIf(e -> e.dimension().equals(dim) && e.x() == pos.getX() && e.y() == pos.getY() && e.z() == pos.getZ());
		ENTRIES.add(new MemoryEntry(dim, id, pos.getX(), pos.getY(), pos.getZ(), lbl, src, System.currentTimeMillis()));
		if (ENTRIES.size() > 128) {
			ENTRIES.remove(0);
		}
		save(client);
	}

	public static synchronized boolean forgetAt(Minecraft client, BlockPos pos) {
		if (client == null || client.level == null || pos == null) return false;
		ensureLoaded(client);
		String dim = client.level.dimension().location().toString();
		boolean removed = ENTRIES.removeIf(e -> e.dimension().equals(dim) && e.x() == pos.getX() && e.y() == pos.getY() && e.z() == pos.getZ());
		if (removed) save(client);
		return removed;
	}

	public static synchronized MemoryEntry findNearest(Minecraft client, String query) {
		if (client == null || client.player == null || client.level == null) return null;
		ensureLoaded(client);
		pruneMissing(client);

		String dim = client.level.dimension().location().toString();
		String q = normalizeQuery(query);
		BlockPos origin = client.player.blockPosition();

		return ENTRIES.stream()
			.filter(e -> e.dimension().equals(dim))
			.filter(e -> e.blockId().toLowerCase(Locale.ROOT).contains(q) || e.label().toLowerCase(Locale.ROOT).contains(q))
			.min(Comparator.comparingDouble(e -> e.toPos().distSqr(origin)))
			.orElse(null);
	}

	public static synchronized void pruneMissing(Minecraft client) {
		if (client == null || client.level == null) return;
		String dim = client.level.dimension().location().toString();
		boolean changed = ENTRIES.removeIf(e -> {
			if (!e.dimension().equals(dim)) return false;
			BlockPos pos = e.toPos();
			if (!client.level.hasChunkAt(pos)) return false;
			BlockState state = client.level.getBlockState(pos);
			String actualId = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString().toLowerCase(Locale.ROOT);
			return !e.blockId().isEmpty() && !actualId.contains(stripNs(e.blockId()));
		});
		if (changed) save(client);
	}

	public static synchronized int count(Minecraft client) {
		ensureLoaded(client);
		return ENTRIES.size();
	}

	public static synchronized JsonObject toJson(Minecraft client) {
		ensureLoaded(client);
		pruneMissing(client);
		JsonObject res = new JsonObject();
		JsonArray arr = new JsonArray();
		BlockPos origin = client.player != null ? client.player.blockPosition() : BlockPos.ZERO;
		String dim = client.level != null ? client.level.dimension().location().toString() : "";

		for (MemoryEntry e : ENTRIES) {
			JsonObject o = new JsonObject();
			o.addProperty("dimension", e.dimension());
			o.addProperty("blockId", e.blockId());
			o.addProperty("x", e.x());
			o.addProperty("y", e.y());
			o.addProperty("z", e.z());
			o.addProperty("label", e.label());
			o.addProperty("source", e.source());
			o.addProperty("sameDimension", e.dimension().equals(dim));
			if (e.dimension().equals(dim)) {
				o.addProperty("distance", Math.sqrt(e.toPos().distSqr(origin)));
			}
			arr.add(o);
		}
		res.addProperty("count", arr.size());
		res.add("entries", arr);
		return res;
	}

	private static String normalizeQuery(String raw) {
		String q = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
		if (q.startsWith("minecraft:")) q = q.substring("minecraft:".length());
		return switch (q) {
			case "bancada", "workbench", "table", "crafting" -> "crafting_table";
			case "fornalha" -> "furnace";
			case "bau", "baú" -> "chest";
			case "cama" -> "bed";
			default -> q;
		};
	}

	private static String stripNs(String id) {
		int idx = id.indexOf(':');
		return idx >= 0 ? id.substring(idx + 1) : id;
	}
}
