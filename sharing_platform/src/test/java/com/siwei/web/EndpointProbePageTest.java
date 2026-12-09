package com.siwei.web;

import com.siwei.endpoint.*;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.jsoup.Jsoup;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(EndpointController.class)
@ActiveProfiles("test")
class EndpointProbePageTest {
    @Autowired MockMvc mvc;
    @MockBean EndpointService service;
    @MockBean EndpointProbeRepository probes;
    @MockBean ProbeRunner runner;
    @MockBean ConsoleOperations operations;

    @Test void olderTimeoutIsVisibleWithoutDiagnosticsOrCapabilities() throws Exception {
        fixture("FAILED", "CONNECT_OR_SESSION: TIMEOUT");
        var page = Jsoup.parse(html("/config/endpoints"));
        assertThat(page.select(".probe-failure-reason").text()).isEqualTo("连接或会话等待响应超时，诊断未记录具体阶段。");
        assertThat(page.select("details.diag-box")).isEmpty();
        assertThat(page.select(".cap-matrix")).isEmpty();
    }

    @Test void refreshUsesTheSameReasonAndRunningAndSuccessfulProbesOmitIt() throws Exception {
        String path = "/config/endpoints/demo/probe-status";
        fixture("FAILED", "CONNECT: FTPS_TLS_HANDSHAKE_TIMEOUT");
        assertThat(Jsoup.parse(html(path)).select(".probe-failure-reason").text())
                .isEqualTo("服务器已接受 AUTH TLS，但 TLS 握手超时。");
        fixture("FAILED", "CONNECT: AUTHENTICATION_FTP_530");
        assertThat(Jsoup.parse(html(path)).select(".probe-failure-reason").text())
                .isEqualTo("服务器拒绝登录（FTP 530）。");
        fixture("COMPLETED", "CONNECT: OK\nLIST: LIST_FTP_550");
        assertThat(Jsoup.parse(html(path)).select(".probe-failure-reason").text())
                .isEqualTo("列出源目录失败，服务器返回 FTP 550。");
        fixture("FAILED", "CONNECT: OK\nLIST: LIST_FTP_550\nSESSION: TIMEOUT");
        assertThat(Jsoup.parse(html(path)).select(".probe-failure-reason").text())
                .isEqualTo("已连接后的会话时等待服务器响应超时。");
        fixture("RUNNING", "CONNECT: OK");
        assertThat(Jsoup.parse(html(path)).select(".probe-failure-reason")).isEmpty();
        fixture("COMPLETED", "CONNECT: OK");
        var completed = Jsoup.parse(html(path));
        assertThat(completed.select(".probe-failure-reason")).isEmpty();
        assertThat(completed.text()).contains("连接成功");
    }

    @Test void endpointCardsUseFourColumnGridAndIconOnlyHeaderActions() throws Exception {
        var enabled = endpointFixture("ep-enabled", "主用节点", true, EndpointRevision.Protocol.FTPS);
        var disabled = endpointFixture("ep-disabled", "备用节点", false, EndpointRevision.Protocol.SFTP);
        when(service.list()).thenReturn(List.of(enabled, disabled));
        when(probes.findFirstByEndpointIdOrderByStartedAtDesc("ep-enabled")).thenReturn(Optional.empty());
        when(probes.findFirstByEndpointIdOrderByStartedAtDesc("ep-disabled")).thenReturn(Optional.empty());

        var page = Jsoup.parse(html("/config/endpoints"));
        assertThat(page.select("section.node-list.endpoint-grid")).hasSize(1);
        assertThat(page.select(".endpoint-grid article.node-card")).hasSize(2);

        var enabledActions = page.select("[data-endpoint-id='ep-enabled'] .endpoint-card-actions .btn-icon");
        assertThat(enabledActions).hasSize(3);
        assertThat(enabledActions.eachText()).isEmpty();
        assertThat(enabledActions.stream().map(el -> el.attr("aria-label"))).containsExactly("编辑", "停用", "测试连接");
        assertThat(enabledActions.stream().map(el -> el.attr("data-tooltip"))).containsExactly("编辑", "停用", "测试连接");
        assertThat(enabledActions.select("svg")).hasSize(3);
        assertThat(enabledActions.get(2).hasAttr("disabled")).isFalse();

        var disabledCard = page.selectFirst("[data-endpoint-id='ep-disabled']");
        assertThat(disabledCard.classNames()).contains("is-disabled");
        var disabledActions = disabledCard.select(".endpoint-card-actions .btn-icon");
        assertThat(disabledActions).hasSize(3);
        assertThat(disabledActions.eachText()).isEmpty();
        assertThat(disabledActions.stream().map(el -> el.attr("aria-label"))).containsExactly("编辑", "启用", "测试连接");
        assertThat(disabledActions.get(2).hasAttr("disabled")).isTrue();
    }

    private String html(String path) throws Exception {
        return mvc.perform(get(path)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
    }

    private void fixture(String status, String details) {
        var endpoint = endpointFixture("demo", "本机 FTPS", true, EndpointRevision.Protocol.FTPS);
        var probe = new EndpointProbe(); probe.revisionId = "revision-demo"; probe.status = status;
        probe.startedAt = Instant.parse("2026-12-08T00:00:00Z"); probe.details = details;
        when(service.list()).thenReturn(List.of(endpoint));
        when(probes.findFirstByEndpointIdOrderByStartedAtDesc(endpoint.id)).thenReturn(Optional.of(probe));
    }

    private Endpoint endpointFixture(String id, String name, boolean enabled, EndpointRevision.Protocol protocol) {
        var endpoint = new Endpoint(); endpoint.id = id; endpoint.enabled = enabled;
        var revision = new EndpointRevision(); revision.id = "revision-" + id; revision.name = name;
        revision.protocol = protocol; revision.host = "127.0.0.1"; revision.port = protocol == EndpointRevision.Protocol.SFTP ? 22 : 21;
        when(service.current(endpoint.id)).thenReturn(revision);
        return endpoint;
    }
}
