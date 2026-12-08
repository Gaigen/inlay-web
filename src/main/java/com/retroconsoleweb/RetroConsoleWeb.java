package com.retroconsoleweb;

import me.friwi.jcefmaven.CefAppBuilder;
import net.minecraft.client.Minecraft;
import org.cef.CefApp;
import org.cef.CefClient;
import org.cef.browser.CefBrowser;
import org.cef.browser.CefFrame;
import org.cef.browser.CefMessageRouter;
import org.cef.browser.MinecraftOffscreenBrowser;
import org.cef.callback.CefBeforeDownloadCallback;
import org.cef.callback.CefDownloadItem;
import org.cef.callback.CefQueryCallback;
import org.cef.handler.CefDisplayHandlerAdapter;
import org.cef.handler.CefDownloadHandlerAdapter;
import org.cef.handler.CefLifeSpanHandlerAdapter;
import org.cef.handler.CefLoadHandlerAdapter;
import org.cef.handler.CefMessageRouterHandlerAdapter;
import org.cef.handler.CefRequestHandlerAdapter;
import org.cef.network.CefRequest;

import java.nio.file.Files;
import java.util.concurrent.CompletableFuture;

public final class RetroConsoleWeb {
    private static CompletableFuture<Clients> runtime;

    private RetroConsoleWeb() {}

    public static synchronized void shutdown() {
        if (runtime != null) {
            runtime.thenAccept(ignored -> CefApp.getInstance().dispose());
        }
    }

    static synchronized CompletableFuture<CefClient> runtime(boolean local) {
        if (runtime == null) runtime = CompletableFuture.supplyAsync(RetroConsoleWeb::start);
        return runtime.thenApply(clients -> local ? clients.local : clients.web);
    }

    private static Clients start() {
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
            settings.cache_path = folder.resolve("profile").toString();
            settings.root_cache_path = settings.cache_path;
            var app = builder.build();
            var local = app.createClient();
            var web = app.createClient();
            configure(local, true);
            configure(web, false);
            addLocalBridge(local);
            return new Clients(local, web);
        } catch (Exception | LinkageError error) {
            throw new IllegalStateException("Could not start Chromium", error);
        }
    }

    private static void configure(CefClient client, boolean local) {
        client.addLifeSpanHandler(new CefLifeSpanHandlerAdapter() {
            @Override
            public void onAfterCreated(CefBrowser browser) {
                browser.setWindowlessFrameRate(30);
            }

            @Override
            public boolean onBeforePopup(CefBrowser browser, CefFrame frame, String url, String frameName) {
                return true;
            }
        });
        client.addRequestHandler(new CefRequestHandlerAdapter() {
            @Override
            public boolean onBeforeBrowse(CefBrowser browser, CefFrame frame, CefRequest request,
                                          boolean userGesture, boolean redirect) {
                if (!(browser instanceof MinecraftOffscreenBrowser offscreen)) return true;
                String url = request.getURL();
                if (local) return frame.isMain() && !offscreen.isLocalPage(url);
                if (frame.isMain()) return !BrowserSurface.isWebAddress(url) && !"about:blank".equals(url);
                return url.regionMatches(true, 0, "file:", 0, 5);
            }
        });
        if (!local) {
            client.addDisplayHandler(new CefDisplayHandlerAdapter() {
                @Override
                public void onFullscreenModeChange(CefBrowser browser, boolean fullscreen) {
                    if (browser instanceof MinecraftOffscreenBrowser surface) surface.setFullscreen(fullscreen);
                }
            });
            client.addDownloadHandler(new CefDownloadHandlerAdapter() {
                @Override
                public boolean onBeforeDownload(CefBrowser browser, CefDownloadItem item, String name,
                                                CefBeforeDownloadCallback callback) {
                    return true;
                }
            });
        }
        client.addLoadHandler(new CefLoadHandlerAdapter() {
            @Override
            public void onLoadStart(CefBrowser browser, CefFrame frame, CefRequest.TransitionType transition) {
                if (!local && frame.isMain() && browser instanceof MinecraftOffscreenBrowser offscreen) {
                    String url = frame.getURL();
                    if (BrowserSurface.isWebAddress(url) || "about:blank".equals(url)) offscreen.updateLoad(url, true, false);
                }
            }

            @Override
            public void onLoadEnd(CefBrowser browser, CefFrame frame, int status) {
                if (!frame.isMain() || !(browser instanceof MinecraftOffscreenBrowser offscreen)) return;
                String url = frame.getURL();
                if (local && offscreen.isLocalPage(url)) offscreen.documentReady();
                if (!local && BrowserSurface.isWebAddress(url)) {
                    var previous = offscreen.loadState();
                    boolean error = status >= 400 || status == 0 && previous.error() && url.equals(previous.url());
                    offscreen.updateLoad(url, false, error);
                }
                if (!local && "about:blank".equals(url)) offscreen.updateLoad(url, false, false);
            }

            @Override
            public void onLoadError(CefBrowser browser, CefFrame frame, ErrorCode errorCode,
                                    String errorText, String failedUrl) {
                if (!local && frame.isMain() && errorCode != ErrorCode.ERR_ABORTED
                        && browser instanceof MinecraftOffscreenBrowser offscreen) {
                    offscreen.updateLoad(failedUrl, false, true);
                }
            }
        });
    }

    private static void addLocalBridge(CefClient client) {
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
    }

    private record Clients(CefClient local, CefClient web) {}
}
