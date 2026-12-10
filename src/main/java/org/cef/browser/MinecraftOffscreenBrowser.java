package org.cef.browser;

import com.retroconsoleweb.BrowserSurface;
import com.retroconsoleweb.BrowserSurface.HttpAuthChallenge;
import org.cef.CefBrowserSettings;
import org.cef.CefClient;
import org.cef.callback.CefAuthCallback;
import org.cef.callback.CefDragData;
import org.cef.handler.CefRenderHandler;
import org.cef.handler.CefScreenInfo;

import java.awt.Canvas;
import java.awt.Component;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.event.KeyEvent;
import java.awt.event.MouseEvent;
import java.awt.event.MouseWheelEvent;
import java.awt.image.BufferedImage;
import java.net.URI;
import java.nio.ByteBuffer;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Function;

/** Routes browser pixels to Minecraft instead of creating a second GL context. */
public final class MinecraftOffscreenBrowser extends CefBrowser_N implements CefRenderHandler {
    private volatile Viewport viewport;
    private volatile LoadState loadState;
    private volatile String pageTitle = "";
    private volatile boolean fullscreen;
    private volatile double webZoom = 1;
    private final CefRequestContext context;
    private final boolean httpAuth;
    private String navigationOrigin;
    private PendingAuth pendingAuth;
    private boolean authClosed;
    private final String localUrl;
    private volatile byte[] localDocument;
    private volatile boolean documentReady;
    private final Function<String, CompletionStage<String>> messages;
    private final Canvas inputSource = new Canvas();
    private final CopyOnWriteArrayList<Consumer<CefPaintEvent>> paintListeners = new CopyOnWriteArrayList<>();

    public MinecraftOffscreenBrowser(CefClient client, String url, int width, int height, int deviceScale,
                                       Function<String, CompletionStage<String>> messages) {
        this(client, url, width, height, deviceScale, messages, null);
    }

    public MinecraftOffscreenBrowser(CefClient client, String url, int width, int height, int deviceScale,
                                       Function<String, CompletionStage<String>> messages, CefRequestContext context) {
        this(client, url, width, height, deviceScale, messages, context, false);
    }

    public MinecraftOffscreenBrowser(CefClient client, String url, int width, int height, int deviceScale,
                                       Function<String, CompletionStage<String>> messages, CefRequestContext context,
                                       boolean httpAuth) {
        super(client, url, context, null, null, new CefBrowserSettings());
        this.httpAuth = httpAuth;
        this.context = context;
        this.localUrl = url;
        this.loadState = new LoadState(url, true, false);
        this.documentReady = context != null;
        viewport = new Viewport(width, height, deviceScale);
        this.messages = messages;
        inputSource.setSize(width, height);
    }

    @Override
    public void createImmediately() {
        createBrowser(getClient(), 0, getUrl(), true, true, null, getRequestContext());
    }

    @Override
    protected CefBrowser_N createDevToolsBrowser(CefClient client, String url, CefRequestContext context,
                                                CefBrowser_N parent, Point inspectAt) {
        throw new UnsupportedOperationException("Developer tools are unavailable in this surface");
    }

    @Override
    public Component getUIComponent() {
        return inputSource;
    }

    @Override
    public CefRenderHandler getRenderHandler() {
        return this;
    }

    @Override
    public Rectangle getViewRect(CefBrowser browser) {
        return viewport.bounds();
    }

    @Override
    public Point getScreenPoint(CefBrowser browser, Point point) {
        return new Point(point);
    }

    @Override
    public boolean getScreenInfo(CefBrowser browser, CefScreenInfo info) {
        var view = viewport;
        info.Set(view.scale(), 32, 8, false, view.bounds(), view.bounds());
        return true;
    }

    public void resizeViewport(int width, int height) {
        resizeViewport(width, height, viewport.scale());
    }

    public void resizeViewport(int width, int height, int deviceScale) {
        viewport = new Viewport(width, height, deviceScale);
        inputSource.setSize(width, height);
        repaintViewport();
    }

    public void repaintViewport() {
        var view = viewport;
        wasResized(view.width(), view.height());
        invalidate();
    }

    private record Viewport(int width, int height, int scale) {
        Rectangle bounds() { return new Rectangle(width, height); }
    }

    public void setPageTitle(String title) { pageTitle = title; }

    public String pageTitle() { return pageTitle; }

    public void setFullscreen(boolean fullscreen) {
        this.fullscreen = fullscreen;
    }

    public boolean isFullscreen() {
        return fullscreen;
    }

    public void setWebZoom(double factor) {
        if (webZoom == factor) return;
        webZoom = factor;
        applyWebZoom();
    }

