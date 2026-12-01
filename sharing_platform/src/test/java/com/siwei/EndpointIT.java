package com.siwei;

import java.nio.file.*;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.*;
import com.siwei.endpoint.*;
import com.siwei.web.EndpointCsrfFilter;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.*;
import static org.hamcrest.Matchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@AutoConfigureMockMvc
@DirtiesContext
class EndpointIT {
    private static final String URL = TestDatabase.requireUrl(System.getenv());
    private static final String USER = TestDatabase.require(System.getenv(), "TEST_DB_USERNAME");
    private static final String PASSWORD = TestDatabase.require(System.getenv(), "TEST_DB_PASSWORD");
    private static final String SCHEMA = "endpoint_it_" + UUID.randomUUID().toString().replace("-", "");
    @DynamicPropertySource static void database(DynamicPropertyRegistry p) {
        TestCredentialKeys.register(p);
        p.add("spring.datasource.url", () -> URL); p.add("spring.datasource.username", () -> USER);
        p.add("spring.datasource.password", () -> PASSWORD); p.add("spring.datasource.hikari.schema", () -> SCHEMA);
        p.add("spring.flyway.default-schema", () -> SCHEMA);
    }
    @Autowired EndpointService service;
    @Autowired EndpointSettings endpointSettings;
    @Autowired EndpointRepository endpoints;
    @Autowired EndpointRevisionRepository revisions;
    @Autowired EndpointProbeRepository probes;
    @Autowired CredentialCipher cipher;
    @Autowired ProbeRunner runner;
    @Autowired ProbeStore store;
    @Autowired MockMvc mvc;
    @org.springframework.boot.web.server.LocalServerPort int port;
    @TempDir Path root;

    @ParameterizedTest @EnumSource(EndpointRevision.Protocol.class)
    void realProtocolProbeVerifiesAllStagesAndCleansItsOwnFiles(EndpointRevision.Protocol protocol) throws Exception {
        try (ProtocolServers server = new ProtocolServers(root, protocol, ProtocolServers.Mode.NORMAL)) {
            String id = service.save(null, server.form(protocol));
            EndpointProbe p = finish(runner.start(id, 1));
            assertThat(p.status).as(p.details).isEqualTo("COMPLETED");
            assertThat(p.canRead).as(p.details).isTrue(); assertThat(p.canWrite).as(p.details).isTrue();
            assertThat(p.verified).as(p.details).isTrue(); assertThat(p.canRename).as(p.details).isTrue();
            assertThat(p.isStrictPush()).as(p.details).isTrue(); assertThat(p.capacity).matches("UNKNOWN|BYTES:[0-9]+");
            assertThat(p.residuals).isEmpty();
            String html = mvc.perform(get("/config/endpoints")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            assertProbeMetric(card(html, id), "source-read", "读源检测", "通过", "cap-pass");
            try (var files = Files.list(root.resolve("probe"))) { assertThat(files.count()).isZero(); }
            assertThat(Files.readString(root.resolve("sample.bin"))).contains("non-empty");
        }
    }

    @ParameterizedTest @EnumSource(EndpointRevision.Protocol.class)
    void readOnlyIsUsableAndWriteOnlyCannotClaimStrictPush(EndpointRevision.Protocol protocol) throws Exception {
        try (ProtocolServers server = new ProtocolServers(root, protocol, ProtocolServers.Mode.READ_ONLY)) {
            String id = service.save(null, server.form(protocol));
            EndpointProbe p = finish(runner.start(id, 1));
            assertThat(p.canRead).as(p.details).isTrue(); assertThat(p.canWrite).isFalse(); assertThat(p.isStrictPush()).isFalse();
            assertThat(endpoints.findById(id).orElseThrow().enabled).isTrue();
        }
        try (ProtocolServers server = new ProtocolServers(root, protocol, ProtocolServers.Mode.WRITE_ONLY)) {
            String id = service.save(null, server.form(protocol));
            EndpointProbe p = finish(runner.start(id, 1));
            assertThat(p.canRead).as(p.details).isFalse(); assertThat(p.canWrite).as(p.details).isTrue();
            assertThat(p.verified).isFalse(); assertThat(p.isStrictPush()).isFalse();
        }
    }

    @Test void ftpDataChannelFailureIsNotSuccessfulLoginAndStallIsBounded() throws Exception {
        try (ProtocolServers server = new ProtocolServers(root, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.BROKEN_DATA)) {
            String id = service.save(null, server.form(EndpointRevision.Protocol.FTP));
            EndpointProbe p = finish(runner.start(id, 1));
            assertThat(p.details).contains("CONNECT: OK", "LIST_FTP_425");
            assertThat(p.canRead).isFalse(); assertThat(p.canWrite).isFalse(); assertThat(p.isStrictPush()).isFalse();
        }
        try (ProtocolServers server = new ProtocolServers(root, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.STALL_READ)) {
            EndpointForm f = server.form(EndpointRevision.Protocol.FTP); f.timeoutSeconds = 1; f.writeRoot = null; f.probeDirectory = null;
            String id = service.save(null, f);
            long start = System.nanoTime();
            EndpointProbe p = finish(runner.start(id, 1));
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(10));
            assertThat(p.canRead).isFalse(); assertThat(p.details).containsAnyOf("TIMEOUT", "TIMED_OUT");
        }
    }

