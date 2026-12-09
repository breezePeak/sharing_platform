package com.siwei;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.siwei.endpoint.*;
import com.siwei.protocol.RemoteFileClient;
import com.siwei.protocol.RemoteFileClientFactory;
import com.siwei.transfer.*;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.DriverManager;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DirtiesContext
class PushIT {
    private static final String URL = TestDatabase.requireUrl(System.getenv());
    private static final String USER = TestDatabase.require(System.getenv(), "TEST_DB_USERNAME");
    private static final String PASSWORD = TestDatabase.require(System.getenv(), "TEST_DB_PASSWORD");
    private static final String SCHEMA = "push_it_" + UUID.randomUUID().toString().replace("-", "");
    private static final Path SOURCE;
    private static final AtomicBoolean refusePrecheckAck = new AtomicBoolean();
    private static final AtomicBoolean refuseCompleteAck = new AtomicBoolean();
    private static final String SLOW_XML_PUSH = "xml-slow-callback";
    private static volatile CountDownLatch slowAskReceived, releaseSlowAsk;
    private static HttpServer receiver;
    static {
        try { SOURCE = Files.createTempDirectory("push-it-source-"); }
        catch (java.io.IOException error) { throw new ExceptionInInitializerError(error); }
    }

    private static synchronized int receiverPort() {
        if (receiver == null) try {
            receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            receiver.createContext("/notify", exchange -> {
                var node = new ObjectMapper().readTree(exchange.getRequestBody());
                String stage = node.path("stage").asText();
                String id = (refusePrecheckAck.get() && stage.equals("PRECHECK")
                        || refuseCompleteAck.get() && stage.equals("COMPLETE"))
                        ? "wrong" : node.path("notificationId").asText();
                byte[] ack = ("{\"accepted\":true,\"notificationId\":\"" + id + "\",\"taskRecordId\":\""
                        + node.path("taskRecordId").asText() + "\"}").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, ack.length);
                try (var out = exchange.getResponseBody()) { out.write(ack); }
            });
            for (String path : List.of("/doAsk", "/doComplete")) {
                receiver.createContext(path, exchange -> {
                    try {
                        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                        boolean slow = body.contains("<taskId>" + SLOW_XML_PUSH + "</taskId>");
                        if (slow && path.equals("/doAsk")) {
                            slowAskReceived.countDown();
                            try { releaseSlowAsk.await(15, TimeUnit.SECONDS); }
                            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                        }
                        exchange.sendResponseHeaders(slow ? 503 : 204, -1);
                    } finally { exchange.close(); }
                });
            }
            receiver.start();
        } catch (java.io.IOException error) { throw new IllegalStateException(error); }
        return receiver.getAddress().getPort();
    }

    @DynamicPropertySource static void properties(DynamicPropertyRegistry p) {
        p.add("spring.datasource.url", () -> URL); p.add("spring.datasource.username", () -> USER);
        p.add("spring.datasource.password", () -> PASSWORD); p.add("spring.datasource.hikari.schema", () -> SCHEMA);
        p.add("spring.flyway.default-schema", () -> SCHEMA);
        p.add("platform.transfers.callers.push.notification-url", () -> "http://127.0.0.1:" + receiverPort() + "/notify");
        p.add("platform.transfers.callers.push.xml-feedback-url", () -> "http://127.0.0.1:" + receiverPort() + "/doAsk");
        p.add("platform.transfers.callers.push.xml-completion-url", () -> "http://127.0.0.1:" + receiverPort() + "/doComplete");
    }

    @Autowired EndpointService endpoints;
    @Autowired EndpointRevisionRepository revisions;
    @Autowired PushProcessor push;
    // Independent SQL is retained for scheduler/ACK fault injection and database assertions.
    @Autowired JdbcTemplate db;
    @Autowired TaskService tasks;
    @Autowired TaskWorker worker;
    @Autowired NotificationDispatcher notifications;
    @Autowired TransferCallers transferCallers;
    @Autowired TransferSettings transferSettings;
    @Autowired MockMvc mvc;
    @Autowired RemoteFileClientFactory clients;
    @Autowired ObjectMapper json;
    @Autowired PushStore store;
    @Autowired TransferTaskRepository taskRecords;
    @Autowired TransferFileRepository fileRecords;
    @TempDir Path remoteRoot;

    @ParameterizedTest @EnumSource(EndpointRevision.Protocol.class)
    void pushesNestedProductsWithManifestAndReady(EndpointRevision.Protocol protocol) throws Exception {
        Path first = SOURCE.resolve("one"), second = SOURCE.resolve("two");
        Files.createDirectories(first.resolve("nested")); Files.createDirectories(first.resolve("empty"));
        Files.createDirectories(second);
        Files.writeString(first.resolve("nested/a.bin"), "first payload");
        Files.writeString(second.resolve("b.bin"), "second payload");
        try (ProtocolServers server = new ProtocolServers(remoteRoot, protocol, ProtocolServers.Mode.NORMAL)) {
            EndpointForm form = server.form(protocol);
            String endpointId = endpoints.save(null, form);
            String revisionId = revisions.findByEndpointIdAndRevision(endpointId, 1).orElseThrow().id;
            Task task = task(endpointId, revisionId);
            task.taskId = "推送任务 " + protocol;
            db.update("UPDATE transfer_task SET external_task_id=? WHERE id=?", task.taskId, task.taskRecordId);
            TaskProcessor.Result precheck = push.process(task);
            assertThat(precheck.status).describedAs("precheck: %s / %s", precheck.errorType, precheck.errorDetail)
                    .isEqualTo("WAITING_FEEDBACK");
            assertThat(remoteRoot.resolve("deliver/weather/" + task.taskRecordId).resolve(task.taskId + ".ok")).doesNotExist();
            task.phase = "PRECHECK_ACKED";
            assertThat(push.process(task).status).isEqualTo("SUCCEEDED");
            Path delivered = remoteRoot.resolve("deliver/weather/" + task.taskRecordId);
            assertThat(Files.readString(delivered.resolve("p1/nested/a.bin"))).isEqualTo("first payload");
            assertThat(Files.readString(delivered.resolve("p2/b.bin"))).isEqualTo("second payload");
            assertThat(Files.isDirectory(delivered.resolve("p1/empty"))).isTrue();
            assertThat(delivered.resolve(task.taskId + ".ok")).isEmptyFile();
            assertThat(delivered.resolve("_READY")).doesNotExist();
            assertThat(Files.readString(delivered.resolve("_manifest.xml"))).contains(
                    "<manifest version=\"2\"", "taskId=\"" + task.taskId + "\"", "taskRecordId=\"" + task.taskRecordId + "\"",
                    "direction=\"PUSH\"", "productCount=\"2\"", "<directory path=\"p1/empty\"/>",
                    "path=\"p1/nested/a.bin\" size=\"13\"", "sha256=\"" + sha256("first payload") + "\"", "productId=\"p1\"");
            assertThat(db.queryForObject("SELECT count(*) FROM transfer_file WHERE task_id=? AND verified", Integer.class, task.taskRecordId)).isEqualTo(2);
            assertThat(push.process(task).status).isEqualTo("SUCCEEDED");
        }
    }

    @Test void sameSizeSourceChangeAfterPrecheckNeverPublishes() throws Exception {
        Path product = SOURCE.resolve("changed"); Files.createDirectories(product);
        Files.writeString(product.resolve("a.bin"), "original");
        try (ProtocolServers server = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.NORMAL)) {
            EndpointForm form = server.form(EndpointRevision.Protocol.FTP);
            String endpointId = endpoints.save(null, form);
            Task task = task(endpointId, revisions.findByEndpointIdAndRevision(endpointId, 1).orElseThrow().id);
            task.products = List.of(Map.of("product_id", "p1", "product_path", "changed"));
            assertThat(push.process(task).status).isEqualTo("WAITING_FEEDBACK");
            Files.writeString(product.resolve("a.bin"), "replaced");
            task.phase = "PRECHECK_ACKED";
            assertThatThrownBy(() -> push.process(task)).isInstanceOf(PushProcessor.SourceChanged.class);
            assertThat(remoteRoot.resolve("deliver/weather/" + task.taskRecordId).resolve(task.taskId + ".ok")).doesNotExist();
        }
    }

    @ParameterizedTest @EnumSource(EndpointRevision.Protocol.class)
    void sameSizeCorruptTargetNeverPublishes(EndpointRevision.Protocol protocol) throws Exception {
        Path product = SOURCE.resolve("corrupt"); Files.createDirectories(product);
        Files.writeString(product.resolve("a.bin"), "original");
        Path other = SOURCE.resolve("corrupt-other"); Files.createDirectories(other);
        Files.writeString(other.resolve("b.bin"), "original");
        try (ProtocolServers server = new ProtocolServers(remoteRoot, protocol, ProtocolServers.Mode.NORMAL)) {
            EndpointForm form = server.form(protocol);
            String endpointId = endpoints.save(null, form);
            Task task = task(endpointId, revisions.findByEndpointIdAndRevision(endpointId, 1).orElseThrow().id);
            task.products = List.of(Map.of("product_id", "p1", "product_path", "corrupt"),
                    Map.of("product_id", "p2", "product_path", "corrupt-other"));
            assertThat(push.process(task).status).isEqualTo("WAITING_FEEDBACK");
            Path delivered = remoteRoot.resolve("deliver/weather/" + task.taskRecordId);
            Files.createDirectories(delivered.resolve("p2"));
            Files.writeString(delivered.resolve("p2/b.bin"), "replaced");
            task.phase = "PRECHECK_ACKED";
            assertThatThrownBy(() -> push.process(task)).isInstanceOf(java.io.IOException.class).hasMessage("TARGET_HASH_MISMATCH");
            assertThat(delivered.resolve(task.taskId + ".ok")).doesNotExist();
        }
    }

    @Test void extraTargetFileBlocksWholePublication() throws Exception {
        Path product = SOURCE.resolve("extra"); Files.createDirectories(product);
        Files.writeString(product.resolve("a.bin"), "payload");
        try (ProtocolServers server = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.NORMAL)) {
            EndpointForm form = server.form(EndpointRevision.Protocol.FTP);
            String endpointId = endpoints.save(null, form);
            Task task = task(endpointId, revisions.findByEndpointIdAndRevision(endpointId, 1).orElseThrow().id);
            task.products = List.of(Map.of("product_id", "p1", "product_path", "extra"));
            assertThat(push.process(task).status).isEqualTo("WAITING_FEEDBACK");
            Path delivered = remoteRoot.resolve("deliver/weather/" + task.taskRecordId);
            Files.createDirectories(delivered);
            Files.writeString(delivered.resolve("intruder.bin"), "unexpected");
            task.phase = "PRECHECK_ACKED";
            assertThatThrownBy(() -> push.process(task)).isInstanceOf(java.io.IOException.class).hasMessage("EXTRA_TARGET_FILE");
            assertThat(delivered.resolve(task.taskId + ".ok")).doesNotExist();
        }
    }

    @Test void targetWithoutReadbackIsRejectedBeforeBusinessFiles() throws Exception {
        Path product = SOURCE.resolve("writeonly"); Files.createDirectories(product);
        Files.writeString(product.resolve("a.bin"), "payload");
        try (ProtocolServers server = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.SFTP, ProtocolServers.Mode.WRITE_ONLY)) {
            EndpointForm form = server.form(EndpointRevision.Protocol.SFTP);
            String endpointId = endpoints.save(null, form);
            Task task = task(endpointId, revisions.findByEndpointIdAndRevision(endpointId, 1).orElseThrow().id);
            task.products = List.of(Map.of("product_id", "p1", "product_path", "writeonly"));
            assertThat(push.process(task).status).isEqualTo("REJECTED");
            assertThat(Files.exists(remoteRoot.resolve("deliver/weather/" + task.taskRecordId))).isFalse();
        }
    }

    @Test void acceptedTaskKeepsEndpointRevisionAfterDisable() throws Exception {
        Path product = SOURCE.resolve("snapshot"); Files.createDirectories(product);
        Files.writeString(product.resolve("a.bin"), "snapshot payload");
        try (ProtocolServers server = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.NORMAL)) {
            EndpointForm form = server.form(EndpointRevision.Protocol.FTP);
            String endpointId = endpoints.save(null, form);
            Task task = task(endpointId, revisions.findByEndpointIdAndRevision(endpointId, 1).orElseThrow().id);
            task.products = List.of(Map.of("product_id", "p1", "product_path", "snapshot"));
            assertThat(push.process(task).status).isEqualTo("WAITING_FEEDBACK");
            endpoints.toggle(endpointId, 1);
            task.phase = "PRECHECK_ACKED";
            assertThat(push.process(task).status).isEqualTo("SUCCEEDED");
            configureWeather(endpointId);
            String request = "{\"taskId\":\"new-after-disable\",\"direction\":\"PUSH\",\"endpointId\":\"" + endpointId
                    + "\",\"targetPath\":\"deliver\","
                    + "\"products\":[{\"productId\":\"p1\",\"productPath\":\"snapshot\"}]}";
            assertThatThrownBy(() -> tasks.accept("push", tasks.parseJson(request), request, "JSON"))
                    .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        }
    }

    @ParameterizedTest @EnumSource(EndpointRevision.Protocol.class)
    void readyRenameSucceededButReplyLostReconcilesWithoutReupload(EndpointRevision.Protocol protocol) throws Exception {
        Path product = SOURCE.resolve("lost-reply"); Files.createDirectories(product);
        Files.writeString(product.resolve("a.bin"), "fixed content");
        try (ProtocolServers server = new ProtocolServers(remoteRoot, protocol, ProtocolServers.Mode.NORMAL)) {
            EndpointForm form = server.form(protocol);
            String endpointId = endpoints.save(null, form);
            Task task = task(endpointId, revisions.findByEndpointIdAndRevision(endpointId, 1).orElseThrow().id);
            task.products = List.of(Map.of("product_id", "p1", "product_path", "lost-reply"));
            assertThat(push.process(task).status).isEqualTo("WAITING_FEEDBACK");
            task.phase = "PRECHECK_ACKED";
            RemoteFileClientFactory faulty = mock(RemoteFileClientFactory.class);
            when(faulty.connect(any(EndpointRevision.class))).thenAnswer(invocation -> {
                RemoteFileClient real = clients.connect(invocation.getArgument(0));
                return java.lang.reflect.Proxy.newProxyInstance(RemoteFileClient.class.getClassLoader(),
                        new Class<?>[] {RemoteFileClient.class}, (proxy, method, arguments) -> {
                            try {
                                Object value = method.invoke(real, arguments);
                                if (method.getName().equals("rename") && ((String) arguments[1]).endsWith("/" + task.taskId + ".ok")) {
                                    assertThat(remoteRoot.resolve("deliver/weather/" + task.taskRecordId + "/_manifest.xml")).isRegularFile();
                                    real.close();
                                    throw new java.io.IOException("LOST_READY_REPLY");
                                }
                                return value;
                            } catch (java.lang.reflect.InvocationTargetException error) { throw error.getCause(); }
                        });
            });
            PushProcessor interrupted = new PushProcessor(store, json, revisions, transferSettings, faulty);
            assertThatThrownBy(() -> interrupted.process(task)).isInstanceOf(java.io.IOException.class);
            Path delivered = remoteRoot.resolve("deliver/weather/" + task.taskRecordId);
            assertThat(delivered.resolve(task.taskId + ".ok")).isEmptyFile();
            var modified = Files.getLastModifiedTime(delivered.resolve("p1/a.bin"));
            assertThat(push.process(task).status).isEqualTo("SUCCEEDED");
            assertThat(Files.getLastModifiedTime(delivered.resolve("p1/a.bin"))).isEqualTo(modified);
        }
    }

    @ParameterizedTest @EnumSource(EndpointRevision.Protocol.class)
    void interruptedFileStreamRestartsSameFileAndPublishesOnce(EndpointRevision.Protocol protocol) throws Exception {
        Path product = SOURCE.resolve("interrupted"); Files.createDirectories(product);
        Files.writeString(product.resolve("a.bin"), "long enough to break midstream");
        try (ProtocolServers server = new ProtocolServers(remoteRoot, protocol, ProtocolServers.Mode.NORMAL)) {
            EndpointForm form = server.form(protocol);
            String endpointId = endpoints.save(null, form);
            Task task = task(endpointId, revisions.findByEndpointIdAndRevision(endpointId, 1).orElseThrow().id);
            task.products = List.of(Map.of("product_id", "p1", "product_path", "interrupted"));
            assertThat(push.process(task).status).isEqualTo("WAITING_FEEDBACK");
            task.phase = "PRECHECK_ACKED";
            RemoteFileClientFactory faulty = mock(RemoteFileClientFactory.class);
            when(faulty.connect(any(EndpointRevision.class))).thenAnswer(invocation -> {
                RemoteFileClient real = clients.connect(invocation.getArgument(0));
                return java.lang.reflect.Proxy.newProxyInstance(RemoteFileClient.class.getClassLoader(),
                        new Class<?>[] {RemoteFileClient.class}, (proxy, method, arguments) -> {
                            try {
                                if (method.getName().equals("write") && ((String) arguments[0]).contains("/.sharing-file-")) {
                                    java.io.InputStream broken = new java.io.FilterInputStream((java.io.InputStream) arguments[1]) {
                                        int remaining = 4;
                                        @Override public int read(byte[] bytes, int offset, int length) throws java.io.IOException {
                                            if (remaining == 0) throw new java.io.IOException("NETWORK_LOST");
                                            int count = in.read(bytes, offset, Math.min(length, remaining));
                                            if (count > 0) remaining -= count;
                                            return count;
                                        }
                                    };
                                    return method.invoke(real, arguments[0], broken);
                                }
                                return method.invoke(real, arguments);
                            } catch (java.lang.reflect.InvocationTargetException error) { throw error.getCause(); }
                        });
            });
            PushProcessor interrupted = new PushProcessor(store, json, revisions, transferSettings, faulty);
            assertThatThrownBy(() -> interrupted.process(task)).isInstanceOf(java.io.IOException.class);
            assertThat(push.process(task).status).isEqualTo("SUCCEEDED");
            Path delivered = remoteRoot.resolve("deliver/weather/" + task.taskRecordId);
            assertThat(Files.readString(delivered.resolve("p1/a.bin"))).isEqualTo("long enough to break midstream");
            Task visible = tasks.get("test", task.taskRecordId);
            assertThat(visible.uploadedBytes).isEqualTo(visible.totalBytes);
            assertThat(visible.uploadTrafficBytes).isGreaterThan(visible.totalBytes);
            assertThat(visible.retransmittedBytes).isEqualTo(4);
            assertThat(delivered.resolve(task.taskId + ".ok")).isEmptyFile();
        }
    }

    @Test void pushEndpointChoicesFollowCallerAndRoute() throws Exception {
        var form = new EndpointForm();
        form.name = "测试推送连接"; form.host = "127.0.0.1"; form.username = "tester";
        form.password = "fixture-only"; form.isolatedFtpRoot = true;
        form.readRoot = "/in"; form.writeRoot = "/out"; form.probeDirectory = "probe";
        String destination = endpoints.save(null, form);
        String unauthorized = endpoints.save(null, form);
        form.enabled = false;
        String disabled = endpoints.save(null, form);
        form.enabled = true;
        String routeOnly = endpoints.save(null, form);
        form.probeDirectory = null;
        String noProbe = endpoints.save(null, form);
        form.writeRoot = null;
        String readOnly = endpoints.save(null, form);

        var allowed = Set.of(destination, disabled, routeOnly, noProbe, readOnly);
        var previousEndpointIds = transferCallers.all().get("push").getEndpointIds();
        db.update("UPDATE transfer_caller SET endpoint_ids=? WHERE id='push'", (Object) allowed.toArray(new String[0]));
        db.update("INSERT INTO push_route(route_type,endpoint_id,source_directory,target_root,enabled) VALUES ('choices-test',?,?,?,true)",
                routeOnly, SOURCE.toString(), "/deliver");
        try {
            db.update("INSERT INTO push_route(route_type,endpoint_id,source_directory,target_root,enabled) VALUES "
                    + "('choices-unlisted-caller',?,?,?,true),('choices-disabled-endpoint',?,?,?,true)",
                    unauthorized, SOURCE.toString(), "/deliver", disabled, SOURCE.toString(), "/deliver");
            var result = mvc.perform(get("/api/transfers/push-endpoints")).andExpect(status().isOk()).andReturn();
            var options = json.readTree(result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
            assertThat(options.path("endpoints")).isEmpty();
            mvc.perform(get("/api/transfers/push-endpoints").param("sourceCode", "choices-test").header("X-Caller-Id", "push"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.endpoints.length()").value(1))
                    .andExpect(jsonPath("$.endpoints[0].endpointId").value(routeOnly));
            mvc.perform(get("/api/transfers/push-endpoints").param("sourceCode", "choices-unlisted-caller"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.endpoints.length()").value(1))
                    .andExpect(jsonPath("$.endpoints[0].endpointId").value(unauthorized));
            var types = get("/api/transfers/push-product-types");
            var choice = "$.productTypes[?(@.sourceCode == 'choices-test')]";
            mvc.perform(types).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.callerId").value("push"))
                    .andExpect(jsonPath(choice + ".endpointId").value(routeOnly))
                    .andExpect(jsonPath(choice + ".endpointName").value("测试推送连接"))
                    .andExpect(jsonPath(choice + ".protocol").value("FTP"))
                    .andExpect(jsonPath(choice + ".targetPath").value("/deliver"))
                    .andExpect(jsonPath(choice + ".routeVersion").value("web-1"))
                    .andExpect(jsonPath(choice + ".sourceRoot").isEmpty())
                    .andExpect(jsonPath("$.productTypes[?(@.sourceCode == 'choices-unlisted-caller')].endpointId").value(unauthorized))
                    .andExpect(jsonPath("$.productTypes[?(@.sourceCode == 'choices-disabled-endpoint')]").isEmpty());
            db.update("UPDATE push_route SET enabled=false WHERE route_type='choices-test'");
            mvc.perform(get("/api/transfers/push-endpoints").param("sourceCode", "choices-test"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.endpoints").isEmpty());
            mvc.perform(types).andExpect(status().isOk()).andExpect(jsonPath(choice).isEmpty());
            mvc.perform(get("/api/transfers/push-product-types").header("X-Caller-Id", "unknown"))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("CALLER_NOT_CONFIGURED"));
            mvc.perform(get("/api/transfers/push-endpoints").header("X-Caller-Id", "unknown"))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("CALLER_NOT_CONFIGURED"));
        } finally {
            db.update("UPDATE transfer_caller SET endpoint_ids=? WHERE id='push'", (Object) previousEndpointIds.toArray(new String[0]));
            db.update("DELETE FROM push_route WHERE route_type IN ('choices-test','choices-unlisted-caller','choices-disabled-endpoint')");
        }
    }

    @Test void precheckAckGatesRealPushAndCompletionIsAcknowledged() throws Exception {
        Path product = SOURCE.resolve("workflow"); Files.createDirectories(product);
        Files.writeString(product.resolve("a.bin"), "workflow payload");
        try (ProtocolServers server = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.NORMAL)) {
            EndpointForm form = server.form(EndpointRevision.Protocol.FTP);
            String endpointId = endpoints.save(null, form);
            configureWeather(endpointId);
            String request = "{\"taskId\":\"workflow\",\"direction\":\"PUSH\",\"endpointId\":\"" + endpointId
                    + "\",\"sourceCode\":\"weather\",\"targetPath\":\"deliver\",\"fileCount\":1,"
                    + "\"products\":[{\"productId\":\"p1\",\"productPath\":\"workflow\"}]}";
            refusePrecheckAck.set(true);
            refuseCompleteAck.set(true);
            var response = mvc.perform(post("/api/transfers/tasks").contentType("application/json").content(request))
                    .andExpect(status().isAccepted()).andReturn().getResponse();
            String taskId = json.readTree(response.getContentAsString()).path("taskRecordId").asText();
            await(() -> "RETRY_WAIT".equals(db.queryForObject("SELECT status FROM transfer_notification WHERE task_id=? AND stage='PRECHECK'", String.class, taskId)));
            assertThat(Files.exists(remoteRoot.resolve("deliver/weather/" + taskId))).isFalse();
            refusePrecheckAck.set(false);
            db.update("UPDATE transfer_notification SET next_attempt_at=now() WHERE task_id=? AND stage='PRECHECK'", taskId);
            await(() -> {
                notifications.poll(); worker.poll();
                return "ACKED".equals(db.queryForObject("SELECT status FROM transfer_notification WHERE task_id=? AND stage='PRECHECK'", String.class, taskId));
            });
            await(() -> {
                worker.poll(); notifications.poll();
                return "RETRY_WAIT".equals(db.queryForObject("SELECT status FROM transfer_notification WHERE task_id=? AND stage='COMPLETE'", String.class, taskId));
            });
            Path deliveredFile = remoteRoot.resolve("deliver/weather/" + taskId + "/p1/a.bin");
            var modified = Files.getLastModifiedTime(deliveredFile);
            assertThat(tasks.get("push", taskId).phase).isEqualTo("NOTIFYING");
            refuseCompleteAck.set(false);
            db.update("UPDATE transfer_notification SET next_attempt_at=now() WHERE task_id=? AND stage='COMPLETE'", taskId);
            await(() -> {
                notifications.poll();
                return "ACKED".equals(db.queryForObject("SELECT status FROM transfer_notification WHERE task_id=? AND stage='COMPLETE'", String.class, taskId));
            });
            assertThat(Files.getLastModifiedTime(deliveredFile)).isEqualTo(modified);
            mvc.perform(get("/api/transfers/tasks/" + taskId)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.executionStatus").value("SUCCEEDED")).andExpect(jsonPath("$.phase").value("COMPLETE"))
                    .andExpect(jsonPath("$.verifiedBytes").value("workflow payload".length()));
            assertThat(Files.readString(deliveredFile)).isEqualTo("workflow payload");
            assertThat(db.queryForObject("SELECT payload FROM transfer_notification WHERE task_id=? AND stage='COMPLETE'", String.class, taskId))
                    .contains("deliver/weather/" + taskId + "/p1", "\"fileCount\":1");
            mvc.perform(get("/api/transfers/tasks/" + taskId + "/files")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.manifestFrozen").value(true));
        } finally { refusePrecheckAck.set(false); refuseCompleteAck.set(false); }
    }

    @Test void schedulerXmlPublishesRepeatedProductOnceAndCompletesEveryOriginalEntry(@TempDir Path nextSource) throws Exception {
        String productId = "e52ffd79-7c58-48c8-a6f5-a9334c0261de";
        Path source = Files.createDirectories(SOURCE.resolve("xml-product"));
        Files.writeString(source.resolve("data.bin"), "scheduler data");
        try (ProtocolServers server = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.NORMAL)) {
            EndpointForm form = server.form(EndpointRevision.Protocol.FTP);
            String legacyEndpoint = endpoints.save(null, form);
            form.writeRoot = null; form.probeDirectory = null;
            String endpoint = endpoints.save(null, form);
            Files.createDirectories(remoteRoot.resolve("deliver"));
            var caller = transferCallers.all().get("push");
            String originalFeedback = caller.getXmlFeedbackUrl(), originalCompletion = caller.getXmlCompletionUrl();
            String legacyCompletion = java.net.URI.create(originalCompletion).resolve("/old-completion").toString();
            db.update("UPDATE transfer_caller SET xml_feedback_url=?,xml_completion_url=?,endpoint_ids=endpoint_ids || ARRAY[?,?]::varchar[] WHERE id='push'",
                    java.net.URI.create(originalFeedback).resolve("/old-feedback?signature=callback-fixture").toString(),
                    legacyCompletion, legacyEndpoint, endpoint);
            db.update("INSERT INTO push_route(route_type,endpoint_id,source_directory,target_root,enabled) VALUES ('P6D-01',?,?,?,true)",
                    legacyEndpoint, SOURCE.toString(), "legacy-deliver");
            try {
                String pushPage = mvc.perform(get("/config/routes")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
                String displayedFeedback = java.net.URI.create(originalFeedback).resolve("/old-feedback").toString();
                assertThat(pushPage).contains("回调地址", "JSON 接口推送回调", "目标连接", "/legacy-deliver",
                        displayedFeedback, legacyCompletion, caller.getNotificationUrl(), "class=\"cell-inline-sub num\"")
                        .doesNotContain("写入探测目录", "callback-fixture");
                var callbackPage = mvc.perform(get("/config/push/callbacks/edit").param("caller", "push"))
                        .andExpect(status().isOk())
                        .andExpect(content().string(org.hamcrest.Matchers.containsString("href=\"/config/routes#callbacks\""))).andReturn();
                assertThat(callbackPage.getResponse().getContentAsString()).contains("value=\"" + displayedFeedback + "\"")
                        .doesNotContain("callback-fixture");
                var callbackSession = (org.springframework.mock.web.MockHttpSession) callbackPage.getRequest().getSession(false);
                String callbackCsrf = (String) callbackSession.getAttribute("endpointCsrf");
                mvc.perform(post("/config/push/callbacks").session(callbackSession).param("_csrf", callbackCsrf)
                        .param("caller", "push").param("callbackVersion", "0").param("feedbackPath", "http://other-host/doAsk"))
                        .andExpect(status().isBadRequest());
                mvc.perform(post("/config/push/callbacks").session(callbackSession).param("_csrf", callbackCsrf)
                        .param("caller", "push").param("callbackVersion", "0").param("feedbackPath", originalFeedback)
                        .param("completionPath", originalCompletion)).andExpect(redirectedUrl("/config/routes#callbacks"));
                mvc.perform(get("/config/routes")).andExpect(content().string(org.hamcrest.Matchers.containsString(originalFeedback)));
                var page = mvc.perform(get("/config/push/routes/edit").param("caller", "push").param("type", "P6D-01"))
                        .andExpect(status().isOk())
                        .andExpect(content().string(org.hamcrest.Matchers.containsString("href=\"/config/routes#push-config\""))).andReturn();
                var session = (org.springframework.mock.web.MockHttpSession) page.getRequest().getSession(false);
                mvc.perform(post("/config/push/routes").session(session).param("_csrf", (String) session.getAttribute("endpointCsrf"))
                        .param("caller", "push").param("type", "P6D-01").param("endpointId", endpoint)
                        .param("sourceRoot", SOURCE.toString()).param("targetRoot", "/deliver").param("enabled", "true")
                        .param("editing", "true").param("editVersion", "1")).andExpect(redirectedUrl("/config/routes#push-config"));
                mvc.perform(get("/api/transfers/push-endpoints").param("sourceCode", "P6D-01"))
                        .andExpect(status().isOk()).andExpect(jsonPath("$.endpoints[0].endpointId").value(endpoint));
                String entry = "<product><productId>" + productId + "</productId>"
                        + "<productName>样例产品</productName><productPath>xml-product</productPath></product>";
                String xml = "<root><taskId>scheduler-push</taskId><type>P6D-01</type><fileCount>2</fileCount>"
                        + "<createTime>2020-05-17 16:52:32</createTime><productList>" + entry + entry + "</productList></root>";
                mvc.perform(post("/api/transfers/tasks").contentType("application/xml").content(xml))
                        .andExpect(status().isAccepted());
                String id = db.queryForObject("SELECT id FROM transfer_task WHERE external_task_id='scheduler-push'", String.class);
                await(() -> "COMPLETE".equals(tasks.get("push", id).phase));
                Task finished = tasks.get("push", id);
                assertThat(finished.executionStatus).isEqualTo("SUCCEEDED");
                assertThat(finished.routeVersion).isEqualTo("web-2");
                assertThat(finished.endpointId).isEqualTo(endpoint);
                assertThat(finished.totalFiles).isEqualTo(1);
                assertThat(finished.products).hasSize(2);
                Path delivery = remoteRoot.resolve("deliver/P6D-01/" + id);
                assertThat(Files.readString(delivery.resolve(productId + "/data.bin"))).isEqualTo("scheduler data");
                assertThat(delivery.resolve("scheduler-push.ok")).isEmptyFile();
                try (var entries = Files.list(remoteRoot.resolve("deliver"))) {
                    assertThat(entries.anyMatch(p -> p.getFileName().toString().startsWith(".sharing-probe-"))).isFalse();
                }
                String completed = db.queryForObject("SELECT payload FROM transfer_notification WHERE task_id=? AND stage='COMPLETE'", String.class, id);
                assertThat(completed).containsOnlyOnce("<ProductList>").doesNotContain("<fileCount>", "<createTime>");
                assertThat(completed).contains("<productPath>deliver/P6D-01/" + id + "/" + productId);
                assertThat(completed.split("<productId>" + productId + "</productId>", -1)).hasSize(3);
                Files.writeString(Files.createDirectories(nextSource.resolve("xml-product")).resolve("data.bin"), "new rule source");
                mvc.perform(post("/config/push/routes").session(session).param("_csrf", (String) session.getAttribute("endpointCsrf"))
                        .param("caller", "push").param("type", "P6D-01").param("endpointId", endpoint)
                        .param("sourceRoot", nextSource.toString()).param("targetRoot", "/deliver")
                        .param("enabled", "true").param("editing", "true").param("editVersion", "2"))
                        .andExpect(redirectedUrl("/config/routes#push-config"));
                mvc.perform(post("/api/transfers/tasks").contentType("application/xml").content(xml.replace("scheduler-push", "updated-source")))
                        .andExpect(status().isAccepted());
                String updated = db.queryForObject("SELECT id FROM transfer_task WHERE external_task_id='updated-source'", String.class);
                await(() -> "COMPLETE".equals(tasks.get("push", updated).phase));
                assertThat(remoteRoot.resolve("deliver/P6D-01/" + updated + "/" + productId + "/data.bin")).hasContent("new rule source");
                assertThat(delivery.resolve(productId + "/data.bin")).hasContent("scheduler data");
                mvc.perform(post("/config/push/routes/archive").session(session).param("_csrf", (String) session.getAttribute("endpointCsrf"))
                        .param("caller", "push").param("type", "P6D-01").param("editVersion", "3"))
                        .andExpect(redirectedUrl("/config/routes#push-config"));
                mvc.perform(get("/api/transfers/push-endpoints").param("sourceCode", "P6D-01"))
                        .andExpect(status().isOk()).andExpect(jsonPath("$.endpoints").isEmpty());
                mvc.perform(post("/api/transfers/tasks").contentType("application/xml").content(xml.replace("scheduler-push", "deleted-route-task")))
                        .andExpect(status().isBadRequest());
                assertThat(tasks.get("push", id).executionStatus).isEqualTo("SUCCEEDED");
                mvc.perform(post("/config/push/routes").session(session).param("_csrf", (String) session.getAttribute("endpointCsrf"))
                        .param("caller", "push").param("type", "P6D-01").param("endpointId", endpoint)
                        .param("sourceRoot", SOURCE.toString()).param("targetRoot", "/deliver").param("enabled", "true"))
                        .andExpect(redirectedUrl("/config/routes#push-config"));
            } finally {
                db.update("DELETE FROM push_route WHERE route_type='P6D-01'");
                db.update("DELETE FROM push_callback WHERE caller_id='push'");
                db.update("UPDATE transfer_caller SET xml_feedback_url=?,xml_completion_url=?,endpoint_ids=? WHERE id='push'",
                        originalFeedback, originalCompletion, caller.getEndpointIds().toArray(new String[0]));
            }
        }
    }

    @Test void pushRouteBrowsesAuthorizedSftpDirectories(@TempDir Path remoteRoot) throws Exception {
        Files.createDirectories(remoteRoot.resolve("delivery/遥感/archive"));
        Files.writeString(remoteRoot.resolve("delivery/file.bin"), "data");
        try (ProtocolServers server = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.SFTP, ProtocolServers.Mode.NORMAL)) {
            EndpointForm form = server.form(EndpointRevision.Protocol.SFTP);
            form.writeRoot = "/delivery";
            form.probeDirectory = null;
            String endpoint = endpoints.save(null, form);
            var authorized = transferCallers.all().get("push").getEndpointIds().toArray(new String[0]);
            db.update("UPDATE transfer_caller SET endpoint_ids=endpoint_ids || ARRAY[?]::varchar[] WHERE id='push'", endpoint);
            try {
                var page = mvc.perform(get("/config/push/routes/new")).andExpect(status().isOk()).andReturn();
                assertThat(page.getResponse().getContentAsString()).contains("任务来源系统", "浏览远程目录",
                        "data-url=\"/config/push/routes/directories\"");
                var session = (org.springframework.mock.web.MockHttpSession) page.getRequest().getSession(false);
                String csrf = (String) session.getAttribute("endpointCsrf");
                String url = "/config/push/routes/directories";
                mvc.perform(post(url).session(session).param("_csrf", csrf).param("endpointId", endpoint)
                        .param("caller", "unknown")).andExpect(status().isForbidden());
                mvc.perform(post(url).session(session).param("_csrf", csrf).param("endpointId", endpoint)
                        .param("caller", "push")).andExpect(status().isOk())
                        .andExpect(jsonPath("$.path").value("/delivery"))
                        .andExpect(jsonPath("$.parent").value(org.hamcrest.Matchers.nullValue()))
                        .andExpect(jsonPath("$.directories", org.hamcrest.Matchers.contains("遥感")));
                mvc.perform(post(url).session(session).param("_csrf", csrf).param("endpointId", endpoint)
                        .param("caller", "push").param("path", "/delivery/遥感")).andExpect(status().isOk())
                        .andExpect(jsonPath("$.parent").value("/delivery"))
                        .andExpect(jsonPath("$.directories", org.hamcrest.Matchers.contains("archive")));
                mvc.perform(post(url).session(session).param("_csrf", csrf).param("endpointId", endpoint)
                        .param("caller", "push").param("path", "/")).andExpect(status().isBadRequest());
            } finally {
                db.update("UPDATE transfer_caller SET endpoint_ids=? WHERE id='push'", (Object) authorized);
            }
        }
    }

    @Test void listedRepositoryFilesCanBeSelectedAndPublishedWithoutTheirSiblings(@TempDir Path source) throws Exception {
        String type = "selection-test";
        String productId = "e52ffd79-7c58-48c8-a6f5-a9334c0261de";
        Files.writeString(Files.createDirectories(source.resolve("a/deep")).resolve("selected.bin"), "first");
        Files.writeString(Files.createDirectory(source.resolve("b")).resolve("second.bin"), "second");
        Files.writeString(source.resolve("top.bin"), "third");
        Files.createFile(source.resolve("a/deep/ignored.tmp"));
        Files.createDirectory(source.resolve("a/empty"));
        Files.writeString(source.resolve("b/中文.bin"), "browse only");
        try (ProtocolServers server = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.NORMAL)) {
            EndpointForm form = server.form(EndpointRevision.Protocol.FTP);
            form.writeRoot = null; form.probeDirectory = null;
            String endpoint = endpoints.save(null, form);
            Files.createDirectories(remoteRoot.resolve("deliver"));
            var caller = transferCallers.all().get("push");
            db.update("INSERT INTO push_route(route_type,endpoint_id,source_directory,target_root,enabled) VALUES (?,?,?,?,true)",
                    type, endpoint, source.toString(), "/deliver");
            try {
                var browse = get("/api/transfers/push-source-tree").param("sourceCode", type).header("X-Caller-Id", "push");
                var response = mvc.perform(browse).andExpect(status().isOk())
                        .andExpect(header().string("Cache-Control", "no-store"))
                        .andExpect(jsonPath("$.entries[?(@.path == 'b/中文.bin')].type").value("FILE"))
                        .andExpect(jsonPath("$.entries[?(@.path == 'a/empty')].type").value("DIRECTORY"))
                        .andReturn().getResponse();
                String version = json.readTree(response.getContentAsByteArray()).path("routeVersion").asText();
                String xml = "<root><taskId>selected-files</taskId><type>" + type + "</type><fileCount>1</fileCount>"
                        + "<createTime>2020-05-17 16:52:32</createTime><routeVersion>" + version + "</routeVersion>"
                        + "<productList><product><productId>" + productId + "</productId><productName>Files</productName>"
                        + "<productPath>.</productPath><fileList><file>b/second.bin</file><file>top.bin</file>"
                        + "<file>a/deep/selected.bin</file></fileList></product></productList></root>";
                String location = mvc.perform(post("/api/transfers/tasks").contentType("application/xml").content(xml))
                        .andExpect(status().isAccepted()).andReturn().getResponse().getHeader("Location");
                String id = location.substring(location.lastIndexOf('/') + 1);
                await(() -> {
                    worker.poll(); notifications.poll();
                    return "COMPLETE".equals(tasks.get("push", id).phase);
                });
                assertThat(tasks.get("push", id).executionStatus).isEqualTo("SUCCEEDED");
                assertThat(tasks.get("push", id).totalFiles).isEqualTo(3);
                Path delivery = remoteRoot.resolve("deliver/" + type + "/" + id);
                assertThat(delivery.resolve(productId + "/a/deep/selected.bin")).hasContent("first");
                assertThat(delivery.resolve(productId + "/b/second.bin")).hasContent("second");
                assertThat(delivery.resolve(productId + "/top.bin")).hasContent("third");
                assertThat(delivery.resolve(productId + "/a/deep/ignored.tmp")).doesNotExist();
                assertThat(delivery.resolve(productId + "/a/empty")).doesNotExist();
                assertThat(delivery.resolve(productId + "/b/中文.bin")).doesNotExist();
                assertThat(Files.readString(delivery.resolve("_manifest.xml"))).contains("path=\"" + productId + "/a/deep/selected.bin\"",
                        "path=\"" + productId + "/b/second.bin\"", "path=\"" + productId + "/top.bin\"")
                        .doesNotContain("ignored.tmp", "a/empty", "中文.bin");
                assertThat(delivery.resolve("selected-files.ok")).isEmptyFile();
                assertThat(db.queryForObject("SELECT payload FROM transfer_notification WHERE task_id=? AND stage='COMPLETE'", String.class, id))
                        .containsOnlyOnce("<productId>").contains("<productPath>deliver/" + type + "/" + id + "/" + productId + "</productPath>");

                db.update("UPDATE push_route SET edit_version=edit_version+1 WHERE route_type=?", type);
                mvc.perform(post("/api/transfers/tasks").contentType("application/xml").content(xml))
                        .andExpect(status().isOk()).andExpect(header().string("Location", location));
                mvc.perform(post("/api/transfers/tasks").contentType("application/xml").content(xml.replace("top.bin", "different.bin")))
                        .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("TASK_ID_CONFLICT"));
                mvc.perform(post("/api/transfers/tasks").contentType("application/xml").content(xml.replace("selected-files", "new-selection")))
                        .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ROUTE_VERSION_CHANGED"));
            } finally {
                db.update("DELETE FROM push_route WHERE route_type=?", type);
                db.update("UPDATE transfer_caller SET endpoint_ids=? WHERE id='push'", (Object) caller.getEndpointIds().toArray(new String[0]));
            }
        }
    }

    @Test void rejectedPrecheckSendsOnlyPrecheckNotice() throws Exception {
        Path product = SOURCE.resolve("rejected"); Files.createDirectories(product);
        Files.writeString(product.resolve("a.bin"), "payload");
        try (ProtocolServers server = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.SFTP, ProtocolServers.Mode.WRITE_ONLY)) {
            EndpointForm form = server.form(EndpointRevision.Protocol.SFTP);
            String endpointId = endpoints.save(null, form);
            configureWeather(endpointId);
            String request = "{\"taskId\":\"rejected\",\"direction\":\"PUSH\",\"endpointId\":\"" + endpointId
                    + "\",\"sourceCode\":\"weather\",\"targetPath\":\"deliver\","
                    + "\"products\":[{\"productId\":\"p1\",\"productPath\":\"rejected\"}]}";
            var accepted = tasks.accept("push", tasks.parseJson(request), request, "JSON");
            await(() -> {
                worker.poll(); notifications.poll();
                return "REJECTED".equals(tasks.get("push", accepted.taskRecordId).executionStatus);
            });
            assertThat(db.queryForObject("SELECT count(*) FROM transfer_notification WHERE task_id=? AND stage='PRECHECK'", Integer.class, accepted.taskRecordId)).isEqualTo(1);
            assertThat(db.queryForObject("SELECT count(*) FROM transfer_notification WHERE task_id=? AND stage='COMPLETE'", Integer.class, accepted.taskRecordId)).isZero();
            assertThat(Files.exists(remoteRoot.resolve("deliver/weather/" + accepted.taskRecordId))).isFalse();

            String xml = weatherXml("xml-invalid-precheck", "rejected");
            String id = tasks.accept("push", tasks.parseXml(xml), xml, "XML").taskRecordId;
            await(() -> db.queryForObject("SELECT count(*) FROM transfer_notification WHERE task_id=? AND status='ACKED'", Integer.class, id) == 1);
            assertThat(tasks.get("push", id).executionStatus).isEqualTo("FAILED");
            assertThat(db.queryForList("SELECT payload FROM transfer_notification WHERE task_id=?", String.class, id))
                    .singleElement().asString().contains("<result>1</result>", "<rejectrason>").doesNotContain("<rejectrason></rejectrason>");
            assertThat(remoteRoot.resolve("deliver/weather").resolve(id)).doesNotExist();
            mvc.perform(get("/tasks/" + id)).andExpect(status().isOk())
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("预检失败")));
        }
    }

    @Test void centerXmlPushPublishesWhilePrecheckHttpResponseIsStillPending() throws Exception {
        Path product = Files.createDirectories(SOURCE.resolve(SLOW_XML_PUSH));
        Files.writeString(product.resolve("sample.bin"), "payload");
        slowAskReceived = new CountDownLatch(1);
        releaseSlowAsk = new CountDownLatch(1);
        try (ProtocolServers server = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.NORMAL)) {
            String endpoint = endpoints.save(null, server.form(EndpointRevision.Protocol.FTP));
            configureWeather(endpoint);
            String xml = weatherXml(SLOW_XML_PUSH, SLOW_XML_PUSH);
            String id = tasks.accept("push", tasks.parseXml(xml), xml, "XML").taskRecordId;
            try {
                assertThat(slowAskReceived.await(15, TimeUnit.SECONDS)).isTrue();
                await(() -> "SUCCEEDED".equals(tasks.get("push", id).executionStatus));
                assertThat(db.queryForObject("SELECT status FROM transfer_notification WHERE task_id=? AND stage='PRECHECK'", String.class, id))
                        .isEqualTo("SENDING");
                assertThat(tasks.get("push", id).phase).isEqualTo("COMPLETE");
                assertThat(remoteRoot.resolve("deliver/weather").resolve(id).resolve(SLOW_XML_PUSH + ".ok")).isEmptyFile();
            } finally { releaseSlowAsk.countDown(); }
            await(() -> db.queryForObject("SELECT count(*) FROM transfer_notification WHERE task_id=? AND last_error='HTTP 503'",
                    Integer.class, id) == 2);
            assertThat(tasks.get("push", id).executionStatus).isEqualTo("SUCCEEDED");
            assertThat(tasks.get("push", id).phase).isEqualTo("COMPLETE");
        }
    }

    private static String weatherXml(String taskId, String productPath) {
        return "<root><taskId>" + taskId + "</taskId><type>weather</type><fileCount>1</fileCount>"
                + "<createTime>2020-05-17 16:52:32</createTime><productList><product><productId>"
                + UUID.randomUUID() + "</productId><productName>Files</productName><productPath>" + productPath
                + "</productPath></product></productList></root>";
    }

    @Test void frozenFilesAndTaskSnapshotRollBackTogetherOnDatabaseFailure() throws Exception {
        String name = "freeze-rollback-" + UUID.randomUUID(); Files.createDirectories(SOURCE.resolve(name + "/nested"));
        Files.writeString(SOURCE.resolve(name + "/nested/a.bin"), "payload");
        try (ProtocolServers server = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.NORMAL)) {
            EndpointForm form = server.form(EndpointRevision.Protocol.FTP);
            String endpointId = endpoints.save(null, form);
            Task task = task(endpointId, revisions.findByEndpointIdAndRevision(endpointId, 1).orElseThrow().id);
            task.products = List.of(Map.of("product_id", "p1", "product_path", name));
            db.execute("CREATE FUNCTION fail_push_freeze() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.task_id='" + task.taskRecordId + "' THEN RAISE EXCEPTION 'forced'; END IF; RETURN NEW; END $$");
            db.execute("CREATE TRIGGER fail_push_freeze BEFORE INSERT ON transfer_file FOR EACH ROW EXECUTE FUNCTION fail_push_freeze()");
            try {
                assertThatThrownBy(() -> push.process(task)).isInstanceOf(RuntimeException.class);
                assertThat(fileRecords.countByTaskId(task.taskRecordId)).isZero();
                assertThat(store.directories(task.taskRecordId)).isEmpty();
                assertThat(taskRecords.findById(task.taskRecordId).orElseThrow().pushManifestSha256).isNull();
            } finally { db.execute("DROP TRIGGER fail_push_freeze ON transfer_file"); db.execute("DROP FUNCTION fail_push_freeze()"); }
            assertThat(push.process(task).status).isEqualTo("WAITING_FEEDBACK");
            assertThat(fileRecords.countByTaskId(task.taskRecordId)).isEqualTo(1);
        }
    }

    @Test void confirmedPublicationRecoversEvenAfterLocalSourceRootIsRemoved() throws Exception {
        Path isolated = Files.createDirectory(SOURCE.resolve("published-" + UUID.randomUUID()));
        Path product = Files.createDirectory(isolated.resolve("product")); Files.writeString(product.resolve("a.bin"), "fixed");
        try (ProtocolServers server = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.NORMAL)) {
            EndpointForm form = server.form(EndpointRevision.Protocol.FTP);
            String endpointId = endpoints.save(null, form);
            Task task = task(endpointId, revisions.findByEndpointIdAndRevision(endpointId, 1).orElseThrow().id);
            TransferTaskRecord record = taskRecords.findById(task.taskRecordId).orElseThrow();
            record.pushSourceRoot = isolated.toRealPath().toString(); taskRecords.saveAndFlush(record);
            task.products = List.of(Map.of("product_id", "p1", "product_path", "product"));
            assertThat(push.process(task).status).isEqualTo("WAITING_FEEDBACK"); task.phase = "PRECHECK_ACKED";
            assertThat(push.process(task).status).isEqualTo("SUCCEEDED");
            Files.delete(product.resolve("a.bin")); Files.delete(product); Files.delete(isolated);
            assertThat(push.process(task).status).isEqualTo("SUCCEEDED");
        }
    }

    @Test void uploadAndReadbackCheckpointsAreVisibleBeforeTheFileFinishes() throws Exception {
        String sourceName = "progress-" + UUID.randomUUID();
        Files.createDirectories(SOURCE.resolve(sourceName));
        Files.write(SOURCE.resolve(sourceName + "/large.bin"), new byte[10 * 1024 * 1024]);
        try (ProtocolServers server = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.NORMAL)) {
            EndpointForm form = server.form(EndpointRevision.Protocol.FTP);
            String endpointId = endpoints.save(null, form);
            Task task = task(endpointId, revisions.findByEndpointIdAndRevision(endpointId, 1).orElseThrow().id);
            task.products = List.of(Map.of("product_id", "p1", "product_path", sourceName));
            assertThat(push.process(task).status).isEqualTo("WAITING_FEEDBACK"); task.phase = "PRECHECK_ACKED";
            AtomicBoolean uploaded = new AtomicBoolean(), readback = new AtomicBoolean();
            RemoteFileClientFactory observed = mock(RemoteFileClientFactory.class);
            when(observed.connect(any(EndpointRevision.class))).thenAnswer(invocation -> {
                RemoteFileClient real = clients.connect(invocation.getArgument(0));
                return java.lang.reflect.Proxy.newProxyInstance(RemoteFileClient.class.getClassLoader(), new Class<?>[] {RemoteFileClient.class},
                        (proxy, method, arguments) -> {
                    try {
                        if (method.getName().equals("write") && ((String) arguments[0]).contains(".sharing-file-")) {
                            arguments[1] = new java.io.FilterInputStream((java.io.InputStream) arguments[1]) {
                                long count;
                                @Override public int read(byte[] bytes, int offset, int length) throws java.io.IOException {
                                    if (count >= 8 * 1024 * 1024 && uploaded.compareAndSet(false, true)) {
                                        Task visible = tasks.get("test", task.taskRecordId);
                                        assertThat(visible.uploadedBytes).isPositive().isLessThan(visible.totalBytes);
                                        assertThat(visible.phase).isEqualTo("TRANSFERRING"); assertThat(visible.verifiedBytes).isZero();
                                    }
                                    int n = in.read(bytes, offset, length); if (n > 0) count += n; return n;
                                }
                            };
                        }
                        if (method.getName().equals("read") && ((String) arguments[0]).contains(".sharing-file-")) {
                            arguments[1] = new java.io.FilterOutputStream((java.io.OutputStream) arguments[1]) {
                                long count;
                                @Override public void write(byte[] bytes, int offset, int length) throws java.io.IOException {
                                    out.write(bytes, offset, length); count += length;
                                    if (count >= 8 * 1024 * 1024 && readback.compareAndSet(false, true)) {
                                        Task visible = tasks.get("test", task.taskRecordId);
                                        assertThat(visible.readbackBytes).isPositive(); assertThat(visible.uploadedBytes).isEqualTo(visible.totalBytes);
                                        assertThat(visible.phase).isEqualTo("VERIFYING"); assertThat(visible.executionStatus).isEqualTo("RUNNING");
                                    }
                                }
                            };
                        }
                        return method.invoke(real, arguments);
                    } catch (java.lang.reflect.InvocationTargetException error) { throw error.getCause(); }
                });
            });
            assertThat(new PushProcessor(store, json, revisions, transferSettings, observed).process(task).status).isEqualTo("SUCCEEDED");
            Task visible = tasks.get("test", task.taskRecordId);
            assertThat(uploaded).isTrue(); assertThat(readback).isTrue();
            assertThat(visible.uploadedBytes).isEqualTo(visible.totalBytes);
            assertThat(visible.uploadTrafficBytes).isEqualTo(visible.totalBytes);
            assertThat(visible.verifiedBytes).isEqualTo(visible.totalBytes);
            assertThat(visible.retransmittedBytes).isZero();
            assertThat(visible.readbackBytes).isGreaterThanOrEqualTo(visible.totalBytes);
        }
    }

    @ParameterizedTest @EnumSource(EndpointRevision.Protocol.class)
    void manualRecheckUsesExistingPublicationEvidenceWithoutWriting(EndpointRevision.Protocol protocol) throws Exception {
        String sourceName = "recheck-" + UUID.randomUUID();
        Files.createDirectories(SOURCE.resolve(sourceName));
        Files.writeString(SOURCE.resolve(sourceName + "/a.bin"), "read-only recheck");
        try (ProtocolServers server = new ProtocolServers(remoteRoot, protocol, ProtocolServers.Mode.NORMAL)) {
            EndpointForm form = server.form(protocol);
            String endpointId = endpoints.save(null, form);
            Task task = task(endpointId, revisions.findByEndpointIdAndRevision(endpointId, 1).orElseThrow().id);
            task.products = List.of(Map.of("product_id", "p1", "product_path", sourceName));
            assertThat(push.process(task).status).isEqualTo("WAITING_FEEDBACK");
            task.phase = "PRECHECK_ACKED";
            assertThat(push.process(task).status).isEqualTo("SUCCEEDED");
            var record = taskRecords.findById(task.taskRecordId).orElseThrow();
            record.readOnlyRecheck = true;
            taskRecords.saveAndFlush(record);
            Path ready = remoteRoot.resolve("deliver/weather/" + task.taskRecordId).resolve(task.taskId + ".ok");
            Path held = remoteRoot.resolve("held-marker");
            Files.move(ready, held);
            RemoteFileClientFactory readOnly = mock(RemoteFileClientFactory.class);
            when(readOnly.connect(any(EndpointRevision.class))).thenAnswer(invocation -> {
                RemoteFileClient real = clients.connect(invocation.getArgument(0));
                return java.lang.reflect.Proxy.newProxyInstance(RemoteFileClient.class.getClassLoader(),
                        new Class<?>[] {RemoteFileClient.class}, (proxy, method, args) -> {
                            if (Set.of("write", "mkdir", "rename", "deleteTemporary").contains(method.getName()))
                                throw new AssertionError("Manual recheck tried to modify the target");
                            try { return method.invoke(real, args); }
                            catch (java.lang.reflect.InvocationTargetException error) { throw error.getCause(); }
                        });
            });
            PushProcessor recheck = new PushProcessor(store, json, revisions, transferSettings, readOnly);
            assertThat(recheck.process(task).status).isEqualTo("RECONCILING");
            assertThat(ready).doesNotExist();
            Files.move(held, ready);
            assertThat(recheck.process(task).status).isEqualTo("SUCCEEDED");
            Path manifest = ready.resolveSibling("_manifest.xml");
            Files.writeString(manifest, "corrupted");
            assertThatThrownBy(() -> recheck.process(task)).isInstanceOf(java.io.IOException.class)
                    .hasMessage("TARGET_SIZE_MISMATCH");
            Files.delete(ready);
            String oldManifest = "<manifest version=\"1\" taskId=\"" + task.taskRecordId + "\" productCount=\"1\">"
                    + "<file productId=\"p1\" path=\"a.bin\" size=\"17\" sha256=\"" + sha256("read-only recheck") + "\"/></manifest>";
            String oldDigest = sha256(oldManifest);
            db.update("UPDATE transfer_task SET push_manifest=?,push_manifest_sha256=? WHERE id=?",
                    oldManifest, oldDigest, task.taskRecordId);
            Files.writeString(manifest, oldManifest);
            Files.writeString(ready.resolveSibling("_READY"), "taskId=" + task.taskRecordId + "\nmanifestSha256=" + oldDigest + "\nproductCount=1\n");
            assertThat(recheck.process(task).status).isEqualTo("SUCCEEDED");
            assertThat(ready).doesNotExist();
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"FTP,ready,false", "FTP,ready,true", "FTP,manifest,false", "FTP,manifest,true",
            "FTPS,ready,false", "FTPS,ready,true", "FTPS,manifest,false", "FTPS,manifest,true",
            "SFTP,ready,false", "SFTP,ready,true", "SFTP,manifest,false", "SFTP,manifest,true"})
    void interruptedControlFilesRecoverWithoutReupload(EndpointRevision.Protocol protocol, String control, boolean partial) throws Exception {
        String sourceName = "control-" + UUID.randomUUID();
        Files.createDirectories(SOURCE.resolve(sourceName));
        Files.writeString(SOURCE.resolve(sourceName + "/a.bin"), "fixed content");
        try (ProtocolServers server = new ProtocolServers(remoteRoot, protocol, ProtocolServers.Mode.NORMAL)) {
            EndpointForm form = server.form(protocol);
            String endpointId = endpoints.save(null, form);
            Task task = task(endpointId, revisions.findByEndpointIdAndRevision(endpointId, 1).orElseThrow().id);
            task.products = List.of(Map.of("product_id", "p1", "product_path", sourceName));
            assertThat(push.process(task).status).isEqualTo("WAITING_FEEDBACK"); task.phase = "PRECHECK_ACKED";
            RemoteFileClientFactory faulty = mock(RemoteFileClientFactory.class);
            when(faulty.connect(any(EndpointRevision.class))).thenAnswer(invocation -> {
                RemoteFileClient real = clients.connect(invocation.getArgument(0));
                return java.lang.reflect.Proxy.newProxyInstance(RemoteFileClient.class.getClassLoader(),
                        new Class<?>[] {RemoteFileClient.class}, (proxy, method, arguments) -> {
                            try {
                                if (method.getName().equals("write") && ((String) arguments[0]).contains("/.sharing-" + control + "-")) {
                                    byte[] bytes = ((java.io.InputStream) arguments[1]).readAllBytes();
                                    real.write((String) arguments[0], new java.io.ByteArrayInputStream(partial ? Arrays.copyOf(bytes, bytes.length / 2) : bytes));
                                    real.close(); throw new java.io.IOException("INTERRUPTED_CONTROL_WRITE");
                                }
                                return method.invoke(real, arguments);
                            } catch (java.lang.reflect.InvocationTargetException error) { throw error.getCause(); }
                        });
            });
            PushProcessor interrupted = new PushProcessor(store, json, revisions, transferSettings, faulty);
            assertThatThrownBy(() -> interrupted.process(task)).isInstanceOf(java.io.IOException.class);
            Path delivered = remoteRoot.resolve("deliver/weather/" + task.taskRecordId);
            Path temporary = delivered.resolve(".sharing-" + control + "-" + task.taskRecordId);
            assertThat(Files.exists(temporary)).isTrue();
            var modified = Files.getLastModifiedTime(delivered.resolve("p1/a.bin"));
            assertThat(push.process(task).status).isEqualTo("SUCCEEDED");
            assertThat(Files.exists(temporary)).isFalse();
            assertThat(Files.getLastModifiedTime(delivered.resolve("p1/a.bin"))).isEqualTo(modified);
            assertThat(Files.readString(delivered.resolve("_manifest.xml"))).isEqualTo(taskRecords.findById(task.taskRecordId).orElseThrow().pushManifest);
        }
    }

    static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> foreignTargetEntries() {
        var cases = Arrays.stream(EndpointRevision.Protocol.values()).flatMap(protocol -> java.util.stream.Stream.of(
                "other-task", "own-wrong-content", "own-no-intent", "hidden-directory",
                "upload-no-intent", "upload-wrong-content", "same-size-target")
                .map(mode -> org.junit.jupiter.params.provider.Arguments.of(protocol, mode)));
        return java.util.stream.Stream.concat(cases, java.util.stream.Stream.of(
                org.junit.jupiter.params.provider.Arguments.of(EndpointRevision.Protocol.SFTP, "special-type"),
                org.junit.jupiter.params.provider.Arguments.of(EndpointRevision.Protocol.FTP, "list-all-unavailable"),
                org.junit.jupiter.params.provider.Arguments.of(EndpointRevision.Protocol.FTPS, "list-all-unavailable")));
    }

    @ParameterizedTest @org.junit.jupiter.params.provider.MethodSource("foreignTargetEntries")
    void unownedTemporaryFilesStillBlockPublication(EndpointRevision.Protocol protocol, String mode) throws Exception {
        String name = "foreign-" + UUID.randomUUID();
        Files.createDirectories(SOURCE.resolve(name)); Files.writeString(SOURCE.resolve(name + "/a.bin"), "payload");
        var serverMode = mode.equals("special-type") ? ProtocolServers.Mode.LINK_ATTRIBUTES
                : mode.equals("list-all-unavailable") ? ProtocolServers.Mode.DENY_TARGET_LIST_ALL : ProtocolServers.Mode.NORMAL;
        try (ProtocolServers server = new ProtocolServers(remoteRoot, protocol, serverMode)) {
            EndpointForm form = server.form(protocol);
            String endpointId = endpoints.save(null, form);
            Task task = task(endpointId, revisions.findByEndpointIdAndRevision(endpointId, 1).orElseThrow().id);
            task.products = List.of(Map.of("product_id", "p1", "product_path", name));
            var precheck = push.process(task);
            assertThat(precheck.status).as(precheck.errorDetail).isEqualTo("WAITING_FEEDBACK"); task.phase = "PRECHECK_ACKED";
            Path delivered = remoteRoot.resolve("deliver/weather/" + task.taskRecordId); Files.createDirectories(delivered);
            String owner = mode.equals("other-task") ? UUID.randomUUID().toString() : task.taskRecordId;
            String frozen = taskRecords.findById(task.taskRecordId).orElseThrow().pushManifest;
            String contents = mode.equals("own-no-intent") ? frozen : "foreign";
            Path temporary = delivered.resolve(".sharing-manifest-" + owner);
            if (mode.equals("hidden-directory")) {
                temporary = Files.createDirectories(delivered.resolve("p1/.unexpected")).resolve("keep.bin");
                if (System.getProperty("os.name").startsWith("Windows")) Files.setAttribute(temporary.getParent(), "dos:hidden", true);
            } else if (mode.equals("same-size-target")) {
                temporary = Files.createDirectories(delivered.resolve("p1")).resolve("a.bin");
            } else if (mode.equals("special-type")) {
                temporary = Files.createDirectories(delivered.resolve("p1")).resolve(".unexpected-link.bin");
            } else if (mode.startsWith("upload-")) {
                var digest = java.security.MessageDigest.getInstance("SHA-256").digest("p1/a.bin".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                temporary = delivered.resolve(".sharing-file-" + String.format("%064x", new java.math.BigInteger(1, digest)));
                if (mode.equals("upload-no-intent")) contents = "payload";
                else store.uploadStarted(task, store.files(task.taskRecordId).get(0));
            }
            Files.writeString(temporary, contents);
            if (temporary.getFileName().toString().startsWith(".") && System.getProperty("os.name").startsWith("Windows"))
                Files.setAttribute(temporary, "dos:hidden", true);
            if (mode.equals("own-wrong-content")) store.manifestIntent(task);
            String expected = Map.of("other-task", "EXTRA_TARGET_FILE", "own-wrong-content", "UNOWNED_PUBLICATION_TEMPORARY",
                    "own-no-intent", "UNOWNED_PUBLICATION_TEMPORARY", "hidden-directory", "EXTRA_TARGET_DIRECTORY",
                    "special-type", "TARGET_SPECIAL_FILE", "list-all-unavailable", "LIST_ALL_FTP_502",
                    "upload-no-intent", "UNOWNED_UPLOAD_TEMPORARY", "upload-wrong-content", "UNOWNED_UPLOAD_TEMPORARY",
                    "same-size-target", "TARGET_HASH_MISMATCH").get(mode);
            assertThatThrownBy(() -> push.process(task)).isInstanceOf(java.io.IOException.class).hasMessage(expected);
            assertThat(Files.readString(temporary)).isEqualTo(contents);
            assertThat(delivered.resolve(task.taskId + ".ok")).doesNotExist();
        }
    }

    @Test void databaseCollationCannotChangeFrozenManifestAndLateClaimsCannotChangeProgress() throws Exception {
        String name = "sort-" + UUID.randomUUID(); Path product = SOURCE.resolve(name); Files.createDirectories(product);
        for (String path : List.of("Z.bin", "a.bin", "10.bin", "2.bin", "中文/层/a.bin", "é.bin", "😀.bin", "中.bin")) {
            Path file = product.resolve(path); Files.createDirectories(file.getParent()); Files.writeString(file, "same length payload");
        }
        // Independent SQL assertion proves the test actually exercises different PostgreSQL sort orders.
        List<String> localeOrder = db.queryForList("SELECT name FROM (VALUES ('Z.bin'),('a.bin')) v(name) ORDER BY name COLLATE \"default\"", String.class);
        List<String> cOrder = db.queryForList("SELECT name FROM (VALUES ('Z.bin'),('a.bin')) v(name) ORDER BY name COLLATE \"C\"", String.class);
        if (localeOrder.equals(cOrder)) {
            List<String> collations = db.queryForList("SELECT collname FROM pg_collation WHERE (collname LIKE 'en_US%' OR collname LIKE 'en-US%' OR collname LIKE 'English_United States%') AND collname NOT ILIKE '%posix%' ORDER BY collname", String.class);
            assertThat(collations).as("An English PostgreSQL collation is required for this regression").isNotEmpty();
            String collation = collations.get(0).replace("\"", "\"\"");
            localeOrder = db.queryForList("SELECT name FROM (VALUES ('Z.bin'),('a.bin')) v(name) ORDER BY name COLLATE \"" + collation + "\"", String.class);
        }
        assertThat(localeOrder).isNotEqualTo(cOrder);
        try (ProtocolServers server = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.NORMAL)) {
            EndpointForm form = server.form(EndpointRevision.Protocol.FTP);
            String endpointId = endpoints.save(null, form);
            Task task = task(endpointId, revisions.findByEndpointIdAndRevision(endpointId, 1).orElseThrow().id);
            task.products = List.of(Map.of("product_id", "p1", "product_path", name));
            assertThat(push.process(task).status).isEqualTo("WAITING_FEEDBACK"); task.phase = "PRECHECK_ACKED";
            String frozen = taskRecords.findById(task.taskRecordId).orElseThrow().pushManifest;
            assertThat(push.process(task).status).isEqualTo("SUCCEEDED");
            assertThat(Files.readString(remoteRoot.resolve("deliver/weather/" + task.taskRecordId + "/_manifest.xml"))).isEqualTo(frozen);
            Task stale = task;
            TransferTaskRecord record = taskRecords.findById(task.taskRecordId).orElseThrow(); record.claimId = UUID.randomUUID().toString(); taskRecords.saveAndFlush(record);
            TransferFileRecord file = store.files(task.taskRecordId).get(0); long before = file.readbackBytes;
            assertThatThrownBy(() -> store.progress(stale, file, 999, 999, 999, true)).hasMessage("EXECUTION_CLAIM_LOST");
            assertThatThrownBy(() -> store.phase(stale, "PUBLISHING")).hasMessage("EXECUTION_CLAIM_LOST");
            assertThatThrownBy(() -> store.publishIntent(stale)).hasMessage("EXECUTION_CLAIM_LOST");
            assertThat(store.files(task.taskRecordId).get(0).readbackBytes).isEqualTo(before);
        }
    }

    private static void await(java.util.concurrent.Callable<Boolean> condition) throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            try { if (condition.call()) return; }
            catch (org.springframework.dao.EmptyResultDataAccessException ignored) { }
            Thread.sleep(50);
        }
        throw new AssertionError("Timed out waiting for push state");
    }

    private void configureWeather(String endpointId) {
        db.update("INSERT INTO push_route(route_type,endpoint_id,source_directory,target_root,enabled) VALUES ('weather',?,?,?,true) "
                + "ON CONFLICT (route_type) DO UPDATE SET endpoint_id=excluded.endpoint_id", endpointId, SOURCE.toString(), "deliver");
    }

    private static String sha256(String value) throws Exception {
        var bytes = java.security.MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return String.format("%064x", new java.math.BigInteger(1, bytes));
    }

    private Task task(String endpointId, String revisionId) throws Exception {
        Task task = new Task(); task.taskRecordId = UUID.randomUUID().toString(); task.taskId = task.taskRecordId;
        task.callerId = "test"; task.entryType = "JSON"; task.direction = "PUSH"; task.endpointId = endpointId;
        task.endpointRevisionId = revisionId; task.phase = "ACCEPTED";
        task.canonicalRequest = new ObjectMapper().createObjectNode().put("targetPath", "deliver")
                .put("sourceCode", "weather").toString();
        task.products = List.of(Map.of("product_id", "p1", "product_path", "one"),
                Map.of("product_id", "p2", "product_path", "two"));
        task.claimId = UUID.randomUUID().toString();
        TransferTaskRecord record = new TransferTaskRecord();
        record.id = task.taskRecordId; record.callerId = task.callerId; record.externalTaskId = task.taskId;
        record.entryType = task.entryType; record.direction = task.direction; record.endpointId = task.endpointId;
        record.endpointRevisionId = task.endpointRevisionId; record.notificationUrl = "http://127.0.0.1/notify";
        record.canonicalRequest = task.canonicalRequest; record.rawRequest = task.canonicalRequest;
        record.pushSourceRoot = SOURCE.toRealPath().toString(); record.status = "RUNNING"; record.phase = "ACCEPTED";
        record.claimId = task.claimId; record.acceptanceStatus = "NOT_STARTED";
        record.nextRunAt = record.claimedAt = record.createdAt = record.updatedAt = java.time.Instant.now();
        taskRecords.saveAndFlush(record);
        return task;
    }

    @AfterAll static void cleanup() throws Exception {
        if (receiver != null) receiver.stop(0);
        if (!SCHEMA.matches("push_it_[a-f0-9]{32}")) throw new IllegalStateException("Unsafe schema cleanup");
        try (var connection = DriverManager.getConnection(URL, USER, PASSWORD); var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        }
        try (var paths = Files.walk(SOURCE)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> { try { Files.delete(path); } catch (java.io.IOException error) { throw new java.io.UncheckedIOException(error); } });
        }
    }
}
