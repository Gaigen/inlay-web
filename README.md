# Inlay Web

A client-side Chromium rendering library for Minecraft.

Embed a local HTML interface or an HTTPS page in a Minecraft GUI, item or block. Inlay Web starts JCEF on demand, forwards input and exposes each browser surface as a texture. Pocket Slate uses it for the expanded phone interface and the display rendered in the player's hands.

## Install

| Minecraft | Java | Loaders | Download | Source |
| --- | --- | --- | --- | --- |
| 1.20.1 | 17 | Fabric, Forge | [0.1.0-probe.24](https://github.com/Gaigen/inlay-web/releases/tag/v0.1.0-probe.24-mc1.20.1) | [mc/1.20.1](https://github.com/Gaigen/inlay-web/tree/mc/1.20.1) |
| 1.21.1 | 21 | Fabric, NeoForge | [0.1.0-probe.24](https://github.com/Gaigen/inlay-web/releases/tag/v0.1.0-probe.24) | [main](https://github.com/Gaigen/inlay-web/tree/main) |
| 26.1.2 | 25 | Fabric, NeoForge | [0.1.0-probe.24](https://github.com/Gaigen/inlay-web/releases/tag/v0.1.0-probe.24-mc26.1.2) | [mc/26.1.2](https://github.com/Gaigen/inlay-web/tree/mc/26.1.2) |

Install the matching Inlay Web JAR on the **client** alongside the mod that embeds the web UI. Fabric also requires Fabric API. Native binaries and browser profiles live in `inlay-web/` inside the Minecraft instance.

On Windows x64, an app can offer a one-time Chromium download from the [Inlay Web runtime repository](https://github.com/Gaigen/inlay-web-runtime/releases). The library checks the archive's size and SHA-256, installs it under `inlay-web/runtime-downloaded/<sha256>/` and reuses it on later launches. For long instance paths, Windows uses the shorter per-user cache at `%LOCALAPPDATA%/InlayWeb/chromium/<sha256>/`. Browser profiles still live in the instance.

## Configuration

The embedding mod controls browser surfaces. Inlay Web has no crafting recipes or in-game settings of its own. Use the JVM argument `-Dinlay.web.runtime.path=<absolute directory>` for a custom native installation. See [native runtime distribution](#native-runtime-distribution) for storage paths and build-time options.

## Build

The commands below build the 1.21.1 source on `main` with Java 21. For a port, use the matching source branch and the build instructions in its README.

```powershell
.\gradlew.bat remapJar
.\gradlew.bat -p neoforge jar
```

On Linux and macOS, use `./gradlew`. Fabric JARs are written to `build/libs/` and NeoForge JARs to `neoforge/build/libs/`.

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

Use `BrowserSurface.openDocument(origin, html, width, height, scale, messages)` to give bundled HTML a stable HTTPS app origin. Inlay Web serves the main document from memory and Chromium loads remote subresources with normal browser security and referer policies. Supply an app-specific origin ending in `/` and trusted HTML bundled with your mod. Use `resizeViewport` to change layout dimensions without restarting the document.

## Web pages

Use `BrowserSurface.openWeb(width, height)` for a single HTTPS viewport. Use `navigate`, `goBack`, `goForward`, `reload`, and `webState` to build navigation controls. Call `resizeWeb` when the viewport changes to keep the current page and back/forward history.

Each web surface uses a temporary Chromium request context. It has no local page message handler. Draw it on the owning client and close the surface when the tab ends. The client opens HTTPS links clicked in the main document in the same tab when they target a new one. Scripted popups and downloads are blocked. Use the opt-in `openWeb(width, height, true)` overload if your client can display a trusted form for HTTP authentication. Read the pending challenge with `httpAuthChallenge()` and answer or cancel that exact challenge through the surface. Challenges from a different origin and proxy challenges are declined.

Streaming support depends on the codecs, DRM, and requirements of each service. The default JCEF runtime supports WebM. MP4 streams that require H.264 and AAC need a runtime built with those codecs.

## Native runtime distribution

The published builds embed the [Windows x64 download catalog](gradle/windows-x64.properties). It pins the versioned HTTPS URL, size in bytes and SHA-256 for the ZIP containing Chromium and its notices. Other platforms use the standard JCEF startup path. To test a different catalog, pass `-PinlayWindowsRuntimeCatalog=<absolute path to properties file>` to the build. A local preview can use a pinned loopback HTTP URL.

For local testing with a bundled runtime, pass `-PinlayWindowsRuntimeDir=<absolute directory>` instead. The bundled variant extracts into `inlay-web/runtime-bundled/`.

For manual testing on Windows x64, place a complete native distribution in `inlay-web/runtime/` inside the game directory. Inlay Web checks for required files such as `jcef.dll`, `libcef.dll`, the helper, resources, and locales. For a custom directory or other platforms, pass `-Dinlay.web.runtime.path=<absolute directory>` as a Minecraft JVM argument. The explicit path takes precedence over a complete profile folder, followed by a prepared download or bundled runtime on Windows x64. The runtime must match the pinned JCEF API, operating system, and Java architecture. New installations use `inlay-web/profile-custom-runtime/` for these runtimes.

If Inlay Web and Pocket Slate are sibling checkouts, Pocket Slate finds the matching JAR automatically. For a different location, pass `-PwebJar=<absolute path>` to Pocket Slate's build.

## Credits

Inlay Web is developed by **Gaigen**. It uses Chromium through [JCEF](https://bitbucket.org/chromiumembedded/java-cef/) and [JCEFMaven](https://github.com/jcefmaven/jcefmaven). The JAR includes the [JCEFMaven Apache-2.0 license](src/main/resources/META-INF/licenses/jcefmaven-152.0.6-apache-2.0.txt) and the JCEF license. The separate Chromium runtime archive includes the native component notices.
