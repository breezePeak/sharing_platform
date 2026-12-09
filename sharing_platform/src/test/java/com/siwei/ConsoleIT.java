package com.siwei;

import com.siwei.web.EndpointCsrfFilter;
import java.nio.file.*;
import java.sql.DriverManager;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DirtiesContext
class ConsoleIT {
    private static final String URL = TestDatabase.requireUrl(System.getenv());
    private static final String USER = TestDatabase.require(System.getenv(), "TEST_DB_USERNAME");
    private static final String PASSWORD = TestDatabase.require(System.getenv(), "TEST_DB_PASSWORD");
    private static final String SCHEMA = "console_it_" + UUID.randomUUID().toString().replace("-", "");

    @DynamicPropertySource static void properties(DynamicPropertyRegistry p) {
        p.add("spring.datasource.url", () -> URL); p.add("spring.datasource.username", () -> USER);
        p.add("spring.datasource.password", () -> PASSWORD); p.add("spring.datasource.hikari.schema", () -> SCHEMA);
        p.add("spring.flyway.default-schema", () -> SCHEMA);
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired com.siwei.transfer.TransferJpa transferDb;
    @Autowired com.siwei.transfer.ConsoleQueryService console;
    @MockBean org.springframework.scheduling.TaskScheduler scheduler;
    @LocalServerPort int port;

    String endpoint, revision;

    @Test void statisticsCountAllFilteredTasksAndSuccessfulBytesWithoutJoinMultiplication() throws Exception {
        String push = taskAt("PUSH", "SUCCEEDED", "2026-11-29T16:00:00Z");
        pushFile(push, "large.bin", 9007199254740993L);
        pushFile(push, "small.bin", 7);
        String pull = taskAt("PULL", "SUCCEEDED", "2026-11-30T16:00:00Z");
        String reused = taskAt("PULL", "SUCCEEDED", "2026-11-30T16:00:01Z");
        String key = id(), transfer = id();
        db.update("INSERT INTO pull_delivery_key(delivery_key) VALUES (?)", key);
        db.update("INSERT INTO pull_transfer(id,delivery_key,owner_task_id,endpoint_id,source_path,source_version,version_basis,version_strength,observation,config,status) "
                + "VALUES (?,?,?,?,'/shared','v1','TEST','STRONG','{}','{}','PUBLISHED')", transfer, key, pull, endpoint);
        db.update("INSERT INTO pull_file(transfer_id,relative_path,size_bytes) VALUES (?,'a.bin',256),(?,'b.bin',768)", transfer, transfer);
        for (String task : new String[]{pull, reused}) {
            db.update("INSERT INTO pull_task_unit(task_id,source_path,transfer_id) VALUES (?,'/shared',?)", task, transfer);
            db.update("INSERT INTO pull_task_transfer(task_id,transfer_id) VALUES (?,?)", task, transfer);
        }
        db.update("INSERT INTO pull_task_unit(task_id,source_path,transfer_id) VALUES (?,'/alias',?)", pull, transfer);
        String failed = taskAt("PUSH", "FAILED", "2026-11-30T16:00:00Z");
        pushFile(failed, "failed.bin", 32768);
        taskAt("PULL", "REJECTED", "2026-11-30T16:00:00Z");
        taskAt("PULL", "WAITING_ACCEPTANCE", "2026-11-30T16:00:00Z");
        taskAt("PULL", "NO_NEW_DATA", "2026-11-30T16:00:00Z");
        for (int i = 0; i < 24; i++) taskAt("PUSH", "QUEUED", "2026-11-30T16:00:00Z");
        String before = taskAt("PUSH", "SUCCEEDED", "2026-11-29T15:59:59Z");
        String after = taskAt("PUSH", "SUCCEEDED", "2026-12-01T16:00:00Z");
        pushFile(before, "before.bin", 9000);
        pushFile(after, "after.bin", 9000);
        var since = java.time.LocalDate.parse("2026-11-30");
        var until = java.time.LocalDate.parse("2026-12-01");
        var stats = console.statistics("", endpoint, "", since, until, "day");
        assertThat(stats.summary.get("total")).isEqualByComparingTo("31");
        assertThat(stats.summary.get("succeeded")).isEqualByComparingTo("3");
        assertThat(stats.summary.get("failed")).isEqualByComparingTo("2");
        assertThat(stats.summary.get("bytes")).isEqualByComparingTo("9007199254743048");
        assertThat(stats.byType.get("PUSH").get("total")).isEqualByComparingTo("26");
        assertThat(stats.byType.get("PULL").get("bytes")).isEqualByComparingTo("2048");
        assertThat(stats.trend).hasSize(2);
        assertThat(stats.trend.get(0).get("total")).isEqualTo(new java.math.BigDecimal("1"));
        assertThat(stats.trend.get(1).get("total")).isEqualTo(new java.math.BigDecimal("30"));
        for (String period : new String[]{"week", "month"}) {
            var grouped = console.statistics("", endpoint, "", since, until, period);
            assertThat(grouped.summary).isEqualTo(stats.summary);
            assertThat(grouped.trend).hasSize(period.equals("week") ? 1 : 2);
            assertThat(grouped.trend.get(0).get("bucket")).isEqualTo(period.equals("week") ? "2026-11-30" : "2026-11-01");
        }
        var pullStats = console.statistics("PULL", endpoint, "SUCCEEDED", since.minusDays(1), until.plusDays(1), "day");
        assertThat(pullStats.summary.get("total")).isEqualByComparingTo("2");
        assertThat(pullStats.summary.get("bytes")).isEqualByComparingTo("2048");
        assertThat(pullStats.trend.get(0).get("total")).isEqualTo(java.math.BigDecimal.ZERO);
        assertThat(console.statistics("", id(), "", since, until, "day").summary.get("total")).isZero();
        var page = mvc.perform(get("/tasks").param("endpoint", endpoint).param("since", since.toString()).param("until", until.toString()))
                .andExpect(status().isOk()).andReturn();
        var doc = org.jsoup.Jsoup.parse(page.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
        assertThat(doc.selectFirst("[data-stat-total]").text()).isEqualTo("31");
        assertThat(doc.selectFirst("[data-stat-bytes]").text()).isEqualTo("9007199254743048 B");
        assertThat(doc.select(".task-id-link")).hasSize(25);
        var secondPage = mvc.perform(get("/tasks").param("endpoint", endpoint).param("since", since.toString()).param("until", until.toString()).param("page", "1"))
                .andExpect(status().isOk()).andReturn();
        assertThat(org.jsoup.Jsoup.parse(secondPage.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8))
                .selectFirst("[data-stat-total]").text()).isEqualTo("31");
    }

    private String taskAt(String direction, String status, String created) {
        String task = task(direction, status, status);
        db.update("UPDATE transfer_task SET created_at=? WHERE id=?", java.sql.Timestamp.from(java.time.Instant.parse(created)), task);
        return task;
    }

    private void pushFile(String task, String path, long bytes) {
        db.update("INSERT INTO transfer_file(task_id,product_id,relative_path,size_bytes,sha256,source_modified_millis) "
                + "VALUES (?,'p',?,?,repeat('a',64),0)", task, path, bytes);
    }

    @BeforeEach void seed() {
        endpoint = id(); revision = id();
        db.update("INSERT INTO endpoint(id,revision,enabled) VALUES (?,1,true)", endpoint);
        db.update("INSERT INTO endpoint_revision(id,endpoint_id,revision,name,protocol,host,port,username,auth,read_root,write_root,"
                + "timeout_seconds,concurrency,passive,isolated_ftp_root,created_at) VALUES (?,?,1,'旧连接','FTP','ftp.snapshot.invalid',21,"
                + "'test-login','PASSWORD','/source','/target',2,1,true,true,now())", revision, endpoint);
    }

    @Test void realTemplatesSeparateHealthProgressAndHistoryAndPreserveLargeBytes() throws Exception {
        mvc.perform(get("/services")).andExpect(status().isOk()).andExpect(content().string(containsString("连接观测未知")));
        db.update("INSERT INTO endpoint_probe(id,endpoint_id,revision_id,started_at,finished_at,status,can_read,can_write,verified,can_rename,details,residuals,capacity) "
                + "VALUES (?,?,?,now(),now(),'COMPLETED',true,true,true,true,'CONNECT: OK','','UNKNOWN')", id(), endpoint, revision);
        String task = task("PUSH", "RUNNING", "VERIFYING");
        db.update("UPDATE transfer_task SET push_manifest_sha256=repeat('b',64),push_target_root='/target/frozen',current_file='p/25.bin' WHERE id=?", task);
        for (int i = 0; i < 26; i++) {
            long bytes = i == 25 ? 9007199254740993L : 0;
            String name = i == 25 ? "zz-<script>alert(1)</script>.bin" : String.format("%02d.bin", i);
            db.update("INSERT INTO transfer_file(task_id,product_id,relative_path,size_bytes,sha256,source_modified_millis,uploaded_bytes,effective_uploaded_bytes,verified)"
                    + " VALUES (?,'p',?,?,repeat('a',64),0,?,?,?)", task, name, bytes, bytes, bytes, i < 25);
        }
        mvc.perform(get("/tasks/" + task)).andExpect(status().isOk()).andExpect(content().string(containsString("目标核验中")))
                .andExpect(content().string(containsString("9007199254740993"))).andExpect(content().string(containsString("value=\"100\"")))
                .andExpect(content().string(containsString("下一页"))).andExpect(content().string(not(containsString("alert(1)"))));
        mvc.perform(get("/tasks/" + task).param("page", "1")).andExpect(status().isOk())
                .andExpect(content().string(containsString("&lt;script&gt;alert(1)&lt;/script&gt;")));
        db.update("UPDATE transfer_file SET effective_uploaded_bytes=1 WHERE task_id=? AND size_bytes>0", task);
        mvc.perform(get("/tasks/" + task + "/status")).andExpect(status().isOk())
                .andExpect(content().string(containsString("value=\"0\""))).andExpect(content().string(containsString("data-task-summary")));
        String newRevision = id();
        db.update("INSERT INTO endpoint_revision(id,endpoint_id,revision,name,protocol,host,port,username,auth,timeout_seconds,concurrency,passive,isolated_ftp_root,created_at)"
                + " VALUES (?,?,2,'新连接','FTP','ftp.current.invalid',21,'test-login','PASSWORD',2,1,true,true,now())", newRevision, endpoint);
        db.update("UPDATE endpoint SET enabled=false,revision=2 WHERE id=?", endpoint);
        db.update("UPDATE transfer_task SET status='FAILED',error_type='HASH_MISMATCH' WHERE id=?", task);
        mvc.perform(get("/tasks/" + task)).andExpect(status().isOk())
                .andExpect(content().string(containsString("ftp.snapshot.invalid"))).andExpect(content().string(containsString("HASH_MISMATCH")))
                .andExpect(content().string(not(containsString("ftp.current.invalid"))));
        mvc.perform(get("/services")).andExpect(status().isOk())
                .andExpect(content().string(containsString("COMPLETED"))).andExpect(content().string(containsString("旧配置")));
        mvc.perform(get("/tasks").param("endpoint", endpoint).param("status", "FAILED").param("direction", "PUSH"))
                .andExpect(status().isOk()).andExpect(content().string(containsString(task)));
        mvc.perform(get("/tasks").param("status", "invalid")).andExpect(status().isBadRequest());
    }

    @Test void routeConfigurationUsesTwoMenuEntriesAndThreeSections() throws Exception {
        String page = mvc.perform(get("/config/routes")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        int groupStart = page.indexOf("资源配置</span>");
        assertThat(groupStart).isNotNegative();
        String group = page.substring(groupStart, page.indexOf("</div>", groupStart));
        assertThat(group).contains("href=\"/config/endpoints\"", "共享目录配置",
                "href=\"/config/routes\"", "共享规则配置", "aria-current=\"page\"");
        assertThat(group.split("class=\"nav-link", -1)).hasSize(3);
        assertThat(page).contains("id=\"callbacks\"", "id=\"push-config\"", "id=\"pull-config\"",
                "href=\"/config/routes/pull/new\"", "新增拉取配置");
        assertThat(page).doesNotContain("管理拉取监听");
        assertThat(page.indexOf("id=\"callbacks\"")).isLessThan(page.indexOf("id=\"push-config\""));
        assertThat(page.indexOf("id=\"push-config\"")).isLessThan(page.indexOf("id=\"pull-config\""));
        mvc.perform(get("/config/push")).andExpect(redirectedUrl("/config/routes#push-config"));
        mvc.perform(get("/config/pull")).andExpect(redirectedUrl("/config/routes#pull-config"));
        mvc.perform(get("/config/listeners")).andExpect(redirectedUrl("/config/routes#pull-config"));
        String listenerPage = mvc.perform(get("/config/routes/pull/new")).andExpect(status().isOk())
                .andExpect(content().string(containsString("href=\"/config/routes#pull-config\"")))
                .andReturn().getResponse().getContentAsString();
        assertThat(listenerPage).containsPattern("href=\"/config/routes\"\\s+aria-current=\"page\"");
    }

    @Test void showsPullAcceptanceAndPartialFailureAndAuditsSingleStatusCheckedOperations() throws Exception {
        String pull = task("PULL", "WAITING_ACCEPTANCE", "WAITING_ACCEPTANCE");
        db.update("UPDATE transfer_task SET pull_scan_complete=true WHERE id=?", pull);
        mvc.perform(get("/tasks/" + pull)).andExpect(status().isOk())
                .andExpect(content().string(containsString("下载及技术检查通过，待平台验收")))
                .andExpect(content().string(not(containsString("<progress"))));
        db.update("INSERT INTO pull_task_unit(task_id,source_path,status,error_type) VALUES (?,'/in/bad.bin','FAILED','HASH_MISMATCH')", pull);
        mvc.perform(get("/tasks/" + pull).param("view", "units")).andExpect(status().isOk())
                .andExpect(content().string(containsString("部分单元失败，其他单元处理中")))
                .andExpect(content().string(containsString("扫描或预检查中，待确定总量")));
        db.update("UPDATE transfer_task SET status='FAILED',acceptance_status='REJECTED' WHERE id=?", pull);
        mvc.perform(get("/tasks/" + pull)).andExpect(status().isOk()).andExpect(content().string(containsString("平台验收拒绝")));

        String push = task("PUSH", "SUCCEEDED", "NOTIFYING");
        String notice = id();
        db.update("INSERT INTO transfer_notification(id,task_id,stage,result_status,protocol,recipient_url,payload,payload_sha256,next_attempt_at,status,created_at) "
                + "VALUES (?,?,'COMPLETE','SUCCEEDED','JSON','http://127.0.0.1:1/notify','fixed',repeat('a',64),now(),'NEEDS_ATTENTION',now())", notice, push);
        var visit = mvc.perform(get("/tasks/" + push).param("view", "timeline")).andExpect(status().isOk())
                .andExpect(content().string(containsString("交付成功，完成通知待送达"))).andReturn();
        var session = (MockHttpSession) visit.getRequest().getSession(false);
        String csrf = (String) session.getAttribute(EndpointCsrfFilter.TOKEN);
        String nonce = id(), resend = "/tasks/" + push + "/notifications/" + notice + "/resend";
        mvc.perform(post(resend).session(session).param("nonce", nonce)).andExpect(status().isForbidden());
        for (int i = 0; i < 2; i++) mvc.perform(post(resend).session(session).param("_csrf", csrf).param("nonce", nonce)).andExpect(status().is3xxRedirection());
        assertThat(db.queryForObject("SELECT count(*) FROM console_operation WHERE object_id=? AND result='ACCEPTED'", Integer.class, notice)).isEqualTo(1);
        assertThat(db.queryForObject("SELECT actor FROM console_operation WHERE object_id=?", String.class, notice)).isEqualTo("anonymous");
        assertThat(db.queryForObject("SELECT payload FROM transfer_notification WHERE id=?", String.class, notice)).isEqualTo("fixed");
        assertThat(db.queryForObject("SELECT status FROM transfer_task WHERE id=?", String.class, push)).isEqualTo("SUCCEEDED");
        db.update("UPDATE transfer_notification SET status='ACKED' WHERE id=?", notice);
        mvc.perform(post(resend).session(session).param("_csrf", csrf).param("nonce", id())).andExpect(status().isConflict());
        String reconcile = task("PUSH", "RECONCILING", "PUBLISHING");
        db.update("UPDATE transfer_task SET push_publish_intent=true,reconcile_attempts=8,next_run_at=now() WHERE id=?", reconcile);
        assertThat(transferDb.claimTask(reconcile, id())).isZero();
        String recheck = "/tasks/" + reconcile + "/recheck";
        mvc.perform(get("/tasks/" + reconcile)).andExpect(status().isOk()).andExpect(content().string(containsString("发布结果待核对")))
                .andExpect(content().string(containsString("自动核对已到上限")));
        mvc.perform(post(recheck).session(session).param("_csrf", csrf).param("nonce", id())).andExpect(status().is3xxRedirection());
        assertThat(db.queryForObject("SELECT read_only_recheck FROM transfer_task WHERE id=?", Boolean.class, reconcile)).isTrue();
        assertThat(db.queryForObject("SELECT status FROM transfer_task WHERE id=?", String.class, reconcile)).isEqualTo("RECONCILING");
        mvc.perform(post(recheck).session(session).param("_csrf", csrf).param("nonce", id())).andExpect(status().isConflict());
        assertThat(transferDb.claimTask(reconcile, id())).isEqualTo(1);
        mvc.perform(get("/api/transfers/tasks/" + push)).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("CALLER_NOT_CONFIGURED"));
    }

    @Test void consolePagesAndTaskRefreshAreAccessibleWithoutLogin() throws Exception {
        String task = task("PULL", "WAITING_ACCEPTANCE", "WAITING_ACCEPTANCE");
        for (String path : new String[]{"/services", "/services/activity", "/config/endpoints", "/config/routes", "/tasks", "/tasks/" + task + "/status"}) {
            mvc.perform(get(path)).andExpect(status().isOk())
                    .andExpect(header().doesNotExist("WWW-Authenticate"))
                    .andExpect(header().string("Cache-Control", "no-store"));
        }
    }

    @Test void liveActivityOrdersAndPagesOpenTasksAndDropsEachTerminalState() throws Exception {
        String pushing = taskAt("PUSH", "RUNNING", "2100-01-01T00:00:00Z");
        pushFile(pushing, "sending.bin", 100);
        db.update("UPDATE transfer_file SET effective_uploaded_bytes=40 WHERE task_id=?", pushing);
        db.update("UPDATE transfer_task SET push_manifest_sha256=repeat('b',64),phase='TRANSFERRING',current_file='sending.bin' WHERE id=?", pushing);
        String waiting = task("PULL", "WAITING_SOURCE", "WAITING_SOURCE");
        String accepting = task("PULL", "WAITING_ACCEPTANCE", "WAITING_ACCEPTANCE");
        String reconciling = task("PUSH", "RECONCILING", "RECONCILING");
        var first = org.jsoup.Jsoup.parse(mvc.perform(get("/services")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
        assertThat(first.selectFirst("#task-activity tbody a").attr("href")).isEqualTo("/tasks/" + pushing);
        assertThat(first.selectFirst("#task-activity tbody tr").text()).contains("sending.bin", "40 B / 100 B", "传输中");
        assertThat(first.selectFirst("#task-activity progress").attr("value")).isEqualTo("40");
        mvc.perform(get("/services/activity").param("taskPage", "-1")).andExpect(status().isBadRequest());
        for (int i = 0; i < 25; i++) task("PULL", "QUEUED", "QUEUED");
        mvc.perform(get("/services/activity")).andExpect(content().string(containsString("taskPage=1")));
        var activity = new StringBuilder();
        for (int index = 0; index < 8; index++) {
            var page = mvc.perform(get("/services/activity").param("taskPage", Integer.toString(index)))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            activity.append(page);
            if (page.contains("/tasks/" + reconciling)) break;
        }
        assertThat(activity.toString()).contains("/tasks/" + waiting, "/tasks/" + accepting, "/tasks/" + reconciling,
                "总量待确认", "待平台验收", "发布待核对");
        db.update("UPDATE transfer_task SET status='SUCCEEDED' WHERE id=?", pushing);
        db.update("UPDATE transfer_task SET status='FAILED' WHERE id=?", waiting);
        db.update("UPDATE transfer_task SET status='REJECTED' WHERE id=?", accepting);
        db.update("UPDATE transfer_task SET status='NO_NEW_DATA' WHERE id=?", reconciling);
        for (int index = 0; index < 8; index++) {
            var page = console.activity(index, 0);
            assertThat(page.get("liveTasks").toString()).doesNotContain(pushing, waiting, accepting, reconciling);
            if (!Boolean.TRUE.equals(page.get("moreLiveTasks"))) break;
        }
    }

    @Test void liveActivityPagesWaitingBatchesAndExcludesMissingAndOldRules() throws Exception {
        String listener = id();
        String prefix = "activity-batch-";
        db.update("INSERT INTO pull_listener(id,name,enabled,period_seconds,initial_mode,revision,next_run_at) "
                + "VALUES (?,'实时文件测试',false,60,'IMPORT_EXISTING',2,now())", listener);
        db.update("INSERT INTO pull_listener_revision(listener_id,revision,endpoint_id,source_id,source_path,config) "
                + "SELECT ?,v,?,'test','/in','{}' FROM generate_series(1,2) v", listener, endpoint);
        db.update("INSERT INTO pull_candidate(candidate_key,source_id,source_path,observation,stable_count,observed_at) "
                + "VALUES (?,'test','/in','{}',1,now())", listener);
        db.update("INSERT INTO pull_listener_run(id,listener_id,revision,endpoint_revision_id,trigger_type,status,started_at,heartbeat_at,ended_at) "
                + "SELECT concat(?,n),?,CASE WHEN n=28 THEN 1 ELSE 2 END,?,'MANUAL','SUCCEEDED',now(),now(),now()+n*interval '1 second' "
                + "FROM generate_series(1,28) n", prefix, listener, revision);
        db.update("INSERT INTO pull_listener_discovery(run_id,candidate_key,file_ordinal,relative_path,missing) "
                + "SELECT concat(?,n),?,i,concat('file-',n,'-',i,'.bin'),n=27 "
                + "FROM generate_series(1,28) n CROSS JOIN generate_series(1,4) i", prefix, listener);
        String first = mvc.perform(get("/services/activity")).andExpect(status().isOk()).andReturn()
                .getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        var doc = org.jsoup.Jsoup.parse(first);
        assertThat(doc.select("#discovery-activity tbody tr")).hasSize(25);
        assertThat(doc.selectFirst("#discovery-activity tbody tr").text()).contains("4 个文件", "file-26-1.bin", "file-26-3.bin")
                .doesNotContain("file-26-4.bin");
        assertThat(first).contains("discoveryPage=1").doesNotContain(prefix + "27", prefix + "28");
        mvc.perform(get("/services/activity").param("discoveryPage", "1")).andExpect(status().isOk())
                .andExpect(content().string(containsString("file-1-1.bin")));
        db.update("UPDATE pull_listener SET archived=true WHERE id=?", listener);
        mvc.perform(get("/services/activity")).andExpect(status().isOk())
                .andExpect(content().string(containsString("本页暂无等待生成拉取任务的文件")));
    }

    @Test @EnabledIfEnvironmentVariable(named = "TEST_BROWSER_EXE", matches = ".+")
    void chromiumRendersTheLiveConsoleAndStatusEndpoint() throws Exception {
        String task = task("PULL", "WAITING_ACCEPTANCE", "WAITING_ACCEPTANCE");
        var today = java.time.LocalDate.now(com.siwei.transfer.TaskStatistics.ZONE);
        String success = taskAt("PUSH", "SUCCEEDED", today.minusDays(3).atTime(12, 0).atZone(com.siwei.transfer.TaskStatistics.ZONE).toInstant().toString());
        pushFile(success, "shared.bin", 1572864);
        taskAt("PUSH", "FAILED", today.minusDays(5).atTime(12, 0).atZone(com.siwei.transfer.TaskStatistics.ZONE).toInstant().toString());
        assertThat(chromiumPage("/tasks/" + task, "task", 1200, null)).contains("下载及技术检查通过，待平台验收",
                "data-task-summary", "/tasks/" + task + "/status", "/js/task-refresh-");
        String active = taskAt("PUSH", "RUNNING", "2100-01-01T00:00:00Z");
        pushFile(active, "live-sample.bin", 100);
        db.update("UPDATE transfer_task SET push_manifest_sha256=repeat('b',64),phase='TRANSFERRING',current_file='live-sample.bin' WHERE id=?", active);
        assertThat(chromiumPage("/services", "activity-mobile", 390, active)).contains(
                "正在进行的任务", "等待生成拉取任务的文件", "/services/activity", "/js/task-refresh-", "40 B / 100 B");
        assertThat(chromiumPage("/config/pull", "routes-mobile", 390, null)).contains("id=\"callbacks\"", "id=\"push-config\"",
                "id=\"pull-config\"", "新增拉取配置");
        for (int width : new int[]{1440, 390}) {
            String html = chromiumPage("/tasks?endpoint=" + endpoint, "statistics-" + width, width, null);
            var doc = org.jsoup.Jsoup.parse(html);
            assertThat(doc.select("[data-stat-chart] svg")).hasSize(2);
            assertThat(doc.select("[data-stat-chart] svg polyline")).hasSize(4);
            assertThat(doc.select("[data-stat-chart] svg [tabindex=0]")).hasSize(60);
            assertThat(doc.select("[data-trend-row]")).hasSize(30);
            assertThat(doc.select("[data-stat-chart] svg polyline").eachAttr("points"))
                    .allMatch(points -> !points.contains("NaN") && !points.contains("Infinity"));
        }
    }

    private String chromiumPage(String path, String name, int width, String activityTask) throws Exception {
        Path target = Path.of("target").toAbsolutePath();
        Path output = target.resolve("console-browser-" + name + ".html"), errors = target.resolve("console-browser-" + name + ".log");
        Path profile = Files.createTempDirectory(target, "console-chrome-");
        Process browser = new ProcessBuilder(System.getenv("TEST_BROWSER_EXE"), "--headless=new", "--no-first-run", "--disable-gpu",
                "--disable-background-networking", "--no-proxy-server", "--disable-breakpad", "--user-data-dir=" + profile,
                "--remote-debugging-port=0", "about:blank")
                .redirectOutput(output.toFile()).redirectError(errors.toFile()).start();
        try {
            Path activePort = profile.resolve("DevToolsActivePort");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (!Files.exists(activePort) && System.nanoTime() < deadline) Thread.sleep(50);
            assertThat(Files.exists(activePort)).isTrue();
            String debugOrigin = "http://127.0.0.1:" + Files.readAllLines(activePort).get(0);
            var client = java.net.http.HttpClient.newHttpClient();
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            var pages = mapper.readTree(client.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(debugOrigin + "/json/list")).build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString()).body());
            var cdp = new BrowserCommands();
            var socket = client.newWebSocketBuilder().buildAsync(java.net.URI.create(pages.get(0).get("webSocketDebuggerUrl").asText()), cdp).get(5, TimeUnit.SECONDS);
            try {
                cdp.call(socket, "Emulation.setDeviceMetricsOverride", java.util.Map.of("width", width,
                        "height", name.startsWith("statistics-") ? 2600 : 900, "deviceScaleFactor", 1, "mobile", false));
                cdp.call(socket, "Page.navigate", java.util.Map.of("url", "http://127.0.0.1:" + port + path));
                awaitBrowser(cdp, socket, "document.readyState === 'complete' && !!document.querySelector('.app-shell')");
                String taskLink = null;
                if (activityTask != null) {
                    long firstLoad = cdp.call(socket, "Runtime.evaluate", java.util.Map.of("expression", "Math.floor(performance.timeOrigin)",
                            "returnByValue", true)).path("result").path("value").asLong();
                    cdp.call(socket, "Page.reload", java.util.Map.of("ignoreCache", false));
                    taskLink = "document.querySelector(\"#task-activity a[href^='/tasks/" + activityTask + "']\")";
                    awaitBrowser(cdp, socket, "performance.timeOrigin > " + (firstLoad + 1)
                            + " && " + taskLink + "?.closest('tr').querySelector('progress')?.value === 0");
                    db.update("UPDATE transfer_file SET effective_uploaded_bytes=40 WHERE task_id=?", activityTask);
                    awaitBrowser(cdp, socket, taskLink + "?.closest('tr').querySelector('progress')?.value === 40");
                }
                var layout = cdp.call(socket, "Runtime.evaluate", java.util.Map.of("expression",
                        "({html:document.documentElement.outerHTML,width:innerWidth,scrollWidth:document.documentElement.scrollWidth})", "returnByValue", true))
                        .path("result").path("value");
                assertThat(layout.path("width").asInt()).isEqualTo(width);
                if (name.startsWith("statistics-") || activityTask != null) assertThat(layout.path("scrollWidth").asInt()).isLessThanOrEqualTo(width);
                String html = layout.path("html").asText();
                Files.writeString(output, html);
                var screenshot = cdp.call(socket, "Page.captureScreenshot", java.util.Map.of("format", "png", "captureBeyondViewport", false));
                Files.write(target.resolve("console-browser-" + name + ".png"), java.util.Base64.getDecoder().decode(screenshot.get("data").asText()));
                if (taskLink != null) {
                    cdp.call(socket, "Runtime.evaluate", java.util.Map.of("expression", taskLink + ".click()"));
                    awaitBrowser(cdp, socket, "location.pathname.startsWith('/tasks/" + activityTask
                            + "') && !!document.querySelector('[data-task-summary]')");
                }
                return html;
            } finally { socket.abort(); }
        } finally { if (browser.isAlive()) browser.destroyForcibly(); }
    }

    private static void awaitBrowser(BrowserCommands cdp, java.net.http.WebSocket socket, String condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            var result = cdp.call(socket, "Runtime.evaluate", java.util.Map.of("expression", condition, "returnByValue", true));
            if (result.path("result").path("value").asBoolean()) return;
            Thread.sleep(100);
        }
        throw new AssertionError("Browser condition did not hold: " + condition);
    }

