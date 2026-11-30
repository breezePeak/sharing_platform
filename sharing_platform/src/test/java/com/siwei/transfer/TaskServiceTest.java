package com.siwei.transfer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.siwei.endpoint.*;
import java.util.*;
import org.junit.jupiter.api.Test;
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
    private final TaskService service;

    TaskServiceTest() {
        TransferSettings.Caller caller = new TransferSettings.Caller();
        caller.setEndpointIds(Set.of("endpoint"));
        caller.setNotificationUrl("http://127.0.0.1:9000/ack");
        settings.setCallers(Map.of("test", caller));
        service = new TaskService(json, db, tasks, products, notifications,
                mock(PlatformTransactionManager.class), settings, endpoints, revisions, new EndpointSettings(), List.of(), new PullSettings(),
                mock(PullStore.class), mock(PullListenerService.class), mock(PushRouteService.class), mock(PushCallbackService.class), mock(PullSchedulerCallbacks.class));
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

    @Test void resolvesTheSoleCallerAndRejectsAmbiguousOrUnknownCallers() {
        assertThat(service.resolveCaller(null)).isEqualTo("test");
        assertThat(service.resolveCaller("test")).isEqualTo("test");
        assertThatThrownBy(() -> service.resolveCaller("unknown"))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("CALLER_NOT_CONFIGURED");
        settings.setCallers(Map.of("test", settings.getCallers().get("test"), "other", new TransferSettings.Caller()));
        assertThat(service.resolveCaller("other")).isEqualTo("other");
        assertThatThrownBy(() -> service.resolveCaller(null))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("CALLER_REQUIRED");
        settings.setCallers(Map.of());
        assertThatThrownBy(() -> service.resolveCaller(null)).isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(((ResponseStatusException) e).getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
    }

    @Test void noProductionProcessorCannotPersistAnUnrunnableTask() {
        String request = "{\"taskId\":\"a\",\"direction\":\"PUSH\",\"endpointId\":\"endpoint\",\"sourceRoot\":\"local\",\"targetPath\":\"a\",\"products\":[{\"productId\":\"p\",\"productPath\":\"p\"}]}";
        assertThatThrownBy(() -> service.accept("test", service.parseJson(request), request, "JSON"))
                .isInstanceOf(ResponseStatusException.class).satisfies(e -> assertThat(((ResponseStatusException) e).getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
        verifyNoInteractions(db);
    }

    @Test void injectedIdentifierAndUnknownFieldsAreRejectedBeforeDatabaseAccess() {
        String injected = "{\"taskId\":\"x'; DROP TABLE transfer_task;--\",\"direction\":\"PUSH\",\"endpointId\":\"endpoint\"}";
        String unknown = "{\"taskId\":\"ok\",\"direction\":\"PUSH\",\"endpointId\":\"endpoint\",\"callbackUrl\":\"http://evil\"}";
        assertThatThrownBy(() -> service.accept("test", service.parseJson(injected), injected, "JSON"))
                .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.accept("test", service.parseJson(unknown), unknown, "JSON"))
                .isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(db);
    }

    @Test void fileCountMustMatchProductCount() {
        String request = "{\"taskId\":\"count\",\"direction\":\"PUSH\",\"endpointId\":\"endpoint\",\"sourceRoot\":\"local\",\"targetPath\":\"a\",\"fileCount\":2,\"products\":[{\"productId\":\"p\",\"productPath\":\"p\"}]}";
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
                mock(PlatformTransactionManager.class), settings, endpoints, revisions,
                new EndpointSettings(), List.of(processor), new PullSettings(), mock(PullStore.class), mock(PullListenerService.class),
                mock(PushRouteService.class), mock(PushCallbackService.class), mock(PullSchedulerCallbacks.class));
        String request = "{\"taskId\":\"stopped\",\"direction\":\"PUSH\",\"endpointId\":\"endpoint\",\"sourceRoot\":\"local\",\"targetPath\":\"a\",\"products\":[{\"productId\":\"p\",\"productPath\":\"p\"}]}";
        assertThatThrownBy(() -> stopped.accept("test", stopped.parseJson(request), request, "JSON"))
                .isInstanceOf(ResponseStatusException.class).satisfies(e -> assertThat(((ResponseStatusException) e).getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
        verifyNoInteractions(db);
    }
}
