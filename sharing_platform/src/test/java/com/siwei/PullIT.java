package com.siwei;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.siwei.endpoint.*;
import com.siwei.protocol.*;
import com.siwei.transfer.*;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@DirtiesContext
class PullIT {
    @org.springframework.boot.test.context.TestConfiguration
    static class TestTime {
        @org.springframework.context.annotation.Bean @org.springframework.context.annotation.Primary
        MutableClock testClock() { return new MutableClock(); }
    }
    static class MutableClock extends java.time.Clock {
        final AtomicReference<Instant> time = new AtomicReference<>();
        @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
        @Override public java.time.Clock withZone(ZoneId zone) { return java.time.Clock.fixed(instant(), zone); }
        @Override public Instant instant() { Instant value = time.get(); return value == null ? Instant.now() : value; }
        void advance(int seconds) { time.updateAndGet(value -> value.plusSeconds(seconds)); }
    }
    private static final String URL = TestDatabase.requireUrl(System.getenv());
    private static final String USER = TestDatabase.require(System.getenv(), "TEST_DB_USERNAME");
    private static final String PASSWORD = TestDatabase.require(System.getenv(), "TEST_DB_PASSWORD");
    private static final String SCHEMA = "pull_it_" + UUID.randomUUID().toString().replace("-", "");
    private static final Path DELIVERY;
    private static final List<String> payloads = new CopyOnWriteArrayList<>();
    private static final Set<String> lostAcks = ConcurrentHashMap.newKeySet();
    private static final List<String> asks = new CopyOnWriteArrayList<>();
    private static final List<String> completions = new CopyOnWriteArrayList<>();
    private static final AtomicBoolean acceptAsk = new AtomicBoolean();
    private static final AtomicBoolean acceptComplete = new AtomicBoolean();
    private static HttpServer receiver;
    static {
        try { DELIVERY = Files.createTempDirectory("pull-it-delivery-"); }
        catch (java.io.IOException error) { throw new ExceptionInInitializerError(error); }
    }
    private static synchronized int receiverPort() {
        if (receiver == null) try {
            receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            receiver.createContext("/notify", exchange -> {
                String payload = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8); payloads.add(payload);
                JsonNode node = new ObjectMapper().readTree(payload);
                if (lostAcks.contains(node.path("taskId").asText())) { exchange.close(); return; }
                byte[] bytes = ("{\"accepted\":true,\"notificationId\":\"" + node.path("notificationId").asText()
                        + "\",\"taskRecordId\":\"" + node.path("taskRecordId").asText() + "\"}").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                try (var out = exchange.getResponseBody()) { out.write(bytes); }
            });
            receiver.createContext("/doAsk", exchange -> {
                asks.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                exchange.sendResponseHeaders(acceptAsk.get() ? 204 : 503, -1);
                exchange.close();
            });
            receiver.createContext("/doComplete", exchange -> {
                completions.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                exchange.sendResponseHeaders(acceptComplete.get() ? 204 : 503, -1);
                exchange.close();
            });
            receiver.start();
        } catch (java.io.IOException error) { throw new IllegalStateException(error); }
        return receiver.getAddress().getPort();
    }
    @DynamicPropertySource static void properties(DynamicPropertyRegistry p) {
        p.add("spring.datasource.url", () -> URL); p.add("spring.datasource.username", () -> USER);
        p.add("spring.datasource.password", () -> PASSWORD); p.add("spring.datasource.hikari.schema", () -> SCHEMA);
        p.add("spring.flyway.default-schema", () -> SCHEMA);
        p.add("platform.transfers.callers.pull.notification-url", () -> "http://127.0.0.1:" + receiverPort() + "/notify");
        p.add("platform.transfers.callers.other.notification-url", () -> "http://127.0.0.1:" + receiverPort() + "/notify");
        for (String caller : List.of("pull", "other")) {
            p.add("platform.transfers.callers." + caller + ".xml-feedback-url", () -> "http://127.0.0.1:" + receiverPort() + "/doAsk");
            p.add("platform.transfers.callers." + caller + ".xml-completion-url", () -> "http://127.0.0.1:" + receiverPort() + "/doComplete");
        }
        p.add("platform.pulls.listeners.workers", () -> "2");
    }
    @Autowired EndpointService endpoints;
    @Autowired EndpointRevisionRepository revisions;
    @org.springframework.boot.test.mock.mockito.SpyBean RemoteFileClientFactory clients;
    @org.springframework.boot.test.mock.mockito.SpyBean PullSchedulerCallbacks pullCallbacks;
    @Autowired PullSettings pullSettings;
    @Autowired TransferSettings transferSettings;
    @Autowired PullProcessor pulls;
    @Autowired PullListenerService listeners;
    @Autowired PullListenerScanner scanner;
    @Autowired PullStore store;
    @Autowired TransferJpa taskDb;
    @Autowired TaskService tasks;
    @Autowired TaskWorker worker;
    @Autowired NotificationDispatcher notifications;
    @org.springframework.boot.test.mock.mockito.MockBean org.springframework.scheduling.TaskScheduler scheduler;
    @Autowired org.springframework.transaction.PlatformTransactionManager manager;
    @Autowired MutableClock clock;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate db;
    @Autowired MockMvc mvc;
    @TempDir Path remoteRoot;

    @BeforeEach void useLegacyTaskSnapshotsInReceiptTests() {
        doAnswer(call -> call.getArgument(0)).when(pullCallbacks).snapshot(any());
    }

    @AfterEach void stopListeners() {
        db.update("UPDATE pull_listener SET enabled=false,manual_pending=false");
        clock.time.set(null);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void xmlPullContinuesAfterCallbackFailureAndResendsBothNotices(boolean changeSource) throws Exception {
        doCallRealMethod().when(pullCallbacks).snapshot(any());
        clock.time.set(Instant.now());
        acceptAsk.set(false);
        acceptComplete.set(false);
        Path inbox = Files.createDirectories(remoteRoot.resolve("inbox"));
        Path file = Files.writeString(inbox.resolve("a&b.bin"), "sample bytes");
        try (var ftp = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.READ_ONLY)) {
            String source = source(ftp, EndpointRevision.Protocol.FTP, "FILE", changeSource ? "inbox/a&b.bin" : "inbox");
            configured(source).setTaskType("PULL-TEST");
            String id;
            String external;
            if (changeSource) {
                external = UUID.randomUUID().toString();
                id = accept(source, external);
            } else {
                configured(source).setScanDepth(1);
                configured(source).setMinimumObservationSeconds(0);
                String listener = listener(source, 30, "IMPORT_EXISTING");
                assertThat(manualScan(listener).get("created_count")).isEqualTo(1);
                id = listenerTasks(listener).get(0);
                external = id;
            }
            runXmlTask(id);
            assertThat(state(id)).isEqualTo("QUEUED");
            db.update("UPDATE transfer_task SET status='WAITING_FEEDBACK',phase='WAITING_FEEDBACK' WHERE id=?", id);
            String transfer = transferId(id);
            Path delivery = DELIVERY.resolve("pending").resolve(transfer);
            assertThat(delivery).doesNotExist();
            assertThat(((Number) store.progress(id).get("downloaded_bytes")).longValue()).isZero();
            await(() -> { dispatch(); return "RETRY_WAIT".equals(xmlNotice(id, "PRECHECK")); });
            assertThat(asks.stream().filter(p -> p.contains(external))).hasSize(1);
            assertThat(state(id)).isEqualTo("WAITING_FEEDBACK");
            store.releaseSchedulerCallbackWaits();
            assertThat(state(id)).isEqualTo("QUEUED");
            assertThat(delivery).doesNotExist();
            assertThat(((Number) store.progress(id).get("downloaded_bytes")).longValue()).isZero();

            if (changeSource) Files.writeString(file, "modified after precheck");
            runXmlTask(id);
            assertThat(state(id)).isEqualTo(changeSource ? "FAILED" : "SUCCEEDED");
            if (changeSource) {
                assertThat(delivery).doesNotExist();
                assertThat(transferId(id)).isEqualTo(transfer);
            } else {
                assertThat(delivery.resolve("a&b.bin")).hasContent("sample bytes");
            }
            db.update("UPDATE transfer_notification SET next_attempt_at=now()+interval '1 hour' WHERE task_id=? AND stage='PRECHECK'", id);
            await(() -> { dispatch(); return "RETRY_WAIT".equals(xmlNotice(id, "COMPLETE")); });
            db.update("UPDATE transfer_notification SET status='NEEDS_ATTENTION',attempts=5 WHERE task_id=? AND stage='COMPLETE'", id);
            assertThat(taskDb.claimTask(id, UUID.randomUUID().toString())).isZero();
            assertThat(db.queryForObject("SELECT phase FROM transfer_task WHERE id=?", String.class, id)).isEqualTo("COMPLETE");
            db.update("UPDATE transfer_task SET phase='NOTIFYING' WHERE id=?", id);
            store.releaseSchedulerCallbackWaits();
            var terminal = db.queryForMap("SELECT status,phase,attempts,version,updated_at FROM transfer_task WHERE id=?", id);
            assertThat(terminal).containsEntry("phase", "COMPLETE");

            acceptComplete.set(true);
            resendXmlNotice(id, "COMPLETE");
            assertThat(xmlNotice(id, "PRECHECK")).isEqualTo("RETRY_WAIT");
            assertThat(completions.stream().filter(p -> p.contains(external))).hasSize(2);
            assertThat(completions.stream().filter(p -> p.contains(external)).distinct()).singleElement().asString()
                    .contains("<taskId>" + external + "</taskId>", "<type>PULL-TEST</type>", "<productId>" + transfer + "</productId>",
                            changeSource ? "<reason>SOURCE_CHANGED</reason>" : "/pending/" + transfer + "/");

            acceptAsk.set(true);
            resendXmlNotice(id, "PRECHECK");
            assertThat(asks.stream().filter(p -> p.contains(external))).hasSize(2);
            assertThat(asks.stream().filter(p -> p.contains(external)).distinct()).singleElement().asString()
                    .contains("<taskId>" + external + "</taskId>", "<type>PULL-TEST</type>", "<result>0</result>",
                            "<pullInfo><fileList><file><path>inbox/a&amp;b.bin</path><sizeBytes>12</sizeBytes></file></fileList></pullInfo>");
            assertThat(db.queryForMap("SELECT status,phase,attempts,version,updated_at FROM transfer_task WHERE id=?", id)).isEqualTo(terminal);
            assertThat(db.queryForList("SELECT stage FROM transfer_notification WHERE task_id=? ORDER BY created_at", String.class, id))
                    .containsExactly("PRECHECK", "COMPLETE");
            assertThat(payloads).noneMatch(p -> p.contains(external));
        }
    }

    private void resendXmlNotice(String task, String stage) throws Exception {
        String id = db.queryForObject("SELECT id FROM transfer_notification WHERE task_id=? AND stage=?", String.class, task, stage);
        String detail = "/tasks/" + task;
        var visit = mvc.perform(get(detail).param("view", "timeline")).andExpect(status().isOk()).andReturn();
        assertThat(visit.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .contains("doAsk（预检结果）", "doComplete（执行结果）", "HTTP 503", "重试");
        var session = (org.springframework.mock.web.MockHttpSession) visit.getRequest().getSession(false);
        String csrf = (String) session.getAttribute("endpointCsrf");
        String resend = detail + "/notifications/" + id + "/resend";
        mvc.perform(post(resend).session(session).param("_csrf", csrf).param("nonce", UUID.randomUUID().toString()))
                .andExpect(redirectedUrl(detail + "?view=timeline"));
        mvc.perform(post(resend).session(session).param("_csrf", csrf).param("nonce", UUID.randomUUID().toString()))
                .andExpect(status().isConflict());
        await(() -> { dispatch(); return "ACKED".equals(xmlNotice(task, stage)); });
        mvc.perform(get(detail).param("view", "timeline")).andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("HTTP 204")));
    }

    @Test void invalidPullUnitFailsTheWholePrecheckAndLeavesValidDataEligibleForTheNextTask() throws Exception {
        doCallRealMethod().when(pullCallbacks).snapshot(any());
        acceptAsk.set(true);
        Path inbox = Files.createDirectories(remoteRoot.resolve("inbox"));
        Files.writeString(inbox.resolve("a-valid.bin"), "valid");
        Path badFile = Files.writeString(inbox.resolve("z-invalid.bin"), "invalid");
        try (var ftp = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.READ_ONLY)) {
            String source = source(ftp, EndpointRevision.Protocol.FTP, "FILE", "inbox");
            configured(source).setScanDepth(1);
            String task = accept(source);
            doAnswer(call -> {
                RemoteFileClient real = (RemoteFileClient) call.callRealMethod();
                RemoteFileClient remote = mock(RemoteFileClient.class, org.mockito.AdditionalAnswers.delegatesTo(real));
                doReturn(new RemoteFileClient.Entry("z-invalid.bin", 0, true, false, false))
                        .when(remote).lstat("/inbox/z-invalid.bin");
                return remote;
            }).when(clients).connect(any());
            try { runXmlTask(task); }
            finally { doCallRealMethod().when(clients).connect(any()); }
            assertThat(state(task)).isEqualTo("FAILED");
            String aborted = db.queryForObject("SELECT transfer_id FROM pull_task_unit WHERE task_id=? AND source_path='/inbox/a-valid.bin'",
                    String.class, task);
            assertThat(pending(aborted)).doesNotExist();
            assertThat(((Number) store.progress(task).get("downloaded_bytes")).longValue()).isZero();
            await(() -> { dispatch(); return "ACKED".equals(xmlNotice(task, "PRECHECK")); });
            assertThat(state(task)).isEqualTo("FAILED");
            assertThat(db.queryForList("SELECT payload FROM transfer_notification WHERE task_id=?", String.class, task))
                    .singleElement().asString().contains("<result>1</result>", "<rejectrason>UNIT_TYPE_MISMATCH</rejectrason>");
            mvc.perform(get("/tasks/" + task)).andExpect(status().isOk())
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("预检失败")));

            Files.delete(badFile);
            String nextTask = accept(source);
            runXmlTask(nextTask);
            assertThat(state(nextTask)).isEqualTo("QUEUED");
            assertThat(db.queryForObject("SELECT previous_transfer_id FROM pull_transfer WHERE id=?", String.class, transferId(nextTask)))
                    .isEqualTo(aborted);
            runXmlTask(nextTask);
            assertThat(state(nextTask)).isEqualTo("SUCCEEDED");
        }
    }

    private String xmlNotice(String task, String stage) {
        return db.queryForObject("SELECT status FROM transfer_notification WHERE task_id=? AND stage=?", String.class, task, stage);
    }

    private void runXmlTask(String task) {
        String claim = UUID.randomUUID().toString();
        assertThat(taskDb.claimTask(task, claim)).isEqualTo(1);
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(worker, "process", task, claim, pulls);
    }

    @Test void unifiedPullRowsShareCenterAndKeepIndependentDeliveryAndHistory() throws Exception {
        doCallRealMethod().when(pullCallbacks).snapshot(any());
        clock.time.set(Instant.now());
        acceptAsk.set(true);
        acceptComplete.set(true);
        Files.writeString(Files.createDirectories(remoteRoot.resolve("north")).resolve("north.bin"), "north content");
        Files.writeString(Files.createDirectories(remoteRoot.resolve("south")).resolve("south.bin"), "south content");
        Files.createDirectories(remoteRoot.resolve("north/archive"));
        Path northDelivery = Files.createDirectories(DELIVERY.resolve("unified-north"));
        Path updatedNorthDelivery = Files.createDirectories(northDelivery.resolve("区域一").resolve("产品"));
        Path southDelivery = Files.createDirectories(DELIVERY.resolve("unified-south"));
        String url = "/config/routes/pull";
        try (var ftp = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.READ_ONLY)) {
            var connection = ftp.form(EndpointRevision.Protocol.FTP);
            connection.readRoot = null;
            connection.readTestFile = null;
            String endpoint = endpoints.save(null, connection);
            db.update("UPDATE transfer_caller SET endpoint_ids=array_append(endpoint_ids,?) WHERE id='pull'", endpoint);
            var page = mvc.perform(get(url + "/new")).andExpect(status().isOk()).andReturn();
            assertThat(page.getResponse().getContentAsString(StandardCharsets.UTF_8))
                    .contains("选择本地系统目录", "本地落地目录", "name=\"localRoot\"", "name=\"sourcePath\"", "local-directories")
                    .doesNotContain("name=\"recipientId\"", "name=\"callerIds\"", "targetRef");
            var session = (org.springframework.mock.web.MockHttpSession) page.getRequest().getSession(false);
            String csrf = (String) session.getAttribute("endpointCsrf");
            mvc.perform(post(url + "/directories").session(session).param("endpointId", endpoint))
                    .andExpect(status().isForbidden());
            mvc.perform(post(url + "/directories").session(session).param("_csrf", csrf).param("endpointId", endpoint))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.path").value("/"))
                    .andExpect(jsonPath("$.directories", org.hamcrest.Matchers.contains("north", "probe", "south")));
            mvc.perform(post(url + "/directories").session(session).param("_csrf", csrf)
                            .param("endpointId", endpoint).param("path", "/north"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.parent").value("/"))
                    .andExpect(jsonPath("$.directories", org.hamcrest.Matchers.contains("archive")));
            var scopedConnection = ftp.form(EndpointRevision.Protocol.FTP);
            scopedConnection.readRoot = "/north";
            scopedConnection.readTestFile = "north.bin";
            String scopedEndpoint = endpoints.save(null, scopedConnection);
            mvc.perform(post(url + "/directories").session(session).param("_csrf", csrf).param("endpointId", scopedEndpoint))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.path").value("/north"))
                    .andExpect(jsonPath("$.parent", org.hamcrest.Matchers.nullValue()));
            mvc.perform(post(url + "/directories").session(session).param("_csrf", csrf)
                            .param("endpointId", scopedEndpoint).param("path", "/south"))
                    .andExpect(status().isBadRequest());
            mvc.perform(get("/config/routes/center/edit").param("caller", "pull")).andExpect(status().isOk())
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("action=\"/config/routes/center\"")));
            mvc.perform(post("/config/routes/center").session(session).param("_csrf", csrf).param("caller", "pull")
                    .param("callbackVersion", "0").param("feedbackPath", "http://127.0.0.1:" + receiverPort() + "/doAsk")
                    .param("completionPath", "http://127.0.0.1:" + receiverPort() + "/doComplete"))
                    .andExpect(redirectedUrl("/config/routes#callbacks"));
            for (String region : List.of("north", "south")) {
                mvc.perform(post(url).session(session).param("_csrf", csrf).param("name", "unified-" + region)
                        .param("endpointId", endpoint).param("sourcePath", "/" + region)
                        .param("localRoot", (region.equals("north") ? northDelivery : southDelivery).toString())
                        .param("callerIds", "pull")
                        .param("accessBase", "https://business.example/" + region).param("mode", "IMPORT_EXISTING")
                        .param("scanDepth", "1").param("stableObservations", "1").param("minimumObservationSeconds", "0"))
                        .andExpect(redirectedUrl("/config/routes#pull-config"));
            }
            String north = db.queryForObject("SELECT id FROM pull_listener WHERE name='unified-north'", String.class);
            String south = db.queryForObject("SELECT id FROM pull_listener WHERE name='unified-south'", String.class);
            assertThat(listeners.form(north)).containsEntry("period_seconds", 30).containsEntry("enabled", false);
            assertThat(db.queryForObject("SELECT config::json->>'callerIds' FROM pull_listener_revision WHERE listener_id=?", String.class, north))
                    .isEqualTo("[]");
            db.update("UPDATE pull_listener_revision SET config=jsonb_set(config::jsonb, '{callerIds}', CAST(? AS jsonb))::text WHERE listener_id=?",
                    "[\"pull\"]", south);
            assertThatThrownBy(() -> listenerRequest(south, endpoint, null)).hasMessageContaining("SOURCE_FORBIDDEN");
            var editPage = mvc.perform(get(url + "/" + north + "/edit")).andExpect(status().isOk()).andReturn();
            assertThat(editPage.getResponse().getContentAsString(StandardCharsets.UTF_8))
                    .contains("name=\"sourcePath\" value=\"/north\"", "name=\"localRoot\" value=\"" + northDelivery.toRealPath() + "\"");
            mvc.perform(post(url + "/" + north).session(session).param("_csrf", csrf).param("name", "unified-north")
                    .param("endpointId", endpoint).param("editVersion", "1").param("sourcePath", "/north")
                    .param("localRoot", "../unified-south").param("accessBase", "https://business.example/north"))
                    .andExpect(status().isBadRequest());
            mvc.perform(post(url + "/" + north).session(session).param("_csrf", csrf).param("name", "unified-north")
                    .param("endpointId", endpoint).param("editVersion", "1").param("sourcePath", "/north")
                    .param("localRoot", updatedNorthDelivery.toString())
                    .param("accessBase", "https://business.example/north").param("period", "45").param("mode", "IMPORT_EXISTING")
                    .param("scanDepth", "1").param("stableObservations", "1").param("minimumObservationSeconds", "0"))
                    .andExpect(redirectedUrl("/config/routes#pull-config"));
            assertThat(listeners.form(south)).containsEntry("period_seconds", 30).containsEntry("enabled", false);
            var obsolete = listenerJson(north, endpoint, null).put("targetPath", "delivery");
            assertThatThrownBy(() -> tasks.accept("pull", obsolete, obsolete.toString(), "JSON")).hasMessageContaining("INVALID_TASK");
            assertThat(db.queryForObject("SELECT config::json->>'localRoot' FROM pull_listener_revision WHERE listener_id=? AND revision=1", String.class, north))
                    .isEqualTo(northDelivery.toRealPath().toString());
            var routePage = mvc.perform(get("/config/routes")).andExpect(status().isOk()).andReturn();
            assertThat(routePage.getResponse().getContentAsString(StandardCharsets.UTF_8))
                    .contains("/north", "/south", updatedNorthDelivery.toRealPath().toString(), southDelivery.toRealPath().toString(),
                            "45 秒", "手动扫描", "运行记录")
                    .doesNotContain("管理拉取监听", "接收方");
            for (var entry : Map.of("north", north, "south", south).entrySet()) {
                String region = entry.getKey(), listener = entry.getValue();
                assertThat(manualScan(listener).get("created_count")).isEqualTo(1);
                String task = listenerTasks(listener).get(0);
                runXmlTask(task);
                await(() -> { dispatch(); return "QUEUED".equals(state(task)); });
                runXmlTask(task);
                assertThat(state(task)).isEqualTo("SUCCEEDED");
                String transfer = transferId(task);
                Path target = region.equals("north") ? updatedNorthDelivery : southDelivery;
                assertThat(target.resolve("pending").resolve(transfer).resolve(region + ".bin")).hasContent(region + " content");
                await(() -> { dispatch(); return "ACKED".equals(xmlNotice(task, "COMPLETE")); });
                assertThat(completions.stream().filter(p -> p.contains(task))).singleElement().asString()
                        .contains("https://business.example/" + region + "/pending/" + transfer + "/");
            }
            var started = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            doAnswer(call -> {
                EndpointRevision revision = call.getArgument(0);
                if (endpoint.equals(revision.endpointId) && "/north".equals(revision.readRoot)) {
                    started.countDown();
                    if (!release.await(10, TimeUnit.SECONDS)) throw new java.io.IOException("TEST_SCAN_NOT_RELEASED");
                }
                return call.callRealMethod();
            }).when(clients).connect(any(EndpointRevision.class));
            Files.writeString(remoteRoot.resolve("north/new.bin"), "not published after deletion");
            int previousRuns = runCount(north);
            clock.time.updateAndGet(time -> time.plusMillis(5));
            listeners.manual(north);
            pollListeners();
            try {
                assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
                mvc.perform(post(url + "/" + north + "/archive").session(session).param("_csrf", csrf).param("editVersion", "2"))
                        .andExpect(redirectedUrl("/config/routes#pull-config"));
            } finally { release.countDown(); }
            await(() -> "FAILED".equals(latest(north).get("status")));
            assertThat(latest(north)).containsEntry("error_type", "SCAN_SUPERSEDED");
            mvc.perform(post("/config/listeners/" + north + "/run").session(session).param("_csrf", csrf)).andExpect(status().isNotFound());
            assertThat(manualScan(south).get("reused_count")).isEqualTo(1);
            assertThat(runCount(north)).isEqualTo(previousRuns + 1);
            assertThat(listenerTasks(north)).isEmpty();
            assertThat(listeners.form(north)).containsEntry("archived", true).containsEntry("manual_pending", false);
            mvc.perform(get("/config/listeners/" + north + "/runs")).andExpect(status().isOk());
        } finally {
            db.update("DELETE FROM center_callback WHERE caller_id='pull'");
            db.update("DELETE FROM push_callback WHERE caller_id='pull'");
        }
    }

    @Test void webListenerCanRecursivelyScanOnlyItsReadRootAndDefaultsToThirtySeconds() throws Exception {
        clock.time.set(Instant.now());
        Path data = Files.createDirectories(remoteRoot.resolve("data"));
        Path nested = Files.createDirectories(data.resolve("nested/deeper"));
        Files.writeString(data.resolve("top.bin"), "top file");
        Files.writeString(nested.resolve("deep.bin"), "nested file");
        Files.writeString(nested.resolve("ignore.txt"), "other extension");
        Files.writeString(remoteRoot.resolve("outside.bin"), "outside the configured read root");
        try (var ftp = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.FTPS, ProtocolServers.Mode.READ_ONLY)) {
            var connection = ftp.form(EndpointRevision.Protocol.FTPS);
            connection.readRoot = "/data";
            connection.readTestFile = "top.bin";

            String endpoint = endpoints.save(null, connection);
            db.update("UPDATE transfer_caller SET endpoint_ids=array_append(endpoint_ids,?) WHERE id='pull'", endpoint);
            String source = "root-" + UUID.randomUUID();
            var page = mvc.perform(get("/config/routes/pull-sources/new")).andExpect(status().isOk()).andReturn();
            var session = (org.springframework.mock.web.MockHttpSession) page.getRequest().getSession(false);
            String csrf = (String) session.getAttribute("endpointCsrf");
            mvc.perform(post("/config/routes/pull-sources").session(session).param("localRoot", DELIVERY.toString()).param("_csrf", csrf)
                    .param("sourceId", source).param("endpointId", endpoint).param("recipientId", "pull").param("callerIds", "pull")
                    .param("sourcePath", "/").param("accessBase", "https://business.example/data").param("scanDepth", "-1")
                    .param("filePattern", "*.bin").param("stableObservations", "1").param("minimumObservationSeconds", "0"))
                    .andExpect(redirectedUrl("/config/routes#pull-config"));
            mvc.perform(get("/config/routes")).andExpect(status().isOk())
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("<code>PULL</code>")));
            mvc.perform(get("/config/listeners/new").param("sourceId", source)).andExpect(status().isOk())
                    .andExpect(model().attribute("defaultPeriod", "30")).andExpect(model().attribute("selectedPath", "/"));
            mvc.perform(post("/config/listeners").session(session).param("_csrf", csrf).param("name", source)
                    .param("sourceId", source).param("sourcePath", "/").param("mode", "IMPORT_EXISTING"))
                    .andExpect(redirectedUrl("/config/routes#pull-config"));
            String listener = db.queryForObject("SELECT id FROM pull_listener WHERE name=?", String.class, source);
            assertThat(listeners.form(listener).get("period_seconds")).isEqualTo(30);
            assertThat(manualScan(listener).get("created_count")).isEqualTo(2);
            String task = listenerTasks(listener).get(0);
            runOnce(task, pulls);
            assertThat(state(task)).isEqualTo("WAITING_ACCEPTANCE");
            var deliveries = tasks.get("pull", task).deliveries;
            assertThat(deliveries).extracting(unit -> unit.get("source_path"))
                    .containsExactlyInAnyOrder("/data/top.bin", "/data/nested/deeper/deep.bin");
            for (var delivery : deliveries) pulls.confirm("pull", receipt((String) delivery.get("transfer_id"), "ACCEPTED"));
            assertThat(state(task)).isEqualTo("SUCCEEDED");
            String narrowed = listenerRequest(listener, endpoint, "nested/deeper/deep.bin");
            runOnce(narrowed, pulls);
            assertThat(state(narrowed)).isEqualTo("SUCCEEDED");
            assertThat(tasks.get("pull", narrowed).deliveries).extracting(unit -> unit.get("source_path"))
                    .containsExactly("/data/nested/deeper/deep.bin");
            assertThatThrownBy(() -> listenerRequest(listener, endpoint, "../outside.bin"))
                    .hasMessageContaining("LISTENER_SCOPE_MISMATCH");
        }
    }

    @Test void webSourceIsImmediatelyUsableAndEditsRefreshListenerRules() throws Exception {
        clock.time.set(Instant.now());
        Path incoming = Files.createDirectories(remoteRoot.resolve("incoming"));
        Files.writeString(incoming.resolve("a.bin"), "first delivery");
        Files.writeString(incoming.resolve("a.txt"), "after the rule edit");
        try (ProtocolServers ftp = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.NORMAL)) {
            var connection = ftp.form(EndpointRevision.Protocol.FTP);

            String endpoint = endpoints.save(null, connection);
            db.update("UPDATE transfer_caller SET endpoint_ids=array_append(endpoint_ids,?) WHERE id='pull'", endpoint);
            String id = "web-" + UUID.randomUUID();
            String route = "/config/routes/pull-sources";
            var page = mvc.perform(get(route + "/new").param("listener", "true")).andExpect(status().isOk()).andReturn();
            var session = (org.springframework.mock.web.MockHttpSession) page.getRequest().getSession(false);
            String csrf = (String) session.getAttribute("endpointCsrf");

            mvc.perform(post(route)).andExpect(status().isForbidden());
            mvc.perform(post(route).session(session).param("localRoot", DELIVERY.toString()).param("_csrf", csrf).param("sourceId", id)
                    .param("endpointId", endpoint).param("recipientId", "other").param("sourcePath", "incoming")
                    .param("accessBase", "https://business.example/data"))
                    .andExpect(status().isBadRequest());
            mvc.perform(post(route).session(session).param("localRoot", DELIVERY.toString()).param("_csrf", csrf).param("sourceId", id).param("listener", "true")
                    .param("endpointId", endpoint).param("recipientId", "pull").param("callerIds", "pull")
                    .param("sourcePath", "incoming").param("accessBase", "https://business.example/data")
                    .param("filePattern", "*.bin").param("scanDepth", "1")
                    .param("stableObservations", "1").param("minimumObservationSeconds", "0"))
                    .andExpect(redirectedUrl("/config/listeners/new?sourceId=" + id));
            assertThat(pullSettings.getSources()).doesNotContainKey(id);
            mvc.perform(get("/config/listeners/new").param("sourceId", id)).andExpect(status().isOk())
                    .andExpect(model().attribute("selectedSource", id)).andExpect(model().attribute("selectedPath", "incoming"));
            mvc.perform(get(route + "/" + id + "/edit")).andExpect(status().isOk())
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("href=\"/config/routes#pull-config\"")));
            mvc.perform(get("/config/routes")).andExpect(content().string(org.hamcrest.Matchers.containsString("/config/routes/pull/new?legacySource=" + id)));

            mvc.perform(post("/config/listeners").session(session).param("_csrf", csrf).param("sourceId", id)
                    .param("name", id).param("sourcePath", "incoming").param("mode", "IMPORT_EXISTING"))
                    .andExpect(redirectedUrl("/config/routes#pull-config"));
            String listener = db.queryForObject("SELECT id FROM pull_listener WHERE name=?", String.class, id);
            assertThat(manualScan(listener).get("created_count")).isEqualTo(1);
            String firstTask = listenerTasks(listener).get(0);
            runOnce(firstTask, pulls);
            assertThat(state(firstTask)).isEqualTo("WAITING_ACCEPTANCE");

            mvc.perform(post(route + "/" + id).session(session).param("localRoot", DELIVERY.toString()).param("_csrf", csrf).param("editVersion", "1")
                    .param("endpointId", endpoint).param("recipientId", "pull").param("callerIds", "pull")
                    .param("sourcePath", "incoming").param("accessBase", "https://business.example/data")
                    .param("filePattern", "*.txt").param("scanDepth", "1").param("taskType", "PULL-WEATHER")
                    .param("stableObservations", "1").param("minimumObservationSeconds", "0"))
                    .andExpect(redirectedUrl("/config/routes#pull-config"));
            mvc.perform(get("/config/routes")).andExpect(status().isOk())
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("<code>PULL-WEATHER</code>")));
            assertThat(listeners.form(listener).get("revision")).isEqualTo(2);
            assertThat(db.queryForObject("SELECT cast(pull_config AS json)->>'filePattern' FROM transfer_task WHERE id=?",
                    String.class, firstTask)).isEqualTo("*.bin");
            pulls.confirm("pull", receipt(transferId(firstTask), "ACCEPTED"));
            assertThat(state(firstTask)).isEqualTo("SUCCEEDED");
            assertThat(manualScan(listener).get("created_count")).isEqualTo(1);
            assertThat(db.queryForList("SELECT u.source_path FROM pull_task_unit u JOIN transfer_task t ON t.id=u.task_id "
                    + "WHERE t.listener_id=? ORDER BY u.source_path", String.class, listener))
                    .containsExactly("/incoming/a.bin", "/incoming/a.txt");
            String editedTask = listenerTasks(listener).stream().filter(task -> !task.equals(firstTask)).findFirst().orElseThrow();
            runOnce(editedTask, pulls);
            String editedDelivery = transferId(editedTask);
            pulls.confirm("pull", receipt(editedDelivery, "ACCEPTED"));

            mvc.perform(post(route + "/" + id).session(session).param("localRoot", DELIVERY.toString()).param("_csrf", csrf).param("editVersion", "2")
                    .param("endpointId", endpoint).param("recipientId", "pull").param("sourcePath", "incoming/narrow")
                    .param("accessBase", "https://business.example/data"))
                    .andExpect(status().isConflict());
            assertThat(listeners.sourceForm(id).get("edit_version")).isEqualTo(2);
            var request = json.createObjectNode().put("taskId", UUID.randomUUID().toString()).put("direction", "PULL")
                    .put("endpointId", endpoint).put("listenerId", listener).put("sourcePath", "incoming");
            var accepted = mvc.perform(post("/api/transfers/tasks").header("X-Caller-Id", "pull")
                    .contentType("application/json").content(request.toString())).andExpect(status().isAccepted()).andReturn();
            String apiTask = json.readTree(accepted.getResponse().getContentAsString()).path("taskRecordId").asText();
            runOnce(apiTask, pulls);
            assertThat(transferId(apiTask)).isEqualTo(editedDelivery);
            assertThat(state(apiTask)).isEqualTo("SUCCEEDED");
        }
    }

    @Test void listenersKeepProtocolTargetsIndependentAndCoalesceDueScans() throws Exception {
        clock.time.set(Instant.now());
        Path ftpRoot = remoteRoot.resolve("ftp");
        Files.createDirectories(ftpRoot.resolve("north")); Files.createDirectories(ftpRoot.resolve("south"));
        Files.writeString(ftpRoot.resolve("north/a.bin"), "north");
        Files.writeString(ftpRoot.resolve("south/b.bin"), "south");
        try (ProtocolServers ftp = new ProtocolServers(ftpRoot, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.NORMAL);
             ProtocolServers sftp = new ProtocolServers(remoteRoot.resolve("sftp"), EndpointRevision.Protocol.SFTP, ProtocolServers.Mode.NORMAL);
             StreamingFtpServer broken = new StreamingFtpServer(StreamingFtpServer.Fault.WELCOME)) {
            String northSource = source(ftp, EndpointRevision.Protocol.FTP, "FILE", "north");
            String ftpEndpoint = pullSettings.getSources().get(northSource).getEndpointId();
            String southSource = sourceOn(ftpEndpoint, "FILE", "south");
            String sshSource = source(sftp, EndpointRevision.Protocol.SFTP, "FILE", "sample.bin");
            EndpointForm unreachable = ftp.form(EndpointRevision.Protocol.FTP);
            unreachable.port = broken.port(); unreachable.timeoutSeconds = 1;
            String brokenEndpoint = endpoints.save(null, unreachable);
            db.update("UPDATE transfer_caller SET endpoint_ids=array_append(endpoint_ids,?) WHERE id='pull'", brokenEndpoint);
            String brokenSource = sourceOn(brokenEndpoint, "FILE", "incoming");
            for (String source : List.of(northSource, southSource, brokenSource)) configured(source).setScanDepth(1);
            for (String source : List.of(northSource, southSource, sshSource)) configured(source).setMinimumObservationSeconds(0);
            String north = listener(northSource, 60, "IMPORT_EXISTING");
            String south = listener(southSource, 75, "IMPORT_EXISTING");
            String ssh = listener(sshSource, 120, "IMPORT_EXISTING");
            String down = listener(brokenSource, 60, "IMPORT_EXISTING");
            CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
            doAnswer(call -> {
                RemoteFileClient real = (RemoteFileClient) call.callRealMethod();
                if (!ftpEndpoint.equals(call.<EndpointRevision>getArgument(0).endpointId)) return real;
                RemoteFileClient remote = mock(RemoteFileClient.class, org.mockito.AdditionalAnswers.delegatesTo(real));
                doAnswer(list -> {
                    entered.countDown();
                    if (!release.await(15, TimeUnit.SECONDS)) throw new java.io.IOException("TEST_SCAN_TIMEOUT");
                    return real.list("/north");
                }).when(remote).list("/north");
                return remote;
            }).when(clients).connect(any());
            try {
                listeners.manual(north); // Ensure the first FTP target holds its endpoint's scan slot.
                db.update("UPDATE pull_listener SET next_run_at=? WHERE id=?", java.sql.Timestamp.from(clock.instant().minusSeconds(2)), north);
                db.update("UPDATE pull_listener SET next_run_at=? WHERE id=?", java.sql.Timestamp.from(clock.instant().minusSeconds(1)), ssh);
                pollListeners();
                assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
                await(() -> "SUCCEEDED".equals(latest(ssh).get("status")));
                assertThat(runCount(down)).isZero();
                await(() -> {
                    pollListeners();
                    return "FAILED".equals(latest(down).get("status"));
                });
                assertThat(latest(down).get("error_type")).isEqualTo("SCAN_IO");
                assertThat(runCount(south)).isZero();
                clock.advance(61);
                pollListeners();
                assertThat(runCount(north)).isEqualTo(1);
                assertThat(latest(north).get("coalesced_reason")).isEqualTo("PERIOD_COALESCED");
                assertThat(latest(ssh).get("created_count")).isEqualTo(1);
            } finally { release.countDown(); }
            await(() -> "SUCCEEDED".equals(latest(north).get("status")));
            await(() -> {
                pollListeners();
                return "SUCCEEDED".equals(latest(south).get("status"));
            });
            assertThat(latest(south).get("created_count")).isEqualTo(1);
            assertThat(listenerTasks(south)).hasSize(1);
            assertThatThrownBy(() -> listenerRequest(north, configured(sshSource).getEndpointId(), null))
                    .hasMessageContaining("LISTENER_ENDPOINT_MISMATCH");
            String task = listenerTasks(ssh).get(0);
            runOnce(task, pulls);
            assertThat(state(task)).isEqualTo("WAITING_ACCEPTANCE");
        }
    }

    @Test void stableObservationsUseTheClockAndOnlyCompleteInventoriesChangeCandidates() throws Exception {
        clock.time.set(Instant.now());
        Path north = Files.createDirectories(remoteRoot.resolve("incoming/north"));
        Path south = Files.createDirectories(remoteRoot.resolve("incoming/south"));
        Files.writeString(north.resolve("a.bin"), "first");
        Files.writeString(south.resolve("b.bin"), "second");
        try (ProtocolServers ftp = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.NORMAL)) {
            String source = source(ftp, EndpointRevision.Protocol.FTP, "FILE", "incoming");
            var config = configured(source);
            config.setScanDepth(2); config.setStableObservations(3); config.setObservationSeconds(30);
            String listener = listener(source, 60, "IMPORT_EXISTING");
            var first = manualScan(listener);
            assertThat(first).containsEntry("discovered_file_count", 2).containsEntry("created_count", 0);
            var alerts = json.readTree(mvc.perform(get("/services/scan-alerts")).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString());
            assertThat(alerts).anySatisfy(alert -> {
                assertThat(alert.path("id").asText()).isEqualTo(first.get("id"));
                assertThat(alert.path("discovered_file_count").asInt()).isEqualTo(2);
            });
            assertThat(stability(source, "/incoming/north/a.bin")).isEqualTo(1);
            clock.advance(30);
            Files.delete(north.resolve("a.bin"));
            AtomicBoolean partial = new AtomicBoolean(true);
            doAnswer(call -> {
                RemoteFileClient real = (RemoteFileClient) call.callRealMethod();
                RemoteFileClient remote = mock(RemoteFileClient.class, org.mockito.AdditionalAnswers.delegatesTo(real));
                doAnswer(list -> {
                    if (partial.get()) throw new java.io.IOException("TEST_PARTIAL_SCAN");
                    return real.list("/incoming/south");
                }).when(remote).list("/incoming/south");
                return remote;
            }).when(clients).connect(any());
            assertThat(manualScan(listener)).containsEntry("status", "FAILED").containsEntry("discovered_file_count", 0);
            assertThat(stability(source, "/incoming/north/a.bin")).isEqualTo(1);
            assertThat(stability(source, "/incoming/south/b.bin")).isEqualTo(1);
            partial.set(false);
            assertThat(manualScan(listener).get("discovered_file_count")).isEqualTo(0);
            assertThat(stability(source, "/incoming/north/a.bin")).isZero();
            assertThat(stability(source, "/incoming/south/b.bin")).isEqualTo(2);
            Files.writeString(north.resolve("a.bin"), "new content size");
            clock.advance(30);
            assertThat(manualScan(listener).get("discovered_file_count")).isEqualTo(1);
            assertThat(stability(source, "/incoming/north/a.bin")).isEqualTo(1);
            assertThat(stability(source, "/incoming/south/b.bin")).isEqualTo(3);
            assertThat(listenerTasks(listener)).isEmpty();
            clock.advance(60); manualScan(listener);
            assertThat(listenerTasks(listener)).hasSize(1); // Only south has reached 120 seconds.
            assertThat(listenerTasks(listener).get(0)).isNotBlank();
            clock.advance(60); manualScan(listener);
            assertThat(latest(listener).get("created_count")).isEqualTo(1);
            assertThat(listeners.discoveredFiles((String) first.get("id"), 10, 0)).anySatisfy(file ->
                    assertThat(file).containsEntry("relative_path", "a.bin").containsEntry("missing", true)
                            .containsEntry("task_id", null));
        }
    }

    @Test void discoveryLinksOnlyFilesFromTheNotifiedScanAsTheyBecomeReady() throws Exception {
        clock.time.set(Instant.now());
        Path incoming = Files.createDirectories(remoteRoot.resolve("incoming"));
        Files.writeString(incoming.resolve("old.bin"), "old content");
        try (var ftp = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.NORMAL)) {
            String source = source(ftp, EndpointRevision.Protocol.FTP, "FILE", "incoming");
            var config = configured(source);
            config.setScanDepth(1); config.setStableObservations(2);
            config.setObservationSeconds(1); config.setMinimumObservationSeconds(0);
            String listener = listener(source, 60, "IMPORT_EXISTING");
            manualScan(listener);
            clock.advance(2);
            assertThat(manualScan(listener)).containsEntry("created_count", 1);
            String oldTask = listenerTasks(listener).get(0);

            Files.writeString(incoming.resolve("first.bin"), "first");
            Files.writeString(incoming.resolve("second.bin"), "second");
            var run = manualScan(listener);
            assertThat(run).containsEntry("discovered_file_count", 2).containsEntry("created_count", 0);
            assertThat(listenerTasks(listener)).containsExactly(oldTask);
            mvc.perform(get("/services/scan-alerts")).andExpect(status().isOk())
                    .andExpect(jsonPath("$[?(@.id == '" + run.get("id") + "')].tasks").value(org.hamcrest.Matchers.contains(org.hamcrest.Matchers.empty())));
            String runUrl = "/config/listeners/" + listener + "/runs/" + run.get("id");
            String discoveryUrl = runUrl + "/discoveries?page=0";
            mvc.perform(get("/services/activity")).andExpect(status().isOk())
                    .andExpect(content().string(org.hamcrest.Matchers.containsString(discoveryUrl)))
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("first.bin")))
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("second.bin")));
            mvc.perform(get(runUrl + "/tasks")).andExpect(redirectedUrl(discoveryUrl));
            mvc.perform(get(discoveryUrl)).andExpect(status().isOk())
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("first.bin")))
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("second.bin")))
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("等待生成拉取任务")))
                    .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("/tasks/" + oldTask))));

            clock.advance(2);
            assertThat(manualScan(listener)).containsEntry("created_count", 2).containsEntry("discovered_file_count", 0);
            String newTask = listenerTasks(listener).stream().filter(id -> !id.equals(oldTask)).findFirst().orElseThrow();
            mvc.perform(get("/services/activity")).andExpect(status().isOk())
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("/tasks/" + newTask)))
                    .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString(discoveryUrl))));
            assertThat(store.files(newTask, 10, 0)).extracting(file -> file.get("relative_path"))
                    .containsExactlyInAnyOrder("first.bin", "second.bin");
            String notice = "$[?(@.id == '" + run.get("id") + "')].tasks[*]";
            mvc.perform(get("/services/scan-alerts")).andExpect(status().isOk())
                    .andExpect(jsonPath(notice + ".task_id").value(org.hamcrest.Matchers.contains(newTask)))
                    .andExpect(jsonPath(notice + ".file_count").value(org.hamcrest.Matchers.contains(2)));
            mvc.perform(get("/tasks/" + newTask)).andExpect(status().isOk())
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("first.bin")))
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("second.bin")));
            for (String oldLink : List.of(runUrl + "/tasks", runUrl + "/discoveries")) {
                mvc.perform(get(oldLink)).andExpect(redirectedUrl("/tasks/" + newTask));
            }
            mvc.perform(get(runUrl + "/tasks?all=true")).andExpect(status().isOk())
                    .andExpect(content().string(org.hamcrest.Matchers.containsString(oldTask)));
            var page = mvc.perform(get(discoveryUrl)).andExpect(status().isOk()).andReturn();
            var html = org.jsoup.Jsoup.parse(page.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
            assertThat(html.select("tbody a[href^='/tasks/']")).extracting(link -> link.attr("href"))
                    .containsExactly("/tasks/" + newTask, "/tasks/" + newTask);
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = EndpointRevision.Protocol.class, names = {"FTP", "FTPS"})
    void consoleChecksEnabledFtpLoginsWithoutWritingRemoteFiles(EndpointRevision.Protocol protocol) throws Exception {
        try (var ftp = new ProtocolServers(remoteRoot, protocol, ProtocolServers.Mode.NORMAL)) {
            byte[] sample = Files.readAllBytes(remoteRoot.resolve("sample.bin"));
            EndpointForm form = ftp.form(protocol);
            form.name = "正常的 " + protocol;
            String healthy = endpoints.save(null, form);
            doAnswer(call -> {
                RemoteFileClient real = (RemoteFileClient) call.callRealMethod();
                if (!healthy.equals(call.<EndpointRevision>getArgument(0).endpointId)) return real;
                RemoteFileClient remote = mock(RemoteFileClient.class, org.mockito.AdditionalAnswers.delegatesTo(real));
                doAnswer(close -> {
                    real.close();
                    throw new java.io.IOException("TEST_CLEANUP_FAILURE");
                }).when(remote).close();
                return remote;
            }).when(clients).connect(any());
            form.name = "密码错误的 " + protocol;
            form.password = "wrong-test-password";
            endpoints.save(null, form);
            form.name = "停用的 " + protocol;
            form.enabled = false;
            endpoints.save(null, form);

            var visit = mvc.perform(get("/services")).andExpect(status().isOk()).andReturn();
            var session = (org.springframework.mock.web.MockHttpSession) visit.getRequest().getSession(false);
            String csrf = (String) session.getAttribute(com.siwei.web.EndpointCsrfFilter.TOKEN);
            mvc.perform(post("/services/ftp-health").session(session)).andExpect(status().isForbidden());
            mvc.perform(post("/services/ftp-health").session(session).param("_csrf", csrf)).andExpect(status().isOk());
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            JsonNode result;
            do {
                result = json.readTree(mvc.perform(get("/services/ftp-health")).andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
                if (result.path("pending").asBoolean()) Thread.sleep(50);
            } while (result.path("pending").asBoolean() && System.nanoTime() < deadline);
            assertThat(result.path("pending").asBoolean()).isFalse();
            var failures = new java.util.ArrayList<String>();
            result.path("failures").forEach(failure -> failures.add(failure.asText()));
            assertThat(failures).contains("密码错误的 " + protocol + "（服务端拒绝登录）")
                    .noneMatch(failure -> failure.startsWith("正常的 " + protocol + "（")
                            || failure.startsWith("停用的 " + protocol + "（"));
            try (var files = Files.walk(remoteRoot)) {
                assertThat(files).containsExactlyInAnyOrder(remoteRoot, remoteRoot.resolve("probe"), remoteRoot.resolve("sample.bin"));
            }
            assertThat(Files.readAllBytes(remoteRoot.resolve("sample.bin"))).isEqualTo(sample);
        }
    }

    @Test void baselineSurvivesAnExpiredClaimAndNamePeriodAndScopeChanges() throws Exception {
        clock.time.set(Instant.now());
        Path area = Files.createDirectories(remoteRoot.resolve("incoming"));
        Files.createDirectories(area.resolve("archive"));
        Files.writeString(area.resolve("a.bin"), "old");
        try (ProtocolServers ftp = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.NORMAL)) {
            String source = source(ftp, EndpointRevision.Protocol.FTP, "FILE", "incoming");
            configured(source).setScanDepth(1);
            configured(source).setMinimumObservationSeconds(0);
            String listener = listener(source, 60, "BASELINE_ONLY");
            var config = listeners.form(listener);
            String endpoint = (String) config.get("endpoint_id");
            AtomicBoolean interruptedInventory = new AtomicBoolean(true);
            doAnswer(call -> {
                RemoteFileClient real = (RemoteFileClient) call.callRealMethod();
                RemoteFileClient remote = mock(RemoteFileClient.class, org.mockito.AdditionalAnswers.delegatesTo(real));
                doAnswer(list -> {
                    if (interruptedInventory.get()) throw new java.io.IOException("TEST_BASELINE_INTERRUPTED");
                    return real.list("/incoming");
                }).when(remote).list("/incoming");
                return remote;
            }).when(clients).connect(any());
            assertThat(manualScan(listener).get("status")).isEqualTo("FAILED");
            assertThat(listeners.form(listener).get("initialized_at")).isNull();
            assertThat(count("pull_listener_baseline", "listener_id", listener)).isZero();
            interruptedInventory.set(false);
            String abandoned = UUID.randomUUID().toString();
            var expired = java.sql.Timestamp.from(clock.instant().minusSeconds(180));
            db.update("INSERT INTO pull_listener_run(id,listener_id,revision,endpoint_revision_id,trigger_type,status,started_at,heartbeat_at) "
                    + "VALUES (?,?,1,?,'SCHEDULE','SCANNING',?,?)", abandoned, listener, endpoints.current(endpoint).id, expired, expired);
            assertThat(config.get("initialized_at")).isNull();
            clock.advance(1);
            PullListenerScanner restarted = new PullListenerScanner(store, listeners, pullSettings, pulls, tasks, clients, manager, clock, true, 2, 1);
            try {
                restarted.poll();
                await(() -> "BASELINED".equals(latest(listener).get("status")));
            } finally { restarted.close(); }
            assertThat(db.queryForObject("SELECT status FROM pull_listener_run WHERE id=?", String.class, abandoned)).isEqualTo("INTERRUPTED");
            assertThat(count("pull_listener_baseline", "listener_id", listener)).isEqualTo(1);
            assertThat(listenerTasks(listener)).isEmpty();
            var initialized = listeners.form(listener).get("initialized_at");
            assertThat(initialized).isNotNull();
            clock.advance(1);
            listeners.save(listener, 1, "renamed", source, "incoming", 120, "BASELINE_ONLY", false);
            listeners.toggle(listener, 2);
            assertThat(manualScan(listener).get("created_count")).isEqualTo(0);
            assertThat(listeners.form(listener).get("enabled")).isEqualTo(false);
            assertThat(listeners.form(listener).get("revision")).isEqualTo(1);
            assertThat(listeners.form(listener).get("initialized_at")).isEqualTo(initialized);
            String baselineApi = listenerRequest(listener, endpoint, "incoming/a.bin");
            runOnce(baselineApi, pulls);
            assertThat(state(baselineApi)).isEqualTo("NO_NEW_DATA");
            String separateSource = sourceOn(endpoint, "FILE", "incoming/a.bin");
            configured(separateSource).setRecipientId("other");
            configured(separateSource).setMinimumObservationSeconds(0);
            String separateListener = listener(separateSource, 60, "IMPORT_EXISTING");
            assertThat(manualScan(separateListener).get("created_count")).isEqualTo(1);
            assertConflict(() -> listeners.save(listener, 3, "renamed", source, "incoming/archive", 120, "BASELINE_ONLY", false));
            listeners.save(listener, 3, "renamed", source, "incoming/archive", 120, "BASELINE_ONLY", true);
            assertThat(listeners.form(listener).get("revision")).isEqualTo(2);
            assertThat(listeners.form(listener).get("source_id")).isEqualTo(source);
            Files.writeString(area.resolve("archive/new.bin"), "new version");
            assertThat(manualScan(listener).get("created_count")).isEqualTo(1);
            assertThat(listeners.form(listener).get("initialized_at")).isEqualTo(initialized);
            endpoints.toggle(endpoint, 1);
            assertThatThrownBy(() -> listeners.manual(listener)).hasMessageContaining("ENDPOINT_DISABLED");
            assertThatThrownBy(() -> listenerRequest(listener, endpoint, null)).hasMessageContaining("ENDPOINT_DISABLED");
        }
    }

    @ParameterizedTest @EnumSource(EndpointRevision.Protocol.class)
    void overlappingListenersAndApiShareActualDownloadAcrossSourceAliases(EndpointRevision.Protocol protocol) throws Exception {
        clock.time.set(Instant.now());
        Files.createDirectories(remoteRoot.resolve("incoming"));
        Files.writeString(remoteRoot.resolve("incoming/a.bin"), "payload across entrances");
        try (ProtocolServers server = new ProtocolServers(remoteRoot, protocol, ProtocolServers.Mode.NORMAL)) {
            String folder = source(server, protocol, "FILE", "incoming");
            String endpoint = configured(folder).getEndpointId();
            configured(folder).setScanDepth(1);
            configured(folder).setFilePattern("*.bin");
            configured(folder).setMinimumObservationSeconds(0);
            String file = sourceOn(endpoint, "FILE", "incoming/a.bin");
            configured(file).setMinimumObservationSeconds(0);
            String consumer = sourceOn(endpoint, "FILE", "incoming/a.bin");
            configured(consumer).setRecipientId("other");
            configured(consumer).setMinimumObservationSeconds(0);
            String primary = listener(folder, 60, "IMPORT_EXISTING");
            String overlap = listener(file, 60, "IMPORT_EXISTING");
            String separate = listener(consumer, 60, "IMPORT_EXISTING");
            listeners.toggle(overlap, 1); listeners.toggle(separate, 1);
            String apiTask = listenerRequest(primary, endpoint, "incoming/a.bin");
            assertThat(tasks.get("pull", apiTask).triggerType).isEqualTo("API");
            assertThat(tasks.get("pull", apiTask).listenerId).isEqualTo(primary);
            assertThatThrownBy(() -> listenerRequest(primary, endpoint, "incoming-sibling/a.bin")).hasMessageContaining("LISTENER_SCOPE_MISMATCH");
            assertThatThrownBy(() -> listenerRequest(primary, endpoint, "incoming/a.txt")).hasMessageContaining("LISTENER_SCOPE_MISMATCH");
            mvc.perform(post("/api/transfers/tasks").header("X-Caller-Id", "other").contentType("application/json")
                    .content(listenerJson(primary, endpoint, null).toString())).andExpect(status().isForbidden());

            AtomicInteger reads = new AtomicInteger();
            CountDownLatch entered = new CountDownLatch(1), compete = new CountDownLatch(1);
            doAnswer(call -> {
                RemoteFileClient real = (RemoteFileClient) call.callRealMethod();
                RemoteFileClient remote = mock(RemoteFileClient.class, org.mockito.AdditionalAnswers.delegatesTo(real));
                doAnswer(stat -> {
                    if (!Thread.currentThread().getName().equals("pull-listener-scan") && entered.getCount() > 0) {
                        entered.countDown();
                        if (!compete.await(10, TimeUnit.SECONDS)) throw new java.io.IOException("TEST_RACE_TIMEOUT");
                    }
                    return real.lstat("/incoming/a.bin");
                }).when(remote).lstat("/incoming/a.bin");
                doAnswer(read -> {
                    reads.incrementAndGet(); real.read(read.getArgument(0), read.getArgument(1)); return null;
                }).when(remote).read(eq("/incoming/a.bin"), any());
                return remote;
            }).when(clients).connect(any());
            CompletableFuture<Void> api = CompletableFuture.runAsync(() -> uncheckedRun(apiTask, pulls));
            try {
                assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
                listeners.manual(primary);
                clock.advance(1);
                db.update("UPDATE pull_listener SET next_run_at=? WHERE id=?", java.sql.Timestamp.from(clock.instant().minusSeconds(2)), primary);
                pollListeners();
            } finally { compete.countDown(); }
            api.get(20, TimeUnit.SECONDS);
            await(() -> "SUCCEEDED".equals(latest(primary).get("status")));
            String shared = transferId(apiTask);
            if (shared == null) {
                runOnce(apiTask, pulls);
                shared = transferId(apiTask);
            }
            assertThat(shared).isNotBlank();
            assertThat(count("pull_transfer", "endpoint_id", endpoint)).isEqualTo(1);
            assertThat(reads).hasValue(1);
            assertThat(listenerTasks(primary)).hasSize(1);
            String canonicalKey = db.queryForObject("SELECT delivery_key FROM pull_transfer WHERE id=?", String.class, shared);
            String legacyKey = UUID.randomUUID().toString().replace("-", "").repeat(2);
            db.update("INSERT INTO pull_delivery_key(delivery_key,current_transfer_id) VALUES (?,?)", legacyKey, shared);
            db.update("UPDATE pull_transfer SET delivery_key=? WHERE id=?", legacyKey, shared);
            db.update("DELETE FROM pull_delivery_key WHERE delivery_key=?", canonicalKey);
            assertThat(manualScan(overlap).get("reused_count")).isEqualTo(1);
            assertThat(listenerTasks(overlap)).isEqualTo(listenerTasks(primary));
            assertThat(db.queryForObject("SELECT current_transfer_id FROM pull_delivery_key WHERE delivery_key=?", String.class, canonicalKey)).isEqualTo(shared);
            assertThat(manualScan(separate).get("created_count")).isEqualTo(1);
            runOnce(listenerTasks(separate).get(0), pulls, "other");
            assertThat(count("pull_transfer", "endpoint_id", endpoint)).isEqualTo(2);
            assertThat(reads).hasValue(2);

            var page = mvc.perform(get("/config/routes")).andExpect(status().isOk()).andReturn();
            assertThat(page.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).contains("FTP 监听目录", "运行记录");
            mvc.perform(get("/config/listeners/new")).andExpect(status().isOk());
            mvc.perform(get("/config/listeners/" + primary)).andExpect(status().isOk());
            mvc.perform(get("/config/listeners/" + primary + "/runs")).andExpect(status().isOk());
            mvc.perform(get("/config/listeners/" + primary + "/runs/" + latest(primary).get("id") + "/tasks?all=true")).andExpect(status().isOk());
            mvc.perform(post("/config/listeners/" + primary + "/run")).andExpect(status().isForbidden());
            var session = (org.springframework.mock.web.MockHttpSession) page.getRequest().getSession(false);
            String csrf = (String) session.getAttribute(com.siwei.web.EndpointCsrfFilter.TOKEN);
            mvc.perform(post("/config/listeners/" + primary + "/toggle").session(session).param("_csrf", csrf)
                    .param("editVersion", "1")).andExpect(redirectedUrl("/config/routes#pull-config"));
            mvc.perform(post("/config/listeners/" + primary + "/run").session(session).param("_csrf", csrf))
                    .andExpect(redirectedUrl("/config/listeners/" + primary + "/runs"));
            assertThat(listeners.form(primary)).containsEntry("enabled", false).containsEntry("manual_pending", true);
        }
    }

    @Test void aLiveLargeDownloadLeavesScansAndQueuedEndpointWorkIndependent() throws Exception {
        clock.time.set(Instant.now());
        Path ftpRoot = Files.createDirectories(remoteRoot.resolve("ftp"));
        Files.write(ftpRoot.resolve("large.bin"), new byte[16 * 1024 * 1024]);
        Files.writeString(ftpRoot.resolve("small.bin"), "queued");
        try (ProtocolServers ftp = new ProtocolServers(ftpRoot, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.NORMAL);
             ProtocolServers sftp = new ProtocolServers(remoteRoot.resolve("sftp"), EndpointRevision.Protocol.SFTP, ProtocolServers.Mode.NORMAL)) {
            String large = source(ftp, EndpointRevision.Protocol.FTP, "FILE", "large.bin");
            String endpoint = configured(large).getEndpointId();
            EndpointForm form = endpoints.form(endpoint); form.concurrency = 1;
            endpoints.save(endpoint, form);
            String small = sourceOn(endpoint, "FILE", "small.bin");
            String remote = source(sftp, EndpointRevision.Protocol.SFTP, "FILE", "sample.bin");
            for (String source : List.of(large, small, remote)) configured(source).setMinimumObservationSeconds(0);
            String primary = listener(large, 90, "IMPORT_EXISTING");
            manualScan(primary);
            String downloading = listenerTasks(primary).get(0);
            CountDownLatch bytesArrived = new CountDownLatch(1), resume = new CountDownLatch(1);
            doAnswer(call -> {
                RemoteFileClient real = (RemoteFileClient) call.callRealMethod();
                if (!endpoint.equals(call.<EndpointRevision>getArgument(0).endpointId)) return real;
                RemoteFileClient client = mock(RemoteFileClient.class, org.mockito.AdditionalAnswers.delegatesTo(real));
                doAnswer(read -> {
                    java.io.OutputStream output = read.getArgument(1);
                    real.read("/large.bin", new java.io.FilterOutputStream(output) {
                        private long received;
                        @Override public void write(byte[] bytes, int offset, int length) throws java.io.IOException {
                            out.write(bytes, offset, length);
                            received += length;
                            if (received >= 8 * 1024 * 1024 && bytesArrived.getCount() > 0) {
                                bytesArrived.countDown();
                                try {
                                    if (!resume.await(10, TimeUnit.SECONDS)) throw new java.io.IOException("TEST_DOWNLOAD_TIMEOUT");
                                } catch (InterruptedException error) {
                                    Thread.currentThread().interrupt();
                                    throw new java.io.IOException(error);
                                }
                            }
                        }
                    });
                    return null;
                }).when(client).read(eq("/large.bin"), any());
                return client;
            }).when(clients).connect(any());
            CompletableFuture<Void> transfer = CompletableFuture.runAsync(() -> uncheckedRun(downloading, pulls));
            String queued;
            try {
                assertThat(bytesArrived.await(10, TimeUnit.SECONDS)).isTrue();
                var live = mvc.perform(get("/services/activity")).andExpect(status().isOk()).andReturn();
                var doc = org.jsoup.Jsoup.parse(live.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
                var link = doc.selectFirst("#task-activity a[href='/tasks/" + downloading + "']");
                assertThat(link).isNotNull();
                var row = link.closest("tr");
                assertThat(row.text()).contains("large.bin", "传输中");
                assertThat(Integer.parseInt(row.selectFirst("progress").attr("value"))).isBetween(1, 99);
                String sibling = listener(small, 60, "IMPORT_EXISTING");
                String other = listener(remote, 60, "IMPORT_EXISTING");
                manualScan(sibling);
                queued = listenerTasks(sibling).get(0);
                assertThat(taskDb.claimTask(queued, UUID.randomUUID().toString())).isZero();
                assertThat(state(queued)).isEqualTo("QUEUED");
                manualScan(other);
                runOnce(listenerTasks(other).get(0), pulls);
                assertThat(state(listenerTasks(other).get(0))).isEqualTo("WAITING_ACCEPTANCE");
                assertThat(state(downloading)).isEqualTo("RUNNING");
            } finally { resume.countDown(); }
            transfer.get(20, TimeUnit.SECONDS);
            runOnce(queued, pulls);
            assertThat(state(queued)).isEqualTo("WAITING_ACCEPTANCE");
            assertThat(Files.size(pending(transferId(downloading)).resolve("large.bin"))).isEqualTo(16L * 1024 * 1024);
        }
    }

    @Test void existingHashRulesShareTheEmptyMarkerProtocolAndFailedDeliveriesKeepTheirTask() throws Exception {
        clock.time.set(Instant.now());
        Files.createDirectories(remoteRoot.resolve("incoming"));
        Files.writeString(remoteRoot.resolve("incoming/a.bin"), "actual content");
        Files.writeString(remoteRoot.resolve("incoming/a_manifest.json"),
                "{\"version\":\"1\",\"files\":{\"a.bin\":\"" + "0".repeat(64) + "\"}}");
        Files.createFile(remoteRoot.resolve("incoming/a_manifest.json.ok"));
        try (ProtocolServers ftp = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.NORMAL)) {
            String manifest = source(ftp, EndpointRevision.Protocol.FTP, "FILE", "incoming");
            var source = configured(manifest);
            source.setManifestName("_manifest.json"); source.setValidation("HASH");
            String listener = listener(manifest, 60, "IMPORT_EXISTING");
            String other = sourceOn(source.getEndpointId(), "FILE", "incoming");
            configured(other).setScanDepth(1);
            configured(other).setValidation("HASH");
            configured(other).setManifestName("_different.json");
            listener(other, 60, "IMPORT_EXISTING");
            manualScan(listener);
            String task = listenerTasks(listener).get(0);
            runOnce(task, pulls);
            assertThat(state(task)).isEqualTo("FAILED");
            assertThat(manualScan(listener).get("reused_count")).isEqualTo(1);
            assertThat(listenerTasks(listener)).containsExactly(task);
            assertThat(count("pull_transfer", "endpoint_id", source.getEndpointId())).isEqualTo(1);
        }
    }

    @ParameterizedTest @EnumSource(EndpointRevision.Protocol.class)
    void filePullIsTechnicallyPassedButOnlyReceiptCompletesTask(EndpointRevision.Protocol protocol) throws Exception {
        try (ProtocolServers server = new ProtocolServers(remoteRoot, protocol, ProtocolServers.Mode.READ_ONLY)) {
            String source = source(server, protocol, "FILE", "sample.bin");
            String external = "拉取任务 " + protocol;
            String task = accept(source, external);
            runOnce(task, pulls);
            String id = transferId(task);
            assertThat(state(task)).isEqualTo("WAITING_ACCEPTANCE");
            assertThat(Files.readAllBytes(pending(id).resolve("sample.bin"))).isEqualTo(Files.readAllBytes(remoteRoot.resolve("sample.bin")));
            assertThat(pending(id).resolve(external + ".ok")).isEmptyFile();
            assertThat(pending(id).resolve(".sharing-complete")).doesNotExist();
            try (var entries = Files.list(pending(id))) {
                assertThat(entries.map(path -> path.getFileName().toString()))
                        .containsExactlyInAnyOrder("sample.bin", "_manifest.xml", external + ".ok");
            }
            assertThat(Files.readString(pending(id).resolve("_manifest.xml"))).contains(
                    "<manifest version=\"2\"", "taskId=\"" + external + "\"", "taskRecordId=\"" + task + "\"",
                    "direction=\"PULL\"", "transferId=\"" + id + "\"", "path=\"sample.bin\"",
                    "size=\"" + Files.size(remoteRoot.resolve("sample.bin")) + "\"",
                    "sha256=\"" + db.queryForObject("SELECT actual_hash FROM pull_file WHERE transfer_id=?", String.class, id) + "\"");
            assertThat(tasks.get("pull", task).downloadedBytes).isEqualTo(Files.size(remoteRoot.resolve("sample.bin")));
            assertThatThrownBy(() -> store.fileProgress(id, "sample.bin", "late-claim", 0, null, false)).hasMessageContaining("DELIVERY_CLAIM_LOST");
            assertThat(db.queryForObject("SELECT verified FROM pull_file WHERE transfer_id=?", Boolean.class, id)).isTrue();
            var file = tasks.files("pull", task, 0, 50);
            assertThat(file.get("totalFiles")).isEqualTo(1L);
            assertThat(db.queryForObject("SELECT expected_hash FROM pull_file WHERE transfer_id=?", String.class, id)).isNull();
            assertThat(db.queryForObject("SELECT version_strength FROM pull_transfer WHERE id=?", String.class, id)).isEqualTo("WEAK");
            assertThat(tasks.get("pull", task).listenerId).isEqualTo(apiListeners.get(source));
            JsonNode notice = notice(id);
            assertThat(notice.path("completionMarker").asText()).isEqualTo(external + ".ok");
            assertThat(notice.path("validationLevel").asText()).isEqualTo("BASIC");
            assertThat(notice.path("dataLocation").asText()).startsWith("https://business.example/data/pending/");
            mvc.perform(post("/api/sharing/pull/confirmations").header("X-Caller-Id", "pull")
                    .contentType("application/json").content(receipt(id, "ACCEPTED").toString())).andExpect(status().isOk());
            assertThat(state(task)).isEqualTo("SUCCEEDED");
            assertThat(Files.exists(pending(id))).isTrue();
        }
    }

    @ParameterizedTest @EnumSource(EndpointRevision.Protocol.class)
    void directoryHashPullPreservesListedStructureAcrossProtocols(EndpointRevision.Protocol protocol) throws Exception {
        Path unit = remoteRoot.resolve("package"); Files.createDirectories(unit.resolve("nested")); Files.createDirectories(unit.resolve("empty"));
        Files.writeString(unit.resolve("nested/data.zip"), "archive stays a file");
        manifest(unit, Map.of("nested/data.zip", hash("archive stays a file")), "v1");
        try (ProtocolServers server = new ProtocolServers(remoteRoot, protocol, ProtocolServers.Mode.READ_ONLY)) {
            String source = source(server, protocol, "PACKAGE_DIR", "package");
            var c = pullSettings.getSources().get(source); c.setValidation("HASH"); c.setManifestName("_manifest.json"); c.setReadyName("_READY");
            String task = accept(source); awaitPublished(task); String id = transferId(task);
            assertThat(Files.readString(pending(id).resolve("nested/data.zip"))).isEqualTo("archive stays a file");
            assertThat(pending(id).resolve("empty")).doesNotExist();
            assertThat(pending(id).resolve("_manifest.json")).doesNotExist();
            assertThat(pending(id).resolve("_manifest.json.ok")).doesNotExist();
            assertThat(notice(id).path("totalFiles").asInt()).isEqualTo(1);
            assertThat(notice(id).path("controlFiles").asInt()).isEqualTo(2);
            assertThat(notice(id).path("controlBytes").asLong()).isEqualTo(Files.size(unit.resolve("_manifest.json")));
            assertThat(notice(id).path("validationLevel").asText()).isEqualTo("HASH");
            assertThat(db.queryForObject("SELECT version_strength FROM pull_transfer WHERE id=?", String.class, id)).isEqualTo("STRONG");
        }
    }

    @Test void downloadedJsonAndXmlSamplesRunAsSeparateBatchesAndBadManifestsAreIsolated() throws Exception {
        clock.time.set(Instant.now());
        Path inbox = Files.createDirectories(remoteRoot.resolve("inbox"));
        Path nested = Files.createDirectories(inbox.resolve("nested"));
        Files.writeString(inbox.resolve("example.txt"), "hello");
        Files.writeString(nested.resolve("example.txt"), "hello");
        Files.writeString(inbox.resolve("unlisted.txt"), "leave at source");
        for (String page : List.of("/config/routes/pull/new", "/config/routes/pull-sources/new")) {
            String html = mvc.perform(get(page)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            var view = org.jsoup.Jsoup.parse(html);
            assertThat(view.select("[data-pull-hash][hidden]")).hasSize(2);
            assertThat(view.select("[data-pull-hash] a[download]").eachAttr("href"))
                    .containsExactly("/samples/example_manifest.json", "/samples/example_manifest.xml");
        }
        for (String extension : List.of("json", "xml")) {
            String name = "example_manifest." + extension;
            byte[] sample = mvc.perform(get("/samples/" + name)).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
            Files.write(inbox.resolve(name), sample);
            if (extension.equals("json")) {
                Files.write(nested.resolve(name), sample);
                Files.createFile(nested.resolve(name + ".ok"));
                Files.write(inbox.resolve("nonempty_manifest.json"), sample);
                Files.write(inbox.resolve("nonempty_manifest.json.ok"), sample);
            }
        }
        Files.createFile(inbox.resolve("missing_manifest.json.ok"));
        Files.writeString(inbox.resolve("bad_manifest.xml"), "<invalid/>");
        Files.createFile(inbox.resolve("bad_manifest.xml.ok"));
        try (var ftp = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.READ_ONLY)) {
            String source = source(ftp, EndpointRevision.Protocol.FTP, "FILE", "inbox");
            var cfg = configured(source);
            cfg.setValidation("HASH");
            cfg.setScanDepth(1);
            String listener = listener(source, 60, "IMPORT_EXISTING");
            assertThat(manualScan(listener)).containsEntry("created_count", 0).containsEntry("waiting_count", 3);
            assertThat(db.queryForList("SELECT last_error FROM pull_candidate WHERE source_id=?", String.class, source))
                    .containsExactlyInAnyOrder("READY_NOT_EMPTY", "MANIFEST_MISSING", "INVALID_MANIFEST");
            for (String extension : List.of("json", "xml")) {
                Files.createFile(inbox.resolve("example_manifest." + extension + ".ok"));
            }
            assertThat(manualScan(listener)).containsEntry("created_count", 2).containsEntry("waiting_count", 3);
            String task = listenerTasks(listener).get(0);
            runOnce(task, pulls);
            var deliveries = db.queryForList("SELECT id FROM pull_transfer WHERE owner_task_id=? AND status='PUBLISHED'", String.class, task);
            assertThat(deliveries).hasSize(2);
            for (String delivery : deliveries) {
                assertThat(Files.readString(pending(delivery).resolve("example.txt"))).isEqualTo("hello");
                assertThat(pending(delivery).resolve("unlisted.txt")).doesNotExist();
            }
            cfg.setScanDepth(2);
            int version = ((Number) listeners.form(listener).get("edit_version")).intValue();
            listeners.save(listener, version, source, source, "inbox", 60, "IMPORT_EXISTING", true);
            assertThat(manualScan(listener)).containsEntry("created_count", 1).containsEntry("reused_count", 2);

            String basic = sourceOn(cfg.getEndpointId(), "PACKAGE_DIR", "inbox");
            String basicTask = accept(basic); runOnce(basicTask, pulls);
            assertThat(state(basicTask)).isEqualTo("WAITING_ACCEPTANCE");
            Path basicOutput = pending(transferId(basicTask));
            assertThat(basicOutput.resolve("unlisted.txt")).exists();
            assertThat(basicOutput.resolve("nested/example_manifest.json")).doesNotExist();
            assertThat(basicOutput.resolve("nested/example_manifest.json.ok")).doesNotExist();
        }
    }

    @Test void legacyHashPrecheckCannotRestartDownloadAfterCutover() throws Exception {
        doCallRealMethod().when(pullCallbacks).snapshot(any());
        Path inbox = Files.createDirectories(remoteRoot.resolve("inbox"));
        Files.writeString(inbox.resolve("a.bin"), "hello");
        manifest(inbox, Map.of("a.bin", hash("hello")), "v1");
        try (var ftp = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.READ_ONLY)) {
            String source = source(ftp, EndpointRevision.Protocol.FTP, "FILE", "inbox");
            configured(source).setValidation("HASH");
            String task = accept(source);
            runXmlTask(task);
            db.update("UPDATE transfer_task SET status='WAITING_FEEDBACK',phase='WAITING_FEEDBACK' WHERE id=?", task);
            String id = transferId(task);
            String precheck = db.queryForObject("SELECT id FROM transfer_notification WHERE task_id=? AND stage='PRECHECK'", String.class, task);
            assertThat(db.queryForObject("SELECT payload FROM transfer_notification WHERE id=?", String.class, precheck))
                    .contains("<path>inbox/a.bin</path>");
            db.update("UPDATE transfer_task SET pull_config=jsonb_set(cast(pull_config AS jsonb)-'emptyManifestMarker','{renamedManifest}','true')::text WHERE id=?", task);
            db.update("UPDATE pull_transfer SET config=jsonb_set(cast(config AS jsonb)-'emptyManifestMarker','{renamedManifest}','true')::text WHERE id=?", id);
            String waiting = accept(source);
            db.update("UPDATE transfer_task SET pull_config=(cast(pull_config AS jsonb)-'emptyManifestMarker')::text, "
                    + "status='WAITING_SOURCE',next_run_at=now()+interval '1 day' WHERE id=?", waiting);
            store.wakeLegacyHashTasks();
            assertThat(taskDb.resumeAfterPrecheck(task, precheck)).isZero();
            assertThat(state(waiting)).isEqualTo("QUEUED");
            await(() -> { worker.poll(); return "FAILED".equals(state(task)); });
            await(() -> { worker.poll(); return "FAILED".equals(state(waiting)); });
            assertThat(db.queryForObject("SELECT error_type FROM transfer_task WHERE id=?", String.class, waiting))
                    .isEqualTo("PRECHECK_FAILED");
            assertThat(db.queryForObject("SELECT error_type FROM pull_transfer WHERE id=?", String.class, id)).isEqualTo("HASH_MANIFEST_UPGRADED");
            assertThat(pending(id)).doesNotExist();
        }
    }

    @Test void basicUsesStableObservationAndHashRequiresAnEmptyMarker() throws Exception {
        Files.createDirectories(remoteRoot.resolve("incoming")); Files.writeString(remoteRoot.resolve("incoming/a.bin"), "payload");
        try (ProtocolServers server = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.NORMAL)) {
            String source = source(server, EndpointRevision.Protocol.FTP, "FILE", "incoming/a.bin");
            pullSettings.getSources().get(source).setStableObservations(3);
            String task = accept(source); runOnce(task, pulls);
            assertThat(state(task)).isEqualTo("WAITING_SOURCE");
            assertThat(count("pull_transfer", "owner_task_id", task)).isZero();
            Files.writeString(remoteRoot.resolve("incoming/a.bin"), "changed payload");
            runOnce(task, pulls);
            assertThat(db.queryForObject("SELECT stable_count FROM pull_candidate WHERE source_id=?", Integer.class, source)).isEqualTo(1);
            ageCandidate(source); runOnce(task, pulls); ageCandidate(source); runOnce(task, pulls);
            assertThat(state(task)).isEqualTo("WAITING_ACCEPTANCE");
            assertThat(count("pull_transfer", "owner_task_id", task)).isEqualTo(1);

            String strict = source(server, EndpointRevision.Protocol.FTP, "FILE", "incoming");
            var cfg = pullSettings.getSources().get(strict); cfg.setValidation("HASH"); cfg.setManifestName("_manifest.json");
            Path manifest = Files.writeString(remoteRoot.resolve("incoming/a_manifest.json"), "{\"version\":\"1\",\"files\":{\"a.bin\":\"" + hash("changed payload") + "\"}}");
            String waiting = accept(strict); runOnce(waiting, pulls);
            assertThat(state(waiting)).isEqualTo("NO_NEW_DATA");
            assertThat(count("pull_transfer", "owner_task_id", waiting)).isZero();
            Files.createFile(manifest.resolveSibling("a_manifest.json.ok"));
            String ready = accept(strict); runOnce(ready, pulls);
            assertThat(state(ready)).isEqualTo("WAITING_ACCEPTANCE");
        }
    }

    @Test void missingParentDirectoriesWaitWithinReadRootAndContinueOnTheSameTask() throws Exception {
        Files.createDirectories(remoteRoot.resolve("allowed"));
        try (ProtocolServers server = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.NORMAL)) {
            String source = source(server, EndpointRevision.Protocol.FTP, "FILE", "allowed/future/batch/a.bin");
            String endpoint = pullSettings.getSources().get(source).getEndpointId();
            EndpointForm restricted = server.form(EndpointRevision.Protocol.FTP);
            restricted.readRoot = "/allowed"; restricted.readTestFile = null;
            restricted.revision = 1; endpoints.save(endpoint, restricted);
            pullSettings.getSources().get(source).setSourcePath("future/batch/a.bin");
            String task = accept(source); runOnce(task, pulls);
            assertThat(state(task)).isEqualTo("WAITING_SOURCE");
            assertThat(count("pull_transfer", "owner_task_id", task)).isZero();
            Files.createDirectories(remoteRoot.resolve("allowed/future/batch"));
            Files.writeString(remoteRoot.resolve("allowed/future/batch/a.bin"), "ready later");
            runOnce(task, pulls);
            assertThat(state(task)).isEqualTo("WAITING_ACCEPTANCE");
            assertThat(Files.readString(pending(transferId(task)).resolve("a.bin"))).isEqualTo("ready later");
        }
    }

    @Test void badHashNeverPublishesAndFinalFailureNoticeHasNoDeliveryLocation() throws Exception {
        Path unit = remoteRoot.resolve("bad"); Files.createDirectories(unit); Files.writeString(unit.resolve("a.bin"), "bad-data");
        manifest(unit, Map.of("a.bin", hash("gooddata")), "bad-v1");
        try (ProtocolServers server = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.SFTP, ProtocolServers.Mode.NORMAL)) {
            String source = source(server, EndpointRevision.Protocol.SFTP, "PACKAGE_DIR", "bad");
            var cfg = pullSettings.getSources().get(source); cfg.setValidation("HASH"); cfg.setManifestName("_manifest.json");
            String task = accept(source); runOnce(task, pulls); String id = transferId(task);
            assertThat(state(task)).isEqualTo("FAILED");
            assertThat(tasks.get("pull", task).acceptanceStatus).isEqualTo("NOT_STARTED");
            assertThat(Files.exists(pending(id))).isFalse();
            JsonNode notice = notice(id);
            assertThat(notice.path("errorType").asText()).isEqualTo("HASH_MISMATCH");
            assertThat(notice.has("dataLocation")).isFalse(); assertThat(notice.has("validationLevel")).isFalse();
            assertThat(tasks.get("pull", task).downloadedBytes).isEqualTo(8L);
            assertThat(tasks.get("pull", task).verifiedBytes).isZero();
            assertThatThrownBy(() -> pulls.confirm("pull", receipt(id, "ACCEPTED"))).isInstanceOf(ResponseStatusException.class);
            String retry = accept(source); runOnce(retry, pulls);
            assertThat(transferId(retry)).isEqualTo(id);
            assertThat(db.queryForObject("SELECT attempts FROM pull_transfer WHERE id=?", Integer.class, id)).isEqualTo(1);
        }
    }

    @ParameterizedTest @EnumSource(EndpointRevision.Protocol.class)
    void sourceChangeDuringDownloadRestartsCandidateWithoutMixedPublication(EndpointRevision.Protocol protocol) throws Exception {
        Files.writeString(remoteRoot.resolve("moving.bin"), "original");
        try (ProtocolServers server = new ProtocolServers(remoteRoot, protocol, ProtocolServers.Mode.NORMAL)) {
            String source = source(server, protocol, "FILE", "moving.bin"); String task = accept(source);
            AtomicBoolean changed = new AtomicBoolean();
            RemoteFileClientFactory changing = mock(RemoteFileClientFactory.class);
            when(changing.connect(any())).thenAnswer(invocation -> {
                RemoteFileClient actual = clients.connect(invocation.getArgument(0));
                RemoteFileClient remote = mock(RemoteFileClient.class, org.mockito.AdditionalAnswers.delegatesTo(actual));
                doAnswer(read -> {
                    actual.read(read.getArgument(0), read.getArgument(1));
                    if (changed.compareAndSet(false, true)) Files.writeString(remoteRoot.resolve("moving.bin"), "new changed contents");
                    return null;
                }).when(remote).read(anyString(), any());
                return remote;
            });
            PullProcessor changingPull = new PullProcessor(store, taskDb, json, revisions, changing, transferSettings, manager, clock);
            runOnce(task, changingPull);
            String old = db.queryForObject("SELECT id FROM pull_transfer WHERE owner_task_id=?", String.class, task);
            assertThat(state(task)).isEqualTo("WAITING_SOURCE");
            assertThat(Files.exists(pending(old))).isFalse();
            assertThat(db.queryForObject("SELECT status FROM pull_transfer WHERE id=?", String.class, old)).isEqualTo("SOURCE_CHANGED");
            runOnce(task, pulls); String current = transferId(task);
            assertThat(current).isNotEqualTo(old);
            assertThat(Files.readString(pending(current).resolve("moving.bin"))).isEqualTo("new changed contents");
        }
    }

    @Test void concurrentApiTasksReuseOneDeliveryAndDownload() throws Exception {
        try (ProtocolServers server = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.NORMAL)) {
            String source = source(server, EndpointRevision.Protocol.FTP, "FILE", "sample.bin");
            String first = accept(source), second = accept(source);
            AtomicInteger reads = new AtomicInteger();
            RemoteFileClientFactory counting = mock(RemoteFileClientFactory.class);
            when(counting.connect(any())).thenAnswer(invocation -> {
                RemoteFileClient actual = clients.connect(invocation.getArgument(0));
                RemoteFileClient remote = mock(RemoteFileClient.class, org.mockito.AdditionalAnswers.delegatesTo(actual));
                doAnswer(read -> { reads.incrementAndGet(); actual.read(read.getArgument(0), read.getArgument(1)); return null; }).when(remote).read(anyString(), any());
                return remote;
            });
            PullProcessor processor = new PullProcessor(store, taskDb, json, revisions, counting, transferSettings, manager, clock);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<?> a = pool.submit(() -> uncheckedRun(first, processor)), b = pool.submit(() -> uncheckedRun(second, processor));
                a.get(20, TimeUnit.SECONDS); b.get(20, TimeUnit.SECONDS);
            } finally { pool.shutdownNow(); }
            runOnce(first, pulls); runOnce(second, pulls);
            assertThat(transferId(first)).isEqualTo(transferId(second));
            assertThat(reads.get()).isEqualTo(1);
            assertThat(tasks.get("pull", first).notifications).hasSize(1);
            assertThat(tasks.get("pull", second).notifications).hasSize(1);
            pulls.confirm("pull", receipt(transferId(first), "ACCEPTED"));
            assertThat(state(first)).isEqualTo("SUCCEEDED"); assertThat(state(second)).isEqualTo("SUCCEEDED");
        }
    }

    @Test void changedObservationCanRefreezeTheSameManifestVersionWithoutReusingInvalidatedRound() throws Exception {
        Files.writeString(remoteRoot.resolve("changing.bin"), "fixed content");
        Files.writeString(remoteRoot.resolve("changing_manifest.json"), "{\"version\":\"1\",\"files\":{\"changing.bin\":\"" + hash("fixed content") + "\"}}");
        Files.createFile(remoteRoot.resolve("changing_manifest.json.ok"));
        try (ProtocolServers server = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.NORMAL)) {
            String source = source(server, EndpointRevision.Protocol.FTP, "FILE", "/");
            var config = pullSettings.getSources().get(source); config.setValidation("HASH"); config.setManifestName("_manifest.json");
            String task = accept(source); AtomicBoolean changed = new AtomicBoolean();
            RemoteFileClientFactory changing = mock(RemoteFileClientFactory.class);
            when(changing.connect(any())).thenAnswer(invocation -> {
                RemoteFileClient actual = clients.connect(invocation.getArgument(0));
                RemoteFileClient remote = mock(RemoteFileClient.class, org.mockito.AdditionalAnswers.delegatesTo(actual));
                doAnswer(read -> {
                    actual.read(read.getArgument(0), read.getArgument(1));
                    if ("/changing.bin".equals(read.getArgument(0)) && changed.compareAndSet(false, true))
                        Files.setLastModifiedTime(remoteRoot.resolve("changing.bin"), java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 5000));
                    return null;
                }).when(remote).read(anyString(), any());
                return remote;
            });
            runOnce(task, new PullProcessor(store, taskDb, json, revisions, changing, transferSettings, manager, clock));
            String old = db.queryForObject("SELECT id FROM pull_transfer WHERE owner_task_id=?", String.class, task);
            assertThat(db.queryForObject("SELECT status FROM pull_transfer WHERE id=?", String.class, old)).isEqualTo("SOURCE_CHANGED");
            runOnce(task, pulls); String current = transferId(task);
            assertThat(current).isNotEqualTo(old);
            assertThat(db.queryForObject("SELECT source_version FROM pull_transfer WHERE id=?", String.class, current))
                    .isEqualTo(db.queryForObject("SELECT source_version FROM pull_transfer WHERE id=?", String.class, old));
            assertThat(state(task)).isEqualTo("WAITING_ACCEPTANCE");
        }
    }

    @Test void differentConsumersAndTargetsHaveIndependentDeliveries() throws Exception {
        try (ProtocolServers server = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.NORMAL)) {
            String source = source(server, EndpointRevision.Protocol.FTP, "FILE", "sample.bin");
            String first = accept(source); runOnce(first, pulls);
            pullSettings.getSources().get(source).setRecipientId("other");
            String second = accept(source); runOnce(second, pulls);
            assertThat(transferId(second)).isNotEqualTo(transferId(first));
            Files.createDirectories(DELIVERY.resolve("alternate"));
            pullSettings.getSources().get(source).setLocalRoot(DELIVERY.resolve("alternate").toString());
            try {
                String third = accept(source); runOnce(third, pulls);
                assertThat(transferId(third)).isNotIn(transferId(first), transferId(second));
                assertThat(Files.exists(DELIVERY.resolve("alternate/pending/" + transferId(third) + "/sample.bin"))).isTrue();
            } finally { pullSettings.getSources().get(source).setLocalRoot(DELIVERY.toString()); }
        }
    }

    @ParameterizedTest @EnumSource(EndpointRevision.Protocol.class)
    void lostNotificationAckDoesNotBlockEarlyReceiptOrRedownload(EndpointRevision.Protocol protocol) throws Exception {
        try (ProtocolServers server = new ProtocolServers(remoteRoot, protocol, ProtocolServers.Mode.NORMAL)) {
            String source = source(server, protocol, "FILE", "sample.bin");
            String external = "lost-" + UUID.randomUUID(); lostAcks.add(external);
            String task = accept(source, external); runOnce(task, pulls); String id = transferId(task);
            await(() -> { dispatch(); return "RETRY_WAIT".equals(db.queryForObject("SELECT status FROM transfer_notification WHERE transfer_id=?", String.class, id)); });
            assertThat(state(task)).isEqualTo("WAITING_ACCEPTANCE");
            pulls.confirm("pull", receipt(id, "ACCEPTED"));
            assertThat(state(task)).isEqualTo("SUCCEEDED");
            assertThat(pulls.confirm("pull", receipt(id, "ACCEPTED")).get("outcome")).isEqualTo("DUPLICATE");
            lostAcks.remove(external);
            db.update("UPDATE transfer_notification SET next_attempt_at=now() WHERE transfer_id=?", id);
            await(() -> { dispatch(); return "ACKED".equals(db.queryForObject("SELECT status FROM transfer_notification WHERE transfer_id=?", String.class, id)); });
            assertThat(db.queryForObject("SELECT attempts FROM pull_transfer WHERE id=?", Integer.class, id)).isEqualTo(1);
        }
    }

    @ParameterizedTest @EnumSource(EndpointRevision.Protocol.class)
    void receiptsEnforceRecipientVersionPublishedStateAndTerminalConflictHistory(EndpointRevision.Protocol protocol) throws Exception {
        try (ProtocolServers server = new ProtocolServers(remoteRoot, protocol, ProtocolServers.Mode.NORMAL)) {
            String source = source(server, protocol, "FILE", "sample.bin");
            String task = accept(source); runOnce(task, pulls); String id = transferId(task);
            mvc.perform(post("/api/sharing/pull/confirmations").header("X-Caller-Id", "other")
                    .contentType("application/json").content(receipt(id, "ACCEPTED").toString())).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("RECIPIENT_FORBIDDEN"));
            mvc.perform(post("/api/sharing/pull/confirmations").contentType("application/json").content(receipt(id, "ACCEPTED").toString()))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("CALLER_REQUIRED"));
            ObjectNode wrongVersion = receipt(id, "ACCEPTED").put("sourceVersion", "wrong");
            assertConflict(() -> pulls.confirm("pull", wrongVersion));
            mvc.perform(post("/api/sharing/pull/confirmations").header("X-Caller-Id", "pull")
                    .contentType("application/json").content(receipt(id, "ACCEPTED").toString())).andExpect(status().isOk());
            ObjectNode rejected = receipt(id, "REJECTED").put("reason", "bad quality").put("category", "SOURCE_QUALITY");
            assertConflict(() -> pulls.confirm("pull", rejected));
            assertThat(state(task)).isEqualTo("SUCCEEDED");
            assertThat(db.queryForObject("SELECT count(*) FROM pull_receipt WHERE transfer_id=? AND outcome='CONFLICT'", Integer.class, id)).isEqualTo(2);
        }
    }

    @ParameterizedTest @EnumSource(EndpointRevision.Protocol.class)
    void redeliveryProtectsOldRoundAndIndependentSourceVersions(EndpointRevision.Protocol protocol) throws Exception {
        Files.writeString(remoteRoot.resolve("round.bin"), "version one");
        try (ProtocolServers server = new ProtocolServers(remoteRoot, protocol, ProtocolServers.Mode.NORMAL)) {
            String source = source(server, protocol, "FILE", "round.bin");
            String first = accept(source); runOnce(first, pulls); String old = transferId(first);
            String next = pulls.redeliver(old, "operator repaired local storage");
            assertThat(next).isNotEqualTo(old);
            assertThat(pulls.confirm("pull", receipt(old, "ACCEPTED")).get("outcome")).isEqualTo("HISTORICAL");
            assertThat(db.queryForObject("SELECT acceptance_status FROM pull_transfer WHERE id=?", String.class, next)).isEqualTo("NOT_STARTED");
            assertConflict(() -> pulls.confirm("pull", receipt(next, "ACCEPTED")));
            runOnce(first, pulls);
            assertThat(Files.exists(pending(old))).isTrue(); assertThat(Files.exists(pending(next))).isTrue();
            Files.writeString(remoteRoot.resolve("round.bin"), "version two is different");
            String second = accept(source); runOnce(second, pulls); String other = transferId(second);
            assertThat(other).isNotEqualTo(next);
            pulls.confirm("pull", receipt(next, "ACCEPTED")); pulls.confirm("pull", receipt(other, "ACCEPTED"));
            assertThat(state(first)).isEqualTo("SUCCEEDED"); assertThat(state(second)).isEqualTo("SUCCEEDED");
            assertThat(count("pull_task_transfer", "task_id", first)).isEqualTo(2);
        }
    }

    @Test void multiUnitTaskWaitsForEveryReceiptAndRejectsBadBusinessDataWithoutDownloadLoop() throws Exception {
        Files.createDirectories(remoteRoot.resolve("range"));
        Files.writeString(remoteRoot.resolve("range/a.bin"), "first"); Files.writeString(remoteRoot.resolve("range/b.bin"), "second");
        try (ProtocolServers server = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.SFTP, ProtocolServers.Mode.NORMAL)) {
            String source = source(server, EndpointRevision.Protocol.SFTP, "FILE", "range"); pullSettings.getSources().get(source).setScanDepth(1);
            String task = accept(source); runOnce(task, pulls);
            var units = tasks.get("pull", task).deliveries;
            assertThat(units).hasSize(2);
            String first = (String) units.get(0).get("transfer_id"), second = (String) units.get(1).get("transfer_id");
            for (String delivery : List.of(first, second)) {
                assertThat(pending(delivery).resolve(tasks.get("pull", task).taskId + ".ok")).isEmptyFile();
                assertThat(Files.readString(pending(delivery).resolve("_manifest.xml"))).contains("transferId=\"" + delivery + "\"");
            }
            pulls.confirm("pull", receipt(first, "ACCEPTED"));
            assertThat(state(task)).isEqualTo("WAITING_ACCEPTANCE");
            db.update("UPDATE pull_transfer SET published_at=now()-interval '2 days' WHERE id=?", second);
            runOnce(task, pulls);
            assertThat(db.queryForObject("SELECT acceptance_reminded_at IS NOT NULL FROM pull_transfer WHERE id=?", Boolean.class, second)).isTrue();
            assertThat(state(task)).isEqualTo("WAITING_ACCEPTANCE");
            pulls.confirm("pull", receipt(second, "REJECTED").put("reason", "business quality rejected").put("category", "SOURCE_QUALITY"));
            assertThat(state(task)).isEqualTo("FAILED");
            String again = accept(source); runOnce(again, pulls);
            assertThat(state(again)).isEqualTo("FAILED");
            assertThat(db.queryForObject("SELECT sum(attempts) FROM pull_transfer WHERE id IN (?,?)", Integer.class, first, second)).isEqualTo(2);
        }
    }

    @ParameterizedTest @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void rootControlNameCollisionLeavesSourceIntact(boolean directory) throws Exception {
        Path unit = Files.createDirectories(remoteRoot.resolve("control-collision"));
        Path conflicting = unit.resolve(directory ? "_MANIFEST.XML" : "ORDER.OK");
        if (directory) Files.createDirectory(conflicting);
        else Files.writeString(conflicting, "source file");
        Files.writeString(unit.resolve("sample.bin"), "business data");
        try (ProtocolServers server = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.NORMAL)) {
            String source = source(server, EndpointRevision.Protocol.FTP, "PACKAGE_DIR", "control-collision");
            String task = accept(source, directory ? "order-directory" : "order");
            runOnce(task, pulls);
            String id = transferId(task);
            assertThat(state(task)).isEqualTo("FAILED");
            assertThat(notice(id).path("errorType").asText()).isEqualTo("PUBLICATION_CONTROL_NAME_CONFLICT");
            assertThat(pending(id)).doesNotExist();
            assertThat(conflicting).exists();
        }
    }

    @Test void waitingUnitDoesNotBlockReadySiblingAndEmptyScanHasNoFakeDelivery() throws Exception {
        Files.createDirectories(remoteRoot.resolve("range"));
        Files.writeString(remoteRoot.resolve("range/a.bin"), "first"); Files.writeString(remoteRoot.resolve("range/b.bin"), "");
        Files.createDirectories(remoteRoot.resolve("empty"));
        try (ProtocolServers server = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.NORMAL)) {
            String source = source(server, EndpointRevision.Protocol.FTP, "FILE", "range"); pullSettings.getSources().get(source).setScanDepth(1);
            String task = accept(source); runOnce(task, pulls);
            assertThat(state(task)).isEqualTo("WAITING_SOURCE");
            assertThat(count("pull_transfer", "owner_task_id", task)).isEqualTo(1);
            String emptySource = source(server, EndpointRevision.Protocol.FTP, "FILE", "empty"); pullSettings.getSources().get(emptySource).setScanDepth(1);
            String empty = accept(emptySource); runOnce(empty, pulls);
            assertThat(state(empty)).isEqualTo("NO_NEW_DATA");
            assertThat(count("pull_transfer", "owner_task_id", empty)).isZero();
            assertThat(count("transfer_notification", "task_id", empty)).isZero();
        }
    }

    @ParameterizedTest @org.junit.jupiter.params.provider.CsvSource({"false,false", "true,false", "false,true", "true,true"})
    void publicationRecoversThroughHashCutoverWithoutReadingRemoteAgain(boolean manualRecheck, boolean legacy) throws Exception {
        try (ProtocolServers server = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.NORMAL)) {
            String source = source(server, EndpointRevision.Protocol.FTP, "FILE", "sample.bin"); String task = accept(source);
            db.execute("CREATE FUNCTION fail_pull_notice() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.task_id='" + task
                    + "' THEN RAISE EXCEPTION 'injected outbox failure'; END IF; RETURN NEW; END $$");
            db.execute("CREATE TRIGGER fail_pull_notice BEFORE INSERT ON transfer_notification FOR EACH ROW EXECUTE PROCEDURE fail_pull_notice()");
            try { runOnce(task, pulls); }
            finally { db.execute("DROP TRIGGER fail_pull_notice ON transfer_notification"); db.execute("DROP FUNCTION fail_pull_notice()"); }
            String id = transferId(task);
            assertThat(db.queryForObject("SELECT status FROM pull_transfer WHERE id=?", String.class, id)).isEqualTo("PUBLISHING");
            String marker = tasks.get("pull", task).taskId + ".ok";
            Path manifest = pending(id).resolve("_manifest.xml");
            assertThat(pending(id).resolve(marker)).isEmptyFile();
            if (legacy) {
                Files.delete(pending(id).resolve(marker));
                Files.delete(manifest);
                marker = ".sharing-complete";
                String observation = db.queryForObject("SELECT observation FROM pull_transfer WHERE id=?", String.class, id);
                Files.writeString(pending(id).resolve(marker),
                        id + "\n" + hash(json.readTree(observation).toString()) + "\n");
            }
            assertThat(count("transfer_notification", "task_id", task)).isZero();
            db.update("UPDATE transfer_task SET pull_config=jsonb_set(cast(pull_config AS jsonb),'{validation}','\"HASH\"')::text WHERE id=?", task);
            db.update("UPDATE pull_transfer SET config=jsonb_set(cast(config AS jsonb),'{validation}','\"HASH\"')::text WHERE id=?", id);
            RemoteFileClientFactory counting = mock(RemoteFileClientFactory.class);
            when(counting.connect(any())).thenThrow(new java.io.IOException("OFFLINE"));
            PullProcessor recovery = new PullProcessor(store, taskDb, json, revisions, counting, transferSettings, manager, clock);
            if (manualRecheck) db.update("UPDATE transfer_task SET read_only_recheck=true WHERE id=?", task);
            else db.update("UPDATE pull_transfer SET next_run_at=now() WHERE id=?", id);
            if (manualRecheck && !legacy) {
                Path held = Files.move(manifest, DELIVERY.resolve(id + "-manifest.xml"));
                runOnce(task, recovery);
                assertThat(count("transfer_notification", "task_id", task)).isZero();
                assertThat(manifest).doesNotExist();
                Files.move(held, manifest);
                db.update("UPDATE transfer_task SET read_only_recheck=true WHERE id=?", task);
            }
            runOnce(task, recovery);
            assertThat(state(task)).isEqualTo("WAITING_ACCEPTANCE"); assertThat(notice(id).path("dataLocation").asText()).contains(id);
            assertThat(notice(id).path("completionMarker").asText()).isEqualTo(marker);
            assertThat(db.queryForObject("SELECT count(*) FROM transfer_notification WHERE transfer_id=?", Integer.class, id)).isEqualTo(1);
            verifyNoInteractions(counting);
        }
    }

    @Test void networkRetriesKeepTransferIdAndStopAfterFourAttempts() throws Exception {
        try (ProtocolServers server = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.NORMAL)) {
            String source = source(server, EndpointRevision.Protocol.FTP, "FILE", "sample.bin"); String task = accept(source);
            AtomicInteger reads = new AtomicInteger(); RemoteFileClientFactory failing = mock(RemoteFileClientFactory.class);
            when(failing.connect(any())).thenAnswer(invocation -> {
                RemoteFileClient actual = clients.connect(invocation.getArgument(0));
                RemoteFileClient remote = mock(RemoteFileClient.class, org.mockito.AdditionalAnswers.delegatesTo(actual));
                doAnswer(read -> { reads.incrementAndGet(); throw new java.io.IOException("NETWORK_INTERRUPTED"); }).when(remote).read(anyString(), any());
                return remote;
            });
            PullProcessor processor = new PullProcessor(store, taskDb, json, revisions, failing, transferSettings, manager, clock);
            String id = null;
            for (int i = 0; i < 4; i++) {
                runOnce(task, processor); String current = transferId(task);
                if (id == null) id = current; else assertThat(current).isEqualTo(id);
                db.update("UPDATE pull_transfer SET next_run_at=now() WHERE id=?", id);
            }
            assertThat(state(task)).isEqualTo("FAILED"); assertThat(reads.get()).isEqualTo(4);
            assertThat(notice(id).has("dataLocation")).isFalse();
        }
    }

    @Test void incompleteUnexposedCopyCanRecoverButPublishedContentsCannotBeOverwritten() throws Exception {
        try (ProtocolServers server = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.NORMAL)) {
            String source = source(server, EndpointRevision.Protocol.FTP, "FILE", "sample.bin"); String task = accept(source);
            runOnce(task, pulls); String id = transferId(task);
            Path temporary = DELIVERY.resolve("tmp/" + id); Files.createDirectories(temporary);
            Files.copy(pending(id).resolve("sample.bin"), temporary.resolve("sample.bin"));
            String marker = tasks.get("pull", task).taskId + ".ok";
            Files.delete(pending(id).resolve(marker));
            Path manifest = pending(id).resolve("_manifest.xml");
            String expected = Files.readString(manifest);
            Files.delete(manifest);
            Files.writeString(pending(id).resolve(".sharing-manifest-" + id), expected.substring(0, 20));
            Files.writeString(pending(id).resolve("sample.bin"), "partial copy");
            db.update("DELETE FROM transfer_notification WHERE transfer_id=?", id);
            db.update("UPDATE pull_transfer SET status='PUBLISHING',acceptance_status='NOT_STARTED',published_at=NULL,data_location=NULL WHERE id=?", id);
            runOnce(task, pulls);
            assertThat(state(task)).isEqualTo("WAITING_ACCEPTANCE");
            assertThat(Files.readAllBytes(pending(id).resolve("sample.bin"))).isEqualTo(Files.readAllBytes(remoteRoot.resolve("sample.bin")));
            assertThat(pending(id).resolve(marker)).isEmptyFile();
            assertThat(Files.readString(manifest)).isEqualTo(expected);
            Files.writeString(pending(id).resolve("sample.bin"), "published data tampered");
            db.update("DELETE FROM transfer_notification WHERE transfer_id=?", id);
            db.update("UPDATE pull_transfer SET status='PUBLISHING',acceptance_status='NOT_STARTED',published_at=NULL,data_location=NULL WHERE id=?", id);
            runOnce(task, pulls);
            assertThat(db.queryForObject("SELECT status FROM pull_transfer WHERE id=?", String.class, id)).isEqualTo("PUBLISHING");
            assertThat(Files.readString(pending(id).resolve("sample.bin"))).isEqualTo("published data tampered");
            assertThat(count("transfer_notification", "task_id", task)).isZero();
        }
    }

    @Test void partialScanDoesNotAdvanceCandidateStability() throws Exception {
        Path unit = remoteRoot.resolve("partial"); Files.createDirectories(unit.resolve("nested"));
        Files.writeString(unit.resolve("a.bin"), "payload"); Files.writeString(unit.resolve("nested/b.bin"), "payload");
        try (ProtocolServers server = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.NORMAL)) {
            String source = source(server, EndpointRevision.Protocol.FTP, "PACKAGE_DIR", "partial");
            pullSettings.getSources().get(source).setStableObservations(3); String task = accept(source); runOnce(task, pulls);
            ageCandidate(source);
            RemoteFileClientFactory failing = mock(RemoteFileClientFactory.class);
            when(failing.connect(any())).thenAnswer(invocation -> {
                RemoteFileClient actual = clients.connect(invocation.getArgument(0));
                RemoteFileClient remote = mock(RemoteFileClient.class, org.mockito.AdditionalAnswers.delegatesTo(actual));
                doThrow(new java.io.IOException("INCOMPLETE_SCAN")).when(remote).list("/partial/nested"); return remote;
            });
            runOnce(task, new PullProcessor(store, taskDb, json, revisions, failing, transferSettings, manager, clock));
            assertThat(db.queryForObject("SELECT stable_count FROM pull_candidate WHERE source_id=?", Integer.class, source)).isEqualTo(1);
            runOnce(task, pulls);
            assertThat(db.queryForObject("SELECT stable_count FROM pull_candidate WHERE source_id=?", Integer.class, source)).isEqualTo(2);
            assertThat(count("pull_transfer", "owner_task_id", task)).isZero();
        }
    }

    @Test void configSnapshotsAndIntakeSwitchPreserveExistingQueryAndConfirmation() throws Exception {
        try (ProtocolServers server = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.NORMAL)) {
            String source = source(server, EndpointRevision.Protocol.FTP, "FILE", "sample.bin");
            String external = UUID.randomUUID().toString(), task = accept(source, external);
            pullSettings.getSources().get(source).setAccessBase("C:/not-business-accessible");
            assertThat(accept(source, external)).isEqualTo(task);
            assertThatThrownBy(() -> accept(source)).isInstanceOf(ResponseStatusException.class).satisfies(e -> assertThat(((ResponseStatusException) e).getReason()).isEqualTo("INVALID_PULL_CONFIG"));
            runOnce(task, pulls); String id = transferId(task);
            assertThat(notice(id).path("dataLocation").asText()).startsWith("https://business.example/");
            pullSettings.setIntakeEnabled(false);
            try {
                assertThatThrownBy(() -> accept(source)).isInstanceOf(ResponseStatusException.class).satisfies(e -> assertThat(((ResponseStatusException) e).getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
                assertThat(tasks.get("pull", task).deliveries).hasSize(1);
                pulls.confirm("pull", receipt(id, "ACCEPTED")); assertThat(state(task)).isEqualTo("SUCCEEDED");
            } finally { pullSettings.setIntakeEnabled(true); }
        }
    }

    private String source(ProtocolServers server, EndpointRevision.Protocol protocol, String type, String path) {
        EndpointForm form = server.form(protocol);
        form.concurrency = 2;
        String endpoint = endpoints.save(null, form);
        db.update("UPDATE transfer_caller SET endpoint_ids=array_append(endpoint_ids,?) WHERE id='pull'", endpoint);
        db.update("UPDATE transfer_caller SET endpoint_ids=array_append(endpoint_ids,?) WHERE id='other'", endpoint);
        return sourceOn(endpoint, type, path);
    }
    private String sourceOn(String endpoint, String type, String path) {
        String id = "source-" + UUID.randomUUID(); PullSettings.Source source = new PullSettings.Source();
        source.setEndpointId(endpoint); source.setSourcePath(path); source.setLocalRoot(DELIVERY.toString());
        source.setUnitType(type); source.setRecipientId("pull"); source.setCallerIds(Set.of("pull"));
        source.setAccessBase("https://business.example/data"); source.setStableObservations(1); source.setObservationSeconds(3600);
        pullSettings.getSources().put(id, source); return id;
    }
    private PullSettings.Source configured(String source) { return pullSettings.getSources().get(source); }
    private String listener(String source, int period, String mode) {
        return listeners.save(null, 0, source, source, configured(source).getSourcePath(), period, mode, false);
    }
    private ObjectNode listenerJson(String listener, String endpoint, String path) {
        var request = json.createObjectNode().put("taskId", UUID.randomUUID().toString()).put("direction", "PULL")
                .put("endpointId", endpoint).put("listenerId", listener);
        if (path != null) request.put("sourcePath", path);
        return request;
    }
    private String listenerRequest(String listener, String endpoint, String path) {
        var request = listenerJson(listener, endpoint, path);
        return tasks.accept("pull", request, request.toString(), "JSON").taskRecordId;
    }
    private void pollListeners() {
        scanner.dispatch();
    }
    private Map<String, Object> latest(String listener) {
        return db.queryForList("SELECT * FROM pull_listener_run WHERE listener_id=? ORDER BY started_at DESC,id DESC LIMIT 1", listener)
                .stream().findFirst().orElseGet(Map::of);
    }
    private Map<String, Object> manualScan(String listener) throws Exception {
        Object previous = latest(listener).getOrDefault("id", "");
        clock.time.updateAndGet(time -> time.plusMillis(5));
        listeners.manual(listener);
        pollListeners();
        await(() -> {
            var row = latest(listener);
            if (row.isEmpty() || previous.equals(row.get("id"))) { pollListeners(); return false; }
            return !"SCANNING".equals(row.get("status"));
        });
        return latest(listener);
    }
    private List<String> listenerTasks(String listener) {
        return db.queryForList("SELECT task_id FROM pull_listener_run_task WHERE run_id=?", String.class, latest(listener).get("id"));
    }
    private int runCount(String listener) { return count("pull_listener_run", "listener_id", listener); }
    private int stability(String source, String path) {
        return db.queryForObject("SELECT stable_count FROM pull_candidate WHERE source_id=? AND source_path=?", Integer.class, source, path);
    }
    private String accept(String source) { return accept(source, UUID.randomUUID().toString()); }
    private final Map<String, String> apiListeners = new HashMap<>();
    private String accept(String source, String external) {
        var cfg = pullSettings.getSources().get(source);
        if (cfg.getMinimumObservationSeconds() == null) cfg.setMinimumObservationSeconds(0);
        boolean replay = count("transfer_task", "external_task_id", external) > 0;
        String listener = apiListeners.computeIfAbsent(source, id -> listener(id, 30, "IMPORT_EXISTING"));
        if (!replay && pullSettings.isIntakeEnabled()) {
            int version = ((Number) listeners.form(listener).get("edit_version")).intValue();
            listeners.save(listener, version, source, source, cfg.getSourcePath(), 30, "IMPORT_EXISTING", true);
        }
        ObjectNode request = json.createObjectNode().put("taskId", external).put("direction", "PULL").put("endpointId", cfg.getEndpointId())
                .put("listenerId", listener).put("sourcePath", cfg.getSourcePath());
        return tasks.accept("pull", request, request.toString(), "JSON").taskRecordId;
    }
    private void runOnce(String task, PullProcessor processor) throws Exception {
        runOnce(task, processor, "pull");
    }
    private void runOnce(String task, PullProcessor processor, String caller) throws Exception {
        db.update("UPDATE transfer_task SET next_run_at=now() WHERE id=?", task);
        String claim = UUID.randomUUID().toString();
        if (taskDb.claimTask(task, claim) != 1) {
            await(() -> !"RUNNING".equals(state(task))); return;
        }
        processor.process(tasks.get(caller, task)); processor.finish(task, claim);
    }
    private void uncheckedRun(String task, PullProcessor processor) { try { runOnce(task, processor); } catch (Exception e) { throw new RuntimeException(e); } }
    private void dispatch() {
        notifications.poll();
    }
    private void awaitPublished(String task) throws Exception {
        worker.poll();
        await(() -> "WAITING_ACCEPTANCE".equals(state(task)));
    }
    private String state(String task) { return db.queryForObject("SELECT status FROM transfer_task WHERE id=?", String.class, task); }
    private String transferId(String task) { return db.queryForObject("SELECT transfer_id FROM pull_task_unit WHERE task_id=?", String.class, task); }
    private int count(String table, String field, String id) { return db.queryForObject("SELECT count(*) FROM " + table + " WHERE " + field + "=?", Integer.class, id); }
    private Path pending(String id) { return DELIVERY.resolve("pending/" + id); }
    private ObjectNode receipt(String id, String result) {
        return json.createObjectNode().put("transferId", id).put("sourceVersion", db.queryForObject("SELECT source_version FROM pull_transfer WHERE id=?", String.class, id)).put("result", result);
    }
    private JsonNode notice(String id) throws Exception { return json.readTree(db.queryForObject("SELECT payload FROM transfer_notification WHERE transfer_id=?", String.class, id)); }
    private void ageCandidate(String source) { db.update("UPDATE pull_candidate SET observed_at=now()-interval '2 hours' WHERE source_id=?", source); }
    private void manifest(Path unit, Map<String, String> files, String version) throws Exception {
        Files.writeString(unit.resolve("_manifest.json"), json.createObjectNode().put("version", version).set("files", json.valueToTree(files)).toString());
        Files.createFile(unit.resolve("_manifest.json.ok"));
    }
    private static String hash(String value) throws Exception {
        byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        StringBuilder result = new StringBuilder(); for (byte b : digest) result.append(String.format("%02x", b & 255)); return result.toString();
    }
    private static void assertConflict(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOf(ResponseStatusException.class).satisfies(e -> assertThat(((ResponseStatusException) e).getStatus()).isEqualTo(HttpStatus.CONFLICT));
    }
    private static void await(java.util.function.BooleanSupplier condition) throws Exception { StreamingFtpServer.await(condition, Duration.ofSeconds(20)); }
    @AfterAll static void cleanup(@Autowired org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor scheduler) throws Exception {
        scheduler.destroy();
        if (receiver != null) receiver.stop(0);
        if (!SCHEMA.matches("pull_it_[a-f0-9]{32}")) throw new IllegalStateException("Unsafe schema cleanup");
        try (var connection = DriverManager.getConnection(URL, USER, PASSWORD); var statement = connection.createStatement()) { statement.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE"); }
        try (var paths = Files.walk(DELIVERY)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> { try { Files.delete(path); } catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); } });
        }
    }
}
