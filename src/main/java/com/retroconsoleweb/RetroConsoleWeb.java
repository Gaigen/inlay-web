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
import org.cef.handler.CefRequestHandlerAdapter;
import org.cef.network.CefRequest;

import java.nio.file.Files;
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
            var gameDirectory = Minecraft.getInstance().gameDirectory.toPath().toAbsolutePath().normalize();
            var folder = gameDirectory.resolve("inlay-web");
            var previous = gameDirectory.resolve("retroconsole-web");
            if (Files.notExists(folder) && Files.exists(previous)) folder = previous;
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

                @Override
                public boolean onBeforePopup(CefBrowser browser, CefFrame frame, String url, String frameName) {
                    return browser instanceof MinecraftOffscreenBrowser;
                }
            });
            client.addRequestHandler(new CefRequestHandlerAdapter() {
                @Override
                public boolean onBeforeBrowse(CefBrowser browser, CefFrame frame, CefRequest request,
                                              boolean userGesture, boolean redirect) {
                    return frame.isMain() && browser instanceof MinecraftOffscreenBrowser offscreen
                            && !offscreen.isLocalPage(request.getURL());
                }
            });
            client.addLoadHandler(new CefLoadHandlerAdapter() {
                @Override
                public void onLoadEnd(CefBrowser browser, CefFrame frame, int status) {
                    if (frame.isMain() && browser instanceof MinecraftOffscreenBrowser offscreen
                            && offscreen.isLocalPage(frame.getURL())) {
                        offscreen.documentReady();
                    }
                }
            });
            var handler = new CefMessageRouterHandlerAdapter() {
                @Override
                public boolean onQuery(CefBrowser browser, CefFrame frame, long id, String request,
                                       boolean persistent, CefQueryCallback callback) {
                    if (persistent || !(browser instanceof MinecraftOffscreenBrowser offscreen)) return false;
                    var answer = offscreen.handleLocalMessage(frame, request);
                    if (answer == null) return false;
                    answer.whenComplete((response, failure) -> {
                        if (failure == null) callback.success(response);
                        else callback.failure(1, "Local page request failed");
                    });
                    return true;
                }
            };
            client.addMessageRouter(CefMessageRouter.create(
                    new CefMessageRouter.CefMessageRouterConfig("inlayQuery", "inlayCancel"), handler));
            client.addMessageRouter(CefMessageRouter.create(
                    new CefMessageRouter.CefMessageRouterConfig("retroConsoleQuery", "retroConsoleCancel"), handler));
            return client;
        } catch (Exception | LinkageError error) {
            throw new IllegalStateException("Could not start Chromium", error);
        }
    }
}
