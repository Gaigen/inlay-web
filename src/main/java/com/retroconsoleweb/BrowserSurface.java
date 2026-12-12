package com.retroconsoleweb;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.TextureFormat;
import net.minecraft.util.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.resources.Identifier;
import org.cef.browser.CefRequestContext;
import org.cef.browser.MinecraftOffscreenBrowser;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL30C;
import org.slf4j.LoggerFactory;

import java.awt.event.InputEvent;
import java.awt.event.MouseEvent;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/** A client-owned browser whose latest frame can be drawn wherever Minecraft accepts a texture. */
public final class BrowserSurface implements AutoCloseable {
    private static final AtomicInteger NEXT_TEXTURE = new AtomicInteger();
    private static final int MAX_TEXTURE_EDGE = 4096;
    private static final long REPAINT_INTERVAL_MS = 120;

    private final Identifier textureId = Identifier.fromNamespaceAndPath(
            "retroconsole_web", "page/" + NEXT_TEXTURE.incrementAndGet());
    private final String localUrl;
    private volatile ImageBuffer image;
    private BrowserTexture texture;
    private int displayedWidth;
    private int displayedHeight;
    private long nextRepaint;
    private int repaintAttempts;
    private MinecraftOffscreenBrowser browser;
    private volatile boolean closed;
    private boolean hasFrame;
    private boolean mipmapsDirty;
    private boolean worldFiltering;
    private boolean failed;
    private String pendingUrl = "about:blank";

    private BrowserSurface(String localUrl, int width, int height, int deviceScale,
                           Function<String, CompletionStage<String>> messages, boolean httpAuth, byte[] document) {
        this.localUrl = localUrl;
        image = new ImageBuffer(width, height, deviceScale);

        RetroConsoleWeb.runtime(localUrl != null).whenComplete((client, failure) -> Minecraft.getInstance().execute(() -> {
            if (closed || RetroConsoleWeb.isShuttingDown()) return;
            if (failure != null) {
                fail(failure);
                return;
            }

            try {
                var current = image;
                var context = localUrl == null ? CefRequestContext.createContext(null) : null;
                browser = new MinecraftOffscreenBrowser(client, localUrl == null ? pendingUrl : localUrl,
                        current.logicalWidth, current.logicalHeight, current.scale, messages, context, httpAuth);
                if (document != null) browser.setLocalDocument(document);
                browser.addOnPaintListener(event -> {
                    var frame = image;
                    var pixels = event.getRenderedFrame().duplicate();
                    if (closed || event.getWidth() != frame.width || event.getHeight() != frame.height
                            || pixels.remaining() != frame.pixels.length) return;
                    synchronized (frame) {
                        pixels.get(frame.pixels);
                        frame.pending = true;
                    }
                });
                browser.createImmediately();
            } catch (RuntimeException | LinkageError error) {
                fail(error);
            }
        }));
    }

    public static BrowserSurface openLocal(Path page, int width, int height, int deviceScale,
                                           Function<String, CompletionStage<String>> messages) {
        return new BrowserSurface(page.toAbsolutePath().normalize().toUri().toASCIIString(), width, height, deviceScale, messages, false, null);
    }

    /**
     * Serves bundled HTML from its app's HTTPS origin in Chromium. The main document stays local,
     * while subresources use normal browser networking and referer policies.
     */
    public static BrowserSurface openDocument(String origin, String html, int width, int height, int deviceScale,
                                              Function<String, CompletionStage<String>> messages) {
        var uri = URI.create(origin);
        if (!isWebAddress(origin) || uri.getPort() != -1 || !"/".equals(uri.getRawPath())
                || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("Expected an HTTPS origin ending in '/'");
        }
        return new BrowserSurface(origin, width, height, deviceScale, messages, false, html.getBytes(StandardCharsets.UTF_8));
    }

    /** Opens a session-only web page with its own Chromium request context and no Java message bridge. */
    public static BrowserSurface openWeb(int width, int height) {
        return openWeb(width, height, false);
    }

    /** Enables HTTP authentication for a web surface whose owner can present a trusted login form. */
    public static BrowserSurface openWeb(int width, int height, boolean httpAuth) {
        return new BrowserSurface(null, width, height, 1, null, httpAuth, null);
    }

