package com.siwei;

import com.siwei.web.PageController;
import com.siwei.transfer.TaskStatistics;
import com.siwei.web.TraceFilter;
import com.siwei.web.WebErrors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(controllers = {PageController.class, PageTest.FailureController.class})
@Import({TraceFilter.class, WebErrors.class, PageTest.FailureController.class})
@org.springframework.test.context.ActiveProfiles("test")
class PageTest {
    @Autowired MockMvc mvc;
    @org.springframework.boot.test.mock.mockito.MockBean com.siwei.transfer.ConsoleQueryService console;
    @org.springframework.boot.test.mock.mockito.MockBean com.siwei.web.ConsoleOperations operations;

    @org.junit.jupiter.api.BeforeEach
    void emptyStatistics() {
        when(console.statistics(anyString(), anyString(), anyString(), any(), any(), anyString())).thenAnswer(call ->
                new TaskStatistics(TaskStatistics.periods(call.getArgument(3), call.getArgument(4), call.getArgument(5)), java.util.List.of()));
        when(console.activity(anyInt(), anyInt())).thenReturn(java.util.Map.of("liveTasks", java.util.List.of(),
                "pendingDiscoveries", java.util.List.of(), "moreLiveTasks", false, "moreDiscoveries", false));
    }

    @Test void taskStatisticsUseBeijingDefaultsAndRejectInvalidPeriodsAndDates() throws Exception {
        var today = java.time.LocalDate.now(TaskStatistics.ZONE);
        mvc.perform(get("/tasks")).andExpect(status().isOk())
                .andExpect(model().attribute("since", today.minusDays(29).toString()))
                .andExpect(model().attribute("until", today.toString()))
                .andExpect(model().attribute("period", "day"))
                .andExpect(content().string(containsString("查看趋势数据表")))
                .andExpect(content().string(containsString("/js/task-statistics.js")))
                .andExpect(content().string(containsString("所选范围暂无任务")));
        verify(console).tasks("", "", "", today.minusDays(29).atStartOfDay(TaskStatistics.ZONE).toInstant(),
                today.plusDays(1).atStartOfDay(TaskStatistics.ZONE).toInstant(), 0);
        mvc.perform(get("/tasks").param("since", "2026-11-30").param("until", "2026-12-01").param("period", "week"))
                .andExpect(status().isOk());
        verify(console).tasks("", "", "", java.time.Instant.parse("2026-11-29T16:00:00Z"),
                java.time.Instant.parse("2026-12-01T16:00:00Z"), 0);
        mvc.perform(get("/tasks").param("period", "year")).andExpect(status().isBadRequest())
                .andExpect(content().string(containsString("统计周期无效")));
        mvc.perform(get("/tasks").param("since", "2024-01-01").param("until", "2025-01-01"))
                .andExpect(status().isBadRequest()).andExpect(content().string(containsString("366 个统计周期")));
        mvc.perform(get("/tasks").param("since", "2026-12-02").param("until", "2026-12-01"))
                .andExpect(status().isBadRequest()).andExpect(content().string(containsString("日期范围无效")));
        mvc.perform(get("/tasks").param("since", "bad-date")).andExpect(status().isBadRequest());
    }

