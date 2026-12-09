package com.siwei.transfer;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.*;

class PushProcessorTest {
    @TempDir Path root;
    private final PushProcessor processor = new PushProcessor(null, null, null, new TransferSettings(), null);

    @Test void completionMarkerIsOnePortableFilename() {
        assertThat(DeliveryManifest.markerName("任务 01")).isEqualTo("任务 01.ok");
        for (String id : List.of("../escape", "a/b", "a\\b", "a:b", "file\n", "NUL", "COM¹.log",
                ".sharing-manifest", "中".repeat(85))) {
            assertThatThrownBy(() -> DeliveryManifest.markerName(id)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    private Task task(String... paths) {
        Task task = new Task();
        List<Map<String, Object>> products = new ArrayList<>();
        for (int i = 0; i < paths.length; i++) products.add(Map.of("product_id", "p" + i, "product_path", paths[i]));
        task.products = products;
        return task;
    }

    @Test void scansNestedFilesAndRejectsOverlappingProducts() throws Exception {
        Files.createDirectories(root.resolve("a/nested"));
        Files.writeString(root.resolve("a/nested/data.bin"), "original");
        assertThat(processor.scan(root, task("a"))).hasSize(1);
        assertThatThrownBy(() -> processor.scan(root, task("a", "a/nested")))
                .isInstanceOf(java.io.IOException.class).hasMessage("PRODUCT_PATH_OVERLAP");
    }

    @Test void repeatedSchedulerProductsAreTransferredOnce() throws Exception {
        Files.createDirectories(root.resolve("a/nested"));
        Files.writeString(root.resolve("a/nested/data.bin"), "original");
        Task task = task("a");
        task.xmlCompletionUrl = "http://127.0.0.1/doComplete";
        task.products.add(task.products.get(0));
        assertThat(processor.scan(root, task)).hasSize(1);
        assertThat(processor.scanDirectories(root, task)).containsExactly("p0/nested");
        assertThat(task.products).hasSize(2);
    }

    @Test void changedContentWithSameSizeCannotMatchFrozenSnapshot() throws Exception {
        Files.createDirectories(root.resolve("a"));
        Path file = root.resolve("a/data.bin");
        Files.writeString(file, "original");
        Task task = task("a");
        var frozen = processor.scan(root, task);
        Files.writeString(file, "replaced");
        assertThatThrownBy(() -> processor.verifySource(root, task, frozen, processor.scanDirectories(root, task)))
                .isInstanceOf(java.io.IOException.class).hasMessage("SOURCE_CHANGED");
    }

    @Test void sourceCollectionChangesAfterFreezeAreRejected() throws Exception {
        Files.createDirectories(root.resolve("a"));
        Files.writeString(root.resolve("a/first.bin"), "first");
        Task task = task("a");
        var files = processor.scan(root, task);
        var dirs = processor.scanDirectories(root, task);
        Files.writeString(root.resolve("a/second.bin"), "second");
        assertThatThrownBy(() -> processor.verifySource(root, task, files, dirs))
                .isInstanceOf(PushProcessor.SourceChanged.class).hasMessage("SOURCE_SET_CHANGED");
    }

    @Test void selectionFreezesExactlyTheFilesAndTheirParents() throws Exception {
        Path nested = Files.createDirectories(root.resolve("a/nested"));
        Path other = Files.createDirectory(root.resolve("b"));
        Path selected = Files.writeString(nested.resolve("中文.bin"), "payload");
        Files.writeString(other.resolve("second.bin"), "second");
        Files.createDirectory(root.resolve("a/empty"));
        Path sibling = Files.writeString(nested.resolve("ignored.tmp"), "unselected");
        Task task = task(".");
        task.selectedFiles = List.of("b/second.bin", "a/nested/中文.bin");
        Path source = root.toRealPath();
        var files = processor.scan(source, task);
        var dirs = processor.scanDirectories(source, task);
        assertThat(files).extracting(file -> file.path).containsExactly("a/nested/中文.bin", "b/second.bin");
        assertThat(dirs).containsExactly("p0/a", "p0/a/nested", "p0/b");
        Files.delete(sibling);
        Files.writeString(other.resolve("after-precheck.bin"), "unselected");
        processor.verifySource(source, task, files, dirs);
        Files.writeString(selected, "changed");
        assertThatThrownBy(() -> processor.verifySource(source, task, files, dirs)).hasMessage("SOURCE_CHANGED");
        Files.delete(selected);
        assertThatThrownBy(() -> processor.verifySource(source, task, files, dirs)).hasMessage("SOURCE_CHANGED");
        task.selectedFiles = List.of("a/nested");
        assertThatThrownBy(() -> processor.scan(source, task))
                .isInstanceOf(java.io.IOException.class).hasMessage("LINK_OR_SPECIAL_FILE");
    }

    @Test void rejectsEmptyAndTemporaryFiles() throws Exception {
        Files.createDirectories(root.resolve("a"));
        assertThatThrownBy(() -> processor.scan(root, task("a")))
                .isInstanceOf(java.io.IOException.class).hasMessage("EMPTY_PRODUCT");
        Files.write(root.resolve("a/empty.bin"), new byte[0]);
        assertThatThrownBy(() -> processor.scan(root, task("a")))
                .isInstanceOf(java.io.IOException.class).hasMessage("EMPTY_OR_TEMPORARY_FILE");
        Files.delete(root.resolve("a/empty.bin"));
        Files.writeString(root.resolve("a/.sharing-incomplete"), "x");
        assertThatThrownBy(() -> processor.scan(root, task("a")))
                .isInstanceOf(java.io.IOException.class).hasMessage("EMPTY_OR_TEMPORARY_FILE");
    }
}
