import { McpServer } from '@modelcontextprotocol/server';
import { serveStdio } from '@modelcontextprotocol/server/stdio';
import * as z from 'zod/v4';
import { PilotBridge } from './bridge/pilot-bridge.js';

const bridge = new PilotBridge();

function ok(data: unknown) {
  return {
    content: [{ type: 'text' as const, text: JSON.stringify(data, null, 2) }]
  };
}

function fail(error: unknown) {
  return {
    isError: true,
    content: [{
      type: 'text' as const,
      text: error instanceof Error ? error.message : String(error)
    }]
  };
}

function createServer(): McpServer {
  const server = new McpServer({
    name: 'minepilot',
    version: '0.8.0'
  });

  server.registerTool(
    'pilot_status',
    {
      description: 'Checks MinePilot WebSocket bridge status and active autonomous task status.',
      inputSchema: z.object({})
    },
    async () => {
      try {
        const status = bridge.getStatus();
        let task: unknown = null;
        if (status.modIdentified) {
          task = await bridge.request('pilot.task_status');
        }
        return ok({ ...status, task });
      } catch (e) {
        return fail(e);
      }
    }
  );

  server.registerTool(
    'pilot_state',
    {
      description: 'Gets player position, health, food, air supply, underwater flag, craftingBusy flag, memoryCount, active UI screen state, active task, and compact inventory totals.',
      inputSchema: z.object({})
    },
    async () => {
      try {
        return ok(await bridge.request('pilot.state'));
      } catch (e) {
        return fail(e);
      }
    }
  );

  server.registerTool(
    'pilot_inventory',
    {
      description: 'Returns a compact summary of the player inventory (totals, hotbar, armor, offhand, durability).',
      inputSchema: z.object({})
    },
    async () => {
      try {
        return ok(await bridge.request('pilot.inventory'));
      } catch (e) {
        return fail(e);
      }
    }
  );

  server.registerTool(
    'pilot_memory',
    {
      description: 'Lists remembered placed/observed utility blocks (crafting_table, furnace, chest, bed, etc.) with coordinates and distances so the bot returns to them instead of crafting duplicates.',
      inputSchema: z.object({})
    },
    async () => {
      try {
        return ok(await bridge.request('pilot.memory'));
      } catch (e) {
        return fail(e);
      }
    }
  );

  server.registerTool(
    'pilot_remember',
    {
      description: 'Manually remembers a block/location (defaults to current player position if x/y/z omitted).',
      inputSchema: z.object({
        blockId: z.string().default(''),
        label: z.string().default(''),
        x: z.number().int().optional(),
        y: z.number().int().optional(),
        z: z.number().int().optional()
      })
    },
    async (params) => {
      try {
        return ok(await bridge.request('pilot.remember', params));
      } catch (e) {
        return fail(e);
      }
    }
  );

  server.registerTool(
    'pilot_forget',
    {
      description: 'Forgets a remembered location at coordinates (x, y, z).',
      inputSchema: z.object({
        x: z.number().int(),
        y: z.number().int(),
        z: z.number().int()
      })
    },
    async (params) => {
      try {
        return ok(await bridge.request('pilot.forget', params));
      } catch (e) {
        return fail(e);
      }
    }
  );

  server.registerTool(
    'pilot_find_drops',
    {
      description: 'Finds dropped ItemEntity entities nearby matching target (e.g. log, oak_log, cobblestone), ignoring unrelated drops like rotten flesh.',
      inputSchema: z.object({
        target: z.string().min(1),
        maxDistance: z.number().min(1).max(32).default(16)
      })
    },
    async (params) => {
      try {
        return ok(await bridge.request('pilot.find_drops', params));
      } catch (e) {
        return fail(e);
      }
    }
  );

  server.registerTool(
    'pilot_screen',
    {
      description: 'Checks the currently open screen in Minecraft (none, death, pause, crafting_table, inventory, container) and whether Respawn is available.',
      inputSchema: z.object({})
    },
    async () => {
      try {
        return ok(await bridge.request('pilot.screen'));
      } catch (e) {
        return fail(e);
      }
    }
  );

  server.registerTool(
    'pilot_respawn',
    {
      description: 'Explicitly clicks Respawn when the player is dead or on the death screen. MinePilot never auto-respawns silently.',
      inputSchema: z.object({})
    },
    async () => {
      try {
        return ok(await bridge.request('pilot.respawn'));
      } catch (e) {
        return fail(e);
      }
    }
  );

  server.registerTool(
    'pilot_close_screen',
    {
      description: 'Closes the currently open container, inventory, crafting table, or pause menu screen.',
      inputSchema: z.object({})
    },
    async () => {
      try {
        return ok(await bridge.request('pilot.close_screen'));
      } catch (e) {
        return fail(e);
      }
    }
  );

  server.registerTool(
    'pilot_open_inventory',
    {
      description: 'Opens the player inventory screen.',
      inputSchema: z.object({})
    },
    async () => {
      try {
        return ok(await bridge.request('pilot.open_inventory'));
      } catch (e) {
        return fail(e);
      }
    }
  );

  server.registerTool(
    'pilot_move_slot',
    {
      description: 'Moves or swaps items between container menu slots (in player inventory: 9-35 = main inventory, 36-44 = hotbar 0-8).',
      inputSchema: z.object({
        fromSlot: z.number().int().min(0),
        toSlot: z.number().int().min(0),
        swap: z.boolean().default(true)
      })
    },
    async (params) => {
      try {
        return ok(await bridge.request('pilot.move_slot', params));
      } catch (e) {
        return fail(e);
      }
    }
  );

  server.registerTool(
    'pilot_find_blocks',
    {
      description: 'Finds the closest safe matching blocks (skips submerged and lava-adjacent blocks). Pass radius=0 (default) to scan ALL loaded chunks.',
      inputSchema: z.object({
        target: z.string().min(1),
        radius: z.number().int().min(0).max(256).default(0),
        limit: z.number().int().min(1).max(64).default(16)
      })
    },
    async (params) => {
      try {
        return ok(await bridge.request('pilot.find_blocks', params));
      } catch (e) {
        return fail(e);
      }
    }
  );

  server.registerTool(
    'pilot_go_to',
    {
      description: 'Autonomously navigates to coordinates (x, y, z), XZ-only (omit y), or a remembered block via targetMemory (e.g. "crafting_table" / "bancada"). Swims on water surface, avoids lava/hostiles, and supports multi-block sprint-parkour. Supports 8-direction (cardinal + diagonal) pathfinding with early jump-up timing. Sprints by default; set sprint=false to walk or sneak=true to crouch.',
      inputSchema: z.object({
        x: z.number().int().default(0),
        y: z.number().int().optional(),
        z: z.number().int().default(0),
        targetMemory: z.string().optional(),
        reach: z.number().min(1).max(5).default(1.8),
        sprint: z.boolean().default(true),
        allowParkour: z.boolean().default(true),
        sneak: z.boolean().default(false),
        timeoutMs: z.number().int().min(5000).max(180000).default(60000)
      })
    },
    async (params) => {
      try {
        return ok(await bridge.request('pilot.go_to', params, params.timeoutMs + 5000));
      } catch (e) {
        return fail(e);
      }
    }
  );

  server.registerTool(
    'pilot_gather',
    {
      description: 'Autonomously finds (skipping submerged & lava-risk blocks), mines with true LOS raycast & smooth aim (without activating A* when already within natural reach), clears safe obstacles with tools, collects matching ItemEntity drops, and auto-crafts replacement pickaxes if enabled. Supports 8-direction (cardinal + diagonal) pathfinding with early jump-up timing. Sprints by default; set sprint=false to walk or sneak=true to crouch.',
      inputSchema: z.object({
        target: z.string().min(1),
        count: z.number().int().min(1).max(64).default(1),
        maxRadius: z.number().int().min(0).max(256).default(0),
        autoCraftTools: z.boolean().default(true),
        sprint: z.boolean().default(true),
        timeoutMs: z.number().int().min(10000).max(300000).default(150000)
      })
    },
    async (params) => {
      try {
        return ok(await bridge.request('pilot.gather', params, params.timeoutMs + 5000));
      } catch (e) {
        return fail(e);
      }
    }
  );

  server.registerTool(
    'pilot_recipe_info',
    {
      description: 'Checks EXACTLY which station(s) can craft an item in Minecraft 1.21.1 (inventory_2x2, crafting_table_3x3, furnace, blast_furnace, smoker, stonecutter, smithing_table, enchanting_table, brewing_stand).',
      inputSchema: z.object({
        item: z.string().min(1)
      })
    },
    async (params) => {
      try {
        return ok(await bridge.request('pilot.recipe_info', params));
      } catch (e) {
        return fail(e);
      }
    }
  );

  server.registerTool(
    'pilot_craft',
    {
      description: 'Crafts any Minecraft 1.21.1 recipe mechanically by opening InventoryScreen (2x2) or CraftingScreen (3x3), pulling from ALL 36 slots (hotbar selected/unselected + main), waiting asynchronously for the server take-only ResultSlot sync, and verifying the output was actually taken (with PICKUP fallback if QUICK_MOVE leaves it behind).',
      inputSchema: z.object({
        item: z.string().min(1),
        count: z.number().int().min(1).max(64).default(1),
        autoPlaceTable: z.boolean().default(true)
              })
    },
    async (params) => {
      try {
        return ok(await bridge.request('pilot.craft', params, 25000));
      } catch (e) {
        return fail(e);
      }
    }
  );

  server.registerTool(
    'pilot_hunt_mob',
    {
      description: 'Chases the nearest mob matching entityType using smooth aim, surface swimming, and sprint-parkour. Use mode="hunt" (default) for cooldown combat, creeper spacing, and low-HP retreat; use mode="follow" to follow without attacking.',
      inputSchema: z.object({
        entityType: z.string().min(1),
        mode: z.enum(['hunt', 'follow']).default('hunt'),
        sprint: z.boolean().default(true),
        timeoutMs: z.number().int().min(10000).max(180000).default(60000)
      })
    },
    async (params) => {
      try {
        return ok(await bridge.request('pilot.hunt_mob', params, params.timeoutMs + 5000));
      } catch (e) {
        return fail(e);
      }
    }
  );

  server.registerTool(
    'pilot_build',
    {
      description: 'Procedurally builds a structure near the player using real LOS raycasts and hostile threat evasion. Supported blueprints: house/shelter, wall, floor, tower, bridge.',
      inputSchema: z.object({
        blueprint: z.enum(['house', 'shelter', 'wall', 'floor', 'tower', 'bridge']).default('house'),
        material: z.string().default(''),
        size: z.number().int().min(3).max(9).default(5),
        sprint: z.boolean().default(true),
        timeoutMs: z.number().int().min(15000).max(300000).default(180000)
      })
    },
    async (params) => {
      try {
        return ok(await bridge.request('pilot.build', params, params.timeoutMs + 5000));
      } catch (e) {
        return fail(e);
      }
    }
  );

  server.registerTool(
    'pilot_cancel',
    {
      description: 'Immediately cancels any active MinePilot autonomous task and releases all controls.',
      inputSchema: z.object({})
    },
    async () => {
      try {
        return ok(await bridge.request('pilot.cancel'));
      } catch (e) {
        return fail(e);
      }
    }
  );

  server.registerTool(
    'pilot_vision',
    {
      description: 'Captures a single JPEG frame from Minecraft in memory and returns it as an MCP image.',
      inputSchema: z.object({
        maxWidth: z.number().int().min(160).max(1280).default(480),
        maxHeight: z.number().int().min(90).max(720).default(270),
        quality: z.number().min(0.2).max(0.95).default(0.65)
      })
    },
    async (params) => {
      try {
        const frame = await bridge.request('pilot.vision', params, 15000) as Record<string, unknown>;
        const { imageBase64, ...meta } = frame;
        return {
          content: [
            { type: 'image' as const, data: String(imageBase64), mimeType: String(meta.mimeType ?? 'image/jpeg') },
            { type: 'text' as const, text: JSON.stringify(meta, null, 2) }
          ]
        };
      } catch (e) {
        return fail(e);
      }
    }
  );

  return server;
}

bridge.start();
serveStdio(createServer);
console.error('[MinePilot] MCP server v0.8.0 ready on stdio.');
