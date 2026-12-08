package com.retroconsoleweb.fabric;

import com.retroconsoleweb.RetroConsoleWeb;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;

public final class RetroConsoleWebFabric implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        ClientLifecycleEvents.CLIENT_STOPPING.register(minecraft -> RetroConsoleWeb.shutdown());
    }
}
