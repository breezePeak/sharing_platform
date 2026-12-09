package com.siwei.web;

import com.siwei.endpoint.Endpoint;
import com.siwei.endpoint.EndpointRevision;
import com.siwei.endpoint.EndpointService;
import com.siwei.protocol.ControlledPaths;
import com.siwei.transfer.PullListenerService;
import com.siwei.transfer.PullSettings;
import com.siwei.transfer.PushCallbackService;
import com.siwei.transfer.PushRouteService;
import com.siwei.transfer.RouteProbeService;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jsoup.Jsoup;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = {TransferConfigController.class, PullRouteController.class, PullSourceController.class})
@Import({EndpointCsrfFilter.class, TraceFilter.class, WebErrors.class})
@ActiveProfiles("test")
class TransferConfigControllerTest {
    @Autowired MockMvc mvc;
    @MockBean EndpointService endpoints;
    @MockBean PushRouteService routes;
    @MockBean PushCallbackService callbacks;
    @MockBean PullListenerService listeners;
    @MockBean RouteProbeService routeProbes;

    @Test
    void listsLocalDirectoriesWithoutLinksAndSupportsRootFallback(@TempDir Path root) throws Exception {
        Path alpha = Files.createDirectory(root.resolve("alpha"));
        Files.createDirectory(root.resolve("beta"));
        Files.writeString(root.resolve("ignored.txt"), "file");
        try {
            Files.createSymbolicLink(root.resolve("linked"), alpha);
        } catch (Exception ignored) {
            // Windows 无开发者权限时跳过符号链接创建
        }

        var listing = ControlledPaths.listLocalDirectories(root.toString(), false);
        assertThat(listing.get("path")).isEqualTo(root.toRealPath().toString());
        assertThat(listing.get("selectable")).isEqualTo(true);
        @SuppressWarnings("unchecked")
        var items = (List<Map<String, String>>) listing.get("items");
        assertThat(items).extracting(item -> item.get("name")).containsExactly("alpha", "beta");

        var fallback = ControlledPaths.listLocalDirectories(root.resolve("missing/sub").toString(), false);
        assertThat(fallback.get("path")).isEqualTo(root.toRealPath().toString());

        var roots = ControlledPaths.listLocalDirectories("", false);
        @SuppressWarnings("unchecked")
        var rootItems = (List<Map<String, String>>) roots.get("items");
        assertThat(rootItems).isNotEmpty();
        assertThat(roots.get("parent")).isNull();
    }

