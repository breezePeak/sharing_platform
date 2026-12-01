package com.siwei.web;

import com.siwei.endpoint.EndpointRevision;
import com.siwei.endpoint.EndpointRevisionRepository;
import com.siwei.protocol.RemoteFileClientFactory;
import com.siwei.transfer.PullListenerService;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import javax.annotation.PreDestroy;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ConsoleAlertsController {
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
                try (var connection = clients.connect(target)) {
                    // Connecting authenticates and sets up the configured protocol.
                } catch (IOException | RuntimeException error) {
                    failures.add(target.name);
                    check.failures = List.copyOf(failures);
                }
            }
        } finally {
            check.pending = false;
        }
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
