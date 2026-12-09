package com.siwei.transfer;

import com.siwei.protocol.ControlledPaths;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

final class PushSource {
    private static final int MAX_ENTRIES = 5_000;
    private static final int MAX_DEPTH = 32;

    private PushSource() { }

    static String relative(String value) {
        ControlledPaths.relative(value);
        if (value.length() > 1000 || value.codePoints().anyMatch(c -> c == 0xfffe || c == 0xffff
                || (c >= 0xd800 && c <= 0xdfff))) throw new IllegalArgumentException();
        for (String segment : value.split("/")) {
            Path name = Path.of(segment);
            if (name.getRoot() != null || name.getNameCount() != 1 || !segment.equals(name.toString())
                    || segment.startsWith(".sharing-")) throw new IllegalArgumentException();
        }
        return value;
    }

    static Path resolve(Path root, String relative) throws IOException {
        Path path = root;
        for (String segment : relative(relative).split("/")) {
            path = path.resolve(segment);
            var attributes = attributes(path);
            if (attributes.isSymbolicLink() || attributes.isOther()
                    || (!attributes.isDirectory() && !attributes.isRegularFile()))
                throw new AccessDeniedException("LINK_OR_SPECIAL_FILE");
        }
        Path real = path.toRealPath();
        if (!real.startsWith(root) || !real.equals(path)) throw new AccessDeniedException("SOURCE_OUTSIDE_ROOT");
        return path;
    }

    static List<Map<String, Object>> tree(Path root, String relative, boolean recursive) throws IOException {
        Path directory = relative.isEmpty() ? root : resolve(root, relative);
        if (!attributes(directory).isDirectory()) throw new NotDirectoryException(relative);
        Map<String, Map<String, Object>> entries = new TreeMap<>();
        list(root, directory, relative, recursive, 0, new int[1], entries);
        return new ArrayList<>(entries.values());
    }

    private static void list(Path root, Path directory, String prefix, boolean recursive, int depth,
                             int[] visited, Map<String, Map<String, Object>> entries) throws IOException {
        try (DirectoryStream<Path> children = Files.newDirectoryStream(directory)) {
            for (Path path : children) {
                if (++visited[0] > MAX_ENTRIES) throw new TreeLimitExceeded();
                String key = prefix.isEmpty() ? path.getFileName().toString() : prefix + "/" + path.getFileName();
                try { relative(key); }
                catch (IllegalArgumentException invalid) { continue; }
                var attributes = attributes(path);
                if (attributes.isSymbolicLink() || attributes.isOther()) continue;
                if (attributes.isDirectory()) {
                    if (depth == MAX_DEPTH) throw new TreeLimitExceeded();
                    Path checked = resolve(root, key);
                    entries.put(key, Map.of("path", key, "type", "DIRECTORY"));
                    if (recursive) list(root, checked, key, true, depth + 1, visited, entries);
                } else if (attributes.isRegularFile()) {
                    if (depth == MAX_DEPTH) throw new TreeLimitExceeded();
                    entries.put(key, Map.of("path", key, "type", "FILE", "sizeBytes", attributes.size()));
                }
            }
        } catch (DirectoryIteratorException error) { throw error.getCause(); }
    }

    private static BasicFileAttributes attributes(Path path) throws IOException {
        return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }

    static final class TreeLimitExceeded extends IOException {
        TreeLimitExceeded() { super("SOURCE_TREE_LIMIT"); }
    }
}
