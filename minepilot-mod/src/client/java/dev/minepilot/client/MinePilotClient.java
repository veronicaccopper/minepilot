package dev.minepilot.client;

import dev.minepilot.client.bridge.MinePilotWebSocketServer;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;

public class MinePilotClient implements ClientModInitializer {
	@Override
	public void onInitializeClient() {
		ClientLifecycleEvents.CLIENT_STARTED.register(client -> MinePilotWebSocketServer.startServer());
		ClientLifecycleEvents.CLIENT_STOPPING.register(client -> MinePilotWebSocketServer.stopServer());
		ClientTickEvents.END_CLIENT_TICK.register(MinePilotWebSocketServer::onClientTickEnd);
	}
}
