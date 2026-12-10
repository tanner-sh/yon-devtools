package com.tanner.actionsearch;

import com.intellij.ide.util.gotoByName.ChooseByNameItemProvider;
import com.intellij.ide.util.gotoByName.ChooseByNameViewModel;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.project.Project;
import com.intellij.util.Processor;
import com.tanner.actionsearch.entity.Action;
import com.tanner.base.UapProjectEnvironment;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

public class MyChooseByNameItemProvider implements ChooseByNameItemProvider {

    private static volatile ActionIndexCache sharedCache;

    @Override
    public @NotNull List<String> filterNames(
            @NotNull ChooseByNameViewModel base,
            String @NotNull [] names,
            @NotNull String pattern) {
        return new ArrayList<>();
    }

    @Override
    public boolean filterElements(
            @NotNull ChooseByNameViewModel base,
            @NotNull String pattern,
            boolean everywhere,
            @NotNull ProgressIndicator cancelled,
            @NotNull Processor<Object> consumer) {
        String normalizedPattern = pattern.toLowerCase(Locale.ROOT);
        List<NccActionItem> allItems = loadAllNccActionItems(base.getProject(), cancelled);
        List<NccActionItem> matched = allItems.stream()
                .filter(item -> matches(item, normalizedPattern))
                .toList();
        cancelled.checkCanceled();
        return com.intellij.util.containers.ContainerUtil.process(matched, consumer);
    }

    public static boolean matches(NccActionItem item, String normalizedPattern) {
        if (normalizedPattern.isEmpty()) {
            return true;
        }
        return containsIgnoreCase(item.getName(), normalizedPattern)
                || containsIgnoreCase(item.getLabel(), normalizedPattern)
                || containsIgnoreCase(item.getClazz(), normalizedPattern);
    }

    private static boolean containsIgnoreCase(String value, String normalizedPattern) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(normalizedPattern);
    }

    public static List<NccActionItem> loadAllNccActionItems(
            Project project, @Nullable ProgressIndicator indicator) {
        if (project == null || project.isDisposed()) {
            return List.of();
        }
        UapProjectEnvironment instance = UapProjectEnvironment.getInstance(project);
        if (instance == null) {
            return List.of();
        }
        return loadAllNccActionItemsFromHome(instance.getUapHomePath(), indicator);
    }

    public static List<NccActionItem> loadAllNccActionItemsFromHome(
            String uapHomePath, @Nullable ProgressIndicator indicator) {
        if (uapHomePath == null || uapHomePath.isBlank()) {
            return List.of();
        }
        Path yyconfigPath = Paths.get(uapHomePath)
                .resolve(Paths.get("hotwebs", "nccloud", "WEB-INF", "extend", "yyconfig", "modules"))
                .toAbsolutePath()
                .normalize();
        if (!Files.isDirectory(yyconfigPath)) {
            return List.of();
        }

        List<File> xmlFiles;
        try (Stream<Path> walk = Files.walk(yyconfigPath)) {
            xmlFiles = walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".xml") && p.toString().contains("action"))
                    .map(Path::toFile)
                    .toList();
        } catch (IOException ignored) {
            return List.of();
        }

        DirectoryStamp stamp = computeStamp(yyconfigPath, xmlFiles);
        ActionIndexCache current = sharedCache;
        if (current != null && current.stamp().equals(stamp)) {
            return current.items();
        }

        List<Action> actionList = new ArrayList<>();
        for (File actionFile : xmlFiles) {
            if (indicator != null) {
                indicator.checkCanceled();
            }
            try {
                actionList.addAll(ActionXmlParser.parse(actionFile));
            } catch (Exception ignored) {
            }
        }
        List<NccActionItem> items = actionList.stream()
                .map(a -> new NccActionItem(a.getName(), a.getLabel(), a.getClazz()))
                .toList();
        sharedCache = new ActionIndexCache(stamp, items);
        return items;
    }

    private static DirectoryStamp computeStamp(Path root, List<File> files) {
        long maxLastModified = 0L;
        long totalBytes = 0L;
        long pathHash = 1L;
        for (File f : files) {
            long lm = f.lastModified();
            if (lm > maxLastModified) {
                maxLastModified = lm;
            }
            totalBytes += f.length();
            pathHash = 31L * pathHash + f.getPath().hashCode();
        }
        return new DirectoryStamp(root.toString(), files.size(), maxLastModified, totalBytes, pathHash);
    }

    private record DirectoryStamp(
            String rootPath,
            int fileCount,
            long maxLastModified,
            long totalBytes,
            long pathHash
    ) {
    }

    private record ActionIndexCache(DirectoryStamp stamp, List<NccActionItem> items) {
    }
}
