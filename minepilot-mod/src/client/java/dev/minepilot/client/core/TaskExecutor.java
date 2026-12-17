package dev.minepilot.client.core;

import com.google.gson.JsonObject;
import dev.minepilot.client.craft.AutoCrafter;
import dev.minepilot.client.nav.MovementController;
import net.minecraft.client.Minecraft;
import org.java_websocket.WebSocket;

public final class TaskExecutor {
	@FunctionalInterface
	public interface TaskCallback {
		void complete(WebSocket connection, String requestId, boolean success, JsonObject result, String error);
	}

	private final TaskCallback callback;
	private PilotTask activeTask;
	private WebSocket activeConnection;
	private String activeRequestId;
	private long startedAtMs;
	private long maxDurationMs;

	public TaskExecutor(TaskCallback callback) {
		this.callback = callback;
	}

	public boolean isBusy() {
		return activeTask != null;
	}

	public String getActiveTaskName() {
		return activeTask != null ? activeTask.name() : (AutoCrafter.isBusy() ? "craft" : "none");
	}

	public JsonObject getStatus() {
		JsonObject status = new JsonObject();
		status.addProperty("busy", activeTask != null || AutoCrafter.isBusy());
		status.addProperty("craftingBusy", AutoCrafter.isBusy());
		if (activeTask != null) {
			status.addProperty("task", activeTask.name());
			status.addProperty("progress", activeTask.describeProgress());
			status.addProperty("elapsedMs", System.currentTimeMillis() - startedAtMs);
			status.addProperty("timeoutMs", maxDurationMs);
		}
		return status;
	}

	public void start(
		Minecraft client,
		WebSocket connection,
		String requestId,
		PilotTask task,
		long maxDurationMs
	) {
		if (activeTask != null) {
			callback.complete(
				connection,
				requestId,
				false,
				null,
				"Another task is already running: " + activeTask.name() + ". Cancel it first with pilot_cancel."
			);
			return;
		}
		if (AutoCrafter.isBusy()) {
			callback.complete(
				connection,
				requestId,
				false,
				null,
				"Cannot start '" + task.name() + "': crafting is currently in progress. Wait or call pilot_cancel first."
			);
			return;
		}

		this.activeTask = task;
		this.activeConnection = connection;
		this.activeRequestId = requestId;
		this.startedAtMs = System.currentTimeMillis();
		this.maxDurationMs = Math.max(5000L, maxDurationMs);
	}

	public void tick(Minecraft client) {
		PilotTask task = activeTask;
		if (task == null) {
			return;
		}

		if (activeConnection == null || !activeConnection.isOpen()) {
			cancel(client, "MCP client disconnected.");
			return;
		}

		if (client.player == null || client.level == null || client.gameMode == null) {
			cancel(client, "Player or world became unavailable.");
			return;
		}

		if (System.currentTimeMillis() - startedAtMs > maxDurationMs) {
			cancel(client, "Task timed out after " + maxDurationMs + " ms.");
			return;
		}

		boolean done;
		try {
			done = task.tick(client);
		} catch (Exception ex) {
			finish(client, false, null, "Task error: " + ex.getMessage());
			return;
		}

		if (done) {
			if (task.succeeded()) {
				finish(client, true, task.buildResult(), null);
			} else {
				finish(client, false, task.buildResult(), task.errorMessage());
			}
		}
	}

	public JsonObject cancel(Minecraft client, String reason) {
		JsonObject info = new JsonObject();
		PilotTask task = activeTask;
		info.addProperty("cancelled", task != null);
		if (task != null) {
			info.addProperty("task", task.name());
			info.addProperty("reason", reason);
			finish(client, false, null, reason);
		} else {
			MovementController.releaseAllKeys(client);
		}
		return info;
	}

	private void finish(Minecraft client, boolean success, JsonObject payload, String error) {
		PilotTask task = activeTask;
		WebSocket conn = activeConnection;
		String reqId = activeRequestId;

		activeTask = null;
		activeConnection = null;
		activeRequestId = null;

		if (task != null) {
			try {
				task.onCancel(client);
			} catch (Exception ignored) {}
		}

		MovementController.releaseAllKeys(client);
		if (client != null && client.gameMode != null) {
			client.gameMode.stopDestroyBlock();
		}

		if (conn != null && conn.isOpen() && reqId != null) {
			callback.complete(conn, reqId, success, payload, error);
		}
	}
}
