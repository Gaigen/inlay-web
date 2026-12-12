package com.retroconsoleweb;

import net.minecraft.client.Minecraft;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Interactive installation of the pinned runtime included in this build's download catalog. */
public final class ChromiumRuntime {
    private static final String CATALOG = "/inlay-web/runtime/windows-x64.properties";
    private static final Catalog DOWNLOAD = readCatalog();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NORMAL).build();

    private static volatile Progress progress;
    private static CompletableFuture<Void> installation;

    private ChromiumRuntime() {}

    public enum State { NOT_REQUIRED, WAITING, DOWNLOADING, EXTRACTING, READY, FAILED }

    public record Progress(State state, long received, long total) {
        public boolean needsPreparation() {
            return state != State.NOT_REQUIRED && state != State.READY;
        }
    }

    public static boolean needsPreparation() {
        return status().needsPreparation();
    }

    public static Progress status() {
        var current = progress;
        return current != null ? current : initialStatus();
    }

    private static synchronized Progress initialStatus() {
        if (progress != null) return progress;
        if (DOWNLOAD == null || RetroConsoleWeb.hasRuntimeOverride() || BundledWindowsRuntime.available()
                || RetroConsoleWeb.missingWindowsRuntimeFiles(gameDirectory().resolve("inlay-web/runtime")).isEmpty()) {
            return progress = new Progress(State.NOT_REQUIRED, 0, 0);
        }
        boolean installed = RetroConsoleWeb.missingWindowsRuntimeFiles(destination()).isEmpty();
        return progress = new Progress(installed ? State.READY : State.WAITING,
                installed ? DOWNLOAD.size : 0, DOWNLOAD.size);
    }

    public static synchronized CompletableFuture<Void> prepare() {
        if (!status().needsPreparation()) return CompletableFuture.completedFuture(null);
        if (installation != null && !installation.isDone()) return installation;
        progress = new Progress(State.DOWNLOADING, 0, DOWNLOAD.size);
        installation = CompletableFuture.runAsync(ChromiumRuntime::install, task -> {
            var worker = new Thread(task, "Inlay Web runtime installer");
            worker.setDaemon(true);
            worker.start();
        });
        return installation;
    }

    static Path installedPath() {
        return status().state() == State.READY ? destination() : null;
    }

    private static void install() {
        try {
            Path cache = cache();
            Files.createDirectories(cache);
            Path archive = Files.createTempFile(cache, "chromium-", ".part");
            try {
                download(archive);
                progress = new Progress(State.EXTRACTING, DOWNLOAD.size, DOWNLOAD.size);
                try (var bytes = Files.newInputStream(archive)) {
                    BundledWindowsRuntime.install(cache, DOWNLOAD.sha256, bytes);
                }
            } finally {
                Files.deleteIfExists(archive);
            }
            progress = new Progress(State.READY, DOWNLOAD.size, DOWNLOAD.size);
        } catch (Exception problem) {
            if (problem instanceof InterruptedException) Thread.currentThread().interrupt();
            progress = new Progress(State.FAILED, progress.received(), DOWNLOAD.size);
            LoggerFactory.getLogger("inlay-web").warn("Could not install Chromium", problem);
            throw new IllegalStateException("Could not install Chromium", problem);
        }
    }

    private static void download(Path archive) throws Exception {
        var digest = MessageDigest.getInstance("SHA-256");
        try (var output = Files.newOutputStream(archive)) {
            var request = HttpRequest.newBuilder(DOWNLOAD.url).timeout(Duration.ofMinutes(10)).GET().build();
            var download = HTTP.sendAsync(request, head -> {
                if (head.statusCode() != 200) return HttpResponse.BodySubscribers.discarding();
                return HttpResponse.BodySubscribers.ofByteArrayConsumer(chunk -> chunk.ifPresent(bytes -> {
                    long next = progress.received() + bytes.length;
                    if (next > DOWNLOAD.size) throw new IllegalStateException("Chromium archive exceeds its pinned size");
                    try {
                        output.write(bytes);
                        digest.update(bytes);
                        progress = new Progress(State.DOWNLOADING, next, DOWNLOAD.size);
                    } catch (IOException problem) {
                        throw new UncheckedIOException(problem);
                    }
                }));
            });
            try {
                var response = download.get(10, TimeUnit.MINUTES);
                if (response.statusCode() != 200) throw new IOException("Chromium download returned HTTP " + response.statusCode());
            } finally {
                if (!download.isDone()) download.cancel(true);
            }
        }
        if (Files.size(archive) != DOWNLOAD.size || !DOWNLOAD.sha256.equals(HexFormat.of().formatHex(digest.digest()))) {
            throw new IOException("Chromium archive failed size or SHA-256 verification");
        }
    }

    private static Path gameDirectory() {
        return Minecraft.getInstance().gameDirectory.toPath().toAbsolutePath().normalize();
    }

    private static Path cache() {
        Path instanceCache = gameDirectory().resolve("inlay-web/runtime-downloaded");
        if (instanceCache.resolve(DOWNLOAD.sha256).resolve("d3dcompiler_47.dll").toString().length() < 240) {
            return instanceCache;
        }

        // CEF and the Windows native loader still have path-length limits under deep launcher profiles.
        String localAppData = System.getenv("LOCALAPPDATA");
        Path userCache = localAppData == null || localAppData.isBlank()
                ? Path.of(System.getProperty("user.home"), "AppData", "Local")
                : Path.of(localAppData);
        return userCache.resolve("InlayWeb").resolve("chromium");
    }

    private static Path destination() { return cache().resolve(DOWNLOAD.sha256); }

    private static Catalog readCatalog() {
        String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
        String arch = System.getProperty("os.arch", "");
        if (!os.startsWith("windows") || !("amd64".equals(arch) || "x86_64".equals(arch))) return null;
        try (var input = ChromiumRuntime.class.getResourceAsStream(CATALOG)) {
            if (input == null) return null;
            var properties = new Properties();
            properties.load(input);
            var url = URI.create(properties.getProperty("url"));
            long size = Long.parseLong(properties.getProperty("size"));
            String sha256 = properties.getProperty("sha256", "");
            boolean loopbackPreview = "http".equals(url.getScheme()) && "127.0.0.1".equals(url.getHost());
            if (url.getHost() == null || url.getUserInfo() != null || url.getFragment() != null
                    || !("https".equals(url.getScheme()) || loopbackPreview)
                    || size <= 0 || !sha256.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("Invalid Windows Chromium download catalog");
            }
            return new Catalog(url, size, sha256);
        } catch (IOException | RuntimeException problem) {
            throw new IllegalStateException("Could not read the pinned Chromium download catalog", problem);
        }
    }

    private record Catalog(URI url, long size, String sha256) {}
}