    @ParameterizedTest @EnumSource(EndpointRevision.Protocol.class)
    void cleanupFailureRecordsOwnedResidualsAndRenameFailureHasSeparateStage(EndpointRevision.Protocol protocol) throws Exception {
        try (ProtocolServers server = new ProtocolServers(root, protocol, ProtocolServers.Mode.CLEANUP_FAIL)) {
            String id = service.save(null, server.form(protocol));
            EndpointProbe p = finish(runner.start(id, 1));
            assertThat(p.residuals).as(p.details).contains("/probe/.sharing-probe-");
            assertThat(p.isStrictPush()).isFalse(); assertThat(p.details).contains("CLEANUP_FILE:");
        }
        try (ProtocolServers server = new ProtocolServers(root, protocol, ProtocolServers.Mode.RENAME_FAIL)) {
            String id = service.save(null, server.form(protocol));
            EndpointProbe p = finish(runner.start(id, 1));
            assertThat(p.canWrite).as(p.details).isTrue(); assertThat(p.verified).as(p.details).isTrue();
            assertThat(p.canRename).isFalse(); assertThat(p.isStrictPush()).isFalse(); assertThat(p.details).contains("RENAME:");
        }
    }

    @Test void overallDeadlineClosesLiveFtpSessionAndRetainsPossibleResiduals() throws Exception {
        try (ProtocolServers server = new ProtocolServers(root, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.SLOW_COMMANDS)) {
            EndpointForm f = server.form(EndpointRevision.Protocol.FTP);
            f.timeoutSeconds = 1; f.readRoot = null; f.readTestFile = null;
            String id = service.save(null, f);
            EndpointProbe p = finish(runner.start(id, 1));
            assertThat(p.status).as(p.details).isEqualTo("TIMED_OUT");
            assertThat(p.residuals).contains("/probe/.sharing-probe-");
            assertThat(p.isStrictPush()).isFalse();
        }
    }

