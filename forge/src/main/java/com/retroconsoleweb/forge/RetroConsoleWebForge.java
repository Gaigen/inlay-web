package com.retroconsoleweb.forge;

import com.retroconsoleweb.RetroConsoleWeb;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.GameShuttingDownEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent;

@Mod(RetroConsoleWebForge.ID)
public final class RetroConsoleWebForge {
    static final String ID = "retroconsole_web";

    @Mod.EventBusSubscriber(modid = ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.MOD)
    public static final class ClientSetup {
        @SubscribeEvent
        public static void register(FMLClientSetupEvent event) {
            MinecraftForge.EVENT_BUS.addListener((GameShuttingDownEvent ignored) -> RetroConsoleWeb.shutdown());
        }
    }
}
