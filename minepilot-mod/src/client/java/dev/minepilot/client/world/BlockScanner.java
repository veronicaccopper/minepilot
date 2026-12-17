package dev.minepilot.client.world;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Scans all loaded chunks around the player (including underground depths)
 * with submerged-block and lava-flow hazard filtering, plus ItemEntity drop scanning.
 */
public final class BlockScanner {
	private BlockScanner() {}

	public static boolean matchesTarget(String blockId, String query) {
		String id = blockId.toLowerCase(Locale.ROOT);
		String q = query.trim().toLowerCase(Locale.ROOT);
		if (q.isEmpty()) return false;
		if (id.equals(q) || id.equals("minecraft:" + q)) return true;
		if (q.equals("log") || q.equals("logs") || q.equals("wood")) {
			return id.endsWith("_log") || id.endsWith("_wood");
		}
		if (q.equals("stone") || q.equals("cobblestone")) {
			return id.equals("minecraft:stone") || id.equals("minecraft:cobblestone");
		}
		if (q.equals("ore")) {
			return id.endsWith("_ore");
		}
		if (q.equals("coal")) {
			return id.equals("minecraft:coal_ore") || id.equals("minecraft:deepslate_coal_ore") || id.equals("minecraft:coal");
		}
		if (q.equals("iron")) {
			return id.equals("minecraft:iron_ore") || id.equals("minecraft:deepslate_iron_ore") || id.equals("minecraft:raw_iron");
		}
		if (q.equals("diamond")) {
			return id.equals("minecraft:diamond_ore") || id.equals("minecraft:deepslate_diamond_ore") || id.equals("minecraft:diamond");
		}
		return id.contains(q);
	}

	/**
	 * maxRadius <= 0 scans all loaded chunks around the player (up to client render distance).
	 * By default skips submerged blocks and blocks with adjacent flowing-lava risk.
	 */
	public static List<BlockPos> findClosest(
		Minecraft client,
		String query,
		int maxRadius,
		int limit,
		Set<BlockPos> exclude
	) {
		return findClosest(client, query, maxRadius, limit, exclude, true);
	}

	public static List<BlockPos> findClosest(
		Minecraft client,
		String query,
		int maxRadius,
		int limit,
		Set<BlockPos> exclude,
		boolean skipUnsafe
	) {
		LocalPlayer player = client.player;
		if (player == null || client.level == null) {
			return List.of();
		}

		BlockPos origin = player.blockPosition();
		int originChunkX = origin.getX() >> 4;
		int originChunkZ = origin.getZ() >> 4;
		int chunkRadius = maxRadius <= 0
			? Math.min(8, Math.max(2, client.options.getEffectiveRenderDistance()))
			: Math.min(8, Math.max(1, (maxRadius + 15) >> 4));

		List<BlockPos> found = new ArrayList<>();
		double maxDistSq = maxRadius > 0 ? (double) maxRadius * maxRadius : Double.MAX_VALUE;
		int minBuildY = client.level.getMinBuildHeight();

		for (int cr = 0; cr <= chunkRadius; cr++) {
			for (int dxC = -cr; dxC <= cr; dxC++) {
				for (int dzC = -cr; dzC <= cr; dzC++) {
					if (Math.max(Math.abs(dxC), Math.abs(dzC)) != cr) continue;

					int cx = originChunkX + dxC;
					int cz = originChunkZ + dzC;
					if (!client.level.hasChunk(cx, cz)) continue;

					LevelChunk chunk = client.level.getChunk(cx, cz);
					LevelChunkSection[] sections = chunk.getSections();
					int baseX = cx << 4;
					int baseZ = cz << 4;

					for (int si = 0; si < sections.length; si++) {
						LevelChunkSection section = sections[si];
						if (section == null || section.hasOnlyAir()) continue;
						int secBaseY = minBuildY + (si << 4);

						for (int ly = 0; ly < 16; ly++) {
							int wy = secBaseY + ly;
							for (int lz = 0; lz < 16; lz++) {
								int wz = baseZ + lz;
								for (int lx = 0; lx < 16; lx++) {
									BlockState state = section.getBlockState(lx, ly, lz);
									if (state.isAir()) continue;
									String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
									if (!matchesTarget(id, query)) continue;

									BlockPos pos = new BlockPos(baseX + lx, wy, wz);
									if (exclude != null && exclude.contains(pos)) continue;
									if (pos.distSqr(origin) > maxDistSq) continue;

									if (skipUnsafe) {
										if (InteractionHelper.isSubmergedBlock(client.level, pos)) continue;
										if (InteractionHelper.isUnsafeToBreakDueToLava(client.level, pos)) continue;
									}

									// Opportunistically remember utility blocks we spot
									if (WorldMemory.isTrackedBlock(id)) {
										WorldMemory.remember(client, pos, id, "seen", "");
									}

									found.add(pos);
								}
							}
						}
					}
				}
			}

			if (found.size() >= Math.max(limit * 2, 24)) {
				break;
			}
		}

		found.sort(Comparator.comparingDouble(p -> p.distSqr(origin)));
		if (found.size() > limit) {
			return new ArrayList<>(found.subList(0, limit));
		}
		return found;
	}

	/**
	 * Finds dropped ItemEntity objects matching query (e.g., ignores rotten flesh when looking for logs).
	 */
	public static List<ItemEntity> findMatchingDrops(Minecraft client, String query, double maxDistance) {
		LocalPlayer player = client.player;
		if (player == null || client.level == null) {
			return List.of();
		}

		double maxDistSq = maxDistance * maxDistance;
		List<ItemEntity> drops = new ArrayList<>();
		for (Entity e : client.level.entitiesForRendering()) {
			if (!(e instanceof ItemEntity itemEntity) || !itemEntity.isAlive() || itemEntity.getItem().isEmpty()) {
				continue;
			}
			if (player.distanceToSqr(itemEntity) > maxDistSq) continue;
			if (InteractionHelper.isSubmergedBlock(client.level, itemEntity.blockPosition())) continue;
			String id = BuiltInRegistries.ITEM.getKey(itemEntity.getItem().getItem()).toString();
			if (matchesTarget(id, query)) {
				drops.add(itemEntity);
			}
		}

		drops.sort(Comparator.comparingDouble(player::distanceToSqr));
		return drops;
	}
}