    /** A pending login challenge owned by this surface. Pass this exact object when responding. */
    public record HttpAuthChallenge(String origin) {}

    public HttpAuthChallenge httpAuthChallenge() {
        return browser == null ? null : browser.httpAuthChallenge();
    }

    public void answerHttpAuth(HttpAuthChallenge challenge, String username, String password) {
        if (browser != null) browser.answerHttpAuth(challenge, username, password);
    }

    public void cancelHttpAuth(HttpAuthChallenge challenge) {
        if (browser != null) browser.answerHttpAuth(challenge, null, null);
    }

    public static boolean isWebAddress(String url) {
        try {
            var address = URI.create(url);
            return "https".equalsIgnoreCase(address.getScheme()) && address.getHost() != null
                    && address.getRawUserInfo() == null && address.getPort() <= 65535;
        } catch (IllegalArgumentException error) {
            return false;
        }
    }

    public boolean navigate(String url) {
        if (localUrl != null || closed || failed || !isWebAddress(url)) return false;
        pendingUrl = url;
        if (browser != null) {
            browser.beginNavigation(url);
            browser.loadURL(url);
        }
        return true;
    }

    public WebState webState() {
        if (browser == null) return new WebState(pendingUrl, !failed && !closed, failed, false, false);
        var load = browser.loadState();
        return new WebState(load.url(), load.loading(), load.error(), browser.canGoBack(), browser.canGoForward());
    }

    /** The web document's display title as reported by Chromium. */
    public String pageTitle() {
        return localUrl == null && browser != null ? browser.pageTitle() : "";
    }

    /** Whether the web document has entered Chromium's fullscreen mode. */
    public boolean isFullscreen() {
        return localUrl == null && browser != null && browser.isFullscreen();
    }

    /** Leaves document fullscreen while keeping the page and its playback session open. */
    public void exitFullscreen() {
        if (isFullscreen()) {
            browser.executeJavaScript("if (document.fullscreenElement) document.exitFullscreen().catch(() => {});",
                    browser.getURL(), 0);
        }
    }

    public void goBack() {
        if (localUrl == null && browser != null && browser.canGoBack()) browser.goBack();
    }

    public void goForward() {
        if (localUrl == null && browser != null && browser.canGoForward()) browser.goForward();
    }

    public void reload() {
        if (localUrl == null && browser != null) browser.reload();
    }

    /** Changes the page scale without changing the backing texture or pointer coordinates. */
    public void setWebZoom(double factor) {
        if (!Double.isFinite(factor) || factor < 0.25 || factor > 5) {
            throw new IllegalArgumentException("Invalid web zoom factor");
        }
        if (localUrl == null && !closed && browser != null) browser.setWebZoom(factor);
    }

    public void resizeWeb(int width, int height) {
        resizeWeb(width, height, image.scale);
    }

    /** Changes the web viewport and its backing density independently. */
    public void resizeWeb(int width, int height, int deviceScale) {
        if (localUrl == null) resize(width, height, deviceScale);
    }

    /** Keeps CSS and input coordinates stable while changing the surface's raster density. */
    public void resizeScale(int deviceScale) {
        var current = image;
        resize(current.logicalWidth, current.logicalHeight, deviceScale);
    }

    /** Resizes the laid-out page and backing texture without navigating or recreating the document. */
    public void resizeViewport(int width, int height, int deviceScale) {
        resize(width, height, deviceScale);
    }

    private void resize(int width, int height, int deviceScale) {
        var current = image;
        if (closed || current.logicalWidth == width && current.logicalHeight == height && current.scale == deviceScale) return;
        image = new ImageBuffer(width, height, deviceScale);
        if (browser != null) {
            browser.resizeViewport(width, height, deviceScale);
            repaintAttempts = 6;
            nextRepaint = Util.getMillis() + REPAINT_INTERVAL_MS;
        }
    }

