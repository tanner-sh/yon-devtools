package com.tanner.patcher.action;

import com.tanner.base.BusinessException;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import java.util.zip.CRC32;
import java.util.zip.CheckedOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;


/**
 * 补丁包压缩工具
 */
public class ZipUtil {

    private static final int BUFFER = 8192;


    public static String toZip(String exportPath, String patchName) throws BusinessException {
        return toZip(exportPath, patchName, false);
    }

    static Path getZipPath(String exportPath, String patchName) throws BusinessException {
        Path sourcePath = Path.of(exportPath).toAbsolutePath().normalize();
        Path parent = sourcePath.getParent();
        if (parent == null) {
            throw new BusinessException("zip failed: invalid export path");
        }
        String fileName = sourcePath.getFileName().toString();
        Path zipPath = parent.resolve(fileName + "_" + patchName + ".zip").normalize();
        if (!zipPath.getParent().equals(parent)) {
            throw new BusinessException("zip failed: invalid patch name");
        }
        return zipPath;
    }

    static String toZip(String exportPath, String patchName, boolean replaceExisting)
            throws BusinessException {
        Path sourcePath = Path.of(exportPath).toAbsolutePath().normalize();
        Path zipPath = getZipPath(exportPath, patchName);
        return toZip(sourcePath, zipPath, replaceExisting);
    }

    static String toZip(Path sourceDirectory, Path zipPath, boolean replaceExisting)
            throws BusinessException {
        Path sourcePath = sourceDirectory.toAbsolutePath().normalize();
        Path normalizedZipPath = zipPath.toAbsolutePath().normalize();
        File file = sourcePath.toFile();
        Path temporary = null;
        try {
            if (Files.exists(normalizedZipPath, LinkOption.NOFOLLOW_LINKS)
                    && (!replaceExisting || !Files.isRegularFile(normalizedZipPath, LinkOption.NOFOLLOW_LINKS))) {
                throw new FileAlreadyExistsException(normalizedZipPath.toString());
            }
            Path zipParent = normalizedZipPath.getParent();
            if (zipParent == null) {
                throw new BusinessException("zip failed: invalid export path");
            }
            Files.createDirectories(zipParent);
            temporary = Files.createTempFile(zipParent, normalizedZipPath.getFileName().toString(), ".tmp");
            try (FileOutputStream fileOutputStream = new FileOutputStream(temporary.toFile());
             CheckedOutputStream cos = new CheckedOutputStream(fileOutputStream, new CRC32());
             ZipOutputStream out = new ZipOutputStream(cos)) {
                compress(file, out, sourcePath);
            }
            if (replaceExisting) {
                try {
                    Files.move(temporary, normalizedZipPath, StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException ignored) {
                    Files.move(temporary, normalizedZipPath, StandardCopyOption.REPLACE_EXISTING);
                }
            } else {
                Files.move(temporary, normalizedZipPath);
            }
        } catch (FileAlreadyExistsException e) {
            throw new BusinessException("补丁路径已存在: " + normalizedZipPath, e);
        } catch (Exception e) {
            throw new BusinessException("zip failed : " + e.getMessage());
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException ignored) {
                }
            }
        }
        return normalizedZipPath.toString();
    }

    private static void compress(File file, ZipOutputStream out, Path basePath) throws IOException {
        /* 判断是目录还是文件 */
        if (file.isDirectory()) {
            compressDirectory(file, out, basePath);
        } else {
            compressFile(file, out, basePath);
        }
    }

    /**
     * 压缩目录
     *
     * @param dir      dir
     * @param out      out
     * @param basePath basePath
     */
    private static void compressDirectory(File dir, ZipOutputStream out, Path basePath)
            throws IOException {
        if (!dir.exists()) {
            return;
        }
        File[] files = dir.listFiles();
        if (files != null) {
            for (File file : files) {
                /* 递归 */
                compress(file, out, basePath);
            }
        }
    }

    /**
     * 压缩文件
     *
     * @param file     file
     * @param out      out
     * @param basePath basePath
     */
    private static void compressFile(File file, ZipOutputStream out, Path basePath)
            throws IOException {
        if (!file.exists()) {
            return;
        }
        try (BufferedInputStream bis = new BufferedInputStream(new FileInputStream(file))) {
            String filePath = basePath.relativize(file.toPath().toAbsolutePath().normalize())
                    .toString().replace(File.separatorChar, '/');
            ZipEntry entry = new ZipEntry(filePath);
            out.putNextEntry(entry);
            int count;
            byte[] data = new byte[BUFFER];
            while ((count = bis.read(data, 0, BUFFER)) != -1) {
                out.write(data, 0, count);
            }
            out.closeEntry();
        }
    }

}
