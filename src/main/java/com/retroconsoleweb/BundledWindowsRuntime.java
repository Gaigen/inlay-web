package com.retroconsoleweb;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.zip.ZipInputStream;

final class BundledWindowsRuntime {
    private static final String RESOURCE = "/inlay-web/runtime/windows-x64";

    private BundledWindowsRuntime() {}

    static boolean available() {
        return BundledWindowsRuntime.class.getResource(RESOURCE + ".sha256") != null;
    }

    static Path install(Path cache) throws IOException {
        String checksum;
        try (var metadata = BundledWindowsRuntime.class.getResourceAsStream(RESOURCE + ".sha256")) {
            if (metadata == null) return null;
            checksum = new String(metadata.readNBytes(128), StandardCharsets.US_ASCII).strip();
        }
        try (var archive = BundledWindowsRuntime.class.getResourceAsStream(RESOURCE + ".zip")) {
            if (archive == null) throw new IOException("Packaged Chromium archive is missing");
            return install(cache, checksum, archive);
        }
    }

    static Path install(Path cache, String checksum, InputStream archive) throws IOException {
        if (!checksum.matches("[0-9a-f]{64}")) {
            throw new IOException("Invalid packaged Chromium checksum");
        }

        Path destination = cache.resolve(checksum);
        if (RetroConsoleWeb.missingWindowsRuntimeFiles(destination).isEmpty()) return destination;

        Files.createDirectories(cache);
        Path staging = Files.createTempDirectory(cache, "extract-");
        try {
            extract(staging, checksum, archive);
            var missing = RetroConsoleWeb.missingWindowsRuntimeFiles(staging);
            if (!missing.isEmpty()) {
                throw new IOException("Packaged Chromium is missing " + missing);
            }
            try {
                Files.move(staging, destination);
            } catch (IOException failure) {
                // A second client using the same profile may have installed this archive first.
                if (!RetroConsoleWeb.missingWindowsRuntimeFiles(destination).isEmpty()) throw failure;
            }
        } finally {
            if (Files.exists(staging)) {
                try (var files = Files.walk(staging)) {
                    for (Path path : files.sorted(Comparator.reverseOrder()).toList()) {
                        Files.deleteIfExists(path);
                    }
                }
            }
        }
        return destination;
    }

    private static void extract(Path directory, String checksum, InputStream archive) throws IOException {
        var digest = sha256();
        var verified = new DigestInputStream(new BufferedInputStream(archive), digest);
        try (var zip = new ZipInputStream(verified)) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                Path target = directory.resolve(entry.getName()).normalize();
                if (!target.startsWith(directory) || target.equals(directory)) {
                    throw new IOException("Invalid path in packaged Chromium archive");
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(zip, target);
                }
            }
            // The ZIP reader stops at the central directory. Include all remaining bytes in the digest.
            verified.transferTo(OutputStream.nullOutputStream());
        }
        if (!HexFormat.of().formatHex(digest.digest()).equals(checksum)) {
            throw new IOException("Packaged Chromium checksum mismatch");
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }
}
