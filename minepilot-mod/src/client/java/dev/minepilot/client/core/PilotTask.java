package dev.minepilot.client.core;

import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;

public interface PilotTask {
	String name();

	String describeProgress();

	/**
	 * Called once per client tick on the main thread.
	 * Return true when finished (success or failure).
	 */
	boolean tick(Minecraft client);

	boolean succeeded();

	JsonObject buildResult();

	String errorMessage();

	void onCancel(Minecraft client);
}
