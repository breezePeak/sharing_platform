package com.siwei.protocol;

import java.io.File;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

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

    public static Path routeDirectory(String value, boolean writable) throws IOException {
        if (value == null || value.length() > 1000 || value.startsWith("//") || value.startsWith("\\\\"))
            throw invalid();
        Path input = Paths.get(value);
        if (!input.equals(input.normalize())) throw invalid();
        Path directory = localDirectory(value);
        if ((writable ? !Files.isWritable(directory) : !Files.isReadable(directory))
                || directory.toString().length() > 1000) throw invalid();
        return directory;
    }

    /**
     * 枚举本机可访问的目录（用于控制台弹窗选路）。
     * Windows 初始空路径展示所有可用盘符，Linux 直接从根目录 / 开始。
     */
    public static Map<String, Object> listLocalDirectories(String requestedPath, boolean writable) throws IOException {
        Path current = resolveBrowseDirectory(requestedPath);
        if (current == null) {
            return localRootsListing();
        }
        List<Map<String, String>> items = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(current)) {
            for (Path child : stream) {
                if (isBrowsableChild(child)) {
                    String childPath = child.toString();
                    if (childPath.length() <= 1000) {
                        items.add(Map.of("name", child.getFileName().toString(), "path", childPath));
                    }
                }
            }
        }
        items.sort(Comparator.comparing(item -> item.get("name"), String.CASE_INSENSITIVE_ORDER));
        Path parent = current.getParent();
        String parentPath = parent != null ? parent.toString() : (hasMultipleRoots() ? "" : null);
        boolean selectable = current.toString().length() <= 1000
                && (writable ? Files.isWritable(current) : Files.isReadable(current));

        Map<String, Object> listing = new LinkedHashMap<>();
        listing.put("path", current.toString());
        listing.put("parent", parentPath);
        listing.put("selectable", selectable);
        listing.put("items", items);
        return listing;
    }

    private static Map<String, Object> localRootsListing() {
        List<Map<String, String>> items = new ArrayList<>();
        for (File root : sortedRoots()) {
            Path path = root.toPath();
            if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                String label = path.toString();
                items.add(Map.of("name", label, "path", label));
            }
        }
        Map<String, Object> listing = new LinkedHashMap<>();
        listing.put("path", "系统磁盘");
        listing.put("parent", null);
        listing.put("selectable", false);
        listing.put("items", items);
        return listing;
    }

    private static Path resolveBrowseDirectory(String requestedPath) {
        if (requestedPath == null || requestedPath.isBlank()) {
            return hasMultipleRoots() ? null : singleRoot();
        }
        String trimmed = requestedPath.trim();
        if (trimmed.length() <= 1000 && !trimmed.startsWith("//") && !trimmed.startsWith("\\\\")) {
            try {
                Path candidate = Paths.get(trimmed);
                if (candidate.isAbsolute()) {
                    while (candidate != null && !Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS)) {
                        candidate = candidate.getParent();
                    }
                    if (candidate != null) {
                        return localDirectory(candidate.toString());
                    }
                }
            } catch (InvalidPathException | IOException ignored) {
                // 输入了尚未创建或含特殊链接的路径时，回退到系统根目录浏览
            }
        }
        return hasMultipleRoots() ? null : singleRoot();
    }

    private static boolean isBrowsableChild(Path child) {
        try {
            if (!Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) return false;
            var attrs = Files.readAttributes(child, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return !attrs.isSymbolicLink() && !attrs.isOther();
        } catch (IOException | SecurityException ignored) {
            return false;
        }
    }

    private static File[] sortedRoots() {
        File[] roots = File.listRoots();
        if (roots == null) return new File[0];
        Arrays.sort(roots, Comparator.comparing(File::getPath, String.CASE_INSENSITIVE_ORDER));
        return roots;
    }

    private static boolean hasMultipleRoots() {
        File[] roots = File.listRoots();
        return roots != null && roots.length > 1;
    }

    private static Path singleRoot() {
        File[] roots = File.listRoots();
        return (roots != null && roots.length == 1) ? roots[0].toPath() : Paths.get("/");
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
