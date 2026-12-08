package com.retroconsoleweb;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.ResourceLocation;
import org.cef.browser.MinecraftOffscreenBrowser;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL12C;
import org.lwjgl.opengl.GL30C;
import org.slf4j.LoggerFactory;

import java.awt.event.InputEvent;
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
    private final int pixelWidth;
    private final int pixelHeight;
    private final byte[] latestPixels;
    private final ByteBuffer uploadBuffer;
    private final DynamicTexture texture;
    private MinecraftOffscreenBrowser browser;
    private volatile boolean closed;
    private boolean framePending;
    private boolean sizeReported;
    private boolean hasFrame;
    private boolean mipmapsDirty;
    private boolean worldFiltering;
    private boolean failed;

    private BrowserSurface(Path page, int width, int height, int deviceScale,
                           Function<String, CompletionStage<String>> messages) {
        this.localUrl = page.toUri().toASCIIString();
        this.deviceScale = deviceScale;
        this.pixelWidth = width * deviceScale;
        this.pixelHeight = height * deviceScale;
        this.latestPixels = new byte[pixelWidth * pixelHeight * 4];
        this.uploadBuffer = ByteBuffer.allocateDirect(latestPixels.length);
        this.texture = new DynamicTexture(pixelWidth, pixelHeight, false);
        Minecraft.getInstance().getTextureManager().register(textureId, texture);
        texture.setFilter(true, false);

        RetroConsoleWeb.runtime().whenComplete((client, failure) -> Minecraft.getInstance().execute(() -> {
            if (closed) return;
            if (failure != null) {
                fail(failure);
                return;
            }

            try {
                browser = new MinecraftOffscreenBrowser(client, localUrl, width, height, deviceScale, messages);
                browser.addOnPaintListener(event -> {
                    var pixels = event.getRenderedFrame().duplicate();
                    if (closed) return;
                    if (event.getWidth() != pixelWidth || event.getHeight() != pixelHeight
                            || pixels.remaining() != latestPixels.length) {
                        if (!sizeReported) {
                            LoggerFactory.getLogger("retroconsole-web").warn("Chromium produced {}x{}, expected {}x{}",
                                    event.getWidth(), event.getHeight(), pixelWidth, pixelHeight);
                            sizeReported = true;
                        }
                        return;
                    }
                    synchronized (latestPixels) {
                        pixels.get(latestPixels);
                        framePending = true;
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
        return new BrowserSurface(page.toAbsolutePath().normalize(), width, height, deviceScale, messages);
    }

    public boolean ready() {
        return hasFrame;
    }

    public boolean failed() {
        return failed;
    }

    private void fail(Throwable problem) {
        failed = true;
        LoggerFactory.getLogger("retroconsole-web").error("Could not open Chromium surface", problem);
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
                    pixelWidth, pixelHeight, pixelWidth, pixelHeight);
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
        return new TextureRegion(textureId, x * deviceScale / (float) pixelWidth, y * deviceScale / (float) pixelHeight,
                (x + width) * deviceScale / (float) pixelWidth, (y + height) * deviceScale / (float) pixelHeight);
    }

    public record TextureRegion(ResourceLocation texture, float u0, float v0, float u1, float v1) {}

    public void updateTexture() {
        synchronized (latestPixels) {
            if (!framePending || closed) return;
            uploadBuffer.clear();
            uploadBuffer.put(latestPixels);
            uploadBuffer.flip();
            framePending = false;
        }
        RenderSystem.bindTextureForSetup(texture.getId());
        RenderSystem.pixelStore(GL11C.GL_UNPACK_ROW_LENGTH, 0);
        RenderSystem.pixelStore(GL11C.GL_UNPACK_SKIP_ROWS, 0);
        RenderSystem.pixelStore(GL11C.GL_UNPACK_SKIP_PIXELS, 0);
        RenderSystem.pixelStore(GL11C.GL_UNPACK_ALIGNMENT, 4);
        GL11C.glTexSubImage2D(GL11C.GL_TEXTURE_2D, 0, 0, 0, pixelWidth, pixelHeight,
                GL12C.GL_BGRA, GL11C.GL_UNSIGNED_BYTE, uploadBuffer);
        hasFrame = true;
        mipmapsDirty = true;
    }

    public void sendLocalEvent(String type, com.google.gson.JsonElement data) {
        if (browser == null || !hasFrame || !localUrl.equals(browser.getURL())) return;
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
            browser.close(true);
            browser = null;
        }
        Minecraft.getInstance().getTextureManager().release(textureId);
    }
}
