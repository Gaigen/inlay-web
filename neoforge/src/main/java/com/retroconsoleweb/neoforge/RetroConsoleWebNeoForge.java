package com.retroconsoleweb.neoforge;

import com.retroconsoleweb.RetroConsoleWeb;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.GameShuttingDownEvent;

@Mod(value = "retroconsole_web", dist = Dist.CLIENT)
public final class RetroConsoleWebNeoForge {
    public RetroConsoleWebNeoForge() {
        NeoForge.EVENT_BUS.addListener((GameShuttingDownEvent ignored) -> RetroConsoleWeb.shutdown());
    }
}
