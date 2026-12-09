package com.siwei.transfer;

import com.fasterxml.jackson.databind.*;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import javax.annotation.PreDestroy;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Component
@org.springframework.context.annotation.DependsOn("startupRecovery")
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = "platform.recovery.dispatch-enabled", matchIfMissing = true)
public class NotificationDispatcher {
    private static final Logger log = LoggerFactory.getLogger(NotificationDispatcher.class);
    private final TransferJpa db;
    private final TransferNotificationRepository notificationRecords;
    private final ObjectMapper json;
    private final int maxAttempts;
    private final TransactionTemplate tx;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final ThreadPoolExecutor sender = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new SynchronousQueue<>(), r -> {
        Thread thread = new Thread(r, "notification-sender"); thread.setDaemon(true); return thread;
    }, new ThreadPoolExecutor.DiscardPolicy());
    private final ExecutorService readers = Executors.newCachedThreadPool(r -> {
        Thread thread = new Thread(r, "notification-ack"); thread.setDaemon(true); return thread;
    });

    public NotificationDispatcher(TransferJpa db, TransferNotificationRepository notificationRecords,
                                  ObjectMapper json, TransferSettings settings,
                                  org.springframework.transaction.PlatformTransactionManager manager) {
        this.db = db; this.notificationRecords = notificationRecords; this.json = json;
        this.tx = new TransactionTemplate(manager);
        this.maxAttempts = Math.max(1, Math.min(20, settings.getNotificationAttempts()));
    }

    @Scheduled(fixedDelay = 1000)
    public void schedulePoll() {
        sender.execute(() -> {
            try { poll(); }
            catch (RuntimeException error) { log.warn("notification poll failed type={}", error.getClass().getSimpleName()); }
        });
    }

    public void poll() {
        List<Map<String, Object>> due = db.dueNotifications();
        for (Map<String, Object> row : due) {
            if (Thread.currentThread().isInterrupted()) return;
            send(row);
        }
    }

    private void send(Map<String, Object> row) {
        String id = (String) row.get("id"), taskId = (String) row.get("task_id");
        String claim = UUID.randomUUID().toString();
        int updated = db.claimNotification(id, claim);
        if (updated == 0) return;
        String protocol = (String) row.get("protocol");
        boolean schedulerXml = LegacyXml.SCHEDULER_PROTOCOL.equals(protocol);
        String error = null, ack = null;
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create((String) row.get("recipient_url")))
                    .timeout(Duration.ofSeconds(10)).header("Content-Type", protocol.equals("JSON") ? "application/json" : "application/xml")
                    .POST(HttpRequest.BodyPublishers.ofString((String) row.get("payload"))).build();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            CompletableFuture<HttpResponse<InputStream>> pending = client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
            HttpResponse<InputStream> response;
            try { response = pending.get(remaining(deadline), TimeUnit.NANOSECONDS); }
            catch (Exception e) { pending.cancel(true); throw e; }
            try (InputStream stream = response.body()) {
                if (response.statusCode() < 200 || response.statusCode() >= 300) error = "HTTP " + response.statusCode();
                else if (schedulerXml) ack = "HTTP " + response.statusCode();
                else {
                    Future<byte[]> reading = readers.submit(() -> stream.readNBytes(4097));
                    String body;
                    try {
                        byte[] bytes = reading.get(remaining(deadline), TimeUnit.NANOSECONDS);
                        if (bytes.length > 4096) throw new IllegalStateException("ACK_TOO_LARGE");
                        body = new String(bytes, StandardCharsets.UTF_8);
                    } catch (Exception e) { reading.cancel(true); pending.cancel(true); throw e; }
                    if (protocol.equals("XML")) {
                        if (!LegacyXml.ack(body, id, taskId)) throw new IllegalStateException("ACK_MISMATCH");
                    } else {
                        JsonNode parsed = json.readTree(body);
                        if (!parsed.path("accepted").isBoolean() || !parsed.path("accepted").asBoolean()
                                || !id.equals(parsed.path("notificationId").asText())
                                || !taskId.equals(parsed.path("taskRecordId").asText())) throw new IllegalStateException("ACK_MISMATCH");
                    }
                    ack = body;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); error = "INTERRUPTED";
        } catch (Exception e) {
            Throwable cause = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
            if (error == null && ack == null) error = cause.getClass().getSimpleName();
        }
        if (ack != null) {
            String acceptedAck = ack;
            try {
                tx.executeWithoutResult(status -> {
                    int marked = db.ackNotification(id, claim, acceptedAck, schedulerXml);
                    if (marked == 1 && !schedulerXml) db.resumeAfterPrecheck(taskId, id);
                });
            } catch (RuntimeException persistenceFailure) {
                log.warn("notification ACK persistence failed id={} type={}", id, persistenceFailure.getClass().getSimpleName());
            }
        } else {
            int attempts = notificationRecords.findById(id).orElseThrow().attempts;
            String nextStatus = attempts >= maxAttempts ? "NEEDS_ATTENTION" : "RETRY_WAIT";
            long delay = Math.min(300, 1L << Math.min(8, attempts));
            db.retryNotification(id, claim, nextStatus, java.sql.Timestamp.from(Instant.now().plusSeconds(delay)), error);
        }
    }
    private static long remaining(long deadline) throws TimeoutException {
        long nanos = deadline - System.nanoTime();
        if (nanos <= 0) throw new TimeoutException("ACK_DEADLINE");
        return nanos;
    }
    @PreDestroy public void close() {
        sender.shutdownNow();
        readers.shutdownNow();
    }
}
