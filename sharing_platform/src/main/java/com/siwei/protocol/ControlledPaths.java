package com.siwei.protocol;

import java.io.IOException;
import java.nio.file.*;

public final class ControlledPaths {
    private ControlledPaths() { }

    public static String remoteRoot(String value) {
        if (value == null || value.isBlank()) return null;
        if (!value.startsWith("/") || value.length() > 1000) throw invalid();
        if (value.equals("/")) return value;
        String normalized = value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
        relative(normalized.substring(1));
        return normalized;
    }

    public static String relative(String value) {
        if (value == null || value.isBlank() || value.startsWith("/") || value.contains("\\")
                || value.codePoints().anyMatch(c -> c < 32 || c == 127)) throw invalid();
        for (String part : value.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..") || part.startsWith("-")) throw invalid();
        }
        return value;
    }

    public static String resolve(String root, String relative) {
        if (root == null) throw invalid();
        return (root.equals("/") ? "" : remoteRoot(root)) + "/" + relative(relative);
    }

    public static boolean within(String root, String path) {
        return root != null && (root.equals("/") || path.equals(root) || path.startsWith(root + "/"));
    }

    public static Path localDirectory(String value) throws IOException {
        Path path = Paths.get(value);
        if (!path.isAbsolute()) throw invalid();
        rejectLinks(path);
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) throw invalid();
        return path.toRealPath();
    }

    private static void rejectLinks(Path path) throws IOException {
        Path current = path.getRoot();
        for (Path part : path) {
            current = current.resolve(part);
            java.nio.file.attribute.BasicFileAttributes attributes = Files.readAttributes(current,
                    java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attributes.isSymbolicLink() || attributes.isOther()) throw invalid();
        }
    }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("路径必须位于配置根目录内，且不能含链接或特殊路径段"); }
}