    @Test void totalDeadlineStopsBothContinuousTransfersAndReleasesWorkerSlots() throws Exception {
        try (StreamingFtpServer streaming = new StreamingFtpServer(StreamingFtpServer.Fault.RETR);
             ProtocolServers normal = new ProtocolServers(root, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.NORMAL)) {
            EndpointForm f = normal.form(EndpointRevision.Protocol.FTP);
            f.port = streaming.port(); f.timeoutSeconds = 1; f.concurrency = 2; f.writeRoot = null; f.probeDirectory = null;
            String id = service.save(null, f);
            String first = runner.start(id, 1), second = runner.start(id, 1);
            StreamingFtpServer.await(() -> streaming.started.get() == 2 && streaming.bytes.get() >= 32768, Duration.ofSeconds(3));
            var workers = (java.util.concurrent.ThreadPoolExecutor) org.springframework.test.util.ReflectionTestUtils.getField(runner, "workers");
            assertThat(workers.getActiveCount()).isEqualTo(2);
            String next = service.save(null, normal.form(EndpointRevision.Protocol.FTP));
            assertThatThrownBy(() -> runner.start(next, 1)).isInstanceOfSatisfying(org.springframework.web.server.ResponseStatusException.class,
                    e -> assertThat(e.getStatus()).isEqualTo(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS));
            assertThat(finish(first).status).isEqualTo("TIMED_OUT");
            assertThat(finish(second).status).isEqualTo("TIMED_OUT");
            StreamingFtpServer.await(() -> streaming.stopped.get() == 2 && workers.getActiveCount() == 0, Duration.ofSeconds(3));
            long stoppedBytes = streaming.bytes.get();
            EndpointProbe accepted = finish(runner.start(next, 1));
            assertThat(accepted.status).as(accepted.details).isEqualTo("COMPLETED");
            assertThat(accepted.isStrictPush()).as(accepted.details).isTrue();
            assertThat(streaming.bytes.get()).isEqualTo(stoppedBytes);
            assertThat(probes.findById(first).orElseThrow().status).isEqualTo("TIMED_OUT");
            assertThat(probes.findById(second).orElseThrow().status).isEqualTo("TIMED_OUT");
            assertThat(streaming.failures).isEmpty();
        }
    }

