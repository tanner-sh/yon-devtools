package com.tanner.base;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

public class ClassLoaderUtil {

    public static URLClassLoader getUapJdbcClassLoader(String homePath) throws BusinessException {
        try {
            if (homePath == null || homePath.isBlank()) {
                throw new BusinessException("请先设置 NC Home");
            }
            List<Path> allJars = new ArrayList<>();
            Path driverDir = Path.of(homePath, "driver");
            if (Files.isDirectory(driverDir)) {
                try (Stream<Path> walk = Files.walk(driverDir)) {
                    walk.filter(Files::isRegularFile)
                            .filter(p -> p.getFileName().toString().endsWith(".jar"))
                            .forEach(allJars::add);
                }
            }
            // oracle 需要额外加载 orai18n.jar
            Path libDir = Path.of(homePath, "lib");
            if (Files.isDirectory(libDir)) {
                try (Stream<Path> walk = Files.walk(libDir)) {
                    walk.filter(Files::isRegularFile)
                            .filter(p -> {
                                String name = p.getFileName().toString();
                                return name.endsWith(".jar") && name.startsWith("orai");
                            })
                            .forEach(allJars::add);
                }
            }
            Map<String, Path> libJarsMap = new LinkedHashMap<>();
            for (Path jar : allJars) {
                libJarsMap.put(jar.getFileName().toString(), jar);
            }
            URL[] urls = new URL[libJarsMap.size()];
            int index = 0;
            for (Path jar : libJarsMap.values()) {
                urls[index++] = jar.toUri().toURL();
            }
            return new URLClassLoader(urls, ClassLoader.getSystemClassLoader());
        } catch (IOException e) {
            throw new BusinessException("读取驱动失败!" + e.getMessage(), e);
        }
    }

}
