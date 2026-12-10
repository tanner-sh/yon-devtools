package com.tanner.langsearch;

import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.progress.ProgressIndicator;
import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

public final class SearchAction {

    private static final Logger LOG = Logger.getInstance(SearchAction.class);
    private static final int MAX_CACHED_JARS = 512;
    private static final Map<String, CachedJarResources> JAR_CACHE = new ConcurrentHashMap<>();

    private SearchAction() {
    }

    public static List<LangInfo> scanLanguageJars(String homePath, String searchValue,
                                                  @Nullable ProgressIndicator indicator,
                                                  List<String> warnings) {
        if (homePath == null || homePath.isBlank() || searchValue == null || searchValue.isEmpty()) {
            return List.of();
        }
        Path langDir = Path.of(homePath, "langlib");
        if (!Files.isDirectory(langDir)) {
            return List.of();
        }
        List<File> jarFiles;
        try (Stream<Path> walk = Files.walk(langDir)) {
            jarFiles = walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".jar"))
                    .map(Path::toFile)
                    .toList();
        } catch (IOException e) {
            warnings.add(langDir + ": " + e.getMessage());
            LOG.warn("Failed to list language directory: " + langDir, e);
            return List.of();
        }

        List<LangInfo> matchedLangs = new ArrayList<>();
        for (File file : jarFiles) {
            checkCanceled(indicator);
            List<DecodedPropertyEntry> entries = loadOrGetCachedJarEntries(file, indicator, warnings);
            String jarPath = file.getPath();
            for (DecodedPropertyEntry entry : entries) {
                checkCanceled(indicator);
                String[] lines = entry.lines();
                for (int i = 0; i < lines.length; i++) {
                    if (lines[i].contains(searchValue)) {
                        matchedLangs.add(new LangInfo(
                                i + 1,
                                jarPath,
                                entry.entryName(),
                                entry.language(),
                                lines[i]
                        ));
                    }
                }
            }
        }
        return matchedLangs;
    }

    private static List<DecodedPropertyEntry> loadOrGetCachedJarEntries(
            File file,
            @Nullable ProgressIndicator indicator,
            List<String> warnings
    ) {
        String normalizedPath = file.toPath().toAbsolutePath().normalize().toString();
        long lastModified = file.lastModified();
        long size = file.length();
        CachedJarResources cached = JAR_CACHE.get(normalizedPath);
        if (cached != null && cached.lastModified() == lastModified && cached.size() == size) {
            return cached.entries();
        }

        List<DecodedPropertyEntry> parsed = new ArrayList<>();
        try (JarFile jarFile = new JarFile(file)) {
            Enumeration<JarEntry> entries = jarFile.entries();
            String displayPath = file.getPath();
            while (entries.hasMoreElements()) {
                checkCanceled(indicator);
                JarEntry entry = entries.nextElement();
                if (!entry.isDirectory() && entry.getName().endsWith(".properties")) {
                    try (InputStream is = jarFile.getInputStream(entry)) {
                        String[] lines = decodeLines(is.readAllBytes());
                        if (lines.length > 0) {
                            String language = detectLanguage(displayPath, entry.getName());
                            parsed.add(new DecodedPropertyEntry(entry.getName(), language, lines));
                        }
                    }
                }
            }
        } catch (IOException exception) {
            String warning = file.getPath() + ": " + exception.getMessage();
            warnings.add(warning);
            LOG.warn("Failed to read language JAR: " + file, exception);
            return List.of();
        }

        if (JAR_CACHE.size() >= MAX_CACHED_JARS) {
            JAR_CACHE.clear();
        }
        List<DecodedPropertyEntry> immutableEntries = List.copyOf(parsed);
        JAR_CACHE.put(normalizedPath, new CachedJarResources(lastModified, size, immutableEntries));
        return immutableEntries;
    }

    private static void checkCanceled(@Nullable ProgressIndicator indicator) {
        if (indicator != null) {
            indicator.checkCanceled();
        }
    }

    private static String detectLanguage(String path, String text) {
        if (path.contains("simpchn") || text.contains("simpchn")) {
            return "简体中文";
        } else if (path.contains("tradchn") || text.contains("tradchn")) {
            return "繁体中文";
        } else if (path.contains("english") || text.contains("english")) {
            return "英文";
        }
        return "-";
    }

    static List<LineMatch> findMatchingLines(byte[] content, String searchValue) {
        for (Charset charset : candidateCharsets(content)) {
            try {
                String[] lines = decodeLinesWithCharset(content, charset);
                List<LineMatch> matches = new ArrayList<>();
                for (int i = 0; i < lines.length; i++) {
                    if (lines[i].contains(searchValue)) {
                        matches.add(new LineMatch(i + 1, lines[i]));
                    }
                }
                if (!matches.isEmpty()) {
                    return matches;
                }
            } catch (CharacterCodingException ignored) {
                // Try the next supported language-pack encoding.
            }
        }
        return List.of();
    }

    private static String[] decodeLines(byte[] content) {
        for (Charset charset : candidateCharsets(content)) {
            try {
                return decodeLinesWithCharset(content, charset);
            } catch (CharacterCodingException ignored) {
                // Try next charset
            }
        }
        return new String[0];
    }

    private static String[] decodeLinesWithCharset(byte[] content, Charset charset)
            throws CharacterCodingException {
        String text = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(content))
                .toString();
        if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
            text = text.substring(1);
        }
        return text.split("\\R", -1);
    }

    private static Set<Charset> candidateCharsets(byte[] content) {
        Set<Charset> charsets = new LinkedHashSet<>();
        if (startsWith(content, (byte) 0xFE, (byte) 0xFF)) {
            charsets.add(StandardCharsets.UTF_16BE);
        } else if (startsWith(content, (byte) 0xFF, (byte) 0xFE)) {
            charsets.add(StandardCharsets.UTF_16LE);
        } else if (startsWith(content, (byte) 0xEF, (byte) 0xBB, (byte) 0xBF)) {
            charsets.add(StandardCharsets.UTF_8);
        } else if (looksLikeUtf16Be(content)) {
            charsets.add(StandardCharsets.UTF_16BE);
        } else if (looksLikeUtf16Le(content)) {
            charsets.add(StandardCharsets.UTF_16LE);
        }
        charsets.add(StandardCharsets.UTF_8);
        charsets.add(Charset.forName("GB18030"));
        charsets.add(StandardCharsets.UTF_16BE);
        charsets.add(StandardCharsets.UTF_16LE);
        charsets.add(StandardCharsets.ISO_8859_1);
        return charsets;
    }

    private static boolean looksLikeUtf16Be(byte[] content) {
        int samplePairs = Math.min(content.length / 2, 64);
        int evenNulls = 0;
        for (int i = 0; i < samplePairs; i++) {
            if (content[i * 2] == 0 && content[i * 2 + 1] != 0) {
                evenNulls++;
            }
        }
        return evenNulls >= 2;
    }

    private static boolean looksLikeUtf16Le(byte[] content) {
        int samplePairs = Math.min(content.length / 2, 64);
        int oddNulls = 0;
        for (int i = 0; i < samplePairs; i++) {
            if (content[i * 2] != 0 && content[i * 2 + 1] == 0) {
                oddNulls++;
            }
        }
        return oddNulls >= 2;
    }

    private static boolean startsWith(byte[] content, byte... prefix) {
        return content.length >= prefix.length
                && Arrays.equals(Arrays.copyOf(content, prefix.length), prefix);
    }

    static int cachedJarCountForTest() {
        return JAR_CACHE.size();
    }

    static void clearCacheForTest() {
        JAR_CACHE.clear();
    }

    private record DecodedPropertyEntry(String entryName, String language, String[] lines) {
    }

    private record CachedJarResources(long lastModified, long size, List<DecodedPropertyEntry> entries) {
    }

    record LineMatch(int lineNumber, String text) {
    }
}
