package com.siwei.transfer;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.siwei.endpoint.*;
import com.siwei.protocol.ControlledPaths;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class PullListenerService {
    static final String CURRENT = "SELECT l.*,r.endpoint_id,r.source_id,r.source_path,r.config FROM pull_listener l "
            + "JOIN pull_listener_revision r ON r.listener_id=l.id AND r.revision=l.revision";
    private final PullStore db;
    private final EndpointRepository endpoints;
    private final EndpointRevisionRepository revisions;
    private final PullSettings pulls;
    private final TransferCallers registry;
    private final PushCallbackService callbacks;
    private final ObjectMapper json;
    private final Clock clock;
    private final boolean engineEnabled;

    public PullListenerService(PullStore db, EndpointRepository endpoints, EndpointRevisionRepository revisions,
            PullSettings pulls, TransferCallers registry, PushCallbackService callbacks, ObjectMapper json, Clock clock,
            @org.springframework.beans.factory.annotation.Value("${platform.pulls.enabled:true}") boolean engineEnabled) {
        this.db = db; this.endpoints = endpoints; this.revisions = revisions;
        this.pulls = pulls; this.registry = registry; this.callbacks = callbacks; this.json = json; this.clock = clock;
        this.engineEnabled = engineEnabled;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list() {
        return db.rows("SELECT l.id,l.name,l.enabled,l.next_run_at,r.endpoint_id,r.source_path,"
                + "s.status AS run_status,s.error_type,s.started_at,s.candidate_count,s.created_count,s.reused_count "
                + "FROM pull_listener l JOIN pull_listener_revision r ON r.listener_id=l.id AND r.revision=l.revision "
                + "LEFT JOIN LATERAL "
                + "(SELECT * FROM pull_listener_run WHERE listener_id=l.id ORDER BY started_at DESC,id DESC LIMIT 1) s ON true "
                + "WHERE NOT l.archived ORDER BY l.name,l.id");
    }

    Map<String, PullSettings.Source> sources() {
        Map<String, PullSettings.Source> result = new TreeMap<>(pulls.getSources());
        for (var row : db.rows("SELECT id,config,archived FROM pull_source")) {
            String id = (String) row.get("id");
            if (Boolean.TRUE.equals(row.get("archived"))) result.remove(id);
            else result.put(id, storedSource(row));
        }
        return result;
    }

    public Map<String, Object> sourceForm(String id) {
        var rows = db.rows("SELECT id,endpoint_id,edit_version,config FROM pull_source WHERE id=? AND NOT archived", id);
        if (rows.isEmpty()) throw TaskService.error(HttpStatus.NOT_FOUND, "SOURCE_NOT_FOUND");
        var row = rows.get(0);
        row.put("source", storedSource(row));
        return row;
    }

    public List<Map<String, Object>> sourceEndpoints() {
        return db.rows("SELECT e.id,r.name,r.protocol,r.read_root FROM endpoint e "
                + "JOIN endpoint_revision r ON r.endpoint_id=e.id AND r.revision=e.revision "
                + "WHERE r.read_root IS NOT NULL ORDER BY r.name,e.id");
    }

    public Map<String, Set<String>> sourceRecipients() {
        Map<String, Set<String>> callers = new TreeMap<>();
        registry.all().forEach((id, caller) -> {
            if (PullSchedulerCallbacks.configured(caller)) callers.put(id, caller.getEndpointIds());
        });
        return callers;
    }

    public Map<String, Set<String>> sourceCallers() {
        Map<String, Set<String>> callers = new TreeMap<>();
        registry.all().forEach((id, caller) -> callers.put(id, caller.getEndpointIds()));
        return callers;
    }

    @Transactional
    public void saveSource(String id, boolean creating, int editVersion, PullSettings.Source source) {
        if (id == null || !id.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,99}") || source.getEndpointId() == null
                || source.getEndpointId().length() > 36 || source.getSourcePath() == null
                || source.getSourcePath().length() > 1000 || source.getAccessBase() == null
                || source.getAccessBase().length() > 1000 || source.getFilePattern() == null
                || source.getFilePattern().isBlank() || source.getFilePattern().length() > 255)
            throw TaskService.error(HttpStatus.BAD_REQUEST, "INVALID_PULL_CONFIG");
        Endpoint endpoint = lockEndpoint(source.getEndpointId());
        EndpointRevision revision = current(endpoint);
        if (creating && pulls.getSources().containsKey(id))
            throw TaskService.error(HttpStatus.CONFLICT, "SOURCE_ID_EXISTS");
        if (!creating) {
            var previous = sourceForm(id);
            if (!endpoint.id.equals(previous.get("endpoint_id")))
                throw TaskService.error(HttpStatus.BAD_REQUEST, "SOURCE_ENDPOINT_FIXED");
            if (number(previous, "edit_version") != editVersion)
                throw TaskService.error(HttpStatus.CONFLICT, "STALE_SOURCE");
        }
        var callers = sourceCallers();
        if (source.getRecipientId() == null || !sourceRecipients().getOrDefault(source.getRecipientId(), Set.of()).contains(endpoint.id)
                || source.getCallerIds().stream().anyMatch(caller -> !callers.getOrDefault(caller, Set.of()).contains(endpoint.id)))
            throw TaskService.error(HttpStatus.BAD_REQUEST, "SOURCE_CALLER_NOT_ALLOWED");
        if (source.getMinimumObservationSeconds() == null) source.setMinimumObservationSeconds(120);
        ObjectNode config = snapshot(id, source, source.getSourcePath(), revision);
        rejectConflictingSources(id, source.getSourcePath(), revision, config);
        rejectConflictingListeners(null, id, endpoint.id, source.getSourcePath(), config);
        String stored = json.valueToTree(source).toString();
        if (creating) {
            if (db.update("INSERT INTO pull_source(id,endpoint_id,config) VALUES (?,?,?) ON CONFLICT DO NOTHING", id, endpoint.id, stored) != 1)
                throw TaskService.error(HttpStatus.CONFLICT, "SOURCE_ID_EXISTS");
            return;
        }
        db.update("UPDATE pull_source SET config=?,edit_version=edit_version+1 WHERE id=?", stored, id);
        refreshSourceListeners(id, source, revision);
    }

    private void refreshSourceListeners(String id, PullSettings.Source source, EndpointRevision endpoint) {
        var linked = db.rows(CURRENT + " WHERE r.source_id=? AND NOT l.archived "
                + "AND (CAST(r.config AS json)->>'routeManaged') IS DISTINCT FROM 'true' ORDER BY l.id FOR UPDATE OF l", id);
        Timestamp now = Timestamp.from(clock.instant());
        Map<String, ObjectNode> changed = new HashMap<>();
        for (var row : linked) {
            String listener = (String) row.get("id"), path = (String) row.get("source_path");
            if (!PullSettings.within(path, source.getSourcePath()))
                throw TaskService.error(HttpStatus.CONFLICT, "SOURCE_SCOPE_IN_USE");
            var config = snapshot(id, source, path, endpoint);
            var previous = parse(row.get("config"));
            if (!config.path("localRoot").equals(previous.path("localRoot")))
                throw TaskService.error(HttpStatus.CONFLICT, "EDIT_RULE_LOCAL_DIRECTORY");
            if (config.equals(previous)) continue;
            int revision = number(row, "revision") + 1;
            insertRevision(listener, revision, endpoint.endpointId, id, path, config);
            db.update("UPDATE pull_listener SET revision=?,edit_version=edit_version+1,next_run_at=? WHERE id=?", revision, now, listener);
            changed.put(listener, config);
        }
        for (var row : linked) {
            String listener = (String) row.get("id"), path = (String) row.get("source_path");
            var config = changed.get(listener);
            if (config == null) continue;
            rejectConflictingSources(id, path, endpoint, config);
            rejectConflictingListeners(listener, endpoint.endpointId, path, config);
        }
    }

    private PullSettings.Source source(String id) {
        var rows = db.rows("SELECT config,archived FROM pull_source WHERE id=?", id);
        return rows.isEmpty() ? pulls.getSources().get(id)
                : Boolean.TRUE.equals(rows.get(0).get("archived")) ? null : storedSource(rows.get(0));
    }

    private PullSettings.Source storedSource(Map<String, Object> row) {
        try { return json.readValue((String) row.get("config"), PullSettings.Source.class); }
        catch (JsonProcessingException error) { throw new IllegalStateException(error); }
    }

    public List<Map<String, Object>> routeEndpoints() {
        return db.rows("SELECT e.id,r.name,r.protocol FROM endpoint e JOIN endpoint_revision r ON r.endpoint_id=e.id "
                + "AND r.revision=e.revision ORDER BY r.name,e.id");
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> pullRoutes() {
        var result = db.rows("SELECT l.id,l.name,l.enabled,l.period_seconds,l.edit_version,r.source_id,r.source_path,r.config,"
                + "er.name AS endpoint_name,er.protocol FROM pull_listener l JOIN pull_listener_revision r ON r.listener_id=l.id "
                + "AND r.revision=l.revision JOIN endpoint e ON e.id=r.endpoint_id JOIN endpoint_revision er ON er.endpoint_id=e.id "
                + "AND er.revision=e.revision WHERE NOT l.archived ORDER BY l.name,l.id");
        Set<String> bound = new HashSet<>();
        for (var row : db.rows("SELECT DISTINCT source_id FROM pull_listener_revision")) bound.add((String) row.get("source_id"));
        for (var row : result) {
            var config = parse(row.get("config"));
            row.put("directory", PullSettings.resolveScope(config.path("remoteRoot").asText(), (String) row.get("source_path")));
            row.put("local", config.path("localRoot").asText());
            row.put("task_type", config.path("taskType").asText(PullSettings.DEFAULT_TASK_TYPE));
        }
        for (var entry : sources().entrySet()) {
            if (bound.contains(entry.getKey())) continue;
            var source = entry.getValue();
            var endpoint = endpoints.findById(source.getEndpointId()).map(this::current).orElse(null);
            var row = new LinkedHashMap<String, Object>();
            row.put("id", null); row.put("name", entry.getKey()); row.put("source_id", entry.getKey());
            row.put("endpoint_name", endpoint == null ? source.getEndpointId() : endpoint.name);
            row.put("protocol", endpoint == null ? "" : endpoint.protocol.name());
            row.put("directory", absoluteDirectory(source.getSourcePath(), endpoint == null ? null : endpoint.readRoot));
            row.put("local", source.getLocalRoot());
            row.put("task_type", Objects.requireNonNullElse(source.getTaskType(), PullSettings.DEFAULT_TASK_TYPE));
            row.put("edit_version", sourceEditVersion(entry.getKey()));
            row.put("enabled", false); row.put("period_seconds", null);
            result.add(row);
        }
        return result;
    }

    public Map<String, Object> routeForm(String id, String legacySource) {
        if (id != null) {
            var row = form(id);
            active(row);
            var config = parse(row.get("config"));
            PullSettings.Source definition = routeDefinition(config);
            definition.setSourcePath(PullSettings.resolveScope(config.path("remoteRoot").asText(), (String) row.get("source_path")));
            row.put("definition", definition);
            return row;
        }
        var definition = legacySource == null ? new PullSettings.Source() : source(legacySource);
        if (definition == null) throw TaskService.error(HttpStatus.NOT_FOUND, "SOURCE_NOT_FOUND");
        if (legacySource == null) definition.setScanDepth(1);
        else {
            var endpoint = endpoints.findById(definition.getEndpointId()).map(this::current).orElse(null);
            definition.setSourcePath(absoluteDirectory(definition.getSourcePath(), endpoint == null ? null : endpoint.readRoot));
        }
        return Map.of("definition", definition, "name", legacySource == null ? "" : legacySource,
                "period_seconds", 30, "initial_mode", "BASELINE_ONLY", "enabled", false,
                "edit_version", legacySource == null ? 0 : sourceEditVersion(legacySource));
    }

    private static String absoluteDirectory(String path, String root) {
        if (path == null || root == null) return path;
        try { return PullSettings.resolveScope(root, path); }
        catch (IllegalArgumentException error) { return path; }
    }

    private PullSettings.Source routeDefinition(JsonNode config) {
        try {
            return json.readerFor(PullSettings.Source.class).without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).readValue(config);
        } catch (java.io.IOException error) { throw new IllegalStateException(error); }
    }

    private int sourceEditVersion(String id) {
        return db.rows("SELECT edit_version FROM pull_source WHERE id=? AND NOT archived", id)
                .stream().map(row -> number(row, "edit_version")).findFirst().orElse(0);
    }

    @Transactional
    public void savePullRoute(String id, String legacySource, int version, String name, int period, String mode, boolean enabled,
                              PullSettings.Source source) {
        if (name == null || name.isBlank() || name.length() > 100 || source.getEndpointId() == null
                || period < 1 || period > 86400 || !Set.of("IMPORT_EXISTING", "BASELINE_ONLY").contains(mode))
            throw TaskService.error(HttpStatus.BAD_REQUEST, "INVALID_LISTENER");
        var endpoint = lockEndpoint(source.getEndpointId());
        var current = current(endpoint);
        var previous = id == null ? null : require(CURRENT + " WHERE l.id=? FOR UPDATE OF l", id);
        if (previous != null) {
            active(previous);
            checkVersion(previous, version);
            if (!endpoint.id.equals(previous.get("endpoint_id"))) throw TaskService.error(HttpStatus.BAD_REQUEST, "LISTENER_IDENTITY_FIXED");
            if (previous.get("initialized_at") != null && !mode.equals(previous.get("initial_mode")))
                throw TaskService.error(HttpStatus.BAD_REQUEST, "LISTENER_IDENTITY_FIXED");
        } else if (legacySource != null) {
            var legacy = source(legacySource);
            if (legacy == null || !endpoint.id.equals(legacy.getEndpointId()) || version != sourceEditVersion(legacySource)
                    || !db.rows(CURRENT + " WHERE r.source_id=?", legacySource).isEmpty())
                throw TaskService.error(HttpStatus.CONFLICT, "STALE_SOURCE");
        }
        if (enabled) callbacks.centerPair();
        String directory = ControlledPaths.remoteRoot(source.getSourcePath());
        String root = current.readRoot == null ? directory : current.readRoot;
        if (directory == null || !ControlledPaths.within(root, directory))
            throw TaskService.error(HttpStatus.BAD_REQUEST, "LISTENER_SCOPE_MISMATCH");
        String path = root.equals(directory) ? "/" : directory.substring(root.equals("/") ? 1 : root.length() + 1);
        source = routeDefinition(json.valueToTree(source));
        if (source.getMinimumObservationSeconds() == null) source.setMinimumObservationSeconds(120);
        source.setSourcePath(path);
        source.setRecipientId(callbacks.centerCaller());
        String listener = id == null ? UUID.randomUUID().toString() : id;
        String sourceId = previous != null ? (String) previous.get("source_id") : legacySource == null ? listener : legacySource;
        var config = PullSettings.configuredSnapshot(json, sourceId, source, path, current.forPullRoute(root), null, true);
        config.put("routeManaged", true).putArray("callerIds");
        rejectConflictingListeners(listener, endpoint.id, path, config);
        Timestamp now = Timestamp.from(clock.instant());
        if (previous == null) {
            db.update("INSERT INTO pull_listener(id,name,period_seconds,initial_mode,revision,next_run_at,enabled) VALUES (?,?,?,?,1,?,?)",
                    listener, name.trim(), period, mode, now, enabled);
            insertRevision(listener, 1, endpoint.id, sourceId, path, config);
        } else {
            int revision = number(previous, "revision");
            if (!config.equals(parse(previous.get("config")))) insertRevision(listener, ++revision, endpoint.id, sourceId, path, config);
            db.update("UPDATE pull_listener SET name=?,period_seconds=?,initial_mode=?,enabled=?,revision=?,next_run_at=?,edit_version=edit_version+1 WHERE id=?",
                    name.trim(), period, mode, enabled, revision, now, listener);
        }
    }

    @Transactional
    public void archiveListener(String id, int version) {
        var row = require(CURRENT + " WHERE l.id=? FOR UPDATE OF l", id);
        active(row);
        checkVersion(row, version);
        db.update("UPDATE pull_listener SET archived=true,enabled=false,manual_pending=false,edit_version=edit_version+1 WHERE id=?", id);
    }

    @Transactional
    public void archiveSource(String id, int version) {
        var source = source(id);
        if (source == null) throw TaskService.error(HttpStatus.NOT_FOUND, "SOURCE_NOT_FOUND");
        lockEndpoint(source.getEndpointId());
        if (!db.rows(CURRENT + " WHERE r.source_id=?", id).isEmpty())
            throw TaskService.error(HttpStatus.CONFLICT, "SOURCE_SCOPE_IN_USE");
        int changed = version == 0
                ? db.update("INSERT INTO pull_source(id,endpoint_id,config,archived) VALUES (?,?,?,true) ON CONFLICT DO NOTHING",
                        id, source.getEndpointId(), json.valueToTree(source).toString())
                : db.update("UPDATE pull_source SET archived=true,edit_version=edit_version+1 WHERE id=? AND edit_version=? AND NOT archived", id, version);
        if (changed != 1) throw TaskService.error(HttpStatus.CONFLICT, "STALE_SOURCE");
    }

    private static void active(Map<String, Object> row) {
        if (Boolean.TRUE.equals(row.get("archived"))) throw TaskService.error(HttpStatus.NOT_FOUND, "LISTENER_NOT_FOUND");
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> sourceDetails() {
        Map<String, Map<String, Object>> endpointInfo = new HashMap<>();
        for (var ep : db.rows("SELECT e.id,r.name,r.protocol FROM endpoint e JOIN endpoint_revision r ON r.endpoint_id=e.id AND r.revision=e.revision")) {
            endpointInfo.put((String) ep.get("id"), ep);
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (var entry : sources().entrySet()) {
            PullSettings.Source s = entry.getValue();
            Map<String, Object> ep = endpointInfo.get(s.getEndpointId());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", entry.getKey());
            row.put("endpointId", s.getEndpointId());
            row.put("endpointName", ep == null ? s.getEndpointId() : ep.get("name"));
            row.put("protocol", ep == null ? "" : ep.get("protocol"));
            row.put("sourcePath", s.getSourcePath());
            row.put("unitType", s.getUnitType());
            row.put("scanDepth", s.getScanDepth());
            row.put("filePattern", s.getFilePattern());
            row.put("validation", s.getValidation());
            row.put("localRoot", s.getLocalRoot());
            row.put("recipientId", s.getRecipientId());
            row.put("manifestName", s.getManifestName());
            row.put("readyName", s.getReadyName());
            row.put("stableObservations", s.getStableObservations());
            row.put("minimumObservationSeconds", s.getMinimumObservationSeconds() == null ? 120 : s.getMinimumObservationSeconds());
            result.add(row);
        }
        return result;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> form(String id) {
        var listener = require(CURRENT + " WHERE l.id=?", id);
        JsonNode config = parse(listener.get("config"));
        for (String field : List.of("unitType", "filePattern", "scanDepth", "manifestName", "readyName", "validation", "localRoot",
                "recipientId", "stableObservations", "minimumObservationSeconds"))
            listener.put(field, config.path(field).asText(null));
        return listener;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> history(String id) {
        form(id);
        return db.rows("SELECT s.*,r.source_path,CAST(EXTRACT(epoch FROM s.ended_at-s.started_at) AS double precision) AS elapsed_seconds "
                + "FROM pull_listener_run s JOIN pull_listener_revision r ON r.listener_id=s.listener_id AND r.revision=s.revision "
                + "WHERE s.listener_id=? ORDER BY s.started_at DESC,s.id DESC LIMIT 30", id);
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> recentDiscoveries() {
        var runs = db.rows("SELECT r.id,r.listener_id,r.discovered_file_count,"
                + "coalesce(cast(links.tasks AS text),'[]') AS tasks FROM "
                + "(SELECT id,listener_id,discovered_file_count,ended_at FROM pull_listener_run "
                + "WHERE discovered_file_count>0 AND ended_at>=now()-interval '10 minutes' "
                + "ORDER BY ended_at DESC,id DESC LIMIT 100) r "
                + "LEFT JOIN LATERAL (SELECT json_agg(m ORDER BY m.task_id) AS tasks FROM "
                + "(SELECT t.owner_task_id AS task_id,count(*) AS file_count FROM pull_listener_discovery d "
                + "JOIN pull_transfer t ON t.id=d.transfer_id WHERE d.run_id=r.id GROUP BY t.owner_task_id) m) links ON true "
                + "ORDER BY r.ended_at DESC,r.id DESC");
        runs.forEach(run -> run.put("tasks", parse(run.get("tasks"))));
        return runs;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> discoveryRun(String listener, String run) {
        return require("SELECT r.id,r.started_at,r.discovered_file_count,"
                + "(SELECT CASE WHEN count(*)=r.discovered_file_count AND count(DISTINCT t.owner_task_id)=1 "
                + "THEN min(t.owner_task_id) END FROM pull_listener_discovery d "
                + "JOIN pull_transfer t ON t.id=d.transfer_id WHERE d.run_id=r.id) AS task_id "
                + "FROM pull_listener_run r WHERE r.listener_id=? AND r.id=?", listener, run);
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> discoveredFiles(String run, int limit, long offset) {
        return db.rows("SELECT c.source_path,d.relative_path,d.missing,t.owner_task_id AS task_id "
                + "FROM pull_listener_discovery d JOIN pull_candidate c ON c.candidate_key=d.candidate_key "
                + "LEFT JOIN pull_transfer t ON t.id=d.transfer_id WHERE d.run_id=? "
                + "ORDER BY c.source_path,d.relative_path,d.candidate_key,d.file_ordinal LIMIT ? OFFSET ?", run, limit, offset);
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> runTasks(String id, String run) {
        require("SELECT id FROM pull_listener_run WHERE listener_id=? AND id=?", id, run);
        return db.rows("SELECT t.id,t.external_task_id,t.trigger_type,t.status,t.acceptance_status,t.error_type "
                + "FROM pull_listener_run_task a JOIN transfer_task t ON t.id=a.task_id WHERE a.run_id=? "
                + "ORDER BY t.created_at,t.id", run);
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> apiTasks(String id) {
        form(id);
        return db.rows("SELECT id,external_task_id,trigger_type,status,acceptance_status,error_type "
                + "FROM transfer_task WHERE listener_id=? AND trigger_type='API' ORDER BY created_at DESC LIMIT 30", id);
    }

    @Transactional
    public String save(String id, int editVersion, String name, String source, String path, int period, String mode, boolean inherit) {
        if (name == null || name.isBlank() || name.length() > 100 || source == null || source.length() > 100
                || path == null || path.length() > 1000 || period < 1 || period > 86400
                || !Set.of("IMPORT_EXISTING", "BASELINE_ONLY").contains(mode))
            throw TaskService.error(HttpStatus.BAD_REQUEST, "INVALID_LISTENER");
        PullSettings.Source selected = source(source);
        if (selected == null) throw TaskService.error(HttpStatus.BAD_REQUEST, "SOURCE_NOT_CONFIGURED");
        Endpoint endpoint = lockEndpoint(selected.getEndpointId());
        EndpointRevision endpointRevision = current(endpoint);
        ObjectNode config = snapshot(source, selected, path, endpointRevision);
        rejectConflictingSources(source, path, endpointRevision, config);
        rejectConflictingListeners(id, endpoint.id, path, config);
        Timestamp now = Timestamp.from(clock.instant());
        if (id == null) {
            id = UUID.randomUUID().toString();
            db.update("INSERT INTO pull_listener(id,name,period_seconds,initial_mode,revision,next_run_at) VALUES (?,?,?,?,1,?)",
                    id, name.trim(), period, mode, now);
            insertRevision(id, 1, endpoint.id, source, path, config);
            return id;
        }
        Map<String, Object> previous = require(CURRENT + " WHERE l.id=? FOR UPDATE OF l", id);
        active(previous);
        if (parse(previous.get("config")).path("routeManaged").asBoolean())
            throw TaskService.error(HttpStatus.CONFLICT, "STALE_LISTENER");
        checkVersion(previous, editVersion);
        if (!endpoint.id.equals(previous.get("endpoint_id")) || !mode.equals(previous.get("initial_mode")))
            throw TaskService.error(HttpStatus.BAD_REQUEST, "LISTENER_IDENTITY_FIXED");
        int revision = number(previous, "revision");
        boolean scopeChanged = !path.equals(previous.get("source_path")) || !config.equals(parse(previous.get("config")));
        if (scopeChanged) {
            if (!inherit) throw TaskService.error(HttpStatus.CONFLICT, "CONFIRM_SCOPE_CHANGE");
            insertRevision(id, ++revision, endpoint.id, source, path, config);
        }
        boolean reschedule = scopeChanged || period != number(previous, "period_seconds");
        db.update("UPDATE pull_listener SET name=?,period_seconds=?,revision=?,edit_version=edit_version+1,"
                + "next_run_at=CASE WHEN ? THEN cast(? AS timestamptz) ELSE next_run_at END WHERE id=?",
                name.trim(), period, revision, reschedule, now, id);
        return id;
    }

    @Transactional
    public void toggle(String id, int editVersion) {
        var listener = require("SELECT edit_version,enabled,archived FROM pull_listener WHERE id=? FOR UPDATE", id);
        active(listener);
        checkVersion(listener, editVersion);
        if (!Boolean.TRUE.equals(listener.get("enabled"))) callbacks.centerPair();
        db.update("UPDATE pull_listener SET enabled=NOT enabled,edit_version=edit_version+1,"
                + "next_run_at=CASE WHEN enabled THEN next_run_at ELSE cast(? AS timestamptz) END WHERE id=?",
                Timestamp.from(clock.instant()), id);
    }

    @Transactional
    public void manual(String id) {
        if (!engineEnabled || !pulls.isIntakeEnabled())
            throw TaskService.error(HttpStatus.SERVICE_UNAVAILABLE, "ENGINE_NOT_READY");
        var listener = form(id);
        Endpoint endpoint = lockEndpoint((String) listener.get("endpoint_id"));
        if (!endpoint.enabled) throw TaskService.error(HttpStatus.BAD_REQUEST, "ENDPOINT_DISABLED");
        active(require("SELECT archived FROM pull_listener WHERE id=? FOR UPDATE", id));
        callbacks.centerPair();
        // One pending manual scan survives capacity limits and supersedes the next due tick.
        db.update("UPDATE pull_listener SET manual_pending=true WHERE id=? AND NOT EXISTS "
                + "(SELECT 1 FROM pull_listener_run WHERE listener_id=? AND status='SCANNING' AND trigger_type='MANUAL')", id, id);
        db.update("UPDATE pull_listener_run SET coalesced_reason='MANUAL_ALREADY_RUNNING' WHERE listener_id=? "
                + "AND status='SCANNING' AND trigger_type='MANUAL'", id);
    }

    ObjectNode resolveApi(ObjectNode request, String caller, EndpointRevision endpoint) {
        String id = TaskService.required(request, "listenerId", 36);
        var listener = require(CURRENT + " WHERE l.id=? FOR SHARE OF l", id);
        active(listener);
        if (!endpoint.endpointId.equals(listener.get("endpoint_id")))
            throw TaskService.error(HttpStatus.BAD_REQUEST, "LISTENER_ENDPOINT_MISMATCH");
        if (parse(listener.get("config")).path("routeManaged").asBoolean())
            throw TaskService.error(HttpStatus.FORBIDDEN, "SOURCE_FORBIDDEN");
        PullSettings.Source available = source((String) listener.get("source_id"));
        if (available == null || !available.getCallerIds().contains(caller))
            throw TaskService.error(HttpStatus.FORBIDDEN, "SOURCE_FORBIDDEN");
        ObjectNode config = checkedSnapshot(listener, endpoint);
        String base = (String) listener.get("source_path");
        String path = request.has("sourcePath") ? TaskService.required(request, "sourcePath", 1000) : base;
        if (!PullSettings.within(path, base)) throw TaskService.error(HttpStatus.BAD_REQUEST, "LISTENER_SCOPE_MISMATCH");
        try {
            if (PullSettings.resolveScope(config.path("remoteRoot").asText(), path).length() > 1000) throw new IllegalArgumentException();
        }
        catch (IllegalArgumentException error) { throw TaskService.error(HttpStatus.BAD_REQUEST, "LISTENER_SCOPE_MISMATCH"); }
        int depth = config.path("scanDepth").asInt();
        if (!base.equals(path) && depth != PullSettings.RECURSIVE_SCAN) {
            int difference = PullSettings.pathDepth(path) - PullSettings.pathDepth(base);
            if (PullManifest.active(config)) {
                depth = Math.max(1, depth) - difference;
                if (depth < 1) throw TaskService.error(HttpStatus.BAD_REQUEST, "LISTENER_SCOPE_MISMATCH");
            } else {
                depth -= difference;
                String name = path.substring(path.lastIndexOf('/') + 1);
                if (depth < 0 || (depth == 0 && !PullProcessor.selected(name, config)))
                    throw TaskService.error(HttpStatus.BAD_REQUEST, "LISTENER_SCOPE_MISMATCH");
            }
            config.put("scanDepth", depth);
        }
        return config.put("requestPath", path).put("listenerRevision", number(listener, "revision"));
    }

    ObjectNode checkedSnapshot(Map<String, Object> listener, EndpointRevision endpoint) {
        active(listener);
        callbacks.centerPair();
        String path = (String) listener.get("source_path");
        String id = (String) listener.get("source_id");
        ObjectNode stored = ((ObjectNode) parse(listener.get("config"))).deepCopy();
        stored.remove(List.of("targetRef", "targetSubdirectory"));
        if (stored.path("routeManaged").asBoolean()) {
            String root = stored.path("remoteRoot").asText();
            if (endpoint.readRoot != null && !ControlledPaths.within(endpoint.readRoot, root))
                throw TaskService.error(HttpStatus.CONFLICT, "LISTENER_SCOPE_REVIEW_REQUIRED");
            var definition = routeDefinition(stored);
            var config = PullSettings.configuredSnapshot(json, id, definition, path, endpoint.forPullRoute(root), null, true);
            config.put("routeManaged", true).set("callerIds", stored.path("callerIds"));
            if (!config.equals(stored)) throw TaskService.error(HttpStatus.CONFLICT, "LISTENER_SCOPE_REVIEW_REQUIRED");
            config.put("recipientId", callbacks.centerCaller());
            rejectConflictingListeners((String) listener.get("id"), endpoint.endpointId, path, config);
            return PullSettings.forScanning(config);
        }
        ObjectNode config = snapshot(id, source(id), path, endpoint);
        if (!config.equals(stored))
            throw TaskService.error(HttpStatus.CONFLICT, "LISTENER_SCOPE_REVIEW_REQUIRED");
        rejectConflictingSources(id, path, endpoint, config);
        rejectConflictingListeners((String) listener.get("id"), endpoint.endpointId, path, config);
        return PullSettings.forScanning(config);
    }

    void rejectConflictingListeners(String id, String endpoint, String path, JsonNode config) {
        rejectConflictingListeners(id, null, endpoint, path, config);
    }

    private void rejectConflictingListeners(String id, String source, String endpoint, String path, JsonNode config) {
        for (var other : db.rows(CURRENT + " WHERE r.endpoint_id=? AND NOT l.archived", endpoint))
            if (!Objects.equals(id, other.get("id")) && !Objects.equals(source, other.get("source_id")))
                compare(path, config, (String) other.get("source_path"), parse(other.get("config")));
    }

    private void rejectConflictingSources(String source, String path, EndpointRevision endpoint, JsonNode config) {
        for (var entry : sources().entrySet()) {
            var other = entry.getValue();
            if (entry.getKey().equals(source) || !endpoint.endpointId.equals(other.getEndpointId())
                    || !Objects.equals(config.path("localRoot").asText(), other.getLocalRoot())
                    || !Objects.equals(config.path("recipientId").asText(), other.getRecipientId())
                    || !Objects.equals(config.path("validation").asText(), other.getValidation())
                    || other.getSourcePath() == null || !overlap(path, other.getSourcePath())) continue;
            compare(path, config, other.getSourcePath(), snapshot(entry.getKey(), other, other.getSourcePath(), endpoint));
        }
    }

    private static void compare(String path, JsonNode config, String otherPath, JsonNode other) {
        String a = PullSettings.resolveScope(config.path("remoteRoot").asText(), path);
        String b = PullSettings.resolveScope(other.path("remoteRoot").asText(), otherPath);
        if (!overlap(a, b) || !PullProcessor.deliveryScope(config).equals(PullProcessor.deliveryScope(other))) return;
        boolean hash = "HASH".equals(config.path("validation").asText());
        boolean sameUnitType = config.path("unitType").equals(other.path("unitType"));
        boolean sameUnitDepth = PullSettings.pathDepth(a) + config.path("scanDepth").asInt()
                == PullSettings.pathDepth(b) + other.path("scanDepth").asInt();
        if (!hash && (!sameUnitType || (config.path("unitType").asText().equals("PACKAGE_DIR") && !sameUnitDepth)))
            throw TaskService.error(HttpStatus.CONFLICT, "OVERLAPPING_VERSION_RULES");
    }

    private static boolean overlap(String a, String b) {
        return PullSettings.within(a, b) || PullSettings.within(b, a);
    }

    private ObjectNode snapshot(String id, PullSettings.Source source, String path, EndpointRevision endpoint) {
        ObjectNode config = PullSettings.configuredSnapshot(json, id, source, path, endpoint, source.getRecipientId() == null ? null : registry.all().get(source.getRecipientId()));
        if (!config.hasNonNull("minimumObservationSeconds")) config.put("minimumObservationSeconds", 120);
        return config;
    }

    private void insertRevision(String id, int revision, String endpoint, String source, String path, ObjectNode config) {
        db.update("INSERT INTO pull_listener_revision(listener_id,revision,endpoint_id,source_id,source_path,config) VALUES (?,?,?,?,?,?)",
                id, revision, endpoint, source, path, config.toString());
    }

    Endpoint lockEndpoint(String id) {
        return endpoints.lockById(id).orElseThrow(() -> TaskService.error(HttpStatus.BAD_REQUEST, "ENDPOINT_NOT_FOUND"));
    }

    EndpointRevision current(Endpoint endpoint) {
        return revisions.findByEndpointIdAndRevision(endpoint.id, endpoint.revision).orElseThrow();
    }

    Map<String, Object> require(String sql, Object... args) {
        return db.rows(sql, args).stream().findFirst().orElseThrow(() -> TaskService.error(HttpStatus.NOT_FOUND, "LISTENER_NOT_FOUND"));
    }

    private JsonNode parse(Object value) {
        try { return json.readTree((String) value); }
        catch (JsonProcessingException error) { throw new IllegalStateException(error); }
    }

    private static void checkVersion(Map<String, Object> previous, int editVersion) {
        if (editVersion != number(previous, "edit_version"))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "STALE_LISTENER");
    }

    static int number(Map<String, Object> row, String field) { return ((Number) row.get(field)).intValue(); }
}
