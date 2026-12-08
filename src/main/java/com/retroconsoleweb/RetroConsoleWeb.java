package com.retroconsoleweb;

import me.friwi.jcefmaven.CefAppBuilder;
import net.minecraft.client.Minecraft;
import org.cef.CefApp;
import org.cef.CefClient;
import org.cef.browser.CefBrowser;
import org.cef.browser.CefFrame;
import org.cef.browser.CefMessageRouter;
import org.cef.callback.CefQueryCallback;
import org.cef.browser.MinecraftOffscreenBrowser;
import org.cef.handler.CefLifeSpanHandlerAdapter;
import org.cef.handler.CefLoadHandlerAdapter;
import org.cef.handler.CefMessageRouterHandlerAdapter;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;

public final class RetroConsoleWeb {
    private static CompletableFuture<CefClient> runtime;

    private RetroConsoleWeb() {}

    public static synchronized void shutdown() {
        if (runtime != null && runtime.isDone() && !runtime.isCompletedExceptionally()) {
            CefApp.getInstance().dispose();
        }
    }

    static synchronized CompletableFuture<CefClient> runtime() {
        if (runtime == null) runtime = CompletableFuture.supplyAsync(RetroConsoleWeb::start);
        return runtime;
    }

    private static CefClient start() {
        try {
            Path folder = Minecraft.getInstance().gameDirectory.toPath().toAbsolutePath().normalize().resolve("retroconsole-web");
            var builder = new CefAppBuilder();
            builder.setInstallDir(folder.resolve("jcef-152.0.6").toFile());
            var settings = builder.getCefSettings();
            settings.windowless_rendering_enabled = true;
            settings.background_color = settings.new ColorType(0, 0, 0, 0);
            builder.addJcefArgs("--disable-lcd-text");
            builder.getCefSettings().cache_path = folder.resolve("profile").toString();
            builder.getCefSettings().root_cache_path = folder.resolve("profile").toString();
            var client = builder.build().createClient();
            client.addLifeSpanHandler(new CefLifeSpanHandlerAdapter() {
                @Override
                public void onAfterCreated(CefBrowser browser) {
                    browser.setWindowlessFrameRate(30);
                }
            });
            client.addLoadHandler(new CefLoadHandlerAdapter() {
                @Override
                public void onLoadEnd(CefBrowser browser, CefFrame frame, int status) {
                    if (frame.isMain() && browser instanceof MinecraftOffscreenBrowser offscreen) {
                        offscreen.documentReady();
                    }
                }
            });
            var config = new CefMessageRouter.CefMessageRouterConfig("retroConsoleQuery", "retroConsoleCancel");
            client.addMessageRouter(CefMessageRouter.create(config, new CefMessageRouterHandlerAdapter() {
                @Override
                public boolean onQuery(CefBrowser browser, CefFrame frame, long id, String request,
                                       boolean persistent, CefQueryCallback callback) {
                    if (persistent || !(browser instanceof MinecraftOffscreenBrowser offscreen)) return false;
                    var answer = offscreen.handleLocalMessage(frame, request);
                    if (answer == null) return false;
                    answer.whenComplete((response, failure) -> {
                        if (failure == null) callback.success(response);
                        else callback.failure(1, "Phone operation failed");
                    });
                    return true;
                }
            }));
            return client;
        } catch (Exception | LinkageError error) {
            throw new IllegalStateException("Could not start Chromium", error);
        }
    }
}
