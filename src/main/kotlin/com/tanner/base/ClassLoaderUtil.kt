package com.tanner.base

import java.io.IOException
import java.net.URL
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path

object ClassLoaderUtil {

    @JvmStatic
    @Throws(BusinessException::class)
    fun getUapJdbcClassLoader(homePath: String?): URLClassLoader {
        try {
            if (homePath == null || homePath.isBlank()) {
                throw BusinessException("请先设置 NC Home")
            }
            val allJars = ArrayList<Path>()
            val driverDir = Path.of(homePath, "driver")
            if (Files.isDirectory(driverDir)) {
                Files.walk(driverDir).use { walk ->
                    walk.filter { Files.isRegularFile(it) }
                        .filter { it.fileName.toString().endsWith(".jar") }
                        .forEach { allJars.add(it) }
                }
            }
            // oracle 需要额外加载 orai18n.jar
            val libDir = Path.of(homePath, "lib")
            if (Files.isDirectory(libDir)) {
                Files.walk(libDir).use { walk ->
                    walk.filter { Files.isRegularFile(it) }
                        .filter {
                            val name = it.fileName.toString()
                            name.endsWith(".jar") && name.startsWith("orai")
                        }
                        .forEach { allJars.add(it) }
                }
            }
            val libJarsMap = LinkedHashMap<String, Path>()
            for (jar in allJars) {
                libJarsMap[jar.fileName.toString()] = jar
            }
            val urls: Array<URL> = libJarsMap.values.map { it.toUri().toURL() }.toTypedArray()
            return URLClassLoader(urls, ClassLoader.getSystemClassLoader())
        } catch (e: IOException) {
            throw BusinessException("读取驱动失败!" + e.message, e)
        }
    }
}
