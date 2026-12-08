package com.retroconsoleweb;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.ResourceLocation;
import org.cef.browser.CefRequestContext;
import org.cef.browser.MinecraftOffscreenBrowser;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL12C;
import org.lwjgl.opengl.GL30C;
import org.slf4j.LoggerFactory;

import java.awt.event.InputEvent;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/** A client-owned browser whose latest frame can be drawn wherever Minecraft accepts a texture. */
public final class BrowserSurface implements AutoCloseable {
    private static final AtomicInteger NEXT_TEXTURE = new AtomicInteger();

    private final ResourceLocation textureId = ResourceLocation.fromNamespaceAndPath(
            "retroconsole_web", "page/" + NEXT_TEXTURE.incrementAndGet());
    private final String localUrl;
    private final int deviceScale;
    private volatile ImageBuffer image;
    private DynamicTexture texture;
    private MinecraftOffscreenBrowser browser;
    private volatile boolean closed;
    private boolean hasFrame;
    private boolean mipmapsDirty;
    private boolean worldFiltering;
    private boolean failed;
    private String pendingUrl = "about:blank";

    private BrowserSurface(String localUrl, int width, int height, int deviceScale,
                           Function<String, CompletionStage<String>> messages) {
        this.localUrl = localUrl;
        this.deviceScale = deviceScale;
        allocateImage(width, height);

        RetroConsoleWeb.runtime(localUrl != null).whenComplete((client, failure) -> Minecraft.getInstance().execute(() -> {
            if (closed) return;
            if (failure != null) {
                fail(failure);
                return;
            }

            try {
                var current = image;
                var context = localUrl == null ? CefRequestContext.createContext(null) : null;
                browser = new MinecraftOffscreenBrowser(client, localUrl == null ? pendingUrl : localUrl,
                        current.width / deviceScale, current.height / deviceScale, deviceScale, messages, context);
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
        return new BrowserSurface(page.toAbsolutePath().normalize().toUri().toASCIIString(), width, height, deviceScale, messages);
    }

    /** Opens a session-only web page with its own Chromium request context and no Java message bridge. */
    public static BrowserSurface openWeb(int width, int height) {
        return new BrowserSurface(null, width, height, 1, null);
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
        if (browser != null) browser.loadURL(url);
        return true;
    }

    public WebState webState() {
        if (browser == null) return new WebState(pendingUrl, !failed && !closed, failed, false, false);
        var load = browser.loadState();
        return new WebState(load.url(), load.loading(), load.error(), browser.canGoBack(), browser.canGoForward());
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

    public void resizeWeb(int width, int height) {
        if (localUrl != null || closed || image.width == width && image.height == height) return;
        allocateImage(width, height);
        if (browser != null) browser.resizeViewport(width, height);
    }

    private void allocateImage(int width, int height) {
        if (width <= 0 || height <= 0 || width > 2048 / deviceScale || height > 2048 / deviceScale) {
            throw new IllegalArgumentException("Invalid browser viewport");
        }
        image = new ImageBuffer(width * deviceScale, height * deviceScale);
        texture = new DynamicTexture(image.width, image.height, false);
        Minecraft.getInstance().getTextureManager().register(textureId, texture);
        texture.setFilter(true, false);
        hasFrame = false;
        mipmapsDirty = false;
        worldFiltering = false;
    }

    public record WebState(String url, boolean loading, boolean error, boolean canGoBack, boolean canGoForward) {}

    public boolean ready() {
        return hasFrame;
    }

    public boolean failed() {
        return failed;
    }

    private void fail(Throwable problem) {
        failed = true;
        LoggerFactory.getLogger("inlay-web").error("Could not open Chromium surface", problem);
    }

    public void draw(GuiGraphics graphics, int x, int y, int targetWidth, int targetHeight) {
        updateTexture();
        if (!hasFrame) return;

        if (worldFiltering) {
            texture.setFilter(true, false);
            worldFiltering = false;
        }
        graphics.flush();
        RenderSystem.enableBlend();
        // Chromium has already multiplied the color channels by alpha.
        RenderSystem.blendFuncSeparate(GL11C.GL_ONE, GL11C.GL_ONE_MINUS_SRC_ALPHA,
                GL11C.GL_ONE, GL11C.GL_ONE_MINUS_SRC_ALPHA);
        try {
            graphics.blit(textureId, x, y, targetWidth, targetHeight, 0, 0,
                    image.width, image.height, image.width, image.height);
        } finally {
            RenderSystem.defaultBlendFunc();
            RenderSystem.disableBlend();
        }
    }

    /** Returns the current opaque page region for use on an in-world surface. */
    public TextureRegion textureRegion(int x, int y, int width, int height) {
        updateTexture();
        if (closed || !hasFrame) return null;
        if (mipmapsDirty) {
            RenderSystem.bindTextureForSetup(texture.getId());
            // Three levels cover the reduced in-world screen without mipmapping the full-size UI.
            GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL12C.GL_TEXTURE_MAX_LEVEL, 3);
            GL30C.glGenerateMipmap(GL11C.GL_TEXTURE_2D);
            mipmapsDirty = false;
        }
        if (!worldFiltering) {
            texture.setFilter(true, true);
            worldFiltering = true;
        }
        return new TextureRegion(textureId, x * deviceScale / (float) image.width, y * deviceScale / (float) image.height,
                (x + width) * deviceScale / (float) image.width, (y + height) * deviceScale / (float) image.height);
    }

    public record TextureRegion(ResourceLocation texture, float u0, float v0, float u1, float v1) {}

    public void updateTexture() {
        var current = image;
        synchronized (current) {
            if (!current.pending || closed) return;
            current.upload.clear();
            current.upload.put(current.pixels);
            current.upload.flip();
            current.pending = false;
        }
        RenderSystem.bindTextureForSetup(texture.getId());
        RenderSystem.pixelStore(GL11C.GL_UNPACK_ROW_LENGTH, 0);
        RenderSystem.pixelStore(GL11C.GL_UNPACK_SKIP_ROWS, 0);
        RenderSystem.pixelStore(GL11C.GL_UNPACK_SKIP_PIXELS, 0);
        RenderSystem.pixelStore(GL11C.GL_UNPACK_ALIGNMENT, 4);
        GL11C.glTexSubImage2D(GL11C.GL_TEXTURE_2D, 0, 0, 0, current.width, current.height,
                GL12C.GL_BGRA, GL11C.GL_UNSIGNED_BYTE, current.upload);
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

    public void mouse(int action, int x, int y, int button, int modifiers) {
        if (browser != null && hasFrame) browser.mouse(action, x, y, button, modifiers);
    }

    public void wheel(int x, int y, int steps) {
        if (browser != null && hasFrame) browser.wheel(x, y, steps);
    }

    public void key(int action, int code, char character, int modifiers) {
        if (browser != null && hasFrame) browser.key(action, code, character, modifiers);
    }

    /** Sends navigation keys whose GLFW events have no AWT scan code on Windows. */
    public void navigationKey(String name, int virtualKey, int modifiers, boolean pressed) {
        if (browser == null || !hasFrame) return;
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
        if (browser != null) {
            browser.closeSurface();
            browser = null;
        }
        Minecraft.getInstance().getTextureManager().release(textureId);
    }

    private static final class ImageBuffer {
        private final int width;
        private final int height;
        private final byte[] pixels;
        private final ByteBuffer upload;
        private boolean pending;

        ImageBuffer(int width, int height) {
            this.width = width;
            this.height = height;
            pixels = new byte[width * height * 4];
            upload = ByteBuffer.allocateDirect(pixels.length);
        }
    }
}
