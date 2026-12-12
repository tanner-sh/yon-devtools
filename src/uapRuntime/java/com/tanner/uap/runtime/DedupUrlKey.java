package com.tanner.uap.runtime;

import java.io.File;
import java.net.URI;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;

/**
 * Computes a canonical physical-source identity key for classloader resource URLs
 * so duplicate entries exposed by both the application classloader and a delegated
 * Tomcat WebappClassLoader collapse cleanly to one entry while preserving order.
 */
public final class DedupUrlKey {

    private static final boolean IS_WINDOWS =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    private DedupUrlKey() {
    }

    public static String canonicalKey(URL url) {
        if (url == null) {
            return "";
        }
        return canonicalKey(url.toExternalForm());
    }

    public static String canonicalKey(String rawUrl) {
        if (rawUrl == null || rawUrl.isEmpty()) {
            return "";
        }
        String trimmed = rawUrl.trim();
        if (trimmed.startsWith("jar:")) {
            int sep = trimmed.indexOf("!/");
            if (sep > 4) {
                String archivePart = trimmed.substring(4, sep);
                String entryPart = normalizeEntry(trimmed.substring(sep + 2));
                return "jar:" + canonicalKey(archivePart) + "!/" + entryPart;
            }
            int bang = trimmed.indexOf('!');
            if (bang > 4) {
                String archivePart = trimmed.substring(4, bang);
                String entryPart = normalizeEntry(trimmed.substring(bang + 1));
                return "jar:" + canonicalKey(archivePart) + "!/" + entryPart;
            }
        }
        if (trimmed.startsWith("war:")) {
            int starSep = trimmed.indexOf("*/");
            if (starSep > 4) {
                String archivePart = trimmed.substring(4, starSep);
                String entryPart = normalizeEntry(trimmed.substring(starSep + 2));
                return "war:" + canonicalKey(archivePart) + "*/" + entryPart;
            }
            int caretSep = trimmed.indexOf("^/");
            if (caretSep > 4) {
                String archivePart = trimmed.substring(4, caretSep);
                String entryPart = normalizeEntry(trimmed.substring(caretSep + 2));
                return "war:" + canonicalKey(archivePart) + "*/" + entryPart;
            }
        }
        if (trimmed.startsWith("file:")) {
            String fileKey = canonicalFileKey(trimmed);
            if (fileKey != null) {
                return "file:" + fileKey;
            }
        }
        return trimmed;
    }

    private static String canonicalFileKey(String fileUrl) {
        try {
            URI uri = URI.create(fileUrl);
            if (!"file".equalsIgnoreCase(uri.getScheme())) {
                return null;
            }
            Path path = Paths.get(uri);
            return normalizePath(path);
        } catch (Exception ignored) {
            // Fallback for unescaped spaces or Windows quirks in file: URLs
            try {
                String rawPath = new URL(fileUrl).getPath();
                if (rawPath != null && !rawPath.isEmpty()) {
                    Path path = new File(rawPath).toPath();
                    return normalizePath(path);
                }
            } catch (Exception ignoredAgain) {
                // Fall through to raw URL
            }
            return null;
        }
    }

    private static String normalizePath(Path path) {
        Path resolved;
        try {
            resolved = Files.exists(path) ? path.toRealPath() : path.toAbsolutePath().normalize();
        } catch (Exception e) {
            resolved = path.toAbsolutePath().normalize();
        }
        String normalized = resolved.toString().replace('\\', '/');
        while (normalized.length() > 1 && normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return IS_WINDOWS ? normalized.toLowerCase(Locale.ROOT) : normalized;
    }

    private static String normalizeEntry(String entry) {
        String s = entry.replace('\\', '/');
        while (s.startsWith("/")) {
            s = s.substring(1);
        }
        return s;
    }
}
