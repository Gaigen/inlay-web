package com.retroconsoleweb;

import me.friwi.jcefmaven.CefAppBuilder;
import me.friwi.jcefmaven.MavenCefAppHandlerAdapter;
import net.minecraft.client.Minecraft;
import org.cef.CefApp;
import org.cef.CefClient;
import org.cef.browser.CefBrowser;
import org.cef.browser.CefFrame;
import org.cef.browser.CefMessageRouter;
import org.cef.browser.MinecraftOffscreenBrowser;
import org.cef.callback.CefAuthCallback;
import org.cef.callback.CefBeforeDownloadCallback;
import org.cef.callback.CefCallback;
import org.cef.callback.CefDownloadItem;
import org.cef.callback.CefQueryCallback;
import org.cef.callback.CefResourceReadCallback;
import org.cef.handler.CefDisplayHandlerAdapter;
import org.cef.handler.CefDownloadHandlerAdapter;
import org.cef.handler.CefLifeSpanHandlerAdapter;
import org.cef.handler.CefLoadHandlerAdapter;
import org.cef.handler.CefMessageRouterHandlerAdapter;
import org.cef.handler.CefRequestHandlerAdapter;
import org.cef.handler.CefResourceHandler;
import org.cef.handler.CefResourceHandlerAdapter;
import org.cef.handler.CefResourceRequestHandler;
import org.cef.handler.CefResourceRequestHandlerAdapter;
import org.cef.misc.BoolRef;
import org.cef.misc.IntRef;
import org.cef.misc.StringRef;
import org.cef.network.CefRequest;
import org.cef.network.CefResponse;
import org.slf4j.LoggerFactory;

