package com.siwei.transfer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.siwei.endpoint.EndpointRevision;
import com.siwei.protocol.ControlledPaths;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class RuleDirectoryMigration {
    private final JdbcTemplate db;
    private final Environment environment;
    private final PullSettings pulls;
    private final ObjectMapper json;

    public RuleDirectoryMigration(DataSource dataSource, Environment environment, PullSettings pulls, ObjectMapper json) {
        this.db = new JdbcTemplate(dataSource);
        this.environment = environment;
        this.pulls = pulls;
        this.json = json;
    }

    public void run(boolean preflight) {
        var aliases = Binder.get(environment).bind("platform.endpoints.local-roots", Bindable.mapOf(String.class, String.class))
                .orElse(Map.of());
        List<Runnable> changes = new ArrayList<>();
        List<String> invalid = new ArrayList<>();
        boolean callerCutover = completed("transfer-caller-cutover");
        Map<String, TransferSettings.Caller> legacyCallers = callerCutover ? Map.of() : Binder.get(environment)
                .bind("platform.transfers.callers", Bindable.mapOf(String.class, TransferSettings.Caller.class)).orElse(Map.of());
        Map<String, TransferSettings.Caller> callers = new HashMap<>(legacyCallers);
        if (db.queryForObject("SELECT to_regclass('transfer_caller') IS NOT NULL", Boolean.class))
            callers.putAll(new TransferCallers(db).all());
        legacyCallers.forEach((id, config) -> changes.add(() -> db.update("INSERT INTO transfer_caller"
                + "(id,endpoint_ids,notification_url,xml_feedback_url,xml_completion_url) VALUES (?,?,?,?,?) ON CONFLICT DO NOTHING",
                id, config.getEndpointIds().toArray(new String[0]), config.getNotificationUrl(),
                config.getXmlFeedbackUrl(), config.getXmlCompletionUrl())));

        Set<String> pushEndpoints = new HashSet<>();
        Map<String, Map<String, Object>> storedPush = new HashMap<>();
        for (var row : db.queryForList("SELECT r.*,to_jsonb(r)->>'source_directory' AS directory FROM push_route r")) {
            String type = (String) row.get("route_type");
            if (storedPush.putIfAbsent(type, row) != null) {
                invalid.add("推送规则 " + type + "：数据库中存在重复的任务单类型");
                continue;
            }
            if (Boolean.TRUE.equals(row.get("archived"))) continue;
            if (Boolean.TRUE.equals(row.get("enabled")))
                pushEndpoints.add((String) row.get("endpoint_id"));
            String caller = legacyCaller(row);
            String label = "推送规则 " + (caller == null ? type : caller + "/" + type);
            if (row.get("directory") != null) {
                if (preflight) directory(aliases, (String) row.get("directory"), null, false, label, invalid);
                continue;
            }
            String path = directory(aliases, (String) row.get("source_ref"), null, false, label, invalid);
            if (path != null) changes.add(() -> db.update("UPDATE push_route SET source_directory=?,source_ref=NULL "
                    + "WHERE route_type=? AND source_directory IS NULL", path, type));
        }
        Set<String> importedTypes = new HashSet<>();
        legacyCallers.forEach((caller, config) -> config.getRoutes().forEach((type, route) -> {
            String label = "推送配置 " + caller + "/" + type;
            var stored = storedPush.get(type);
            if (stored != null) {
                String previousCaller = legacyCaller(stored);
                if (previousCaller != null && !caller.equals(previousCaller)) {
                    invalid.add(label + "：与数据库中 " + previousCaller + "/" + type + " 的任务单类型重复");
                } else if (caller.equals(previousCaller) && !Boolean.TRUE.equals(stored.get("archived")) && route.getNotificationUrl() != null) {
                    changes.add(() -> db.update("UPDATE push_route SET notification_url=? WHERE route_type=? AND notification_url IS NULL",
                            route.getNotificationUrl(), type));
                }
                return;
            }
            if (!importedTypes.add(type)) {
                invalid.add(label + "：旧配置中存在重复的任务单类型");
                return;
            }
            if (route.isEnabled() && route.getEndpointId() != null)
                pushEndpoints.add(route.getEndpointId());
            String source = route.getSourceRoot();
            if (route.getEndpointId() == null || !db.queryForObject("SELECT EXISTS(SELECT 1 FROM endpoint WHERE id=?)", Boolean.class, route.getEndpointId())) {
                invalid.add(label + "：连接不存在");
                return;
            }
            String path = directory(aliases, source, null, false, label, invalid);
            if (path != null) changes.add(() -> db.update("INSERT INTO push_route(legacy_caller_id,route_type,endpoint_id,source_directory,target_root,enabled,notification_url,legacy_version) "
                    + "VALUES (?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING", caller, type, route.getEndpointId(), path,
                    route.getTargetRoot(), route.isEnabled(), route.getNotificationUrl(), absolute(source) ? route.getVersion() : null));
        }));
        if (!callerCutover) changes.add(() -> complete("transfer-caller-cutover"));
        if (!completed("rule-directory-cutover")) {
            for (String endpoint : db.queryForList("SELECT e.id FROM endpoint e JOIN endpoint_revision r "
                    + "ON r.endpoint_id=e.id AND r.revision=e.revision WHERE e.enabled AND r.local_source_ref IS NOT NULL", String.class)) {
                if (!pushEndpoints.contains(endpoint) && callers.values().stream().anyMatch(config -> config.getEndpointIds().contains(endpoint)))
                    invalid.add("连接 " + endpoint + "：请配置带任务单类型的推送规则");
            }
            changes.add(() -> complete("rule-directory-cutover"));
        }

        Map<String, ObjectNode> sources = new TreeMap<>();
        pulls.getSources().forEach((id, source) -> sources.put(id, json.valueToTree(source)));
        Set<String> storedSources = new HashSet<>();
        for (var row : db.queryForList("SELECT id,config,archived FROM pull_source")) {
            String id = (String) row.get("id");
            storedSources.add(id);
            if (Boolean.TRUE.equals(row.get("archived"))) sources.remove(id);
            else sources.put(id, object((String) row.get("config")));
        }
        Set<String> linked = new HashSet<>(db.queryForList("SELECT DISTINCT source_id FROM pull_listener_revision", String.class));
        sources.forEach((id, source) -> {
            String label = "拉取来源 " + id;
            boolean legacy = !source.hasNonNull("localRoot");
            String path = source.path("localRoot").asText(null);
            if (legacy || preflight) path = directory(aliases, legacy ? source.path("targetRef").asText(null) : path, null, true, label, invalid);
            if (path == null) return;
            source.put("localRoot", path).remove(List.of("targetRef", "targetSubdirectory"));
            if (legacy && !linked.contains(id) && !source.hasNonNull("minimumObservationSeconds"))
                source.put("minimumObservationSeconds", 0);
            if (legacy && storedSources.contains(id)) changes.add(() -> db.update("UPDATE pull_source SET config=? WHERE id=?", source.toString(), id));
            if (legacy && !storedSources.contains(id)) changes.add(() -> db.update("INSERT INTO pull_source(id,endpoint_id,config) VALUES (?,?,?) "
                    + "ON CONFLICT DO NOTHING", id, source.path("endpointId").asText(), source.toString()));
            if (!linked.contains(id)) prepareListener(id, source, callers.get(source.path("recipientId").asText()), changes, invalid);
        });
        for (var row : db.queryForList("SELECT l.id,l.name,r.revision,r.config FROM pull_listener l JOIN pull_listener_revision r "
                + "ON r.listener_id=l.id AND r.revision=l.revision WHERE NOT l.archived")) {
            ObjectNode config = object((String) row.get("config"));
            String label = "拉取规则 " + row.get("name");
            boolean missingPath = !config.hasNonNull("localRoot");
            if (missingPath) {
                String path = directory(aliases, config.path("targetRef").asText(null), config.path("targetSubdirectory").asText(null), true, label, invalid);
                if (path == null) continue;
                config.put("localRoot", path);
            } else if (preflight) {
                directory(aliases, config.path("localRoot").asText(), null, true, label, invalid);
            }
            if (config.has("targetRef") || config.has("targetSubdirectory") || missingPath) {
                config.remove(List.of("targetRef", "targetSubdirectory"));
                changes.add(() -> db.update("UPDATE pull_listener_revision SET config=? WHERE listener_id=? AND revision=?",
                        config.toString(), row.get("id"), row.get("revision")));
            }
        }

        if (!invalid.isEmpty()) throw new IllegalStateException("本地目录迁移发现问题：\n" + String.join("\n", invalid));
        if (!preflight) changes.forEach(Runnable::run);
        else System.out.println("本地目录迁移预检通过。待写入 " + changes.size() + " 项，预检未修改数据。");
    }

    private boolean completed(String name) {
        return db.queryForObject("SELECT EXISTS(SELECT 1 FROM platform_metadata WHERE name=?)", Boolean.class, name);
    }

    private static String legacyCaller(Map<String, Object> row) {
        return (String) (row.containsKey("legacy_caller_id") ? row.get("legacy_caller_id") : row.get("caller_id"));
    }

    private void complete(String name) {
        db.update("INSERT INTO platform_metadata(name,value) VALUES (?,'complete') ON CONFLICT DO NOTHING", name);
    }

    private void prepareListener(String id, ObjectNode source, TransferSettings.Caller recipient, List<Runnable> changes, List<String> invalid) {
        String endpointId = source.path("endpointId").asText();
        var endpoints = db.queryForList("SELECT r.read_root FROM endpoint e JOIN endpoint_revision r ON r.endpoint_id=e.id "
                + "AND r.revision=e.revision WHERE e.id=?", endpointId);
        if (endpoints.isEmpty()) {
            invalid.add("拉取来源 " + id + "：连接不存在");
            return;
        }
        try {
            var endpoint = new EndpointRevision();
            endpoint.endpointId = endpointId;
            endpoint.readRoot = (String) endpoints.get(0).get("read_root");
            var definition = json.treeToValue(source, PullSettings.Source.class);
            String scope = definition.getSourcePath();
            var snapshot = PullSettings.configuredSnapshot(json, id, definition, scope, endpoint, recipient);
            if (!snapshot.hasNonNull("minimumObservationSeconds")) snapshot.put("minimumObservationSeconds", 120);
            String listener = UUID.nameUUIDFromBytes(("pull-source:" + id).getBytes(StandardCharsets.UTF_8)).toString();
            changes.add(() -> {
                db.update("INSERT INTO pull_listener(id,name,period_seconds,initial_mode,revision,next_run_at,enabled) "
                        + "VALUES (?,?,30,'IMPORT_EXISTING',1,now(),false)", listener, id);
                db.update("INSERT INTO pull_listener_revision(listener_id,revision,endpoint_id,source_id,source_path,config) "
                        + "VALUES (?,1,?,?,?,?)", listener, endpointId, id, scope, snapshot.toString());
            });
        } catch (IOException | RuntimeException error) {
            invalid.add("拉取来源 " + id + "：请检查连接读取根、来源范围、接收方和目录");
        }
    }

    private static boolean absolute(String value) {
        try { return value != null && Path.of(value).isAbsolute(); }
        catch (IllegalArgumentException ignored) { return false; }
    }

    private static String directory(Map<String, String> aliases, String value, String subdirectory, boolean writable,
                                    String label, List<String> invalid) {
        String path = absolute(value) ? value : value == null ? null : aliases.get(value);
        if (path == null) {
            invalid.add(label + "：缺少本地绝对路径" + (value == null ? "" : "，旧值为 " + value));
            return null;
        }
        try {
            Path root = ControlledPaths.routeDirectory(path, writable);
            if (subdirectory == null) return root.toString();
            Path child = root.resolve(ControlledPaths.relative(subdirectory));
            if (!child.startsWith(root)) throw new IllegalArgumentException();
            Path selected = ControlledPaths.routeDirectory(child.toString(), writable);
            if (!selected.startsWith(root)) throw new IllegalArgumentException();
            return selected.toString();
        } catch (IOException | IllegalArgumentException error) {
            invalid.add(label + "：目录不存在、不可访问或不是本地普通目录");
            return null;
        }
    }

    private ObjectNode object(String value) {
        try { return (ObjectNode) json.readTree(value); }
        catch (IOException error) { throw new IllegalStateException("旧规则配置无法读取", error); }
    }

}