    @Test
    void localDirectoriesEndpointRequiresCsrfAndReturnsSubdirectories(@TempDir Path root) throws Exception {
        Files.createDirectory(root.resolve("sub-dir"));
        Files.writeString(root.resolve("plain.bin"), "payload");

        mvc.perform(post("/config/local-directories").param("path", root.toString()))
                .andExpect(status().isForbidden());

        var session = new MockHttpSession();
        session.setAttribute(EndpointCsrfFilter.TOKEN, "csrf-token");
        mvc.perform(post("/config/local-directories").session(session).param("_csrf", "csrf-token")
                        .param("path", root.toString()).param("writable", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.path").value(root.toRealPath().toString()))
                .andExpect(jsonPath("$.selectable").value(true))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].name").value("sub-dir"));
    }

    @Test
    void pushAndPullFormsRenderInlineEditableInputsAndLocalPickerWithoutPortRestriction() throws Exception {
        var endpoint = new Endpoint();
        endpoint.id = "ep-1";
        var currentEndpoint = new EndpointRevision();
        currentEndpoint.endpointId = "ep-1";
        currentEndpoint.name = "测试FTP";
        currentEndpoint.protocol = EndpointRevision.Protocol.FTP;
        when(endpoints.list()).thenReturn(List.of(endpoint));
        when(endpoints.current("ep-1")).thenReturn(currentEndpoint);

        var pullFormRow = Map.<String, Object>of(
                "definition", new PullSettings.Source(),
                "name", "",
                "period_seconds", 30,
                "initial_mode", "BASELINE_ONLY",
                "enabled", false,
                "edit_version", 0);
        when(listeners.routeForm(any(), any())).thenReturn(pullFormRow);
        when(listeners.routeEndpoints()).thenReturn(List.of());
        when(listeners.sourceEndpoints()).thenReturn(List.of());
        when(listeners.sourceRecipients()).thenReturn(Map.of("caller", Set.of("ep-1")));
        when(listeners.sourceCallers()).thenReturn(Map.of());

        String pushHtml = mvc.perform(get("/config/push/routes/new")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(pushHtml).doesNotContain("打开本机管理页面");
        var pushDoc = Jsoup.parse(pushHtml);
        assertThat(pushDoc.selectFirst("#push-source").hasAttr("readonly")).isFalse();
        assertThat(pushDoc.select("#push-source").parents().first().hasClass("input-with-action")).isTrue();
        assertThat(pushDoc.select("[data-local-picker=push-source]")).hasSize(1);
        assertThat(pushDoc.select("[data-remote-picker=push-target]")).hasSize(1);
        assertThat(pushDoc.select("[data-route-test=push]")).hasSize(1);
        assertThat(pushDoc.selectFirst("#local-directories")).isNotNull();

        String pullHtml = mvc.perform(get("/config/routes/pull/new")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(pullHtml).doesNotContain("打开本机管理页面");
        var pullDoc = Jsoup.parse(pullHtml);
        assertThat(pullDoc.selectFirst("#sourcePath").attr("type")).isNotEqualTo("hidden");
        assertThat(pullDoc.selectFirst("#localRoot").hasAttr("readonly")).isFalse();
        assertThat(pullDoc.select("#sourcePath").parents().first().hasClass("input-with-action")).isTrue();
        assertThat(pullDoc.select("#localRoot").parents().first().hasClass("input-with-action")).isTrue();
        assertThat(pullDoc.select("[data-remote-picker=sourcePath]")).hasSize(1);
        assertThat(pullDoc.select("[data-local-picker=localRoot]")).hasSize(1);
        assertThat(pullDoc.select("[data-route-test=pull]")).hasSize(1);
        assertThat(pullDoc.selectFirst("#local-directories")).isNotNull();

        String sourceHtml = mvc.perform(get("/config/routes/pull-sources/new")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(sourceHtml).doesNotContain("打开本机管理页面");
        var sourceDoc = Jsoup.parse(sourceHtml);
        assertThat(sourceDoc.selectFirst("#localRoot").hasAttr("readonly")).isFalse();
        assertThat(sourceDoc.select("#localRoot").parents().first().hasClass("input-with-action")).isTrue();
        assertThat(sourceDoc.select("[data-local-picker=localRoot]")).hasSize(1);
    }

    @Test
    void pushAndPullRouteTestEndpointsRequireCsrfAndDelegateToProbeService() throws Exception {
        when(routeProbes.testPush("P6D-01", null, null, null))
                .thenReturn(Map.of("ok", true, "summary", "测试全部通过", "checks", List.of()));
        when(routeProbes.testPull(null, "ep-1", "/incoming", "D:/pull"))
                .thenReturn(Map.of("ok", true, "summary", "测试全部通过", "checks", List.of()));

        mvc.perform(post("/config/push/routes/test").param("type", "P6D-01"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/config/routes/pull/test").param("endpointId", "ep-1"))
                .andExpect(status().isForbidden());

        var session = new MockHttpSession();
        session.setAttribute(EndpointCsrfFilter.TOKEN, "csrf-token");

        mvc.perform(post("/config/push/routes/test").session(session).param("_csrf", "csrf-token").param("type", "P6D-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.summary").value("测试全部通过"));

        mvc.perform(post("/config/routes/pull/test").session(session).param("_csrf", "csrf-token")
                        .param("endpointId", "ep-1").param("sourcePath", "/incoming").param("localRoot", "D:/pull"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true));

        mvc.perform(post("/config/push/routes").session(session).param("_csrf", "csrf-token")
                        .param("type", "P6D-01").param("endpointId", "ep-1").param("sourceRoot", "D:/push")
                        .param("targetRoot", "/out").param("enabled", "true"))
                .andExpect(status().is3xxRedirection());
        org.mockito.Mockito.verify(routes).save("P6D-01", "ep-1", "D:/push", "/out", true, false, 0);
    }
}