import java.awt.EventQueue;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class RetroConsoleWeb {
    private static final String DEFAULT_RUNTIME = "jcef-152.0.6";
    private static final String RUNTIME_OVERRIDE = "inlay.web.runtime.path";
    private static final org.slf4j.Logger LOGGER = LoggerFactory.getLogger("inlay-web");
    private static final List<String> WINDOWS_RUNTIME_FILES = List.of(
            "jcef.dll", "libcef.dll", "jcef_helper.exe", "icudtl.dat", "resources.pak", "locales/en-US.pak");
    // JCEF suppresses windowless popups before the Java lifespan handler sees them.
    private static final String SAME_TAB_LINKS = """
            (() => {
                document.addEventListener('click', event => {
                    if (!event.isTrusted || event.button !== 0 || event.ctrlKey || event.metaKey ||
                            event.shiftKey || event.altKey || event.defaultPrevented) return;
                    const link = event.composedPath().find(node =>
                        node instanceof HTMLAnchorElement && node.hasAttribute('href'));
                    if (!link || link.protocol !== 'https:' || link.username || link.password ||
                            link.hasAttribute('download')) return;
                    const target = link.getAttribute('target');
                    const effectiveTarget = target ?? document.querySelector('base[target]')?.target;
                    if (effectiveTarget?.toLowerCase() !== '_blank') return;
                    link.target = '_self';
                    setTimeout(() => {
                        if (link.target !== '_self') return;
                        if (target === null) link.removeAttribute('target');
                        else link.target = target;
                    }, 0);
                }, true);
            })();
            """;
    private static CompletableFuture<Clients> runtime;
    private static volatile boolean shuttingDown;

    private RetroConsoleWeb() {}

    public static void shutdown() {
        CompletableFuture<Clients> current;
        synchronized (RetroConsoleWeb.class) {
            if (shuttingDown) return;
            shuttingDown = true;
            current = runtime;
        }
        if (current == null) return;

        // Calling dispose on CEF's UI thread can close browsers inline while JCEF iterates its client list.
        var finished = current.thenComposeAsync(clients -> {
            clients.app.dispose();
            return clients.terminated;
        });
        // CEF closes its browsers and message loop asynchronously on the AWT thread.
        if (EventQueue.isDispatchThread()) return;
        try {
            finished.get(8, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException problem) {
            LOGGER.warn("Chromium did not finish shutting down", problem);
        }
    }

    static boolean isShuttingDown() {
        return shuttingDown;
    }

    static synchronized CompletableFuture<CefClient> runtime(boolean local) {
        if (shuttingDown) {
            return CompletableFuture.failedFuture(new IllegalStateException("Chromium is shutting down"));
        }
        if (runtime == null) {
            if (ChromiumRuntime.needsPreparation()) {
                return CompletableFuture.failedFuture(new IllegalStateException("Chromium setup requires confirmation"));
            }
            runtime = CompletableFuture.supplyAsync(RetroConsoleWeb::start);
        }
        return runtime.thenApply(clients -> local ? clients.local : clients.web);
    }

    private static Clients start() {
        try {
            var gameDirectory = Minecraft.getInstance().gameDirectory.toPath().toAbsolutePath().normalize();
            var installFolder = gameDirectory.resolve("inlay-web");
            var installedRuntime = installFolder.resolve("runtime");
            var previous = gameDirectory.resolve("retroconsole-web");
            var folder = installFolder;
            if (Files.exists(previous)
                    && Files.notExists(installFolder.resolve("profile"))
                    && Files.notExists(installFolder.resolve("profile-custom-runtime"))
                    && Files.notExists(installFolder.resolve(DEFAULT_RUNTIME))) {
                // Creating only a runtime folder or cache should not move an existing Chromium profile.
                folder = previous;
            }
            var builder = new CefAppBuilder();
            var terminated = new CompletableFuture<Void>();
            builder.setAppHandler(new MavenCefAppHandlerAdapter() {
                @Override
                public void stateHasChanged(CefApp.CefAppState state) {
                    if (state == CefApp.CefAppState.TERMINATED) terminated.complete(null);
                }
            });
            Path customRuntime = runtimeDirectory(installedRuntime, installFolder.resolve("runtime-bundled"));
            Path profile = folder.resolve("profile");
            if (customRuntime == null) {
                builder.setInstallDir(folder.resolve(DEFAULT_RUNTIME).toFile());
            } else {
                builder.setInstallDir(customRuntime.toFile());
                builder.setSkipInstallation(true);
                profile = folder.resolve("profile-custom-runtime");
            }
            var settings = builder.getCefSettings();
            settings.windowless_rendering_enabled = true;
            settings.background_color = settings.new ColorType(0, 0, 0, 0);
            // Off-screen clients cannot host Chrome's modal HTTP login prompt.
            // Route HTTP auth to the request handler so the surface owner can present it.
            builder.addJcefArgs("--disable-lcd-text", "--disable-chrome-login-prompt");
            settings.cache_path = profile.toString();
            settings.root_cache_path = settings.cache_path;
            var app = builder.build();
            var local = app.createClient();
            var web = app.createClient();
            configure(local, true);
            configure(web, false);
            addLocalBridge(local);
            return new Clients(app, local, web, terminated);
        } catch (Exception | LinkageError error) {
            throw new IllegalStateException("Could not start Chromium", error);
        }
    }

    static boolean hasRuntimeOverride() {
        return System.getProperty(RUNTIME_OVERRIDE) != null;
    }

    private static Path runtimeDirectory(Path installedRuntime, Path bundledCache) throws IOException {
        String override = System.getProperty(RUNTIME_OVERRIDE);
        if (override != null) {
            var directory = Path.of(override);
            if (!directory.isAbsolute() || !Files.isDirectory(directory)) {
                throw new IllegalArgumentException(RUNTIME_OVERRIDE + " must point to an existing absolute directory");
            }
            return directory;
        }
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String architecture = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        if (!os.startsWith("windows") || !("amd64".equals(architecture) || "x86_64".equals(architecture))) {
            return null;
        }
        if (Files.exists(installedRuntime)) {
            var missing = missingWindowsRuntimeFiles(installedRuntime);
            if (missing.isEmpty()) {
                LOGGER.info("Using the compatible Chromium runtime installed in the Minecraft profile");
                return installedRuntime;
            }
            LOGGER.warn("Inlay Web runtime folder is incomplete. Missing {}.", missing);
        }
        var managed = ChromiumRuntime.installedPath();
        if (managed != null) {
            LOGGER.info("Using the Chromium runtime downloaded by Inlay Web");
            return managed;
        }
        var bundled = BundledWindowsRuntime.install(bundledCache);
        if (bundled != null) {
            LOGGER.info("Using the Chromium runtime packaged with Inlay Web");
        }
        return bundled;
    }

    static List<String> missingWindowsRuntimeFiles(Path directory) {
        return WINDOWS_RUNTIME_FILES.stream()
                .filter(name -> !Files.isRegularFile(directory.resolve(name)))
                .toList();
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
                if (local) {
                    if (frame.isMain()) return !offscreen.isLocalPage(url);
                    return offscreen.localDocument() != null && url.regionMatches(true, 0, "file:", 0, 5);
                }
                if (frame.isMain()) {
                    if (!BrowserSurface.isWebAddress(url) && !"about:blank".equals(url)) return true;
                    offscreen.beginNavigation(url);
                    return false;
                }
                return url.regionMatches(true, 0, "file:", 0, 5);
            }

            @Override
            public CefResourceRequestHandler getResourceRequestHandler(CefBrowser browser, CefFrame frame,
                                                                        CefRequest request, boolean navigation,
                                                                        boolean download, String initiator,
                                                                        BoolRef disableDefaultHandling) {
                if (!local || !navigation || download || frame == null || !frame.isMain()
                        || !(browser instanceof MinecraftOffscreenBrowser offscreen)
                        || !offscreen.isLocalPage(request.getURL())) return null;
                var document = offscreen.localDocument();
                if (document == null) return null;
                return new CefResourceRequestHandlerAdapter() {
                    @Override
                    public CefResourceHandler getResourceHandler(CefBrowser owner, CefFrame documentFrame, CefRequest resource) {
                        return new DocumentResource(document);
                    }
                };
            }

            @Override
            public boolean getAuthCredentials(CefBrowser browser, String originUrl, boolean isProxy,
                                              String host, int port, String realm, String scheme, CefAuthCallback callback) {
                return !local && !isProxy && browser instanceof MinecraftOffscreenBrowser offscreen
                        && offscreen.requestHttpAuth(originUrl, callback);
            }
        });
        if (!local) {
            client.addDisplayHandler(new CefDisplayHandlerAdapter() {
                @Override
                public void onTitleChange(CefBrowser browser, String title) {
                    if (browser instanceof MinecraftOffscreenBrowser surface) surface.setPageTitle(title);
                }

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
                    if (BrowserSurface.isWebAddress(url)) {
                        frame.executeJavaScript(SAME_TAB_LINKS, url, 0);
                        offscreen.updateLoad(url, true, false);
                    } else if ("about:blank".equals(url)) {
                        offscreen.updateLoad(url, true, false);
                    }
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
                    if (!error) offscreen.applyWebZoom();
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

    private record Clients(CefApp app, CefClient local, CefClient web, CompletableFuture<Void> terminated) {}

    private static final class DocumentResource extends CefResourceHandlerAdapter {
        private final byte[] document;
        private int offset;

        private DocumentResource(byte[] document) { this.document = document; }

        @Override
        public boolean open(CefRequest request, BoolRef handleRequest, CefCallback callback) {
            handleRequest.set(true);
            return true;
        }

        @Override
        public void getResponseHeaders(CefResponse response, IntRef length, StringRef redirect) {
            response.setStatus(200);
            response.setMimeType("text/html");
            response.setHeaderByName("Content-Type", "text/html; charset=utf-8", true);
            response.setHeaderByName("Referrer-Policy", "strict-origin-when-cross-origin", true);
            response.setHeaderByName("Cache-Control", "no-store", true);
            length.set(document.length);
        }

        @Override
        public boolean read(byte[] destination, int requested, IntRef read, CefResourceReadCallback callback) {
            int count = Math.min(requested, document.length - offset);
            System.arraycopy(document, offset, destination, 0, count);
            offset += count;
            read.set(count);
            return count > 0;
        }
    }
}
