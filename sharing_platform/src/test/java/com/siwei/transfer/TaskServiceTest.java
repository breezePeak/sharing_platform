package com.siwei.transfer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.siwei.endpoint.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TaskServiceTest {
    private final ObjectMapper json = new ObjectMapper();
    private final TransferJpa db = mock(TransferJpa.class);
    private final TransferTaskRepository tasks = mock(TransferTaskRepository.class);
    private final TransferProductRepository products = mock(TransferProductRepository.class);
    private final TransferNotificationRepository notifications = mock(TransferNotificationRepository.class);
    private final EndpointRepository endpoints = mock(EndpointRepository.class);
    private final EndpointRevisionRepository revisions = mock(EndpointRevisionRepository.class);
    private final TransferSettings settings = new TransferSettings();
    private final TransferCallers callers = mock(TransferCallers.class);
    private final PushRouteService routes = mock(PushRouteService.class);
    private final TaskService service;

    TaskServiceTest() {
        TransferSettings.Caller caller = new TransferSettings.Caller();
        caller.setEndpointIds(Set.of("endpoint"));
        caller.setNotificationUrl("http://127.0.0.1:9000/ack");
        when(callers.all()).thenReturn(Map.of("test", caller));
        var route = new TransferSettings.Route();
        route.setEndpointId("endpoint");
        route.setSourceRoot(System.getProperty("java.io.tmpdir"));
        route.setTargetRoot("/a");
        route.setEnabled(true);
        when(routes.find("weather")).thenReturn(route);
        when(routes.entry("weather")).thenReturn(new PushRouteService.Entry(route, 1, false, null));
        service = new TaskService(json, db, tasks, products, notifications,
                mock(PlatformTransactionManager.class), settings, callers, endpoints, revisions, List.of(), new PullSettings(),
                mock(PullStore.class), mock(PullListenerService.class), routes, mock(PushCallbackService.class), mock(PullSchedulerCallbacks.class));
    }

    @Test void routesAndConnectionCredentialsAreServerSideAndXxeIsRejected() {
        String xxe = "<!DOCTYPE taskNotice [<!ENTITY xxe SYSTEM 'file:///etc/passwd'>]><taskNotice><taskId>&xxe;</taskId></taskNotice>";
        assertThatThrownBy(() -> service.parseXml(xxe)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.parseJson("{" + "x".repeat(32769) + "}"))
                .isInstanceOf(ResponseStatusException.class);
    }

    @Test void schedulerTaskNoticeParsesDocumentFieldsAndKeepsTransferSettingsServerSide() {
        String notice = "<root><taskId>任务 01</taskId><type>P6A</type><fileCount>1</fileCount>"
                + "<satellite>GF7</satellite><orbitId>123</orbitId><sensorId>CCD</sensorId>"
                + "<createTime>2020-05-17 16:52:32</createTime><rtaskId>request-01</rtaskId>"
                + "<productList><product><productId>12345678901234567890123456789012</productId>"
                + "<productName>产品名称</productName><productPath>batch/产品</productPath></product></productList></root>";
        var parsed = service.parseXml(notice);
        assertThat(parsed.path("taskId").asText()).isEqualTo("任务 01");
        assertThat(parsed.path("type").asText()).isEqualTo("P6A");
        assertThat(parsed.path("xmlMetadata")).isEqualTo(json.createObjectNode().put("createTime", "2020-05-17 16:52:32")
                .put("satellite", "GF7").put("orbitId", "123").put("sensorId", "CCD").put("rtaskId", "request-01"));
        assertThat(parsed.path("products").get(0).path("productName").asText()).isEqualTo("产品名称");
        assertThat(parsed.has("sourceRoot") || parsed.has("targetPath") || parsed.has("endpointId")).isFalse();
        for (String invalid : List.of(notice.replace("2020-05-17", "2020-02-30"),
                notice.replace("<productName>产品名称</productName>", ""),
                notice.replace("productList", "ProductList"),
                notice.replace("<fileCount>1", "<fileCount>2"),
                notice.replace("</root>", "<targetPath>outside</targetPath></root>")))
            assertThatThrownBy(() -> service.parseXml(invalid)).isInstanceOf(ResponseStatusException.class);
    }

    @Test void selectedTaskNoticeRequiresAnExactVersionedFileList() throws Exception {
        String notice = "<root><taskId>selection</taskId><type>weather</type><fileCount>1</fileCount>"
                + "<createTime>2020-05-17 16:52:32</createTime><routeVersion>web-7</routeVersion>"
                + "<productList><product><productId>12345678901234567890123456789012</productId>"
                + "<productName>产品名称</productName><productPath>.</productPath>"
                + "<fileList><file>目录/ 中文&amp;.bin</file><file>a.bin</file></fileList></product></productList></root>";
        var parsed = service.parseXml(notice);
        assertThat(parsed.path("selectedFiles")).isEqualTo(json.readTree("[\"a.bin\",\"目录/ 中文&.bin\"]"));
        assertThat(parsed.path("routeVersion").asText()).isEqualTo("web-7");
        for (String malformed : List.of(notice.replace("目录/ 中文&amp;.bin", "../escape.bin"),
                notice.replace("目录/ 中文&amp;.bin", "A.BIN"), notice.replace("目录/ 中文&amp;.bin", "/absolute.bin"),
                notice.replace("<file>目录/ 中文&amp;.bin</file><file>a.bin</file>", ""),
                notice.replace("<routeVersion>web-7</routeVersion>", ""), notice.replace("<productPath>.</productPath>", "<productPath>dir</productPath>"))) {
            assertThatThrownBy(() -> service.parseXml(malformed)).hasMessageContaining("INVALID_TASK");
        }
        assertThatThrownBy(() -> service.accept("test", parsed, notice, "XML")).hasMessageContaining("ROUTE_VERSION_CHANGED");
        verifyNoInteractions(db);
    }

    @Test void repositoryTreeUsesTheCallerRouteAndReturnsOnlyRelativePaths(@TempDir Path root) throws Exception {
        Files.createDirectories(root.resolve("a/空目录"));
        Files.writeString(root.resolve("a/中文.bin"), "123");
        var route = routes.find("weather");
        route.setSourceRoot(root.toString());
        route.setEnabled(true);
        var endpoint = new Endpoint(); endpoint.enabled = true;
        when(endpoints.findById("endpoint")).thenReturn(Optional.of(endpoint));

        var tree = service.pushSourceTree("weather", "", true);
        assertThat(tree).containsEntry("routeVersion", "1").containsEntry("entries", List.of(
                Map.of("path", "a", "type", "DIRECTORY"), Map.of("path", "a/中文.bin", "type", "FILE", "sizeBytes", 3L),
                Map.of("path", "a/空目录", "type", "DIRECTORY")));
        assertThat(service.pushSourceTree("weather", "", false)).containsEntry("entries",
                List.of(Map.of("path", "a", "type", "DIRECTORY")));
        assertThat(service.pushSourceTree("weather", "a", false)).containsEntry("entries", List.of(
                Map.of("path", "a/中文.bin", "type", "FILE", "sizeBytes", 3L), Map.of("path", "a/空目录", "type", "DIRECTORY")));
        assertThatThrownBy(() -> service.pushSourceTree("weather", "../", true)).hasMessageContaining("INVALID_SOURCE_PATH");
        assertThatThrownBy(() -> service.pushSourceTree("weather", "a/中文.bin", true)).hasMessageContaining("SOURCE_PATH_NOT_FOUND");
        assertThatThrownBy(() -> service.resolveOptionalCaller("unprivileged")).hasMessageContaining("CALLER_NOT_CONFIGURED");
    }

    @Test void largeRepositoriesRejectFullTraversalAndStillAllowBrowsingFolders(@TempDir Path root) throws Exception {
        Path directory = root;
        for (int i = 0; i < 33; i++) directory = Files.createDirectory(directory.resolve("d"));
        assertThatThrownBy(() -> PushSource.tree(root.toRealPath(), "", true)).hasMessageContaining("SOURCE_TREE_LIMIT");
        assertThat(PushSource.tree(root.toRealPath(), "d", true)).hasSize(32);
        for (int i = 0; i < 5000; i++) Files.createFile(root.resolve("file-" + i));
        assertThatThrownBy(() -> PushSource.tree(root.toRealPath(), "", false)).hasMessageContaining("SOURCE_TREE_LIMIT");
    }

    @Test void repositoryTreesExcludeLinksAndRejectLinkedSelections(@TempDir Path root) throws Exception {
        Path directory = Files.createDirectory(root.resolve("directory"));
        Files.writeString(directory.resolve("file.bin"), "payload");
        Path link = root.resolve("link");
        try { Files.createSymbolicLink(link, directory); }
        catch (java.io.IOException | UnsupportedOperationException e) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "Symbolic links unavailable: " + e.getClass().getSimpleName());
        }
        assertThat(PushSource.tree(root.toRealPath(), "", true)).extracting(entry -> entry.get("path"))
                .containsExactly("directory", "directory/file.bin");
        assertThatThrownBy(() -> PushSource.resolve(root.toRealPath(), "link/file.bin")).hasMessage("LINK_OR_SPECIAL_FILE");
    }

    @Test void resolvesTheSoleCallerAndRejectsAmbiguousOrUnknownCallers() {
        assertThat(service.resolveCaller(null)).isEqualTo("test");
        assertThat(service.resolveCaller("test")).isEqualTo("test");
        assertThat(service.resolveOptionalCaller(null)).isEqualTo("test");
        assertThatThrownBy(() -> service.resolveCaller("unknown"))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("CALLER_NOT_CONFIGURED");
        var configured = callers.all().get("test");
        when(callers.all()).thenReturn(Map.of("test", configured, "other", new TransferSettings.Caller()));
        assertThat(service.resolveCaller("other")).isEqualTo("other");
        assertThat(service.resolveOptionalCaller(null)).isNull();
        assertThatThrownBy(() -> service.resolveCaller(null))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("CALLER_REQUIRED");
        when(callers.all()).thenReturn(Map.of());
        assertThat(service.resolveOptionalCaller(null)).isNull();
        assertThatThrownBy(() -> service.resolveCaller(null)).isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(((ResponseStatusException) e).getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
    }

    @Test void noProductionProcessorCannotPersistAnUnrunnableTask() {
        String request = "{\"taskId\":\"a\",\"direction\":\"PUSH\",\"endpointId\":\"endpoint\",\"sourceCode\":\"weather\",\"targetPath\":\"a\",\"products\":[{\"productId\":\"p\",\"productPath\":\"p\"}]}";
        assertThatThrownBy(() -> service.accept("test", service.parseJson(request), request, "JSON"))
                .isInstanceOf(ResponseStatusException.class).satisfies(e -> assertThat(((ResponseStatusException) e).getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
        verifyNoInteractions(db);
    }

    @Test void injectedIdentifierAndUnknownFieldsAreRejectedBeforeDatabaseAccess() {
        String injected = "{\"taskId\":\"x'; DROP TABLE transfer_task;--\",\"direction\":\"PUSH\",\"endpointId\":\"endpoint\"}";
        String unknown = "{\"taskId\":\"ok\",\"direction\":\"PUSH\",\"sourceCode\":\"weather\",\"endpointId\":\"endpoint\",\"callbackUrl\":\"http://evil\"}";
        assertThatThrownBy(() -> service.accept("test", service.parseJson(injected), injected, "JSON"))
                .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.accept("test", service.parseJson(unknown), unknown, "JSON"))
                .isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(db);
    }

    @Test void directoryAliasesAreRejectedAtIntake() {
        for (String request : List.of(
                "{\"taskId\":\"a\",\"direction\":\"PUSH\",\"endpointId\":\"endpoint\",\"sourceCode\":\"weather\",\"sourceRoot\":\"local\"}",
                "{\"taskId\":\"b\",\"direction\":\"PULL\",\"endpointId\":\"endpoint\",\"listenerId\":\"listener\",\"targetPath\":\"delivery\"}",
                "{\"taskId\":\"c\",\"direction\":\"PULL\",\"endpointId\":\"endpoint\",\"listenerId\":\"listener\",\"sourceId\":\"legacy\"}")) {
            assertThatThrownBy(() -> service.accept("test", service.parseJson(request), request, "JSON"))
                    .hasMessageContaining("INVALID_TASK");
        }
        verifyNoInteractions(db);
    }

    @Test void fileCountMustMatchProductCount() {
        String request = "{\"taskId\":\"count\",\"direction\":\"PUSH\",\"endpointId\":\"endpoint\",\"sourceCode\":\"weather\",\"targetPath\":\"a\",\"fileCount\":2,\"products\":[{\"productId\":\"p\",\"productPath\":\"p\"}]}";
        assertThatThrownBy(() -> service.accept("test", service.parseJson(request), request, "JSON"))
                .isInstanceOf(ResponseStatusException.class).satisfies(e -> assertThat(((ResponseStatusException) e).getStatus()).isEqualTo(HttpStatus.BAD_REQUEST));
    }

    @Test void stoppingNewPushIntakeKeepsExistingProcessorOutOfAcceptancePath() {
        settings.setPushIntakeEnabled(false);
        TaskProcessor processor = new TaskProcessor() {
            public String direction() { return "PUSH"; }
            public Result process(Task task) { return new Result("SUCCEEDED", "COMPLETE", null, null); }
        };
        TaskService stopped = new TaskService(json, db, tasks, products, notifications,
                mock(PlatformTransactionManager.class), settings, callers, endpoints, revisions,
                List.of(processor), new PullSettings(), mock(PullStore.class), mock(PullListenerService.class),
                routes, mock(PushCallbackService.class), mock(PullSchedulerCallbacks.class));
        String request = "{\"taskId\":\"stopped\",\"direction\":\"PUSH\",\"endpointId\":\"endpoint\",\"sourceCode\":\"weather\",\"targetPath\":\"a\",\"products\":[{\"productId\":\"p\",\"productPath\":\"p\"}]}";
        assertThatThrownBy(() -> stopped.accept("test", stopped.parseJson(request), request, "JSON"))
                .isInstanceOf(ResponseStatusException.class).satisfies(e -> assertThat(((ResponseStatusException) e).getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
        verifyNoInteractions(db);
    }
}