    /** CDP viewport emulation avoids Chrome's minimum native window width on Windows. */
    private static class BrowserCommands implements java.net.http.WebSocket.Listener {
        final java.util.concurrent.BlockingQueue<String> messages = new java.util.concurrent.LinkedBlockingQueue<>();
        final StringBuilder fragments = new StringBuilder();
        final com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        int id;

        @Override public java.util.concurrent.CompletionStage<?> onText(java.net.http.WebSocket socket, CharSequence text, boolean last) {
            fragments.append(text);
            if (last) { messages.add(fragments.toString()); fragments.setLength(0); }
            socket.request(1);
            return null;
        }

        com.fasterxml.jackson.databind.JsonNode call(java.net.http.WebSocket socket, String method, java.util.Map<String, Object> params) throws Exception {
            int request = ++id;
            socket.sendText(mapper.writeValueAsString(java.util.Map.of("id", request, "method", method, "params", params)), true).get(5, TimeUnit.SECONDS);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (System.nanoTime() < deadline) {
                String message = messages.poll(1, TimeUnit.SECONDS);
                if (message == null) continue;
                var response = mapper.readTree(message);
                if (response.path("id").asInt() == request) {
                    assertThat(response.has("error")).as(method + ": " + response).isFalse();
                    return response.get("result");
                }
            }
            throw new AssertionError("Browser command timed out: " + method);
        }
    }

    private String task(String direction, String status, String phase) {
        String task = id();
        db.update("INSERT INTO transfer_task(id,caller_id,external_task_id,entry_type,direction,endpoint_id,endpoint_revision_id,notification_url,"
                + "canonical_request,raw_request,status,phase,next_run_at,created_at,updated_at) "
                + "VALUES (?,'test',?,'JSON',?,?,?,'http://127.0.0.1:1/notify','{}','{}',?,?,now()+interval '1 day',now(),now())",
                task, task, direction, endpoint, revision, status, phase);
        return task;
    }

    private static String id() { return UUID.randomUUID().toString(); }

    @AfterAll static void cleanup(@Autowired org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor scheduler) throws Exception {
        scheduler.destroy();
        if (!SCHEMA.matches("console_it_[a-f0-9]{32}")) throw new IllegalStateException("Unsafe schema");
        try (var connection = DriverManager.getConnection(URL, USER, PASSWORD); var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        }
    }
}