    @ParameterizedTest @EnumSource(EndpointRevision.Protocol.class)
    void failedSourceReadIsNotOverriddenBySuccessfulTargetReadback(EndpointRevision.Protocol protocol) throws Exception {
        try (ProtocolServers server = new ProtocolServers(root, protocol, ProtocolServers.Mode.DENY_SOURCE)) {
            EndpointForm f = server.form(protocol);
            f.readRoot = "/pull"; f.readTestFile = "source.bin"; f.writeRoot = "/push";
            String id = service.save(null, f);
            EndpointProbe p = finish(runner.start(id, 1));
            assertThat(p.status).as(p.details).isEqualTo("COMPLETED");
            assertThat(p.canRead).as(p.details).isFalse();
            assertThat(p.details).contains(protocol == EndpointRevision.Protocol.SFTP ? "READ: SFTP_STATUS_3" : "READ: READ_OPEN_FTP_550");
            assertThat(p.canWrite).as(p.details).isTrue(); assertThat(p.verified).as(p.details).isTrue();
            assertThat(p.canRename).isTrue(); assertThat(p.residuals).isEmpty(); assertThat(p.isStrictPush()).isTrue();
            String html = mvc.perform(get("/config/endpoints")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            var row = card(html, id);
            assertProbeMetric(row, "source-read", "读源检测", "未通过", "cap-fail");
            assertProbeMetric(row, "target-integrity", "写入目标完整性", "通过", "cap-pass");
            assertThat(row.text()).contains("READ:", "满足本次探测的严格推送条件");
        }
    }

    @Test void probeStatusHidesPendingMetricsAndDistinguishesChecksThatDidNotRun() throws Exception {
        EndpointForm form = new EndpointForm();
        form.name = "status test"; form.host = "127.0.0.1"; form.username = "tester";
        form.password = "fixture-only"; form.readRoot = "/"; form.isolatedFtpRoot = true;
        String id = service.save(null, form);
        EndpointProbe probe = store.create(id, 1);
        String url = "/config/endpoints/" + id + "/probe-status";
        mvc.perform(get("/config/endpoints")).andExpect(status().isOk())
                .andExpect(content().string(containsString("data-status-url=\"" + url + "\"")));
        mvc.perform(get(url)).andExpect(status().isOk())
                .andExpect(content().string(containsString("检测中")))
                .andExpect(content().string(containsString("data-probe-running")))
                .andExpect(content().string(not(containsString("probe-metrics"))));

        probe.status = "COMPLETED";
        probe.details = "LIST: OK\nREAD: NOT_TESTED_SPECIFY_TEST_OBJECT\nWRITE: OK\nSIZE_AND_READBACK_SHA256: OK\nRENAME: OK";
        probe.canWrite = true; probe.verified = true; probe.canRename = true;
        store.finish(probe);
        String html = mvc.perform(get(url)).andExpect(status().isOk())
                .andExpect(content().string(containsString("检测完成")))
                .andExpect(content().string(not(containsString("data-probe-running"))))
                .andReturn().getResponse().getContentAsString();
        var fragment = org.jsoup.Jsoup.parseBodyFragment(html);
        assertProbeMetric(fragment, "source-read", "读源检测", "未检测", "cap-skip");
        assertProbeMetric(fragment, "target-integrity", "写入目标完整性", "通过", "cap-pass");
    }

    private static org.jsoup.nodes.Element card(String html, String id) {
        var cards = org.jsoup.Jsoup.parse(html).select("[data-endpoint-id='" + id + "']");
        assertThat(cards).hasSize(1);
        return cards.first();
    }

    private static void assertProbeMetric(org.jsoup.nodes.Element scope, String metric, String label, String status, String state) {
        var item = scope.select("[data-probe-metric=" + metric + "]");
        assertThat(item).hasSize(1);
        assertThat(item.first().classNames()).contains(state);
        assertThat(item.select(".cap-label").eachText()).containsExactly(label);
        assertThat(item.select(".cap-val").eachText()).containsExactly(status);
    }

    @ParameterizedTest @EnumSource(EndpointRevision.Protocol.class)
    void targetReadbackDoesNotClaimAnUnconfiguredSourceWasRead(EndpointRevision.Protocol protocol) throws Exception {
        try (ProtocolServers server = new ProtocolServers(root, protocol, ProtocolServers.Mode.DENY_SOURCE)) {
            for (String readRoot : new String[] {"/pull", null}) {
                EndpointForm f = server.form(protocol);
                f.readRoot = readRoot; f.readTestFile = null; f.writeRoot = "/push";
                String id = service.save(null, f);
                EndpointProbe p = finish(runner.start(id, 1));
                assertThat(p.canRead).as(p.details).isFalse();
                assertThat(p.canWrite).as(p.details).isTrue(); assertThat(p.verified).as(p.details).isTrue();
                assertThat(p.isStrictPush()).isTrue();
                if (readRoot != null) assertThat(p.details).contains("READ: NOT_TESTED_SPECIFY_TEST_OBJECT");
            }
        }
    }

    @Test void snapshotsSurviveRestartRetainOldCredentialsAndOldProbeIsStale() throws Exception {
        String id, originalRevision, ftpId;
        try (ProtocolServers server = new ProtocolServers(root, EndpointRevision.Protocol.SFTP, ProtocolServers.Mode.NORMAL)) {
            id = service.save(null, server.form(EndpointRevision.Protocol.SFTP));
            originalRevision = service.current(id).id;
            finish(runner.start(id, 1));
            EndpointForm f = service.form(id); f.name = "updated"; f.password = "new-password-canary";
            service.save(id, f);
            assertThat(cipher.decrypt(revisions.findById(originalRevision).orElseThrow())).isEqualTo(ProtocolServers.PASSWORD);
            assertThat(cipher.decrypt(service.current(id))).isEqualTo("new-password-canary");
            assertThat(service.form(id).password).isEmpty();
            EndpointForm retained = service.form(id); retained.name = "retained with blank password";
            service.save(id, retained);
            assertThat(cipher.decrypt(service.current(id))).isEqualTo("new-password-canary");
            assertThatThrownBy(() -> service.save(id, retained)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
            mvc.perform(get("/config/endpoints")).andExpect(status().isOk())
                    .andExpect(content().string(containsString("检测已过期")))
                    .andExpect(content().string(not(containsString("new-password-canary"))))
                    .andExpect(content().string(not(containsString(ProtocolServers.PASSWORD))));
            service.clearCredential(id, 3);
            assertThat(service.current(id).hasSecret()).isFalse();
            assertThat(revisions.findById(originalRevision)).isPresent();
            service.toggle(id, 4);
            assertThat(endpoints.findById(id).orElseThrow().enabled).isFalse();
            assertThatThrownBy(() -> runner.start(id, 5)).isInstanceOf(IllegalArgumentException.class);
        }
        try (ProtocolServers server = new ProtocolServers(root, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.NORMAL)) {
            ftpId = service.save(null, server.form(EndpointRevision.Protocol.FTP));
        }
        String[] args = {"--server.port=0", "--spring.datasource.url=" + URL, "--spring.datasource.username=" + USER,
                "--spring.datasource.password=" + PASSWORD, "--spring.datasource.hikari.schema=" + SCHEMA,
                "--spring.flyway.default-schema=" + SCHEMA};
        try (var context = new SpringApplicationBuilder(App.class).profiles("test").properties(TestCredentialKeys.properties()).run(args)) {
            EndpointService restarted = context.getBean(EndpointService.class);
            assertThat(restarted.current(id).revision).isEqualTo(5);
            assertThat(restarted.current(id).name).isEqualTo("retained with blank password");
            assertThat(restarted.current(ftpId).protocol).isEqualTo(EndpointRevision.Protocol.FTP);
            assertThat(context.getBean(CredentialCipher.class).decrypt(restarted.current(ftpId))).isEqualTo(ProtocolServers.PASSWORD);
            assertThat(context.getBean(EndpointRevisionRepository.class).findById(originalRevision)).isPresent();
        }
    }

    @Test void formsProtectAgainstForgeryOverpostingSecretEchoAndInvalidProtocolSettings() throws Exception {
        var page = mvc.perform(get("/config/endpoints/new")).andExpect(status().isOk()).andReturn();
        MockHttpSession session = (MockHttpSession) page.getRequest().getSession();
        String token = (String) session.getAttribute(EndpointCsrfFilter.TOKEN);
        mvc.perform(post("/config/endpoints").param("name", "attacker")).andExpect(status().isForbidden());
        mvc.perform(post("/config/endpoints").session(session).param("_csrf", "wrong")).andExpect(status().isForbidden());
        mvc.perform(post("/config/endpoints").session(session).param("_csrf", token).param("name", "valid")
                .param("host", "127.0.0.1").param("username", "tester").param("password", "secret-form-canary")
                .param("readRoot", "/").param("isolatedFtpRoot", "true").param("secret", "overpost"))
                .andExpect(status().isBadRequest()).andExpect(content().string(not(containsString("secret-form-canary"))));
        try (ProtocolServers server = new ProtocolServers(root, EndpointRevision.Protocol.SFTP, ProtocolServers.Mode.NORMAL)) {
            EndpointForm f = server.form(EndpointRevision.Protocol.SFTP); f.fingerprint = "";
            assertThatThrownBy(() -> service.save(null, f)).isInstanceOf(IllegalArgumentException.class);
            f.fingerprint = server.fingerprint; f.readTestFile = "../escape";
            assertThatThrownBy(() -> service.save(null, f)).isInstanceOf(IllegalArgumentException.class);
            f.readTestFile = "sample.bin"; f.localTargetRef = "unconfigured-root";
            assertThatThrownBy(() -> service.save(null, f)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test void interruptedProbeRetainsEvidenceAndLateWorkerCannotOverwriteTimeout() throws Exception {
        try (ProtocolServers server = new ProtocolServers(root, EndpointRevision.Protocol.FTP, ProtocolServers.Mode.NORMAL)) {
            String id = service.save(null, server.form(EndpointRevision.Protocol.FTP));
            EndpointProbe p = store.create(id, 1);
            store.progress(p.id, "WRITE_STARTED", "/probe/.sharing-probe-" + "a".repeat(32));
            assertThatThrownBy(() -> store.create(id, 1)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
            store.stop(p.id, "TIMED_OUT"); p.status = "COMPLETED"; p.verified = true; p.residuals = "";
            store.finish(p);
            assertThat(probes.findById(p.id).orElseThrow().status).isEqualTo("TIMED_OUT");
            assertThat(probes.findById(p.id).orElseThrow().residuals).isNotEmpty();
            EndpointProbe interrupted = store.create(id, 1); store.recoverInterrupted();
            assertThat(probes.findById(interrupted.id).orElseThrow().status).isEqualTo("INTERRUPTED");
        }
    }

    @Test void realHttpSessionCanSaveAnEscapedFormAndRejectsMissingCsrf() throws Exception {
        var client = java.net.http.HttpClient.newBuilder().cookieHandler(new java.net.CookieManager()).build();
        String base = "http://127.0.0.1:" + port;
        var page = client.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(base + "/config/endpoints/new")).build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        assertThat(page.statusCode()).isEqualTo(200);
        var matcher = java.util.regex.Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"").matcher(page.body());
        assertThat(matcher.find()).isTrue();
        String body = "_csrf=" + matcher.group(1) + "&name=%3Cscript%3Ewire-test%3C%2Fscript%3E&host=127.0.0.1&port=21"
                + "&username=tester&password=runtime-form-secret&isolatedFtpRoot=true&enabled=true";
        var saved = client.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(base + "/config/endpoints"))
                .header("Content-Type", "application/x-www-form-urlencoded").POST(java.net.http.HttpRequest.BodyPublishers.ofString(body)).build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        assertThat(saved.statusCode()).isEqualTo(302);
        var list = client.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(base + "/config/endpoints")).build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        assertThat(list.statusCode()).isEqualTo(200);
        assertThat(list.body()).contains("&lt;script&gt;wire-test&lt;/script&gt;").doesNotContain("runtime-form-secret", "<script>wire-test");
        var forged = client.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(base + "/config/endpoints"))
                .header("Content-Type", "application/x-www-form-urlencoded").POST(java.net.http.HttpRequest.BodyPublishers.ofString("name=forged")).build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        assertThat(forged.statusCode()).isEqualTo(403);
    }

    @Test void pullDirectoryFormPreservesConnectionCredentialsAndLegacyPushScope() throws Exception {
        endpointSettings.getLocalRoots().put("directory-test", root.toString());
        var form = new EndpointForm();
        form.name = "Separated configuration"; form.host = "127.0.0.1";
        form.username = "tester"; form.password = "fixture-only"; form.isolatedFtpRoot = true;
        form.writeRoot = "/out"; form.probeDirectory = "probe"; form.localSourceRef = "directory-test";
        String id = service.save(null, form);
        assertThat(service.current(id).readRoot).isNull();
        assertThat(service.current(id).writeRoot).isEqualTo("/out");
        var page = mvc.perform(get("/config/endpoints/" + id)).andExpect(status().isOk())
                .andExpect(content().string(not(containsString("name=\"readRoot\"")))).andReturn();
        var session = (MockHttpSession) page.getRequest().getSession(false);
        String csrf = (String) session.getAttribute(EndpointCsrfFilter.TOKEN);
        String pull = "/config/pull/directories/" + id;
        mvc.perform(get(pull)).andExpect(status().isOk()).andExpect(content().string(containsString("本地落地目录")))
                .andExpect(content().string(containsString("href=\"/config/routes#pull-config\"")));
        mvc.perform(post(pull).session(session).param("_csrf", csrf).param("revision", "1").param("remoteRoot", "/in")
                .param("probePath", "sample.bin").param("localRoot", "directory-test"))
                .andExpect(redirectedUrl("/config/routes#pull-config"));
        mvc.perform(post("/config/endpoints/" + id).session(session).param("_csrf", csrf).param("revision", "2")
                .param("name", "Renamed connection").param("host", "127.0.0.1").param("username", "tester")
                .param("isolatedFtpRoot", "true")).andExpect(redirectedUrl("/config/endpoints"));
        var saved = service.current(id);
        assertThat(saved.name).isEqualTo("Renamed connection");
        assertThat(saved.readRoot).isEqualTo("/in");
        assertThat(saved.writeRoot).isEqualTo("/out");
        assertThat(saved.localSourceRef).isEqualTo("directory-test");
        assertThat(saved.localTargetRef).isEqualTo("directory-test");
        assertThat(cipher.decrypt(saved)).isEqualTo("fixture-only");
    }

    private EndpointProbe finish(String probeId) {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (System.nanoTime() < deadline) {
            EndpointProbe p = probes.findById(probeId).orElseThrow();
            if (!p.status.equals("RUNNING")) return p;
            try { Thread.sleep(50); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
        }
        throw new AssertionError("Probe exceeded test deadline: " + probeId);
    }
    @AfterAll static void cleanup() throws Exception {
        if (!SCHEMA.matches("endpoint_it_[a-f0-9]{32}")) throw new IllegalStateException("Unsafe schema cleanup");
        try (var c = DriverManager.getConnection(URL, USER, PASSWORD); var s = c.createStatement()) {
            s.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        }
    }
}