    @Test void taskStatisticsRenderExactBytesAndPreserveFiltersOnPagination() throws Exception {
        var row = new java.util.HashMap<String, Object>();
        row.putAll(java.util.Map.of("id", "task-1", "external_task_id", "external-1", "direction", "PUSH", "protocol", "FTP",
                "endpoint_name", "本机", "source", "source", "known", false, "status", "SUCCEEDED", "display", "SUCCEEDED", "phase", "COMPLETE"));
        row.put("notices", java.util.Map.of("pending", 0L, "pending_legacy", 0L, "failed", 0L, "total", 0L));
        row.put("acceptance_status", "NOT_STARTED");
        row.put("created_at", java.sql.Timestamp.from(java.time.Instant.parse("2026-11-30T16:00:00Z")));
        when(console.tasks(anyString(), anyString(), anyString(), any(), any(), anyInt()))
                .thenReturn(java.util.Collections.nCopies(26, row));
        doReturn(new TaskStatistics(java.util.List.of(java.time.LocalDate.parse("2026-12-01")), java.util.List.of(java.util.Map.of(
                "bucket", "2026-12-01", "direction", "PUSH", "total", 30, "succeeded", 30, "failed", 0, "bytes", "9007199254740993"))))
                .when(console).statistics(anyString(), anyString(), anyString(), any(), any(), anyString());
        var result = mvc.perform(get("/tasks").param("since", "2026-12-01").param("until", "2026-12-01")
                .param("period", "month").param("direction", "PUSH").param("endpoint", "ep").param("status", "SUCCEEDED"))
                .andExpect(status().isOk()).andReturn();
        var doc = org.jsoup.Jsoup.parse(result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
        assertThat(doc.selectFirst("[data-stat-total]").text()).isEqualTo("30");
        assertThat(doc.selectFirst("[data-stat-bytes]").text()).isEqualTo("9007199254740993 B");
        assertThat(doc.selectFirst("[data-trend-row]").attr("data-bytes")).isEqualTo("9007199254740993");
        assertThat(doc.select(".pagination-bar a").attr("href")).contains("page=1", "period=month", "direction=PUSH", "endpoint=ep",
                "status=SUCCEEDED", "since=2026-12-01", "until=2026-12-01");
        assertThat(doc.text()).contains("2026-12-01 00:00:00 北京时间");
    }

    @Test
    void pagesAreDirectlyAccessibleAndRenderHonestEmptyStates() throws Exception {
        String consoleScript;
        try (var script = getClass().getResourceAsStream("/static/js/console.js")) {
            consoleScript = "/js/console-" + org.springframework.util.DigestUtils.md5DigestAsHex(script) + ".js";
        }
        for (String page : new String[] {"/services", "/tasks"}) {
            mvc.perform(get(page)).andExpect(status().isOk())
                    .andExpect(content().string(containsString(page.equals("/services") ? "暂无配置服务" : "当前筛选下暂无任务")))
                    .andExpect(content().string(containsString("/css/app.css")))
                    .andExpect(content().string(containsString("src=\"" + consoleScript + "\"")))
                    .andExpect(content().string(containsString("data-scan-url=\"/services/scan-alerts\"")))
                    .andExpect(content().string(containsString("data-task-url=\"/tasks/SCAN_TASK_ID\"")))
                    .andExpect(content().string(containsString("data-ftp-url=\"/services/ftp-health\"")))
                    .andExpect(content().string(not(containsString("/login"))));
        }
        mvc.perform(get(consoleScript)).andExpect(status().isOk())
                .andExpect(content().string(containsString("function renderScan()")));
        mvc.perform(get("/")).andExpect(redirectedUrl("/services"));
        mvc.perform(get("/config")).andExpect(redirectedUrl("/config/endpoints"));
        mvc.perform(get("/login")).andExpect(status().isNotFound());
    }

    @Test
    void traceIdsAreGeneratedByTheServerAndStylesAreLocal() throws Exception {
        mvc.perform(get("/services").header("X-Trace-Id", "untrusted"))
                .andExpect(header().exists("X-Trace-Id"))
                .andExpect(header().string("X-Trace-Id", not("untrusted")));
        mvc.perform(get("/css/app.css")).andExpect(status().isOk());
    }

    @Test
    void configurationRedirectDoesNotAcceptWrites() throws Exception {
        var visit = mvc.perform(get("/config")).andReturn();
        var session = (org.springframework.mock.web.MockHttpSession) visit.getRequest().getSession(false);
        String csrf = (String) session.getAttribute(com.siwei.web.EndpointCsrfFilter.TOKEN);
        mvc.perform(post("/config").session(session).param("_csrf", csrf)).andExpect(status().isMethodNotAllowed());
    }

    @Test
    void errorsHideSecretsAndInvalidParametersHaveUsefulMessage() throws Exception {
        mvc.perform(get("/test/failure")).andExpect(status().isInternalServerError())
                .andExpect(content().string(containsString("追踪编号")))
                .andExpect(content().string(not(containsString("database-password-canary"))))
                .andExpect(content().string(not(containsString("IllegalStateException"))));
        mvc.perform(get("/test/parameters").param("count", "invalid"))
                .andExpect(status().isBadRequest()).andExpect(content().string(containsString("请求参数无效")));
        mvc.perform(get("/test/parameters")).andExpect(status().isBadRequest());
        mvc.perform(get("/test/parameters").param("count", "1")).andExpect(status().isNoContent());
    }

    @Controller
    static class FailureController {
        @GetMapping("/test/failure")
        String failure() {
            throw new IllegalStateException("database-password-canary");
        }

        @GetMapping("/test/parameters")
        @ResponseStatus(HttpStatus.NO_CONTENT)
        void parameters(@RequestParam int count) { }
    }
}
