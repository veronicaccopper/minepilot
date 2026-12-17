<p align="center">
  <img src="minepilot-mod/src/main/resources/assets/minepilot/icon.png" alt="MinePilot icon" width="96" height="96">
</p>

<h1 align="center">MinePilot</h1>

<p align="center">
  <strong>MinePilot 0.8.0 Beta 1</strong><br>
  Autonomous Minecraft Java 1.21.1 agent mod (Fabric) + TypeScript MCP server
</p>

<p align="center">
  <img alt="Version" src="https://img.shields.io/badge/publication-0.8.0--beta.1-blue">
  <img alt="Minecraft" src="https://img.shields.io/badge/Minecraft-1.21.1-green">
  <img alt="Loader" src="https://img.shields.io/badge/Fabric%20Loader-%3E%3D0.20.1-orange">
  <img alt="Java" src="https://img.shields.io/badge/Java-%3E%3D21-red">
  <img alt="License" src="https://img.shields.io/badge/license-CC0--1.0-lightgrey">
</p>

---

## Version

This repository publishes **MinePilot 0.8.0 Beta 1** (Git tag `v0.8.0-beta.1`).

- The internal software version is **0.8.0** (`minepilot-mod/gradle.properties`, `minepilot-mcp/package.json`, the MCP server banner and the mod's WebSocket `hello` message all report `0.8.0`).
- "Beta 1" identifies this first public beta publication of the existing 0.8.0 codebase. It does not change the internal version or behavior of the software.

---

## Table of contents

- [Overview](#overview)
- [Architecture](#architecture)
- [Repository layout](#repository-layout)
- [Requirements](#requirements)
- [Installation and build](#installation-and-build)
- [Running and MCP configuration](#running-and-mcp-configuration)
- [How MinePilot works](#how-minepilot-works)
- [MCP tools reference](#mcp-tools-reference)
- [WebSocket protocol](#websocket-protocol)
- [Core mechanics](#core-mechanics)
- [Configuration and persistent data](#configuration-and-persistent-data)
- [Usage examples](#usage-examples)
- [Known limitations](#known-limitations)
- [Developer notes](#developer-notes)
- [License](#license)

---

## Overview

MinePilot is a two-part system that lets an MCP-compatible AI agent observe and control a player in **Minecraft Java Edition 1.21.1** (Fabric):

1. **`minepilot-mod`** — a Fabric client mod written in Java 21. It exposes a local WebSocket bridge on `127.0.0.1:8766` and implements autonomous tasks, pathfinding, movement, world interaction, crafting, inventory access, persistent block memory, screen handling and screenshot capture.
2. **`minepilot-mcp`** — a TypeScript MCP server that communicates with MCP clients over stdio and forwards tool calls to the mod over the WebSocket bridge.

The mod acts strictly through Minecraft's own client APIs and in-game key bindings/input handlers. It does not send OS-level mouse or keyboard events to other windows. All movement and interaction are suspended while a Minecraft screen (inventory, container, pause, death, etc.) is open.

The current codebase provides:

- Autonomous point-to-point navigation (`pilot_go_to`)
- Block gathering with tool checks, drop collection and pickaxe auto-crafting (`pilot_gather`)
- Mechanical crafting in the 2x2 inventory grid or a 3x3 crafting table (`pilot_craft`)
- Recipe/station inspection (`pilot_recipe_info`)
- Mob hunting/following (`pilot_hunt_mob`)
- Procedural structure building (`pilot_build`)
- Player state, inventory, screen and drop inspection
- Persistent world memory of utility blocks
- JPEG screenshot capture (`pilot_vision`)
- Explicit respawn, screen closing and inventory opening controls

---

## Architecture

```text
┌──────────────────────┐        MCP (stdio)        ┌──────────────────────────┐
│  MCP client / agent  │◄─────────────────────────►│  minepilot-mcp           │
└──────────────────────┘                           │  TypeScript MCP server   │
                                                   └────────────┬─────────────┘
                                                                │ WebSocket
                                                                │ ws://127.0.0.1:8766
                                                   ┌────────────▼─────────────┐
                                                   │  minepilot-mod (Fabric)  │
                                                   │  MinePilotWebSocketServer│
                                                   └────────────┬─────────────┘
                                                                │
          ┌────────────────────┬──────────────────┬─────────────┼──────────────────┐
          ▼                    ▼                  ▼             ▼                  ▼
   TaskExecutor          AutoCrafter       MovementController  WorldMemory    ScreenHelper
   GoToTask              StationRegistry   LocalPathfinder     BlockScanner   VisionCapture
   GatherTask            InventoryHelper   ActionCosts         InteractionHelper
   HuntMobTask           SafetyController
   BuildTask
```

### Execution flow

- The Fabric client entrypoint (`MinePilotClient`) starts the WebSocket server on `CLIENT_STARTED`, stops it on `CLIENT_STOPPING`, and registers `MinePilotWebSocketServer::onClientTickEnd` on `END_CLIENT_TICK`.
- On every client tick the server:
  1. Loads `WorldMemory` once if needed.
  2. Clears one-shot click pulses.
  3. Ticks `AutoCrafter` (crafting must keep progressing while a container/inventory screen is open).
  4. If **any** screen is open, releases all movement keys and returns — `SafetyController` and `TaskExecutor` do not tick while a screen is open.
  5. Otherwise ticks `SafetyController`, then `TaskExecutor`.
- `TaskExecutor` runs at most one `PilotTask` at a time. Starting a task while another task or a crafting job is active returns an error. Tasks are cancelled on client disconnect, player/world loss, timeout, or explicit `pilot_cancel`.
- `MinePilotWebSocketServer` handles JSON requests on the client thread via `client.execute(...)`, sending a JSON response keyed by the request `id`.

---

## Repository layout

```text
minepilot/
├── README.md
├── opencode.json
├── minepilot-mod/                         # Fabric mod (Java 21)
│   ├── LICENSE                            # CC0 1.0 Universal
│   ├── build.gradle
│   ├── gradle.properties
│   ├── settings.gradle
│   ├── gradlew
│   ├── gradlew.bat
│   ├── gradle/wrapper/
│   │   ├── gradle-wrapper.jar
│   │   └── gradle-wrapper.properties
│   └── src/
│       ├── main/
│       │   ├── java/dev/minepilot/MinePilot.java
│       │   └── resources/
│       │       ├── fabric.mod.json
│       │       └── assets/minepilot/icon.png
│       └── client/java/dev/minepilot/client/
│           ├── MinePilotClient.java
│           ├── bridge/
│           │   ├── MinePilotWebSocketServer.java
│           │   ├── ScreenHelper.java
│           │   └── VisionCapture.java
│           ├── core/
│           │   ├── PilotTask.java
│           │   └── TaskExecutor.java
│           ├── craft/
│           │   ├── AutoCrafter.java
│           │   └── StationRegistry.java
│           ├── nav/
│           │   ├── ActionCosts.java
│           │   ├── LocalPathfinder.java
│           │   ├── MovementController.java
│           │   └── SafetyController.java
│           ├── tasks/
│           │   ├── BuildTask.java
│           │   ├── GatherTask.java
│           │   ├── GoToTask.java
│           │   └── HuntMobTask.java
│           └── world/
│               ├── BlockScanner.java
│               ├── InteractionHelper.java
│               ├── InventoryHelper.java
│               └── WorldMemory.java
└── minepilot-mcp/                         # MCP server (TypeScript)
    ├── package.json
    ├── tsconfig.json
    └── src/
        ├── index.ts
        └── bridge/pilot-bridge.ts
```

### Module responsibilities

| Module | Responsibility |
|---|---|
| `MinePilot.java` | Common mod entrypoint; logs initialization and provides the `minepilot` resource location helper. |
| `MinePilotClient.java` | Client entrypoint; wires lifecycle events and per-tick updates. |
| `MinePilotWebSocketServer.java` | Local WebSocket server on `127.0.0.1:8766`; protocol v1 request dispatcher, hello handshake, response/error envelopes, state aggregation. |
| `TaskExecutor.java` | Single-task scheduler with timeout, disconnect/world-loss cancellation, key release cleanup and status reporting. |
| `PilotTask.java` | Interface implemented by autonomous tasks (`tick`, progress, result, error, cancel). |
| `LocalPathfinder.java` | 8-direction 3D A* pathfinder with tick-based costs, parkour, obstacle breaking, water/hazard/hostile handling and partial-path fallback. |
| `ActionCosts.java` | Tick-based movement, fall, mining and placement cost constants/formulas. |
| `MovementController.java` | In-game input control, aiming, key holding/pulsing, stuck recovery and path following. |
| `SafetyController.java` | Per-tick emergency swim-up and MLG water-bucket fall protection with post-landing bucket pickup. |
| `GoToTask.java` | Navigation to coordinates (XYZ or XZ-only) or to a remembered block. |
| `GatherTask.java` | Block mining, safe candidate selection, tool crafting, drop sweep and pillar-up scaffolding. |
| `HuntMobTask.java` | Chase/attack or follow the nearest matching living entity. |
| `BuildTask.java` | Procedural placement of fixed blueprint lists using inventory building blocks. |
| `AutoCrafter.java` | Tick-driven crafting state machine for 2x2 inventory and 3x3 crafting table, dependency auto-crafting, result-slot verification. |
| `StationRegistry.java` | Live `RecipeManager` classification of crafting stations and recipe info responses. |
| `BlockScanner.java` | Loaded-chunk block search, query matching, hazard filtering and dropped-item search. |
| `InteractionHelper.java` | Line-of-sight raycasts, smooth aiming, lava-risk and submerged-block checks, tool-aware obstacle clearing. |
| `InventoryHelper.java` | Inventory summary, slot mapping, hotbar selection, tool/weapon/building-block selection, click-based slot movement. |
| `WorldMemory.java` | Persistent dimension-aware memory of utility blocks stored in `config/minepilot_memory.json`. |
| `ScreenHelper.java` | Exact screen/container classification, explicit respawn, screen close and inventory open. |
| `VisionCapture.java` | In-memory framebuffer screenshot downscale and JPEG/base64 capture. |
| `minepilot-mcp/src/index.ts` | Registers 21 MCP tools and serves them over stdio. |
| `minepilot-mcp/src/bridge/pilot-bridge.ts` | WebSocket client with reconnect, hello handshake, request correlation and timeouts. |

---

## Requirements

### Minecraft mod

| Requirement | Version / value |
|---|---|
| Minecraft Java Edition | `1.21.1` |
| Fabric Loader | `>= 0.20.1` (declared in `fabric.mod.json`) |
| Fabric API | `*` at runtime; build uses `0.116.19+1.21.1` |
| Java | `>= 21` |
| Environment | Client (automation runs on the client); `fabric.mod.json` declares `environment: "*"` |
| Build system | Gradle wrapper `9.9.4`, Fabric Loom Remap plugin `1.20-SNAPSHOT` |
| Mod version | `0.8.0` |

### MCP server

| Requirement | Value |
|---|---|
| Node.js | Required to run TypeScript/ESM server (no `engines` field is declared in `package.json`) |
| Runtime | `tsx` (devDependency) or equivalent TypeScript runner |
| Port | WebSocket `ws://127.0.0.1:8766` must be reachable from the MCP server process |

Declared npm dependencies (`minepilot-mcp/package.json`):

- Runtime: `@modelcontextprotocol/server` `^2.5.0`, `ws` `^8.23.3`, `zod` `^4.6.7`
- Development: `@types/node` `^26.6.12`, `@types/ws` `^8.18.2`, `tsx` `^4.23.16`, `typescript` `^7.0.2`

---

## Installation and build

### 1. Build the Fabric mod

From the repository root:

```bash
cd minepilot-mod
./gradlew build
```

On Windows:

```bat
cd minepilot-mod
gradlew.bat build
```

The build uses Mojang official mappings, compiles with Java release 21, splits main/client source sets, and packages the `Java-WebSocket:1.6.0` dependency inside the mod jar (`include` / Jar-in-Jar). The resulting mod jar is produced by Gradle Loom under `minepilot-mod/build/libs/`.

Install into Minecraft:

1. Install Fabric Loader `>= 0.20.1` for Minecraft `1.21.1`.
2. Place the Fabric API jar for 1.21.1 in the `.minecraft/mods` folder.
3. Place the built MinePilot mod jar in the same `mods` folder.
4. Launch Minecraft with the Fabric profile and join a singleplayer or multiplayer world.

> The mod does not include or bundle Minecraft or Fabric API; those are external requirements.

### 2. Install the MCP server

From the repository root:

```bash
cd minepilot-mcp
npm install
```

Available npm scripts (from `package.json`):

```bash
npm run start      # tsx src/index.ts
npm run dev        # tsx watch src/index.ts
npm run typecheck  # tsc --noEmit
```

No `package-lock.json` is included in this source tree; `npm install` resolves the ranges declared in `package.json`.

---

## Running and MCP configuration

Start Minecraft with the mod loaded and join a world. The mod starts its WebSocket server when the Minecraft client starts and logs:

```text
MinePilot WebSocket v0.8.0 listening on 127.0.0.1:8766
```

Register the MCP server in your MCP client. The mod binds to loopback only; the MCP server connects to `ws://127.0.0.1:8766` by default and reconnects every 3 seconds if the connection drops.

Example configuration (matching the structure of `opencode.json`, with a generic path):

```json
{
  "mcp": {
    "servers": {
      "minepilot": {
        "type": "local",
        "command": [
          "/absolute/path/to/minepilot/minepilot-mcp/node_modules/.bin/tsx",
          "/absolute/path/to/minepilot/minepilot-mcp/src/index.ts"
        ],
        "codemode": false
      }
    }
  }
}
```

Replace the paths with the actual location on your machine. The `opencode.json` shipped in this repository contains an author-specific absolute path; adjust it for your environment without changing functional code.

### Environment variable

| Variable | Default | Purpose |
|---|---|---|
| `MINEPILOT_WS_URL` | `ws://127.0.0.1:8766` | WebSocket endpoint used by `PilotBridge`. |

---

## How MinePilot works

### Startup, shutdown and connection handshake

- `CLIENT_STARTED` → `MinePilotWebSocketServer.startServer()` creates and starts the WebSocket server.
- `CLIENT_STOPPING` → cancels the active task and stops the server (1000 ms stop).
- On each new WebSocket connection, the mod immediately sends:

```json
{
  "type": "hello",
  "mod": "minepilot",
  "protocolVersion": 1,
  "modVersion": "0.8.0",
  "minecraftVersion": "1.21.1"
}
```

- `PilotBridge` only issues requests after receiving a valid `hello` (it stores protocol/mod/Minecraft versions). If the bridge is disconnected, `pilot_status` returns bridge status with `modIdentified: false` and `task: null` instead of throwing.
- On WebSocket close, the mod cancels `AutoCrafter` and the active task on the Minecraft client thread with reason `"MCP client disconnected."`

### Request/response envelope

Request:

```json
{
  "type": "request",
  "id": "unique-id",
  "method": "pilot.state",
  "params": {}
}
```

Success response:

```json
{
  "type": "response",
  "id": "unique-id",
  "success": true,
  "result": { }
}
```

Error response:

```json
{
  "type": "response",
  "id": "unique-id",
  "success": false,
  "error": "message"
}
```

Requests without `type: "request"`, `id` or `method` are ignored. Malformed JSON or runtime errors are logged (`Invalid request received by MinePilot.`) without a response. Unknown methods return `"Unknown method: <method>"`.

### UI/screen lock

When `client.screen != null`, the tick handler releases all movement/attack/use keys and skips `SafetyController` and `TaskExecutor`. `AutoCrafter` still ticks before this check so crafting menus can progress. `GatherTask` also explicitly bails out while any screen is open. This prevents movement and camera changes while menus or containers are open.

---

## MCP tools reference

All tools return JSON text content; `pilot_vision` returns an MCP image plus JSON metadata text. Handlers return `isError: true` with the error message when the bridge request fails.

### Observation and inventory

| MCP tool | Mod method | Parameters (default / constraints) | Returns |
|---|---|---|---|
| `pilot_status` | bridge status + `pilot.task_status` | none | Connection state, endpoint, mod info, and active task/crafting status when identified |
| `pilot_state` | `pilot.state` | none | Position, yaw, pitch, health, food, dimension, alive, underwater, air supply, `craftingBusy`, `memoryCount`, screen state, active task status, inventory summary |
| `pilot_inventory` | `pilot.inventory` | none | `selectedSlot`, item `totals`, `hotbar` (9 slots with selected flag), `armor`, `offhand`, durability info |
| `pilot_screen` | `pilot.screen` | none | `screenOpen`, `isContainer`, `screenType`, `title`, `canRespawn`, and container metadata (`containerId`, `slotCount`, `outputSlot` when applicable) |
| `pilot_vision` | `pilot.vision` | `maxWidth` 480 (160–1280), `maxHeight` 270 (90–720), `quality` 0.65 (0.2–0.95) | JPEG image (`imageBase64` consumed by MCP image content) + width, height, mimeType, bytes, timestamp |

`screenType` values include `none`, `death`, `pause`, `inventory`, `crafting_table`, `furnace`, `blast_furnace`, `smoker`, `chest`, `shulker_box`, `hopper`, `dispenser`, `anvil`, `enchanting_table`, `smithing_table`, `brewing_stand`, `container`, or the simple Java class name for other screens.

### Player and world manipulation

| MCP tool | Mod method | Parameters (default / constraints) | Behavior |
|---|---|---|---|
| `pilot_respawn` | `pilot.respawn` | none | Explicitly calls `player.respawn()` and closes the screen only when on the death screen or dead; otherwise returns `respawned: false` with reason. Never runs automatically. |
| `pilot_close_screen` | `pilot.close_screen` | none | Releases keys, closes any container via `closeContainer()`, clears the screen; idempotent. |
| `pilot_open_inventory` | `pilot.open_inventory` | none | Opens `InventoryScreen`; closes other container screens first; reports `alreadyOpen` without toggle-looping. |
| `pilot_move_slot` | `pilot.move_slot` | `fromSlot` >= 0, `toSlot` >= 0, `swap` true | Performs inventory slot move/swap with `PICKUP` clicks on the current container menu. Player inventory menu slots: 9–35 main inventory, 36–44 hotbar 0–8. |
| `pilot_find_blocks` | `pilot.find_blocks` | `target` (min 1), `radius` 0 (0–256), `limit` 16 (1–64) | Finds closest matching blocks in loaded chunks, skipping submerged and lava-adjacent blocks; `radius=0` scans loaded chunks (see [Known limitations](#known-limitations)). |
| `pilot_find_drops` | `pilot.find_drops` | `target` (min 1), `maxDistance` 16 (1–32) | Finds matching `ItemEntity` drops nearby, skipping submerged ones, sorted by distance. |
| `pilot_memory` | `pilot.memory` | none | Lists remembered utility blocks with dimension, coordinates, label, source, `sameDimension` and distance; prunes stale entries first. |
| `pilot_remember` | `pilot.remember` | `blockId` `""`, `label` `""`, optional `x`, `y`, `z` | Stores a memory entry at given coordinates, or at the player's current block position if all coordinates are omitted. Empty `blockId` resolves to the block currently at the position. |
| `pilot_forget` | `pilot.forget` | `x`, `y`, `z` (integers) | Removes the memory entry at those coordinates in the current dimension. |
| `pilot_recipe_info` | `pilot.recipe_info` | `item` (min 1) | Classifies recipe stations using the live `RecipeManager`: `inventory_2x2`, `crafting_table_3x3`, `furnace`, `blast_furnace`, `smoker`, `stonecutter`, `smithing_table`, plus heuristic `enchanting_table` / `brewing_stand` when applicable. |

### Autonomous tasks

| MCP tool | Mod method | Parameters (default / constraints) | Behavior |
|---|---|---|---|
| `pilot_go_to` | `pilot.go_to` | `x` 0, optional `y`, `z` 0, optional `targetMemory`, `reach` 1.8 (1–5), `sprint` true, `allowParkour` true, `sneak` false, `timeoutMs` 60000 (5000–180000) | Navigates to coordinates or a remembered block. With `targetMemory`, coordinates are ignored for destination resolution. Without `y`, resolves surface Y near the player's Y. |
| `pilot_gather` | `pilot.gather` | `target` (min 1), `count` 1 (1–64), `maxRadius` 0 (0–256), `autoCraftTools` true, `sprint` true, `timeoutMs` 150000 (10000–300000) | Searches safe blocks, optionally auto-crafts a pickaxe, mines with LOS/reach, clears obstacles, then sweeps drops. Returns result with `brokenCount`, `requested`, `toolsAutoCrafted`, `scaffoldPlaced`, `completed`. |
| `pilot_craft` | `pilot.craft` | `item` (min 1), `count` 1 (1–64), `autoPlaceTable` true, request timeout 25000 ms | Runs `AutoCrafter`. `count` is the number of crafting batches/operations (clamped by the mod to at least 1), not necessarily individual output items. Returns `success`, `item`, `count` (actual items gained), `stationUsed`, `message`. |
| `pilot_hunt_mob` | `pilot.hunt_mob` | `entityType` (min 1), `mode` `hunt`/`follow` (default `hunt`), `sprint` true, `timeoutMs` 60000 (10000–180000) | Chases nearest matching living entity; `hunt` attacks with cooldown and creeper/low-HP handling, `follow` approaches without attacking. Result: `mode`, `completed`, `query`, `hits`, `retreated`. |
| `pilot_build` | `pilot.build` | `blueprint` `house`/`shelter`/`wall`/`floor`/`tower`/`bridge` (default `house`), `material` `""`, `size` 5 (3–9), `sprint` true, `timeoutMs` 180000 (15000–300000) | Builds a procedural blueprint 3 blocks east of the player's position at task start, using available `BlockItem` stacks matching the material substring. Result: `blueprint`, `placed`, `totalPlanned`, `completed`. |
| `pilot_cancel` | `pilot.cancel` | none | Cancels active crafting and active task, releases all keys and stops block destruction. Returns cancellation info. |

All task tool timeouts are passed to the mod and enforced by `TaskExecutor` (minimum 5000 ms). MCP request timeouts are set to `timeoutMs + 5000` for `go_to`, `gather`, `hunt_mob` and `build`; `craft` uses 25000 ms; `vision` uses 15000 ms; other requests use the bridge default of 15000 ms.

---

## WebSocket protocol

In addition to the MCP layer, the mod's WebSocket server can be called directly. All methods accept a JSON object `params` and return the result described above.

| Method | Key parameters |
|---|---|
| `pilot.state` | none |
| `pilot.inventory` | none |
| `pilot.task_status` | none |
| `pilot.cancel` | none |
| `pilot.memory` | none |
| `pilot.remember` | `blockId`, `label`, optional `x`, `y`, `z` |
| `pilot.forget` | `x`, `y`, `z` |
| `pilot.find_drops` | `target` (default `"log"`), `maxDistance` (default 16.0) |
| `pilot.recipe_info` | `item` (default `"planks"`) |
| `pilot.screen` | none |
| `pilot.respawn` | none |
| `pilot.close_screen` | none |
| `pilot.open_inventory` | none |
| `pilot.move_slot` | `fromSlot`, `toSlot`, `swap` (default true) |
| `pilot.find_blocks` | `target` (default `"oak_log"`), `radius` (default 0), `limit` (default 16) |
| `pilot.go_to` | `x`, optional `y`, `z`, `targetMemory`, `reach`, `sprint`, `allowParkour`, `sneak`, `timeoutMs` |
| `pilot.gather` | `target`, `count`, `maxRadius`, `autoCraftTools`, `sprint`, `timeoutMs` |
| `pilot.craft` | `item`, `count`, `autoPlaceTable` |
| `pilot.hunt_mob` | `entityType`, `mode`, `sprint`, `timeoutMs` |
| `pilot.build` | `blueprint`, `material`, `size`, `sprint`, `timeoutMs` |
| `pilot.vision` | `maxWidth`, `maxHeight`, `quality` |

Note: the mod's raw `pilot.go_to` handler accepts `sneak`; the `pilot_gather` handler does not expose a `sneak` parameter (gathering is controlled by `sprint` and the tasks' internal movement logic).

---

## Core mechanics

### Pathfinding (`LocalPathfinder`, `ActionCosts`)

- 8-direction 3D A* with cardinal and diagonal moves.
- Strict diagonal corner check: both flanking cardinal columns and their head space must be passable, and no hazard at or below those flank cells.
- Costs are expressed in game ticks:
  - Walk `20 / 4.317`, sprint `20 / 5.612`, water `20 / 2.2`, sneak `20 / 1.3`
  - Diagonal cost multiplied by `sqrt(2)`
  - Jump-up adds `JUMP_ONE_BLOCK_COST = 1.563`
  - Fall costs use Minecraft's vertical velocity recurrence `v = (v - 0.08) * 0.98`
  - Mining costs use block hardness, best tool across all 36 inventory slots, harvest correctness and `BREAK_PENALTY_TICKS = 4.0`
- Step kinds: `WALK`, `DIAGONAL`, `JUMP_UP`, `PARKOUR_GAP`, `DROP_DOWN`, `SWIM`, `BREAK_OBSTACLE`.
- Obstacle breaking is allowed for soft obstacles (`*_leaves`, grass/fern/vine/snow/cobweb/azalea types), easy soil blocks (dirt, dirt_path, grass_block, coarse/rooted dirt, podzol, mycelium, sand, red_sand, gravel, mud, clay, soul_sand, soul_soil) or solid blocks the client can break with a proper tool, never unsafe due to lava and never submerged. Standard obstacle breaking only applies to cardinal moves.
- Safe drops from 1 to 3 blocks downward.
- Water traversal is surface-oriented; submerged head space is rejected.
- Parkour when `allowParkour` is true: cardinal gaps up to 4 blocks when sprinting (1 when walking), diagonal 1-block gaps when sprinting; vertical landing options depend on sprint and gap; takeoff/arc/landing clearances and hazards are checked.
- Real-time hostile penalty: enemies within 22 blocks of the player add tick penalties (`<3` blocks: +60, `<5`: +22, `<7`: +6) to nodes.
- Search limit `MAX_NODES = 4800`. If the goal is not reached, a progressive partial path is chosen from the best-so-far candidates using coefficients `{1.5, 2.0, 2.5, 3.0, 4.0, 5.0, 10.0}`, only if it is meaningfully closer than the start (more than 2 blocks closer in squared-distance terms).
- Hazards rejected: lava, fire, soul fire, cactus, magma block, sweet berry bush, wither rose.
- `findSurfaceY(x, z, referenceY)` scans between `referenceY - 48` and `referenceY + 48` (bounded by build height ± 1/2) for a standable position.

### Movement (`MovementController`)

- Uses Minecraft's own key mappings (`keyUp`, `keyDown`, `keyLeft`, `keyRight`, `keyJump`, `keyShift`, `keySprint`, `keyAttack`, `keyUse`). Input is suppressed whenever a screen is open.
- `aimAt`/`aimHorizontal` rotate the player directly; `InteractionHelper.smoothAimAt` rotates in bounded per-call steps with tolerance.
- Path following skips ahead waypoints when close, mines `breakPos` targets when LOS is clear, clears soft leaf blocks above the head when jumping, and otherwise steers toward the waypoint.
- Waypoint completion threshold: horizontal distance `< 0.92` and vertical difference `<= 1.25`.
- Stuck recovery: if horizontal movement is `< 0.04` for 16 consecutive ticks while not breaking, alternates 6 ticks of lateral key nudging with jump.
- Sprinting requires `allowSprint`, not sneaking, food level `> 6`, and horizontal distance `> 1.0` or a parkour step.
- Predictive jump-up lead distances (center distance to waypoint): sprint `1.65`, walk `1.35`, sneak `1.05`; also jumps on horizontal collision when grounded, when swimming, during recovery, or at a parkour drop edge.
- Aiming and movement are blocked while any screen is open; `releaseAllKeys` clears movement, sprint, sneak, attack and use keys.

### Safety (`SafetyController`)

- Emergency swim-up: while underwater or after losing more than 20 air supply from max, holds `keyJump` down.
- MLG water bucket: when airborne, not in water, `fallDistance >= 4.0` and vertical velocity `< -0.55`, checks for ground at 1 or 2 blocks below. If a ground block is near, finds/places a water bucket from inventory into the hotbar, aims at the ground and uses the bucket. After landing (`onGround`), waits 6 ticks, then if a bucket is available selects it, aims at the water position and uses it to pick up the water.

### World interaction (`InteractionHelper`)

- `raycastBlock` performs a real block clip from eye position against the target center and six face-inset points, within the requested reach. Returns clear only when the ray directly hits the target block.
- Lava risk detection checks all 6 direct neighbors of a block plus the 4 horizontal neighbors one block above for lava source or flowing lava.
- Submerged detection returns true if the block itself or the block above is water, or if at least 2 horizontal neighbors are water.
- `canBreakObstacle` rejects air, negative-hardness blocks, lava-risk and submerged blocks; allows soft/easy soil blocks and blocks for which the player has a proper tool (faster than bare hand and harvest-correct when required).
- `smoothAimAt` returns true once aligned within tolerance degrees.

### World scanning (`BlockScanner`)

- Scans loaded chunks in expanding chunk rings around the player and inspects non-air section blocks.
- Query matching is case-insensitive:
  - Exact ID or `minecraft:<query>`
  - `log` / `logs` / `wood` → IDs ending in `_log` or `_wood`
  - `stone` / `cobblestone` → `minecraft:stone` or `minecraft:cobblestone`
  - `ore` → any `*_ore`
  - `coal` → coal ore, deepslate coal ore, coal
  - `iron` → iron ore, deepslate iron ore, raw iron
  - `diamond` → diamond ore, deepslate diamond ore, diamond
  - Fallback: substring match
- When `skipUnsafe` is enabled (default in `find_blocks` and gathering), skips submerged and lava-adjacent blocks.
- Opportunistically records tracked utility blocks into `WorldMemory` with source `"seen"` while scanning.
- `findMatchingDrops` filters living non-empty `ItemEntity` instances within distance, skips submerged positions, matches item IDs using the same query rules, and sorts nearest-first.

### Inventory (`InventoryHelper`)

- Counts items by exact `Item` or query (`planks`, `log`, `pickaxe` special cases plus substring fallback).
- Slot helpers: scans all 36 inventory slots; maps inventory index to menu slot (`0..8` → `36+index`, `9..35` unchanged).
- Hotbar selection sends `ServerboundSetCarriedItemPacket` when the selected slot changes.
- Tool selection scans hotbar first, then moves a faster tool from main inventory into an empty hotbar slot if no hotbar tool improves speed.
- Weapon selection checks the hotbar only, preferring netherite sword, diamond sword, iron sword, stone sword, wooden sword, then any `*_axe`.
- Disposable scaffolding blocks: dirt, coarse dirt, cobblestone, cobbled deepslate, netherrack, gravel, andesite, diorite, granite, tuff, sand. Never uses a block matching the gathering target. Prefers hotbar first, then pulls from main inventory if no valid hotbar block exists.
- Building block selection returns a hotbar `BlockItem` matching the optional material substring, otherwise pulls one from main inventory into an empty hotbar slot (fallback slot 7 if none empty).
- Slot movement performs `PICKUP` clicks with optional swap-back when the cursor is still holding items.

### Crafting (`AutoCrafter`, `StationRegistry`)

- Tick-driven state machine phases: `DECIDE_NEXT`, `ENSURE_SCREEN`, `WAIT_SCREEN_OPEN`, `CLEAR_GRID`, `PLACE_INGREDIENTS`, `WAIT_RESULT`, `WAIT_POST_TAKE`, `FINISH`.
- `count` is target batch count; safety cap `MAX_TOTAL_STEPS = 48` steps per job. `MAX_WAIT_RESULT_TICKS = 20` waiting for the server to populate the output slot; `MAX_WAIT_TABLE_TICKS = 15` waiting for the crafting table screen.
- 2x2 steps open `InventoryScreen`; 3x3 steps look for a nearby crafting table (radius 5, limit 3) with clear LOS, or place one from the hotbar on an adjacent air block with a motion-blocking floor. `autoPlaceTable=false` prevents placing a table.
- If a remembered crafting table exists farther than 5 blocks, the job stops with `TABLE_AT_MEMORY:x,y,z` so the caller can navigate to it first.
- Hardcoded ingredient chains and placement patterns:
  - `planks` (any `*_log`/`*_wood` → planks), `stick`, `crafting_table`, `torch` (coal or charcoal), `wooden_pickaxe`, `stone_pickaxe`, `iron_pickaxe`, `wooden_axe`, `stone_axe`, `wooden_sword`, `stone_sword`, `furnace`, `chest`, `oak_door`
  - Automatic intermediate steps: crafts `planks` or `stick`/`crafting_table` when required and logs/planks are available.
  - `auto_pickaxe`: chooses iron pickaxe if ≥3 iron ingots, else stone pickaxe if ≥3 cobblestone, else wooden pickaxe.
- Item name normalization accepts English IDs and Portuguese aliases (`tabua`/`tabuas`, `graveto`/`gravetos`, `bancada`, `picareta_madeira`, `picareta_pedra`, `picareta_ferro`, `machado_madeira`, `machado_pedra`, `espada_madeira`, `espada_pedra`, `fornalha`, `bau`, `tocha`, `porta`, etc.).
- Patterns are placed using menu clicks across all 36 inventory slots with virtual stack counts to handle split stacks. For items without a hardcoded pattern, `placeViaRecipeManager` finds a matching crafting recipe from the live `RecipeManager` (respecting 2x2 or table availability) and invokes `handlePlaceRecipe`.
- After placement, waits for the server to populate the take-only output slot, records inventory count of the output item before taking, takes via `QUICK_MOVE`, waits 2 ticks, then verifies the inventory count increased. If not, falls back once to `PICKUP` into a matching/empty inventory slot. Leftover carried items are returned to the inventory.
- Output slot indices by station type: inventory/crafting table → slot 0; stonecutter → 1; furnace/blast furnace/smoker/anvil/grindstone/cartography table → 2; smithing table/loom → 3.
- Closes screens it opened and releases movement keys when finishing/cancelling.
- `StationRegistry.inspectRecipe` queries crafting, smelting, blasting, smoking, stonecutting and smithing recipe types live. Special heuristic: if the item key contains `enchant` or `potion` and no recipe station matched, reports `enchanting_table` or `brewing_stand`. `planks` matches any `*_planks` output; `auto_pickaxe` matches any `*_pickaxe` output.

### Tasks

- **GoToTask**: resolves target from `targetMemory` (nearest matching memory entry in the current dimension), explicit XYZ, or XZ-only (finds surface Y relative to current Y). Success when within `reach` (XZ-only checks horizontal distance only; XYZ/memory checks full 3D squared distance). Replans every 20 ticks or when path ends; pathfinder called with reach, parkour flag, obstacle breaking enabled, sprint flag and client for hostile penalties. Evades immediate threats every tick.
- **GatherTask**: tracks inventory count gained vs `goalCount` (clamped 1–64) and broken block count. Cache of up to 48 safe candidate blocks; prioritizes up to 12 candidates with clear LOS at 24-block raycast, then occluded ones. Mines directly without pathfinding if eye-to-center distance `<= 4.3` with LOS `<= 4.5`; otherwise finds an A* path with reach 4.0. While mining, uses the best tool, verifies LOS, mines or clears an obstacle; if a block takes more than 240 ticks, marks it unreachable. If the target is more than 3 blocks above and within 3.5 horizontal blocks, attempts pillar-up using a disposable block (up to 8 placements per task). For stone/ore/coal/iron/diamond/deepslate/obsidian targets, if no pickaxe is present and `autoCraftTools` is true, starts `AutoCrafter` for `auto_pickaxe`; if disabled, returns an error. Tracks broken block positions and timestamps, stops breaking once `brokenCount >= goalCount` or an uncollected drop is 210 seconds old (90 s margin before Minecraft's 5-minute despawn), then sweeps matching live drops within 28 blocks, then visits remembered drop spots for up to 220 sweep ticks. Completes successfully when gained items `>= goalCount` or broken count `>= goalCount`; can resume mining if an early despawn sweep finishes without reaching the goal. Low health (`<= 6.0`) plus immediate threat causes retreat with error.
- **HuntMobTask**: finds nearest living entity whose registry ID equals or contains the query (excluding the player). In `hunt` mode, retreats with error at health `<= 6.0` and evades immediate threats; selects best hotbar weapon; for a swelling creeper within 6 blocks backs away; within 3.1 blocks aims smoothly and attacks when attack strength `>= 0.9`; otherwise paths to the target with reach 2.2, repathing every 15 ticks, falling back to direct key movement. Completes successfully when the target dies/is removed (in both modes). In `follow` mode, stops and aims within 2.8 blocks without attacking.
- **BuildTask**: builds a fixed procedural plan starting at `player.blockPosition().offset(3, 0, 0)` on first tick. Blueprints:
  - `house`/`casa`/`shelter`/`abrigo`: width `max(4, size)`, wall height 3 with a 2-block door on the north edge at `w/2`, plus a flat roof at height 3.
  - `wall`/`muro`: 3 high × `size` long along +X.
  - `floor`/`piso`: `size` × `size` at y − 1.
  - `tower`/`torre`: single column of height `size + 2`.
  - `bridge`/`ponte`: line of length `size + 2` at y − 1.
  Skips already non-air positions; requires a matching building block in inventory; paths within 3.6 reach if farther than 4.5 from the block center; picks a motion-blocking support neighbor and places with smooth aim; records tracked placed blocks; skips a planned block after 16 ticks without placement. Evades immediate threats.

### Persistent memory (`WorldMemory`)

- Stored in `<Minecraft game directory>/config/minepilot_memory.json` as pretty-printed JSON.
- Tracked utility blocks by keyword substring: `crafting_table`, `furnace`, `blast_furnace`, `smoker`, `chest`, `barrel`, `ender_chest`, `bed`, `anvil`, `enchanting_table`, `smithing_table`, `stonecutter`, `grindstone`, `brewing_stand`, `loom`, `cartography_table`, `beacon`.
- Entries are dimension-aware; remembering at the same dimension/coordinates replaces the existing entry. Maximum 128 entries; oldest entries are removed first. Saves after every mutation.
- Query normalization strips `minecraft:` and maps Portuguese/English aliases: `bancada`/`workbench`/`table`/`crafting` → `crafting_table`; `fornalha` → `furnace`; `bau`/`baú` → `chest`; `cama` → `bed`.
- Pruning checks only entries in loaded chunks of the current dimension; an entry is removed if the block at its position no longer contains the stored block ID (namespace stripped).
- Memory is loaded lazily on first `ensureLoaded` call (triggered on client ticks when the server is running, or by memory operations).

### Screen handling and vision

- `ScreenHelper.getScreenState` classifies common screens and container metadata (menu ID, slot count, output slot for known stations).
- `respawn()` requires a death screen or dead player, calls `player.respawn()` and clears the screen.
- `closeScreen()` closes containers cleanly and clears any screen; reports previous/current screen type.
- `openInventory()` avoids reopening an already open inventory and closes other container screens first.
- `VisionCapture.captureJpeg` takes an in-memory screenshot, clamps dimensions to 160–1280 × 90–720 and quality to 0.2–0.95, scales with nearest-neighbor sampling, encodes JPEG in memory, and returns metadata plus base64. Returns null on failure (the mod replies `Failed to capture framebuffer.`).

---

## Configuration and persistent data

| Item | Location / value | Notes |
|---|---|---|
| WebSocket bind address | Hardcoded `127.0.0.1:8766` | Local loopback only; no auth/TLS. |
| Protocol version | `1` | Sent in `hello`. |
| Mod version | `0.8.0` | `MinePilotWebSocketServer.MOD_VERSION`, `gradle.properties`, `fabric.mod.json` (`${version}` expanded from Gradle). |
| MCP server version | `0.8.0` | `package.json` and `McpServer` registration. |
| MCP WebSocket endpoint | `MINEPILOT_WS_URL` (default `ws://127.0.0.1:8766`) | Environment variable read by `PilotBridge`. |
| Memory file | `<gameDir>/config/minepilot_memory.json` | Created automatically on first save; up to 128 entries. |
| Minecraft/Fabric versions | `minecraft_version=1.21.1`, `loader_version=0.20.1`, `fabric_api_version=0.116.19+1.21.1`, `loom_version=1.20-SNAPSHOT` | In `minepilot-mod/gradle.properties`. |
| Gradle options | `-Xmx1G`, parallel, configuration cache | In `gradle.properties`; Gradle wrapper `9.9.4`. |
| License | `CC0-1.0` | `fabric.mod.json` and `minepilot-mod/LICENSE`. |

There is no in-game options screen, command or configuration file other than the world memory JSON.

---

## Usage examples

### Example agent workflow

1. `pilot_status` — confirm the mod is connected and identified (protocol 1, mod 0.8.0, Minecraft 1.21.1).
2. `pilot_state` — inspect position, health, food, screen, active task and inventory summary.
3. `pilot_go_to` with `{ "x": 120, "z": -40 }` — travel to the surface near those coordinates.
4. `pilot_gather` with `{ "target": "log", "count": 8 }` — gather logs, collecting drops and auto-crafting a pickaxe only if tool-requiring targets are requested.
5. `pilot_craft` with `{ "item": "planks", "count": 2 }` — performs two plank batches (8 planks from logs).
6. `pilot_go_to` with `{ "targetMemory": "bancada" }` — return to a remembered crafting table.
7. `pilot_cancel` — stop any running task from another tool call.

### Raw WebSocket example

A direct client can send:

```json
{"type":"request","id":"req-1","method":"pilot.state","params":{}}
```

The mod responds with a `response` envelope whose `result` contains the player/world state, for example including `position`, `health`, `food`, `dimension`, `screen`, `activeTask` and `inventorySummary`.

Remember a block at the player's current position:

```json
{"type":"request","id":"req-2","method":"pilot.remember","params":{"label":"base chest"}}
```

Category aliases accepted in `pilot_gather` targets include exact block/item IDs (e.g. `oak_log`, `stone`) and query groups (`log`, `logs`, `wood`, `ore`, `coal`, `iron`, `diamond`). `pilot_craft` accepts normalized names and Portuguese aliases listed in [Crafting](#crafting-autocrafter-stationregistry).

---

## Known limitations

These behaviors are present in the current 0.8.0 implementation and are documented as-is:

- **Local bridge security**: the WebSocket server listens only on `127.0.0.1:8766` with no authentication or encryption. Any local process able to connect can issue requests. It is not intended to be exposed on a network.
- **Single task model**: only one `PilotTask` and one `AutoCrafter` job can be active at a time. Tasks are not persisted; disconnecting, timeout or client shutdown cancels them. Screens block task and safety ticking until closed.
- **Pathfinding scope**: only loaded chunks are considered, the A* search is capped at 4800 nodes, and partial-path fallback does not guarantee reaching distant goals. `pilot_go_to` may fail with "No safe path found".
- **Block scanning bounds**: `pilot_find_blocks` with `radius=0` scans loaded chunks but the scanner caps the chunk ring radius at `min(8, max(2, renderDistance))` and stops early once enough matches are found. It does not scan unloaded chunks.
- **Crafting scope**: `pilot_craft` operates the player inventory 2x2 grid and nearby/placed crafting tables (3x3). It does not operate furnace, blast furnace, smoker, stonecutter, smithing table, enchanting table or brewing stand screens even though `pilot_recipe_info` reports those stations. General recipes fall back to `handlePlaceRecipe`, but automatic intermediate-ingredient crafting exists only for the hardcoded chains listed above, and the component does not walk to a remembered crafting table (it returns `TABLE_AT_MEMORY:x,y,z` when the table is farther than 5 blocks).
- **Crafting count semantics**: `pilot_craft` `count` is the number of crafting batches; the actual number of items gained is reported in the result `count` and depends on the recipe output count.
- **Gather behavior**: gathering a target considered tool-requiring (query containing `stone`, `ore`, `coal`, `iron`, `diamond`, `deepslate` or `obsidian`) fails if no pickaxe is available and `autoCraftTools=false`. Auto-crafted pickaxe quality depends on available iron/cobblestone/logs. Gather may finish based on broken-block count even if some drops were not collected.
- **Build blueprints**: limited to the six procedural patterns above. Blocks that cannot be placed within 16 ticks or have no path may be skipped; no advanced support/validation beyond adjacent support selection.
- **Hunt/follow behavior**: `follow` mode has no target-distance completion state and runs until timeout/cancel or target removal; `hunt` completes when the target dies/is removed, not after a fixed hit count.
- **Respawn is never automatic**: the player remains on the death screen until `pilot_respawn` is requested.
- **Vision**: capture requires a valid main render target and uses an in-memory JPEG; huge screenshots are downscaled to the clamped requested dimensions.
- **World memory**: capped at 128 entries; entries outside the current dimension are kept and not pruned by `pruneMissing`. Pruning of loaded chunks relies on the stored block ID appearing in the actual block ID.
- **Repository metadata**: `opencode.json` contains an author-specific absolute path; `fabric.mod.json` retains the original author field `"brunotr"`. No `package-lock.json` is included for the MCP server. These are preserved from the original 0.8.0 source.

---

## Developer notes

- **Java sources**: `minepilot-mod` uses split source sets (`main` common, `client` client-only). All automation classes live under `src/client/java/dev/minepilot/client`. The common entrypoint only logs initialization.
- **Java toolchain**: `build.gradle` sets `options.release = 21` and Java 21 source/target compatibility. `processResources` expands `${version}` in `fabric.mod.json` using the Gradle project version (`0.8.0`). The jar task includes `LICENSE` renamed with the project name.
- **Dependencies**: `org.java-websocket:Java-WebSocket:1.6.0` is included in the mod via Loom `include`; Minecraft `1.21.1` with official Mojang mappings, Fabric Loader and Fabric API are declared as mod dependencies. Gson and SLF4J are used through the Minecraft/Fabric runtime classpath.
- **TypeScript**: `tsconfig.json` targets `ES2022`, uses `NodeNext` module/resolution, `strict: true`, `noEmit: true`; source imports use `.js` extensions for ESM compatibility. `npm run typecheck` runs `tsc --noEmit`.
- **MCP server**: binds MCP transport over stdio (`serveStdio`); logs go to stderr (`console.error`). All 21 tools are registered in `minepilot-mcp/src/index.ts`; the bridge is in `src/bridge/pilot-bridge.ts`.
- **Adding/modifying behavior** is outside the scope of this documentation-only publication; the 0.8.0 codebase is preserved as-is.
- **Build artifacts**: no compiled jars, `node_modules`, or build output are committed to this repository.

---

## License

MinePilot is released under **CC0 1.0 Universal**. The full license text is in [`minepilot-mod/LICENSE`](minepilot-mod/LICENSE) and declared as `"license": "CC0-1.0"` in `minepilot-mod/src/main/resources/fabric.mod.json`.
