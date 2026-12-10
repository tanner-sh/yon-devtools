package com.tanner.langsearch;

import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.progress.ProgressIndicator;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.IOUtils;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

public final class SearchAction {

    private static final Logger LOG = Logger.getInstance(SearchAction.class);

    private SearchAction() {
    }

    public static List<LangInfo> scanLanguageJars(String homePath, String searchValue,
                                                  ProgressIndicator indicator,
                                                  List<String> warnings) {
        String langLibPath = homePath + File.separator + "langlib";
        File langDir = new File(langLibPath);
        if (!langDir.isDirectory()) {
            return List.of();
        }
        Collection<File> jarFiles = FileUtils.listFiles(langDir, new String[]{"jar"}, true);
        List<LangInfo> matchedLangs = new ArrayList<>();
        for (File file : jarFiles) {
            indicator.checkCanceled();
            try (JarFile jarFile = new JarFile(file)) {
                Enumeration<JarEntry> entries = jarFile.entries();
                while (entries.hasMoreElements()) {
                    indicator.checkCanceled();
                    JarEntry entry = entries.nextElement();
                    if (entry.getName().endsWith(".properties")) {
                        try (InputStream is = jarFile.getInputStream(entry)) {
                            List<LineMatch> matches = findMatchingLines(
                                    IOUtils.toByteArray(is), searchValue);
                            for (LineMatch match : matches) {
                                String path = file.getPath();
                                String language = detectLanguage(path, entry.getName());
                                matchedLangs.add(new LangInfo(match.lineNumber(), path,
                                        entry.getName(), language, match.text()));
                            }
                        }
                    }
                }
            } catch (IOException exception) {
                String warning = file.getPath() + ": " + exception.getMessage();
                warnings.add(warning);
                LOG.warn("Failed to read language JAR: " + file, exception);
            }
        }
        return matchedLangs;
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
                String text = charset.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(content)).toString();
                if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
                    text = text.substring(1);
                }
                String[] lines = text.split("\\R", -1);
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

    private static Set<Charset> candidateCharsets(byte[] content) {
        Set<Charset> charsets = new LinkedHashSet<>();
        if (startsWith(content, (byte) 0xFE, (byte) 0xFF)) {
            charsets.add(StandardCharsets.UTF_16BE);
        } else if (startsWith(content, (byte) 0xFF, (byte) 0xFE)) {
            charsets.add(StandardCharsets.UTF_16LE);
        } else if (startsWith(content, (byte) 0xEF, (byte) 0xBB, (byte) 0xBF)) {
            charsets.add(StandardCharsets.UTF_8);
        }
        charsets.add(StandardCharsets.UTF_16BE);
        charsets.add(StandardCharsets.UTF_16LE);
        charsets.add(StandardCharsets.UTF_8);
        charsets.add(Charset.forName("GB18030"));
        charsets.add(StandardCharsets.ISO_8859_1);
        return charsets;
    }

    private static boolean startsWith(byte[] content, byte... prefix) {
        return content.length >= prefix.length
                && Arrays.equals(Arrays.copyOf(content, prefix.length), prefix);
    }

    record LineMatch(int lineNumber, String text) {
    }
}
