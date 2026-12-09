package com.siwei.transfer;

import com.siwei.ProtocolServers;
import com.siwei.TestCredentialKeys;
import com.siwei.endpoint.CredentialCipher;
import com.siwei.endpoint.Endpoint;
import com.siwei.endpoint.EndpointRepository;
import com.siwei.endpoint.EndpointRevision;
import com.siwei.endpoint.EndpointService;
import com.siwei.protocol.RemoteFileClientFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RouteProbeServiceTest {
    @TempDir Path tempDir;

    @Test
    @SuppressWarnings("unchecked")
    void pushAndPullRouteTestsVerifyRealSftpAndCleanTemporaryProbeFiles() throws Exception {
        Path remoteRoot = Files.createDirectory(tempDir.resolve("remote"));
        Path localSource = Files.createDirectory(tempDir.resolve("local-push"));
        Path localPull = Files.createDirectory(tempDir.resolve("local-pull"));
        Files.writeString(localSource.resolve("sample.bin"), "non-empty");

        try (ProtocolServers server = new ProtocolServers(remoteRoot, EndpointRevision.Protocol.SFTP, ProtocolServers.Mode.NORMAL)) {
            CredentialCipher cipher = TestCredentialKeys.cipher();
            EndpointRevision revision = new EndpointRevision();
            revision.id = "rev-1";
            revision.endpointId = "ep-1";
            revision.revision = 1;
            revision.name = "SFTP 节点";
            revision.protocol = EndpointRevision.Protocol.SFTP;
            revision.host = "127.0.0.1";
            revision.port = server.port;
            revision.username = "tester";
            revision.auth = EndpointRevision.Auth.PASSWORD;
            revision.fingerprint = server.fingerprint;
            revision.timeoutSeconds = 5;
            revision.concurrency = 2;
            setSecret(revision, cipher.encrypt(ProtocolServers.PASSWORD, revision.id));

            Endpoint endpoint = new Endpoint();
            endpoint.id = "ep-1";
            endpoint.enabled = true;

            EndpointRepository endpoints = mock(EndpointRepository.class);
            EndpointService endpointService = mock(EndpointService.class);
            PushRouteService pushRoutes = mock(PushRouteService.class);
            PullListenerService pullListeners = mock(PullListenerService.class);
            when(endpoints.findById("ep-1")).thenReturn(Optional.of(endpoint));
            when(endpointService.current("ep-1")).thenReturn(revision);

            RouteProbeService service = new RouteProbeService(
                    endpoints, endpointService, pushRoutes, pullListeners,
                    new RemoteFileClientFactory(cipher));

            Map<String, Object> pushOk = service.testPush(null, "ep-1", localSource.toString(), "/probe");
            assertThat(pushOk.get("ok")).isEqualTo(true);
            List<Map<String, Object>> pushChecks = (List<Map<String, Object>>) pushOk.get("checks");
            assertThat(pushChecks).extracting(c -> c.get("name"))
                    .containsExactly("本地源目录", "远端连接与认证", "远程目标目录", "写入文件", "完整性回读", "重命名与清理");
            assertThat(pushChecks).allMatch(c -> Boolean.TRUE.equals(c.get("passed")));
            try (var files = Files.list(remoteRoot.resolve("probe"))) {
                assertThat(files.count()).isZero();
            }

            Map<String, Object> pushMissingTargetDir = service.testPush(null, "ep-1", localSource.toString(), "/missing-target");
            assertThat(pushMissingTargetDir.get("ok")).isEqualTo(false);
            List<Map<String, Object>> missingChecks = (List<Map<String, Object>>) pushMissingTargetDir.get("checks");
            assertThat(missingChecks).filteredOn(c -> "远程目标目录".equals(c.get("name")))
                    .singleElement().satisfies(c -> assertThat(c.get("passed")).isEqualTo(false));

            Map<String, Object> pullOk = service.testPull(null, "ep-1", "/probe", localPull.toString());
            assertThat(pullOk.get("ok")).isEqualTo(true);
            List<Map<String, Object>> pullChecks = (List<Map<String, Object>>) pullOk.get("checks");
            assertThat(pullChecks).extracting(c -> c.get("name"))
                    .containsExactly("本地落地目录", "远端连接与认证", "远端监听目录");
            assertThat(pullChecks).allMatch(c -> Boolean.TRUE.equals(c.get("passed")));

            endpoint.enabled = false;
            Map<String, Object> disabled = service.testPush(null, "ep-1", localSource.toString(), "/");
            assertThat(disabled.get("ok")).isEqualTo(false);
        }
    }

    private static void setSecret(EndpointRevision revision, String encrypted) throws Exception {
        var field = EndpointRevision.class.getDeclaredField("secret");
        field.setAccessible(true);
        field.set(revision, encrypted);
    }
}