    private void prepareTexture(ImageBuffer frame) {
        if (texture != null && texture.getTexture().getWidth(0) == frame.width
                && texture.getTexture().getHeight(0) == frame.height) return;
        var target = new BrowserTexture(textureId, frame.width, frame.height);
        Minecraft.getInstance().getTextureManager().register(textureId, target);
        texture = target;
        worldFiltering = false;
    }

    public record WebState(String url, boolean loading, boolean error, boolean canGoBack, boolean canGoForward) {}

    /** Drops the previous texture frame and requests a repaint of the current page. */
    public void invalidateFrame() {
        var current = image;
        synchronized (current) {
            current.pending = false;
        }
        hasFrame = false;
        repaintAttempts = 6;
        nextRepaint = 0;
    }

    public boolean ready() {
        return !closed && hasFrame && texture != null;
    }

    public boolean failed() {
        return failed;
    }

    private void fail(Throwable problem) {
        failed = true;
        LoggerFactory.getLogger("inlay-web").error("Could not open Chromium surface", problem);
    }

    public void draw(GuiGraphicsExtractor graphics, int x, int y, int targetWidth, int targetHeight) {
        updateTexture();
        if (!ready()) return;

        if (worldFiltering) {
            texture.setWorldFiltering(false);
            worldFiltering = false;
        }
        graphics.blit(RenderPipelines.GUI_TEXTURED_PREMULTIPLIED_ALPHA, textureId, x, y, 0, 0,
                targetWidth, targetHeight, targetWidth, targetHeight);
    }

    /** Returns the current opaque page region for use on an in-world surface. */
    public TextureRegion textureRegion(int x, int y, int width, int height) {
        updateTexture();
        if (!ready()) return null;
        if (mipmapsDirty) {
            texture.updateMipmaps();
            mipmapsDirty = false;
        }
        if (!worldFiltering) {
            texture.setWorldFiltering(true);
            worldFiltering = true;
        }
        return new TextureRegion(textureId, x / (float) displayedWidth, y / (float) displayedHeight,
                (x + width) / (float) displayedWidth, (y + height) / (float) displayedHeight);
    }

    public record TextureRegion(Identifier texture, float u0, float v0, float u1, float v1) {}

    public void updateTexture() {
        var current = image;
        if (closed) return;
        boolean upload;
        synchronized (current) {
            upload = current.pending;
            if (upload) {
                current.convertForUpload();
                current.pending = false;
            }
        }
        if (!upload) {
            if (repaintAttempts > 0 && Util.getMillis() >= nextRepaint && browser != null) {
                browser.repaintViewport();
                repaintAttempts--;
                nextRepaint = Util.getMillis() + REPAINT_INTERVAL_MS;
            }
            return;
        }
        prepareTexture(current);
        RenderSystem.getDevice().createCommandEncoder().writeToTexture(texture.getTexture(),
                current.upload, NativeImage.Format.RGBA, 0, 0, 0, 0, current.width, current.height);
        displayedWidth = current.logicalWidth;
        displayedHeight = current.logicalHeight;
        repaintAttempts = 0;
        hasFrame = true;
        mipmapsDirty = true;
    }

    public void sendLocalEvent(String type, com.google.gson.JsonElement data) {
        if (localUrl == null || browser == null || !hasFrame || !localUrl.equals(browser.getURL())) return;
        var gson = new com.google.gson.Gson();
        browser.executeJavaScript("window.dispatchEvent(new CustomEvent(" + gson.toJson(type)
                + ", {detail:" + gson.toJson(data) + "}))", browser.getURL(), 0);
    }

    public void focus(boolean focused) {
        if (browser != null) browser.setFocus(focused);
    }

    private boolean hasCurrentViewport() {
        var current = image;
        return hasFrame && displayedWidth == current.logicalWidth && displayedHeight == current.logicalHeight;
    }

    public void mouse(int action, int x, int y, int button, int modifiers) {
        if (browser != null && (hasCurrentViewport() || action == MouseEvent.MOUSE_RELEASED)) {
            browser.mouse(action, x, y, button, modifiers);
        }
    }

    public void wheel(int x, int y, int steps) {
        if (browser != null && hasCurrentViewport()) browser.wheel(x, y, steps);
    }

