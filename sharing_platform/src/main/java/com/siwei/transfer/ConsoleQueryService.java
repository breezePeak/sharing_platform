package com.siwei.transfer;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ConsoleQueryService {
    public static final int PAGE_SIZE = 25;
    private static final String TASK = "SELECT t.id,t.external_task_id,t.listener_id,t.listener_revision,t.trigger_type,t.caller_id,"
            + "t.direction,t.status,t.phase,t.acceptance_status,t.error_type,t.error_detail,t.created_at,t.updated_at,t.next_run_at,t.attempts,"
            + "t.current_file,t.read_only_recheck,t.reconcile_attempts,t.push_publish_intent,t.push_target_root,t.push_source_root,t.push_manifest_sha256,"
            + "t.pull_scan_complete,"
            + "(cast(t.pull_config AS json)->>'xmlFeedbackUrl') IS NOT NULL AS pull_center_callback,r.name AS endpoint_name,r.protocol,r.host,r.port,r.revision,"
            + "r.read_root,r.write_root,cast(t.push_route_snapshot AS json)->>'version' AS route_version,"
            + "cast(t.pull_config AS json)->>'recipientId' AS recipient_id,cast(t.pull_config AS json)->>'localRoot' AS target_ref,"
            + "coalesce(cast(t.pull_config AS json)->>'requestPath',cast(t.canonical_request AS json)->>'sourcePath') AS source_path,"
            + "cast(t.canonical_request AS json)->>'targetPath' AS requested_target,"
            + "coalesce(cast(t.pull_config AS json)->>'sourceId',cast(t.canonical_request AS json)->>'sourceCode',t.caller_id) AS source "
            + "FROM transfer_task t JOIN endpoint_revision r ON r.id=t.endpoint_revision_id ";
    private static final String NOTICES = "(n.task_id=? OR n.transfer_id IN (SELECT transfer_id FROM pull_task_transfer WHERE task_id=?))";
    private static final String CENTER_NOTICE = "n.protocol='" + LegacyXml.SCHEDULER_PROTOCOL + "'";
    private static final String RETRYABLE = "n.claim_id IS NULL AND n.last_error IS DISTINCT FROM ? AND "
            + "(n.status IN ('NEEDS_ATTENTION','RETRY_WAIT') OR (n.stage='PRECHECK' AND n.status='ACKED' AND NOT (" + CENTER_NOTICE + ")))";
    private static final String ACTIVITY_STATES = "'RUNNING','QUEUED','WAITING_SOURCE','WAITING_FEEDBACK','WAITING_ACCEPTANCE','RECONCILING'";

    private final PullStore db;
    private final PullListenerService listeners;
    private final TransferCallers registry;
    private final PushRouteService pushRoutes;
    private final PushCallbackService pushCallbacks;

    public ConsoleQueryService(PullStore db, PullListenerService listeners,
                               TransferCallers registry, PushRouteService pushRoutes,
                               PushCallbackService pushCallbacks) {
        this.db = db; this.listeners = listeners;
        this.registry = registry; this.pushRoutes = pushRoutes; this.pushCallbacks = pushCallbacks;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> services() {
        var rows = db.rows("SELECT e.id,e.enabled,r.name,r.protocol,r.host,r.port,r.revision,p.status AS probe_status,p.can_read,"
                + "p.can_write,p.verified,p.can_rename,p.details,p.finished_at,p.started_at,"
                + "coalesce(p.revision_id<>r.id OR p.finished_at<now()-interval '15 minutes',false) AS stale "
                + "FROM endpoint e JOIN endpoint_revision r ON r.endpoint_id=e.id AND r.revision=e.revision "
                + "LEFT JOIN LATERAL (SELECT * FROM endpoint_probe WHERE endpoint_id=e.id ORDER BY started_at DESC LIMIT 1) p ON true "
                + "ORDER BY r.name,e.id");
        Map<Object, List<Map<String, Object>>> grouped = new HashMap<>();
        for (var listener : listeners.list()) grouped.computeIfAbsent(listener.get("endpoint_id"), key -> new ArrayList<>()).add(listener);
        for (var row : rows) row.put("listeners", grouped.getOrDefault(row.get("id"), List.of()));
        return rows;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> taskSummary() {
        var row = new LinkedHashMap<>(db.one(
                "SELECT count(*) FILTER (WHERE status IN ('QUEUED','RUNNING','WAITING_FEEDBACK')) AS active,"
                + "count(*) FILTER (WHERE status IN ('RECONCILING','WAITING_ACCEPTANCE','WAITING_SOURCE')) AS attention,"
                + "count(*) FILTER (WHERE status IN ('FAILED','REJECTED')) AS failed "
                + "FROM transfer_task"));
        var notices = db.one("SELECT count(*) FILTER (WHERE status='NEEDS_ATTENTION') AS pending_notices FROM transfer_notification");
        row.put("pending_notices", notices.get("pending_notices"));
        return row;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Map<String, Object> activity(int taskPage, int discoveryPage) {
        var tasks = activeTasks(taskPage);
        var discoveries = pendingDiscoveries(discoveryPage);
        return Map.of("liveTasks", tasks.subList(0, Math.min(tasks.size(), PAGE_SIZE)),
                "pendingDiscoveries", discoveries.subList(0, Math.min(discoveries.size(), PAGE_SIZE)),
                "moreLiveTasks", tasks.size() > PAGE_SIZE, "moreDiscoveries", discoveries.size() > PAGE_SIZE);
    }

    private List<Map<String, Object>> activeTasks(int page) {
        var rows = db.rows("WITH selected AS (SELECT t.id,t.external_task_id,t.status,t.phase,t.direction,t.acceptance_status,"
                + "t.created_at,t.current_file,t.push_manifest_sha256,t.pull_scan_complete,"
                + "(cast(t.pull_config AS json)->>'xmlFeedbackUrl') IS NOT NULL AS pull_center_callback,"
                + "r.name AS endpoint_name,r.protocol,array_position(ARRAY[" + ACTIVITY_STATES + "],cast(t.status AS text)) AS priority "
                + "FROM transfer_task t JOIN endpoint_revision r ON r.id=t.endpoint_revision_id WHERE t.status IN (" + ACTIVITY_STATES + ") "
                + "ORDER BY priority,t.created_at DESC,t.id LIMIT ? OFFSET ?), "
                + "push_sizes AS (SELECT f.task_id,sum(f.size_bytes) AS bytes,sum(f.effective_uploaded_bytes) AS sent "
                + "FROM transfer_file f JOIN selected s ON s.id=f.task_id AND s.direction='PUSH' GROUP BY f.task_id), "
                + "units AS (SELECT u.task_id,u.transfer_id,x.status,x.acceptance_status,x.current_file,x.claim_id,x.claimed_at,u.status AS unit_status "
                + "FROM pull_task_unit u JOIN selected s ON s.id=u.task_id AND s.direction='PULL' LEFT JOIN pull_transfer x ON x.id=u.transfer_id), "
                + "unit_counts AS (SELECT task_id,count(*) FILTER (WHERE transfer_id IS NULL) AS unresolved,"
                + "count(*) FILTER (WHERE unit_status='FAILED' OR status='FAILED' OR acceptance_status='REJECTED') AS failed,"
                + "count(*) FILTER (WHERE status='PUBLISHING') AS publishing FROM units GROUP BY task_id), "
                + "pull_sizes AS (SELECT u.task_id,sum(f.size_bytes) AS bytes,sum(f.downloaded_bytes) AS sent "
                + "FROM units u JOIN pull_file f ON f.transfer_id=u.transfer_id GROUP BY u.task_id), "
                + "pull_current AS (SELECT DISTINCT ON (task_id) task_id,current_file,status FROM units "
                + "WHERE claim_id IS NOT NULL AND status IN ('DOWNLOADING','PUBLISHING') ORDER BY task_id,claimed_at DESC NULLS LAST,transfer_id) "
                + "SELECT s.*,coalesce(p.bytes,l.bytes,0) AS bytes,coalesce(p.sent,l.sent,0) AS sent,"
                + "coalesce(c.unresolved,0) AS unresolved,coalesce(c.failed,0) AS failed,coalesce(c.publishing,0) AS publishing,"
                + "a.current_file AS pull_current_file,a.status AS pull_active_status FROM selected s LEFT JOIN push_sizes p ON p.task_id=s.id "
                + "LEFT JOIN pull_sizes l ON l.task_id=s.id LEFT JOIN unit_counts c ON c.task_id=s.id "
                + "LEFT JOIN pull_current a ON a.task_id=s.id ORDER BY s.priority,s.created_at DESC,s.id",
                PAGE_SIZE + 1, (long) PAGE_SIZE * page);
        for (var row : rows) {
            boolean push = "PUSH".equals(row.get("direction"));
            boolean known = progressKnown(row, push, row);
            row.put("known", known);
            row.put("percent", progressPercent(row, known));
            String display = label(row, push, row, Map.of());
            if ("RUNNING".equals(row.get("status")) && row.get("pull_active_status") != null)
                display = "PUBLISHING".equals(row.get("pull_active_status")) ? "发布中" : "传输中";
            row.put("display", display);
            if (!push && row.get("pull_current_file") != null) row.put("current_file", row.get("pull_current_file"));
        }
        return rows;
    }

    private List<Map<String, Object>> pendingDiscoveries(int page) {
        return db.rows("WITH batches AS (SELECT r.id AS run_id,r.ended_at,l.id AS listener_id,l.name AS listener_name,"
                + "count(*) AS file_count FROM pull_listener_discovery d JOIN pull_listener_run r ON r.id=d.run_id "
                + "JOIN pull_listener l ON l.id=r.listener_id AND l.revision=r.revision "
                + "WHERE d.transfer_id IS NULL AND NOT d.missing AND NOT l.archived "
                + "GROUP BY r.id,r.ended_at,l.id,l.name ORDER BY r.ended_at DESC,r.id LIMIT ? OFFSET ?) "
                + "SELECT b.*,(preview.names)[1] AS first_file,(preview.names)[2] AS second_file,(preview.names)[3] AS third_file "
                + "FROM batches b CROSS JOIN LATERAL (SELECT ARRAY(SELECT d.relative_path FROM pull_listener_discovery d "
                + "WHERE d.run_id=b.run_id AND d.transfer_id IS NULL AND NOT d.missing "
                + "ORDER BY d.candidate_key,d.file_ordinal LIMIT 3) AS names) preview ORDER BY b.ended_at DESC,b.run_id",
                PAGE_SIZE + 1, (long) PAGE_SIZE * page);
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> connections() {
        return db.rows("SELECT e.id,r.name,r.protocol,r.write_root "
                + "FROM endpoint e JOIN endpoint_revision r ON r.endpoint_id=e.id AND r.revision=e.revision ORDER BY r.name,e.id");
    }

    @Transactional(readOnly = true)
    public Map<String, Object> configuration() {
        Map<String, String> endpointNames = new HashMap<>();
        Map<String, String> endpointWriteRoots = new HashMap<>();
        for (var ep : connections()) {
            endpointNames.put((String) ep.get("id"), (String) ep.get("name"));
            endpointWriteRoots.put((String) ep.get("id"), (String) ep.get("write_root"));
        }
        var routes = new ArrayList<Map<String, Object>>();
        var callbackRows = new ArrayList<Map<String, Object>>();
        for (String caller : new TreeSet<>(registry.all().keySet())) {
            var callback = pushCallbacks.form(caller);
            if (!"".equals(callback.get("notifyOrigin"))) callbackRows.add(callback);
        }
        for (var item : pushRoutes.list().entrySet()) {
            var entry = item.getValue();
            var route = entry.route;
            var row = new LinkedHashMap<String, Object>();
            row.put("type", item.getKey()); row.put("version", route.getVersion());
            row.put("editVersion", entry.editVersion);
            row.put("endpointName", endpointNames.getOrDefault(route.getEndpointId(), route.getEndpointId()));
            row.put("source", route.getSourceRoot());
            row.put("target", PushRouteService.displayDestination(endpointWriteRoots.get(route.getEndpointId()), route.getTargetRoot()));
            row.put("enabled", route.isEnabled());
            routes.add(row);
        }
        String center = pushCallbacks.centerCaller();
        Map<String, Object> centerRow = center == null || !pushCallbacks.centerCandidates().contains(center) ? Map.of() : pushCallbacks.centerForm(center);
        return Map.of("pullRoutes", listeners.pullRoutes(), "routes", routes, "centerCallback", centerRow, "callbackRows", callbackRows);
    }

    static boolean validNotification(String value) {
        if (value == null) return false;
        try {
            var url = java.net.URI.create(value);
            return ("https".equals(url.getScheme()) || "http".equals(url.getScheme())) && url.getHost() != null
                    && url.getUserInfo() == null && url.getFragment() == null;
        } catch (IllegalArgumentException error) { return false; }
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> tasks(String direction, String endpoint, String status, Instant since, Instant until, int page) {
        StringBuilder sql = new StringBuilder(TASK);
        List<Object> args = new ArrayList<>();
        filter(sql, args, direction, endpoint, status, since, until);
        sql.append(" ORDER BY t.created_at DESC,t.id LIMIT ? OFFSET ?");
        args.add(PAGE_SIZE + 1); args.add((long) PAGE_SIZE * page);
        var rows = db.rows(sql.toString(), args.toArray());
        for (var row : rows) status(row, false);
        return rows;
    }

    private static void filter(StringBuilder sql, List<Object> args, String direction, String endpoint,
                               String status, Instant since, Instant until) {
        sql.append("WHERE true");
        if (!direction.isBlank()) { sql.append(" AND t.direction=?"); args.add(direction); }
        if (!endpoint.isBlank()) { sql.append(" AND t.endpoint_id=?"); args.add(endpoint); }
        if (!status.isBlank()) { sql.append(" AND t.status=?"); args.add(status); }
        if (since != null) { sql.append(" AND t.created_at>=?"); args.add(Timestamp.from(since)); }
        if (until != null) { sql.append(" AND t.created_at<?"); args.add(Timestamp.from(until)); }
    }

    @Transactional(readOnly = true)
    public TaskStatistics statistics(String direction, String endpoint, String status, LocalDate since, LocalDate until, String period) {
        var periods = TaskStatistics.periods(since, until, period);
        StringBuilder sql = new StringBuilder("WITH selected AS (SELECT t.id,t.direction,t.status,t.created_at FROM transfer_task t ");
        List<Object> args = new ArrayList<>();
        filter(sql, args, direction, endpoint, status, since.atStartOfDay(TaskStatistics.ZONE).toInstant(),
                until.plusDays(1).atStartOfDay(TaskStatistics.ZONE).toInstant());
        sql.append("), sizes AS ("
                + "SELECT f.task_id,sum(f.size_bytes) AS bytes FROM transfer_file f "
                + "JOIN selected s ON s.id=f.task_id AND s.direction='PUSH' AND s.status='SUCCEEDED' GROUP BY f.task_id "
                + "UNION ALL SELECT u.task_id,sum(f.size_bytes) AS bytes FROM "
                + "(SELECT DISTINCT u.task_id,u.transfer_id FROM pull_task_unit u "
                + "JOIN selected s ON s.id=u.task_id AND s.direction='PULL' AND s.status='SUCCEEDED') u "
                + "JOIN pull_file f ON f.transfer_id=u.transfer_id GROUP BY u.task_id) "
                + "SELECT cast(date_trunc(?,s.created_at AT TIME ZONE 'Asia/Shanghai') AS date) AS bucket,s.direction,"
                + "count(*) AS total,count(*) FILTER (WHERE s.status='SUCCEEDED') AS succeeded,"
                + "count(*) FILTER (WHERE s.status IN ('FAILED','REJECTED')) AS failed,"
                + "coalesce(sum(z.bytes),0) AS bytes FROM selected s LEFT JOIN sizes z ON z.task_id=s.id "
                + "GROUP BY bucket,s.direction ORDER BY bucket,s.direction");
        args.add(period);
        return new TaskStatistics(periods, db.rows(sql.toString(), args.toArray()));
    }

    @Transactional(readOnly = true)
    public Map<String, Object> task(String id) {
        var row = require(TASK + "WHERE t.id=?", id);
        status(row, true);
        return row;
    }

    private void status(Map<String, Object> row, boolean details) {
        String id = (String) row.get("id");
        boolean push = "PUSH".equals(row.get("direction"));
        Map<String, Object> totals = push
                ? db.one("SELECT count(*) AS files,coalesce(sum(size_bytes),0) AS bytes,coalesce(sum(effective_uploaded_bytes),0) AS sent,"
                        + "count(*) FILTER (WHERE verified OR (size_bytes>0 AND effective_uploaded_bytes=size_bytes)) AS sent_files,"
                        + "count(*) FILTER (WHERE verified) AS verified_files,coalesce(sum(size_bytes) FILTER (WHERE verified),0) AS verified_bytes,"
                        + "coalesce(sum(readback_bytes),0) AS readback,coalesce(sum(greatest(upload_traffic_bytes-uploaded_bytes,0)),0) AS retransmitted "
                        + "FROM transfer_file WHERE task_id=?", id)
                : db.one("SELECT count(*) AS files,coalesce(sum(f.size_bytes),0) AS bytes,coalesce(sum(f.downloaded_bytes),0) AS sent,"
                        + "count(*) FILTER (WHERE f.verified OR (f.size_bytes>0 AND f.downloaded_bytes=f.size_bytes)) AS sent_files,"
                        + "count(*) FILTER (WHERE f.verified) AS verified_files,coalesce(sum(f.size_bytes) FILTER (WHERE f.verified),0) AS verified_bytes "
                        + "FROM pull_task_unit u JOIN pull_file f ON f.transfer_id=u.transfer_id WHERE u.task_id=?", id);
        Map<String, Object> units = push ? Map.of() : db.one("SELECT count(*) FILTER (WHERE u.transfer_id IS NULL) AS unresolved,"
                + "count(*) FILTER (WHERE u.status='FAILED' OR x.status='FAILED' OR x.acceptance_status='REJECTED') AS failed,"
                + "count(*) FILTER (WHERE x.status='PUBLISHING') AS publishing "
                + "FROM pull_task_unit u LEFT JOIN pull_transfer x ON x.id=u.transfer_id WHERE u.task_id=?", id);
        Map<String, Object> notices = db.one("SELECT count(*) AS total,count(*) FILTER (WHERE status<>'ACKED') AS pending,"
                + "count(*) FILTER (WHERE status<>'ACKED' AND NOT (" + CENTER_NOTICE + ")) AS pending_legacy,"
                + "count(*) FILTER (WHERE status='NEEDS_ATTENTION') AS failed FROM transfer_notification n WHERE " + NOTICES, id, id);
        boolean known = progressKnown(row, push, units);
        row.putAll(totals);
        row.put("known", known);
        row.put("notices", notices);
        row.put("display", label(row, push, units, notices));
        if (!details) return;
        row.put("percent", progressPercent(totals, known));
        row.put("sampled_at", Instant.now());
        row.put("publication_attention", Set.of("RECONCILING", "WAITING_SOURCE").contains(row.get("status"))
                && number(row, "reconcile_attempts") >= TransferJpa.RECONCILE_LIMIT && !Boolean.TRUE.equals(row.get("read_only_recheck")));
        row.put("elapsed", Math.max(0, Duration.between(((Timestamp) row.get("created_at")).toInstant(),
                (Set.of("SUCCEEDED", "FAILED", "REJECTED", "NO_NEW_DATA").contains(row.get("status"))
                        ? ((Timestamp) row.get("updated_at")).toInstant() : Instant.now())).getSeconds()));
        row.put("recheck", !Boolean.TRUE.equals(row.get("read_only_recheck")) && (push
                ? "RECONCILING".equals(row.get("status")) && Boolean.TRUE.equals(row.get("push_publish_intent"))
                : "WAITING_SOURCE".equals(row.get("status")) && number(units, "publishing") > 0));
        row.put("source_wait", null);
        if (!push) {
            var active = db.rows("SELECT x.current_file,x.attempts FROM pull_task_unit u JOIN pull_transfer x ON x.id=u.transfer_id "
                    + "WHERE u.task_id=? AND x.status IN ('DOWNLOADING','PUBLISHING') ORDER BY x.claimed_at DESC NULLS LAST,x.id LIMIT 1", id);
            if (!active.isEmpty()) {
                var file = active.get(0);
                row.put("current_file", file.get("current_file"));
                row.put("attempts", Math.max(number(row, "attempts"), number(file, "attempts")));
            }
            var waits = db.rows("SELECT source_path,error_type FROM pull_task_unit WHERE task_id=? AND transfer_id IS NULL AND status='WAITING_SOURCE' "
                    + "AND error_type IS NOT NULL ORDER BY source_path LIMIT 1", id);
            row.put("source_wait", waits.isEmpty() ? null : waits.get(0));
        }
    }

    private static boolean progressKnown(Map<String, Object> task, boolean push, Map<String, Object> units) {
        return push ? task.get("push_manifest_sha256") != null
                : Boolean.TRUE.equals(task.get("pull_scan_complete")) && number(units, "unresolved") == 0;
    }

    private static Integer progressPercent(Map<String, Object> totals, boolean known) {
        BigDecimal bytes = decimal(totals, "bytes");
        return known && bytes.signum() > 0
                ? decimal(totals, "sent").multiply(BigDecimal.valueOf(100)).divide(bytes, 0, RoundingMode.DOWN).min(BigDecimal.valueOf(100)).intValue()
                : null;
    }

    private static String label(Map<String, Object> task, boolean push, Map<String, Object> units, Map<String, Object> notices) {
        String status = (String) task.get("status"), phase = (String) task.get("phase");
        if ("RECONCILING".equals(status) || (!push && number(units, "publishing") > 0)) return "发布结果待核对";
        if (!push && number(units, "failed") > 0 && Set.of("RUNNING", "WAITING_SOURCE", "WAITING_ACCEPTANCE").contains(status))
            return "部分单元失败，其他单元处理中";
        if ("WAITING_ACCEPTANCE".equals(status)) return "下载及技术检查通过，待平台验收";
        if ("FAILED".equals(status) && "PRECHECK".equals(phase)) return "预检失败";
        if ("WAITING_FEEDBACK".equals(status) && Boolean.TRUE.equals(task.get("pull_center_callback"))) return "文件清单已固定，等待中心确认";
        if ("WAITING_SOURCE".equals(status)) return "等待源数据就绪";
        if ("REJECTED".equals(task.get("acceptance_status"))) return "平台验收拒绝";
        if ("SUCCEEDED".equals(status) && (push || "NOTIFYING".equals(phase)) && number(notices, "pending_legacy") > 0)
            return "交付成功，完成通知待送达";
        if ("RUNNING".equals(status)) {
            if ("VERIFYING".equals(phase)) return "目标核验中";
            if ("PUBLISHING".equals(phase)) return "发布中";
            if ("TRANSFERRING".equals(phase)) return "传输中";
        }
        return status;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> details(String id, String direction, String view, int page) {
        long offset = (long) PAGE_SIZE * page;
        if ("timeline".equals(view)) {
            return db.rows("SELECT * FROM (SELECT n.id,n.created_at AS happened,'NOTICE' AS kind,n.stage AS event,n.status,"
                    + "CASE WHEN " + CENTER_NOTICE + " AND n.status='ACKED' THEN n.ack ELSE n.last_error END AS reason,"
                    + "n.attempts,n.transfer_id," + CENTER_NOTICE + " AS center_notice,(" + RETRYABLE + ") AND (n.status<>'ACKED' OR NOT EXISTS "
                    + "(SELECT 1 FROM console_operation a WHERE a.object_id=n.id AND a.action='RESEND' AND a.result='ACCEPTED')) AS retryable "
                    + "FROM transfer_notification n WHERE " + NOTICES
                    + " UNION ALL SELECT cast(p.id AS varchar),p.created_at,'RECEIPT',p.outcome,p.outcome,NULL,0,p.transfer_id,false,false "
                    + "FROM pull_receipt p JOIN pull_task_transfer x ON x.transfer_id=p.transfer_id WHERE x.task_id=? "
                    + "UNION ALL SELECT a.id,a.occurred_at,'OPERATION',a.action,a.result,a.actor,0,NULL,false,false "
                    + "FROM console_operation a WHERE a.object_id=? OR a.object_id IN (SELECT n.id FROM transfer_notification n WHERE " + NOTICES + ")) events "
                    + "ORDER BY happened DESC,id DESC LIMIT ? OFFSET ?", PullManifest.CUTOVER, id, id, id, id, id, id, PAGE_SIZE + 1, offset);
        }
        if ("units".equals(view)) {
            if ("PUSH".equals(direction)) return db.rows("SELECT product_id,product_path,product_name FROM transfer_product "
                    + "WHERE task_id=? ORDER BY position LIMIT ? OFFSET ?", id, PAGE_SIZE + 1, offset);
            return db.rows("SELECT u.source_path,u.status AS unit_status,u.error_type AS unit_error,x.id AS transfer_id,x.source_version,x.version_basis,"
                    + "x.status,x.acceptance_status,x.error_type,x.acceptance_reason,x.data_location,x.published_at "
                    + "FROM pull_task_unit u LEFT JOIN pull_transfer x ON x.id=u.transfer_id WHERE u.task_id=? "
                    + "ORDER BY u.source_path LIMIT ? OFFSET ?", id, PAGE_SIZE + 1, offset);
        }
        if ("PULL".equals(direction)) return db.rows("SELECT f.transfer_id,f.relative_path,f.size_bytes,f.downloaded_bytes AS effective_bytes,"
                + "f.verified,f.expected_hash,f.actual_hash FROM pull_task_unit u JOIN pull_file f ON f.transfer_id=u.transfer_id "
                + "WHERE u.task_id=? ORDER BY f.transfer_id,f.relative_path LIMIT ? OFFSET ?", id, PAGE_SIZE + 1, offset);
        return db.rows("SELECT product_id,relative_path,size_bytes,effective_uploaded_bytes AS effective_bytes,verified,sha256 AS expected_hash "
                + "FROM transfer_file WHERE task_id=? ORDER BY product_id,relative_path LIMIT ? OFFSET ?",
                id, PAGE_SIZE + 1, offset);
    }

    public String notificationState(String task, String notice) {
        return (String) require("SELECT n.status FROM transfer_notification n WHERE " + NOTICES + " AND n.id=?", task, task, notice).get("status");
    }

    public boolean resend(String task, String notice) {
        return db.update("UPDATE transfer_notification n SET status='PENDING',next_attempt_at=now() WHERE "
                + NOTICES + " AND n.id=? AND " + RETRYABLE, task, task, notice, PullManifest.CUTOVER) == 1;
    }

    public boolean recheck(String task) {
        return db.update("UPDATE transfer_task t SET read_only_recheck=true,next_run_at=now() WHERE t.id=? AND t.claim_id IS NULL "
                + "AND NOT t.read_only_recheck AND ((t.status='RECONCILING' AND t.direction='PUSH' AND t.push_publish_intent) OR "
                + "(t.status='WAITING_SOURCE' AND t.direction='PULL' AND EXISTS (SELECT 1 FROM pull_task_unit u JOIN pull_transfer x "
                + "ON x.id=u.transfer_id WHERE u.task_id=t.id AND x.status='PUBLISHING' AND x.publish_intent)))", task) == 1;
    }

    private Map<String, Object> require(String sql, Object... args) {
        return db.rows(sql, args).stream().findFirst().orElseThrow(() -> TaskService.error(HttpStatus.NOT_FOUND, "RECORD_NOT_FOUND"));
    }

    private static BigDecimal decimal(Map<String, Object> row, String field) { return new BigDecimal(row.get(field).toString()); }
    private static long number(Map<String, Object> row, String field) { return ((Number) row.get(field)).longValue(); }
}
