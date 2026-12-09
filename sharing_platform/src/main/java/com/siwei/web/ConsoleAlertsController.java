package com.siwei.web;

import com.siwei.endpoint.EndpointRevision;
import com.siwei.endpoint.EndpointRevisionRepository;
import com.siwei.protocol.RemoteFileClientFactory;
import com.siwei.transfer.PullListenerService;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import javax.annotation.PreDestroy;
import javax.net.ssl.SSLException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ConsoleAlertsController {
    private static final Logger log = LoggerFactory.getLogger(ConsoleAlertsController.class);
    private final PullListenerService listeners;
    private final EndpointRevisionRepository revisions;
    private final RemoteFileClientFactory clients;
    private final ThreadPoolExecutor checks = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1), work -> {
                Thread thread = new Thread(work, "console-ftp-health");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.DiscardOldestPolicy());
    private volatile Check current = new Check(List.of());

    public ConsoleAlertsController(PullListenerService listeners, EndpointRevisionRepository revisions,
                                   RemoteFileClientFactory clients) {
        this.listeners = listeners;
        this.revisions = revisions;
        this.clients = clients;
    }

    @GetMapping("/services/scan-alerts")
    List<Map<String, Object>> scanAlerts() {
        return listeners.recentDiscoveries();
    }

    @PostMapping("/services/ftp-health")
    synchronized Map<String, Object> startFtpHealth() {
        var targets = revisions.findEnabledConnections(Set.of(EndpointRevision.Protocol.FTP, EndpointRevision.Protocol.FTPS));
        var ids = targets.stream().map(target -> target.id).collect(Collectors.toList());
        if (!current.pending || !current.revisions.equals(ids)) {
            Check next = new Check(ids);
            current = next;
            if (next.pending) checks.execute(() -> checkConnections(next, targets));
        }
        return ftpHealth();
    }

    @GetMapping("/services/ftp-health")
    Map<String, Object> ftpHealth() {
        Check check = current;
        boolean pending = check.pending;
        return Map.of("pending", pending, "failures", check.failures);
    }

    private void checkConnections(Check check, List<EndpointRevision> targets) {
        List<String> failures = new ArrayList<>();
        try {
            for (EndpointRevision target : targets) {
                if (check != current) return;
                boolean connected = false;
                try (var connection = clients.connect(target)) {
                    connected = true;
                } catch (IOException | RuntimeException error) {
                    if (connected) {
                        log.debug("FTP health session cleanup failed endpoint={} type={}", target.endpointId,
                                error.getClass().getSimpleName());
                        continue;
                    }
                    String reason = connectionFailure(error);
                    log.warn("FTP health login failed endpoint={} protocol={} reason={} type={}", target.endpointId,
                            target.protocol, reason, error.getClass().getSimpleName());
                    failures.add(target.name + "（" + reason + "）");
                    check.failures = List.copyOf(failures);
                }
            }
        } finally {
            check.pending = false;
        }
    }

    private static String connectionFailure(Exception error) {
        if (error instanceof UnknownHostException) return "域名解析失败";
        if (error instanceof ConnectException) return "无法建立网络连接";
        if (error instanceof SocketTimeoutException || "NO_PROGRESS_TIMEOUT".equals(error.getMessage())) return "连接超时";
        if (error instanceof SSLException) return "TLS 握手失败";
        String code = error.getMessage();
        if (code != null && code.matches("AUTHENTICATION_FTP_[0-9]{3}")) return "服务端拒绝登录";
        if ("PASSWORD_REENTRY_REQUIRED".equals(code) || "CREDENTIAL_MISSING".equals(code)) return "需要配置连接密码";
        if (code != null && code.startsWith("FTPS_")) return "FTPS 会话设置失败";
        return "连接初始化失败";
    }

    @PreDestroy void close() {
        checks.shutdownNow();
    }

    private static final class Check {
        final List<String> revisions;
        volatile List<String> failures = List.of();
        volatile boolean pending;

        Check(List<String> revisions) {
            this.revisions = revisions;
            this.pending = !revisions.isEmpty();
        }
    }
}