    public void key(int action, int code, char character, int modifiers) {
        if (browser != null && hasCurrentViewport()) browser.key(action, code, character, modifiers);
    }

    /** Sends navigation keys whose GLFW events have no AWT scan code on Windows. */
    public void navigationKey(String name, int virtualKey, int modifiers, boolean pressed) {
        if (browser == null || !hasCurrentViewport()) return;
        var event = new JsonObject();
        boolean enter = name.equals("Enter");
        event.addProperty("type", pressed ? (enter ? "keyDown" : "rawKeyDown") : "keyUp");
        event.addProperty("key", name);
        event.addProperty("code", name);
        event.addProperty("windowsVirtualKeyCode", virtualKey);
        event.addProperty("modifiers",
                ((modifiers & InputEvent.ALT_DOWN_MASK) != 0 ? 1 : 0)
                | ((modifiers & InputEvent.CTRL_DOWN_MASK) != 0 ? 2 : 0)
                | ((modifiers & InputEvent.META_DOWN_MASK) != 0 ? 4 : 0)
                | ((modifiers & InputEvent.SHIFT_DOWN_MASK) != 0 ? 8 : 0));
        if (pressed && enter) {
            event.addProperty("text", "\r");
            event.addProperty("unmodifiedText", "\r");
        }
        var devTools = browser.getDevToolsClient();
        if (devTools != null) devTools.executeDevToolsMethod("Input.dispatchKeyEvent", event.toString());
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        hasFrame = false;
        if (browser != null) {
            browser.closeSurface();
            browser = null;
        }
        Minecraft.getInstance().getTextureManager().release(textureId);
    }

    private static final class BrowserTexture extends AbstractTexture {
        private final int mipLevels;

        private BrowserTexture(Identifier id, int width, int height) {
            var device = RenderSystem.getDevice();
            mipLevels = Math.min(4, Integer.SIZE - Integer.numberOfLeadingZeros(Math.max(width, height)));
            texture = device.createTexture(id.toString(), GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING,
                    TextureFormat.RGBA8, width, height, 1, mipLevels);
            textureView = device.createTextureView(texture);
            setWorldFiltering(false);
        }

        private void setWorldFiltering(boolean world) {
            sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR,
                    world && texture instanceof GlTexture && mipLevels > 1);
        }

        private void updateMipmaps() {
            if (mipLevels <= 1 || !(texture instanceof GlTexture gl)) return;
            int previous = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
            GlStateManager._bindTexture(gl.glId());
            try {
                GL30C.glGenerateMipmap(GL11C.GL_TEXTURE_2D);
            } finally {
                GlStateManager._bindTexture(previous);
            }
        }
    }

    private static final class ImageBuffer {
        private final int logicalWidth;
        private final int logicalHeight;
        private final int scale;
        private final int width;
        private final int height;
        private final byte[] pixels;
        private final ByteBuffer upload;
        private final IntBuffer bgra;
        private final IntBuffer rgba;
        private boolean pending;

        ImageBuffer(int logicalWidth, int logicalHeight, int scale) {
            if (scale <= 0 || logicalWidth <= 0 || logicalHeight <= 0
                    || logicalWidth > MAX_TEXTURE_EDGE / scale || logicalHeight > MAX_TEXTURE_EDGE / scale) {
                throw new IllegalArgumentException("Invalid browser viewport");
            }
            this.logicalWidth = logicalWidth;
            this.logicalHeight = logicalHeight;
            this.scale = scale;
            width = logicalWidth * scale;
            height = logicalHeight * scale;
            pixels = new byte[width * height * 4];
            upload = ByteBuffer.allocateDirect(pixels.length).order(ByteOrder.LITTLE_ENDIAN);
            bgra = ByteBuffer.wrap(pixels).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
            rgba = upload.asIntBuffer();
        }

        private void convertForUpload() {
            // Swap Chromium's blue and red bytes while preserving premultiplied alpha.
            for (int i = 0; i < rgba.capacity(); i++) {
                int pixel = bgra.get(i);
                rgba.put(i, (pixel & 0xFF00FF00) | ((pixel & 0xFF) << 16) | ((pixel >>> 16) & 0xFF));
            }
        }
    }
}
