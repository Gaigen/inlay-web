# Inlay Web

A client-side Chromium rendering library for Minecraft 1.21.1 on Fabric and NeoForge.

Inlay Web starts JCEF on demand, sends mouse and keyboard input to local HTML pages, and exposes each browser surface as a texture. Pocket Slate uses the surface for its GUI and its in-hand screen. The native binaries and Chromium profile are stored in `inlay-web/` inside a new Minecraft instance. Existing installations continue using their existing profile.

## Build and install

Use Java 21. Fabric also requires Fabric API.

```powershell
.\gradlew.bat remapJar
.\gradlew.bat -p neoforge jar
```

On Linux and macOS, use `./gradlew`. Fabric JARs are written to `build/libs/` and NeoForge JARs to `neoforge/build/libs/`. Install the matching JAR on the client alongside the mod that embeds the web UI.

## Example

The following example assumes your client has already extracted a bundled HTML page to a local `Path`. Create the surface on the Minecraft client thread when your screen opens.

```java
BrowserSurface surface = BrowserSurface.openLocal(page, 480, 270, 1, null);
```

In your screen's render method, draw the surface with Minecraft's `GuiGraphics`. Close it when the screen is removed.

```java
surface.draw(graphics, left, top, 480, 270);
```

```java
surface.close();
```

The last argument to `openLocal` is an optional asynchronous handler for messages from the local page. Use `ready()` and `failed()` to render loading and error states. For a texture in the world, call `updateTexture()` before drawing the region returned by `textureRegion()`. Convert mouse coordinates from the displayed rectangle to page coordinates before forwarding input.

See [BrowserSurface](src/main/java/com/retroconsoleweb/BrowserSurface.java) for the full API. Pocket Slate's `PhoneBrowserSession` and `PhoneBrowserScreen` show how to manage browser lifetime and forward input in a complete mod.

## Web pages

Use `BrowserSurface.openWeb(width, height)` for a single HTTPS viewport. Use `navigate`, `goBack`, `goForward`, `reload`, and `webState` to build navigation controls. Call `resizeWeb` when the viewport changes to keep the current page and back/forward history.

Each web surface uses a temporary Chromium request context. It has no local page message handler. Draw it on the owning client and close the surface when the tab ends. The shipped client cancels pop-ups and downloads.

Streaming support depends on the codecs, DRM, and requirements of each service.

If Inlay Web and Pocket Slate are sibling checkouts, Pocket Slate finds the matching JAR automatically. For a different location, pass `-PwebJar=<absolute path>` to Pocket Slate's build.