    public void applyWebZoom() {
        setZoomLevel(Math.log(webZoom) / Math.log(1.2));
    }

    public void updateLoad(String url, boolean loading, boolean error) {
        loadState = new LoadState(url, loading, error);
    }

    public LoadState loadState() {
        return loadState;
    }

    public record LoadState(String url, boolean loading, boolean error) {}

    public void beginNavigation(String url) {
        if (!httpAuth) return;
        PendingAuth previous;
        synchronized (this) {
            navigationOrigin = httpsOrigin(url);
            previous = pendingAuth;
            pendingAuth = null;
        }
        if (previous != null) previous.callback().cancel();
    }

    public synchronized boolean requestHttpAuth(String url, CefAuthCallback callback) {
        if (!httpAuth || authClosed || pendingAuth != null || navigationOrigin == null
                || !navigationOrigin.equals(httpsOrigin(url))) return false;
        pendingAuth = new PendingAuth(new HttpAuthChallenge(navigationOrigin), callback);
        return true;
    }

    public synchronized HttpAuthChallenge httpAuthChallenge() {
        return pendingAuth == null ? null : pendingAuth.challenge();
    }

    public void answerHttpAuth(HttpAuthChallenge challenge, String username, String password) {
        CefAuthCallback callback;
        synchronized (this) {
            if (pendingAuth == null || pendingAuth.challenge() != challenge) return;
            callback = pendingAuth.callback();
            pendingAuth = null;
        }
        if (username == null) callback.cancel();
        else callback.Continue(username, password);
    }

    private static String httpsOrigin(String url) {
        if (!BrowserSurface.isWebAddress(url)) return null;
        URI address = URI.create(url);
        int port = address.getPort();
        return "https://" + address.getHost().toLowerCase(Locale.ROOT) + (port == -1 || port == 443 ? "" : ":" + port);
    }

    private record PendingAuth(HttpAuthChallenge challenge, CefAuthCallback callback) {}

    public void closeSurface() {
        synchronized (this) {
            authClosed = true;
        }
        beginNavigation("about:blank");
        close(true);
        if (context != null) context.dispose();
    }

    public boolean isLocalPage(String url) {
        return localUrl.equals(url);
    }

    public void setLocalDocument(byte[] document) { localDocument = document; }

    public byte[] localDocument() { return localDocument; }

    public CompletionStage<String> handleLocalMessage(CefFrame frame, String request) {
        if (messages == null || !frame.isMain() || !isLocalPage(frame.getURL())) return null;
        return messages.apply(request);
    }

    public void documentReady() {
        documentReady = true;
        invalidate();
    }

    @Override
    public void onPopupShow(CefBrowser browser, boolean show) {}

    @Override
    public void onPopupSize(CefBrowser browser, Rectangle bounds) {}

    @Override
    public void onPaint(CefBrowser browser, boolean popup, Rectangle[] dirtyRects,
                        ByteBuffer pixels, int width, int height) {
        if (popup || !documentReady) return;
        var frame = new CefPaintEvent(browser, false, dirtyRects, pixels, width, height);
        paintListeners.forEach(listener -> listener.accept(frame));
    }

    @Override
    public void addOnPaintListener(Consumer<CefPaintEvent> listener) {
        paintListeners.add(listener);
    }

    @Override
    public void setOnPaintListener(Consumer<CefPaintEvent> listener) {
        paintListeners.clear();
        addOnPaintListener(listener);
    }

    @Override
    public void removeOnPaintListener(Consumer<CefPaintEvent> listener) {
        paintListeners.remove(listener);
    }

    @Override
    public boolean onCursorChange(CefBrowser browser, int cursorType) {
        return false;
    }

    @Override
    public boolean startDragging(CefBrowser browser, CefDragData data, int allowedOperations, int x, int y) {
        return false;
    }

    @Override
    public void updateDragCursor(CefBrowser browser, int operation) {}

    @Override
    public CompletableFuture<BufferedImage> createScreenshot(boolean nativeResolution) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("Capture the Minecraft texture"));
    }

    public void mouse(int action, int x, int y, int button, int modifiers) {
        sendMouseEvent(new MouseEvent(inputSource, action, System.currentTimeMillis(),
                modifiers, x, y, 1, false, button));
    }

    public void wheel(int x, int y, int steps) {
        sendMouseWheelEvent(new MouseWheelEvent(inputSource, MouseEvent.MOUSE_WHEEL,
                System.currentTimeMillis(), 0, x, y, 0, false, MouseWheelEvent.WHEEL_UNIT_SCROLL, 3, steps));
    }

    public void key(int action, int key, char character, int modifiers) {
        sendKeyEvent(new KeyEvent(inputSource, action, System.currentTimeMillis(), modifiers, key, character));
    }
}
