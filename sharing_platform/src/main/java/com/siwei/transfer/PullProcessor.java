package com.siwei.transfer;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.siwei.endpoint.*;
import com.siwei.protocol.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.*;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@ConditionalOnProperty(name = "platform.pulls.enabled", havingValue = "true", matchIfMissing = true)
public class PullProcessor implements TaskProcessor {
    private static final String PRECHECK_FAILED = "PRECHECK_FAILED";
    private final PullStore db;
    private final TransferJpa outbox;
    private final ObjectMapper json;
    private final EndpointRevisionRepository revisions;
    private final RemoteFileClientFactory clients;
    private final TransferSettings settings;
    private final TransactionTemplate tx;
    private final Clock clock;

    public PullProcessor(PullStore db, TransferJpa outbox, ObjectMapper json, EndpointRevisionRepository revisions,
                         RemoteFileClientFactory clients, TransferSettings settings,
                         org.springframework.transaction.PlatformTransactionManager manager, Clock clock) {
        this.db = db; this.outbox = outbox; this.json = json; this.revisions = revisions;
        this.clients = clients; this.settings = settings; this.tx = new TransactionTemplate(manager);
        this.clock = clock;
    }
    @Override public String direction() { return "PULL"; }

    @Override public Result process(Task task) throws Exception {
        var record = db.one("SELECT pull_config,pull_scan_complete,claim_id,listener_id,read_only_recheck FROM transfer_task WHERE id=?", task.taskRecordId);
        JsonNode config = json.readTree((String) record.get("pull_config"));
        EndpointRevision endpoint = revisions.findById(task.endpointRevisionId).orElseThrow();
        String root = config.path("remoteRoot").asText(endpoint.readRoot);
        String scope = PullSettings.resolveScope(root, config.path("requestPath")
                .asText(json.readTree(task.canonicalRequest).path("sourcePath").asText()));
        String listener = (String) record.get("listener_id");
        String claim = (String) record.get("claim_id");
        if (claim == null || !claim.equals(task.claimId)) throw new IllegalStateException("TASK_NOT_CLAIMED");
        boolean retired = "HASH".equals(config.path("validation").asText()) && !PullManifest.active(config);
        if (retired) {
            retireLegacyHash(task.taskRecordId, claim);
            record.put("pull_scan_complete", true);
        }
        boolean approved = !task.schedulerPull || precheckPassed(task.taskRecordId);
        List<Map<String, Object>> units = db.rows("SELECT * FROM pull_task_unit WHERE task_id=? ORDER BY source_path", task.taskRecordId);
        if (retired && units.isEmpty()) return new Result("FAILED", "COMPLETE", PullManifest.CUTOVER, PullManifest.CUTOVER);
        if (Boolean.TRUE.equals(record.get("read_only_recheck"))) {
            for (var unit : units) {
                String id = (String) unit.get("transfer_id");
                if (id != null && "PUBLISHING".equals(transfer(id).get("status")))
                    execute(null, task, id, claim, endpoint.concurrency, true);
            }
            return waiting();
        }
        boolean needsRemote = !(Boolean) record.get("pull_scan_complete") || units.stream().anyMatch(u -> u.get("transfer_id") == null && !"FAILED".equals(u.get("status")));
        boolean workNeeded = needsRemote;
        for (var unit : units) if (unit.get("transfer_id") != null) {
            if (!approved) break;
            var delivery = transfer((String) unit.get("transfer_id"));
            String state = (String) delivery.get("status");
            if (task.schedulerPull && "SOURCE_CHANGED".equals(state)) continue;
            if ((task.schedulerPull || Boolean.TRUE.equals(delivery.get("xml_flow"))) && !task.taskRecordId.equals(delivery.get("owner_task_id"))) continue;
            if (!"SOURCE_CHANGED".equals(state) && !task.endpointRevisionId.equals(delivery.get("owner_revision"))) continue;
            if (!Set.of("PUBLISHED", "FAILED").contains(state)) {
                workNeeded = true;
                if (!state.equals("PUBLISHING")) needsRemote = true;
            }
        }
        if (workNeeded) try (RemoteFileClient remote = needsRemote
                ? clients.connect(config.path("routeManaged").asBoolean() ? endpoint.forPullRoute(root) : endpoint) : null) {
            if (!(Boolean) record.get("pull_scan_complete")) {
                List<String> paths;
                try {
                    paths = discover(remote, scope, config);
                } catch (InvalidSource error) {
                    if (!"HASH_SOURCE_REQUIRES_DIRECTORY".equals(error.getMessage())) throw error;
                    return new Result("FAILED", "COMPLETE", error.getMessage(), "哈希校验需要监听目录，请将来源路径改为目录。");
                }
                if (paths == null) return waiting();
                tx.executeWithoutResult(status -> {
                    for (String path : paths) db.update("INSERT INTO pull_task_unit(task_id,source_path) VALUES (?,?) ON CONFLICT DO NOTHING", task.taskRecordId, path);
                    db.update("UPDATE transfer_task SET pull_scan_complete=true,attempts=0 WHERE id=? AND claim_id=?", task.taskRecordId, claim);
                });
                units = db.rows("SELECT * FROM pull_task_unit WHERE task_id=? ORDER BY source_path", task.taskRecordId);
            }
            for (var unit : units) {
                String path = (String) unit.get("source_path");
                if ("FAILED".equals(unit.get("status"))) {
                    if (!approved) return waiting();
                    continue;
                }
                String transfer = (String) unit.get("transfer_id");
                if (transfer != null) {
                    var delivery = transfer(transfer);
                    if ("SOURCE_CHANGED".equals(delivery.get("status"))) {
                        if (task.schedulerPull) continue;
                        db.update("UPDATE pull_task_unit SET transfer_id=NULL,status='WAITING_SOURCE' WHERE task_id=? AND source_path=?", task.taskRecordId, path);
                        transfer = null;
                    }
                }
                if (transfer == null) {
                    Instant started = clock.instant();
                    try {
                        ObjectNode observation = observe(remote, path, config);
                        transfer = freeze(task, path, config, observation, started, listener);
                        db.update("UPDATE pull_task_unit SET attempts=0 WHERE task_id=? AND source_path=?", task.taskRecordId, path);
                    } catch (NotReady error) {
                        candidateError(task.endpointId, path, config, started, error.getMessage());
                        db.update("UPDATE pull_task_unit SET error_type=? WHERE task_id=? AND source_path=?", error.getMessage(), task.taskRecordId, path);
                        continue;
                    } catch (IOException | IllegalArgumentException error) {
                        candidateError(task.endpointId, path, config, started, reason(error));
                        if (unitFailure(task, path, error) && !approved) return waiting();
                        continue;
                    }
                }
                if (approved && transfer != null && task.endpointRevisionId.equals(transfer(transfer).get("owner_revision")))
                    execute(remote, task, transfer, claim, endpoint.concurrency, false);
            }
        }
        if (!task.schedulerPull) remind(task.taskRecordId, config.path("acceptanceSeconds").asInt());
        // The worker recomputes persisted unit states under a lock before releasing its claim.
        return waiting();
    }

    public void finish(String task, String claim) {
        String config = (String) db.one("SELECT pull_config FROM transfer_task WHERE id=?", task).get("pull_config");
        try { db.aggregate(task, claim, json.readTree(config).path("observationSeconds").asInt()); }
        catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException(e); }
    }

    void finishScheduler(Task task, String claim, Result result) {
        String id = task.taskRecordId;
        tx.executeWithoutResult(status -> {
            var row = db.one("SELECT status,claim_id,pull_config,pull_scan_complete FROM transfer_task WHERE id=? FOR UPDATE", id);
            if (!"RUNNING".equals(row.get("status")) || !claim.equals(row.get("claim_id"))) return;
            JsonNode config = parseConfig((String) row.get("pull_config"));
            boolean retired = "HASH".equals(config.path("validation").asText()) && !PullManifest.active(config);
            boolean prechecked = precheckPassed(id)
                    || (retired && !db.rows("SELECT id FROM transfer_notification WHERE task_id=? AND stage='PRECHECK'", id).isEmpty());
            boolean fatal = "FAILED".equals(result.status);
            if (fatal && prechecked) {
                failUnstartedDeliveries(id, claim, result.errorType);
                db.update("UPDATE pull_task_unit SET status='FAILED',error_type=? WHERE task_id=? AND transfer_id IS NULL", result.errorType, id);
                db.update("UPDATE transfer_task SET pull_scan_complete=true WHERE id=?", id);
            }
            var units = db.deliveries(id);
            var owned = units.stream().filter(u -> id.equals(u.get("owner_task_id"))).collect(java.util.stream.Collectors.toList());
            if (!prechecked) {
                String reason = null;
                if (retired) reason = PullManifest.CUTOVER;
                else if (fatal) reason = Objects.toString(result.errorDetail, Objects.toString(result.errorType, PRECHECK_FAILED));
                else reason = units.stream().filter(u -> "FAILED".equals(u.get("unit_status")))
                            .map(u -> Objects.toString(u.get("unit_error"), "UNIT_FAILED")).findFirst().orElse(null);
                if (reason != null) {
                    failUnstartedDeliveries(id, claim, PRECHECK_FAILED);
                    db.update("UPDATE pull_task_unit SET status='FAILED',error_type=coalesce(error_type,?) WHERE task_id=? AND transfer_id IS NULL", PRECHECK_FAILED, id);
                    if (outbox.finishTask(id, claim, new Result("FAILED", "PRECHECK", PRECHECK_FAILED, reason), true) == 1)
                        schedulerNotification(id, "PRECHECK", "FAILED", config.path("xmlFeedbackUrl").asText(),
                                LegacyXml.pullPrecheck(task, config, List.of(), reason));
                    return;
                }
                boolean frozen = Boolean.TRUE.equals(row.get("pull_scan_complete")) && units.stream()
                        .allMatch(u -> u.get("transfer_id") != null);
                if (!frozen) {
                    db.update("UPDATE transfer_task SET status='WAITING_SOURCE',phase='WAITING_SOURCE',next_run_at=now()+(? * interval '1 second'),"
                            + "claim_id=NULL,claimed_at=NULL,attempts=0,updated_at=now(),version=version+1 WHERE id=? AND claim_id=?",
                            config.path("observationSeconds").asInt(), id, claim);
                    return;
                }
                if (!owned.isEmpty()) {
                    var files = db.rows("SELECT t.source_path,f.relative_path,f.size_bytes,f.expected_hash FROM pull_task_unit u "
                            + "JOIN pull_transfer t ON t.id=u.transfer_id JOIN pull_file f ON f.transfer_id=t.id "
                            + "WHERE u.task_id=? AND t.owner_task_id=? ORDER BY t.source_path,f.relative_path", id, id);
                    String payload = LegacyXml.pullPrecheck(task, config, files, null);
                    if (outbox.finishTask(id, claim, new Result("WAITING_FEEDBACK", "PRECHECK", null, null), true) == 1)
                        schedulerNotification(id, "PRECHECK", "WAITING_FEEDBACK", config.path("xmlFeedbackUrl").asText(), payload);
                    return;
                }
                db.aggregate(id, claim, config.path("observationSeconds").asInt());
                return;
            }
            db.aggregate(id, claim, config.path("observationSeconds").asInt());
            String state = (String) db.one("SELECT status FROM transfer_task WHERE id=?", id).get("status");
            if ("SUCCEEDED".equals(state) || "FAILED".equals(state)) {
                String payload = LegacyXml.pullComplete(task, config, owned, state);
                schedulerNotification(id, "COMPLETE", state, config.path("xmlCompletionUrl").asText(), payload);
                db.update("UPDATE transfer_task SET phase='COMPLETE' WHERE id=?", id);
            }
        });
    }

    private void retireLegacyHash(String task, String claim) {
        tx.executeWithoutResult(status -> {
            if (db.update("UPDATE transfer_task SET pull_scan_complete=true WHERE id=? AND claim_id=?", task, claim) != 1)
                throw new IllegalStateException("TASK_NOT_CLAIMED");
            db.update("UPDATE pull_task_unit u SET status='FAILED',error_type=? WHERE task_id=? AND (transfer_id IS NULL "
                    + "OR EXISTS (SELECT 1 FROM pull_transfer t WHERE t.id=u.transfer_id AND t.status IN ('DOWNLOADING','SOURCE_CHANGED') AND NOT t.publish_intent))",
                    PullManifest.CUTOVER, task);
            for (var transfer : db.rows("SELECT id FROM pull_transfer WHERE owner_task_id=? AND status='DOWNLOADING' AND NOT publish_intent ORDER BY id", task)) {
                String id = (String) transfer.get("id");
                if (db.update("UPDATE pull_transfer SET status='FAILED',error_type=?,claim_id=NULL,claimed_at=NULL,current_file=NULL "
                        + "WHERE id=? AND status='DOWNLOADING' AND NOT publish_intent", PullManifest.CUTOVER, id) == 1)
                    notification(id, null, PullManifest.CUTOVER);
            }
        });
    }

    private boolean precheckPassed(String task) {
        return !db.rows("SELECT id FROM transfer_notification WHERE task_id=? AND stage='PRECHECK' AND protocol=? AND result_status='WAITING_FEEDBACK'",
                task, LegacyXml.SCHEDULER_PROTOCOL).isEmpty();
    }

    private void schedulerNotification(String task, String stage, String result, String url, String payload) {
        outbox.insertNotification(UUID.randomUUID().toString(), task, stage, result, LegacyXml.SCHEDULER_PROTOCOL, url, payload, TaskWorker.sha256(payload));
    }

    void failUnstartedDeliveries(String task, String claim, String reason) {
        tx.executeWithoutResult(status -> {
            for (var delivery : db.rows("SELECT id FROM pull_transfer WHERE owner_task_id=? AND status='DOWNLOADING' AND claim_id IS NULL ORDER BY id", task)) {
                String id = (String) delivery.get("id");
                if (db.update("UPDATE pull_transfer SET status='FAILED',error_type=? WHERE id=? AND status='DOWNLOADING' AND claim_id IS NULL "
                                + "AND EXISTS (SELECT 1 FROM transfer_task WHERE id=? AND claim_id=?)",
                        reason, id, task, claim) == 1) notification(id, null, reason);
            }
        });
    }
    private static Result waiting() { return new Result("WAITING_SOURCE", "PULL", null, null); }

    List<String> discover(RemoteFileClient remote, String scope, JsonNode config) throws IOException {
        String root = config.path("remoteRoot").asText();
        int depth = config.path("scanDepth").asInt();
        if (!PullManifest.active(config) && depth == 0 && isControl(scope.substring(scope.lastIndexOf('/') + 1), config)) return List.of();
        if (!exists(remote, scope, root)) return null;
        if (PullManifest.active(config)) {
            if (!remote.lstat(scope).directory) throw new InvalidSource("HASH_SOURCE_REQUIRES_DIRECTORY");
            List<String> manifests = new ArrayList<>();
            discoverManifests(remote, scope, depth == PullSettings.RECURSIVE_SCAN ? 33 : Math.max(1, depth), manifests, new int[1]);
            Collections.sort(manifests);
            return manifests;
        }
        if (depth == 0) return List.of(scope);
        boolean recursive = depth == PullSettings.RECURSIVE_SCAN;
        if (recursive && !scope.equals(root)) {
            var entry = remote.lstat(scope);
            ordinary(entry);
            if (entry.regular) return selected(scope.substring(scope.lastIndexOf('/') + 1), config) ? List.of(scope) : List.of();
        }
        List<String> result = new ArrayList<>();
        discoverAt(remote, scope, recursive ? 32 : depth, recursive, config, result, new int[1]);
        Collections.sort(result);
        return result;
    }

    private void discoverManifests(RemoteFileClient remote, String directory, int depth, List<String> manifests, int[] visited) throws IOException {
        for (RemoteFileClient.Entry entry : remote.list(directory)) {
            String path = child(directory, entry.name);
            if (++visited[0] > 100000 || path.length() > 1000) throw new InvalidSource("SCAN_TOO_LARGE");
            if (entry.link) continue;
            if (entry.directory && depth > 1) {
                safeName(entry.name);
                discoverManifests(remote, path, depth - 1, manifests, visited);
            } else if (entry.regular && PullManifest.readyName(entry.name)) {
                manifests.add(path);
                if (manifests.size() > 10000) throw new InvalidSource("TOO_MANY_UNITS");
            }
        }
    }

    private static String child(String parent, String name) { return (parent.equals("/") ? "" : parent) + "/" + name; }
    private void discoverAt(RemoteFileClient remote, String root, int depth, boolean recursive, JsonNode config,
                            List<String> found, int[] visited) throws IOException {
        for (RemoteFileClient.Entry entry : remote.list(root)) {
            String path = root.equals("/") ? root + entry.name : root + "/" + entry.name;
            if (++visited[0] > 100000 || path.length() > 1000) throw new InvalidSource("SCAN_TOO_LARGE");
            if (!entry.directory && PullManifest.controlName(entry.name)) continue;
            safeName(entry.name); ordinary(entry);
            if (entry.directory && (recursive || depth > 1)) {
                if (depth == 1) throw new InvalidSource("SOURCE_TOO_DEEP");
                discoverAt(remote, path, depth - 1, recursive, config, found, visited);
            } else if ((recursive || depth == 1) && (config.path("unitType").asText().equals("FILE") ? entry.regular : entry.directory)
                    && selected(entry.name, config)) {
                found.add(path);
            }
            if (found.size() > 10000) throw new InvalidSource("TOO_MANY_UNITS");
        }
    }
    static boolean selected(String name, JsonNode config) {
        return !isControl(name, config)
                && FileSystems.getDefault().getPathMatcher("glob:" + config.path("filePattern").asText()).matches(Paths.get(name));
    }

    ObjectNode observe(RemoteFileClient remote, String path, JsonNode config) throws IOException {
        if (PullManifest.active(config)) return observeManifest(remote, path, config);
        if (!exists(remote, path, config.path("remoteRoot").asText())) throw new NotReady("SOURCE_MISSING");
        boolean file = config.path("unitType").asText().equals("FILE");
        RemoteFileClient.Entry root = remote.lstat(path); ordinary(root);
        if (file != root.regular) throw new InvalidSource("UNIT_TYPE_MISMATCH");
        ObjectNode observed = json.createObjectNode();
        ArrayNode files = observed.putArray("files"), dirs = observed.putArray("directories");
        if (file) addFile(files, path.substring(path.lastIndexOf('/') + 1), root);
        else scanTree(remote, path, "", config, files, dirs, 0);
        List<JsonNode> ordered = new ArrayList<>(); files.forEach(ordered::add);
        ordered.sort(Comparator.comparing(n -> n.path("path").asText())); files.removeAll(); ordered.forEach(files::add);
        List<String> directories = new ArrayList<>(); dirs.forEach(n -> directories.add(n.asText()));
        Collections.sort(directories); dirs.removeAll(); directories.forEach(dirs::add);
        Set<String> folded = new HashSet<>();
        for (JsonNode f : files) if (!folded.add(f.path("path").asText().toLowerCase(Locale.ROOT))) throw new InvalidSource("CASE_COLLISION");
        for (JsonNode d : dirs) if (!folded.add(d.asText().toLowerCase(Locale.ROOT))) throw new InvalidSource("CASE_COLLISION");
        String manifestName = config.path("manifestName").asText(null), readyName = config.path("readyName").asText(null);
        String manifestSha = null;
        int controlFiles = 0; long controlBytes = 0;
        JsonNode expected = null;
        if (manifestName != null && exists(remote, control(path, file, manifestName), config.path("remoteRoot").asText())) {
            byte[] bytes = controlBytes(remote, control(path, file, manifestName));
            controlFiles++; controlBytes += bytes.length;
            manifestSha = hex(sha().digest(bytes));
            JsonNode manifest = json.readTree(bytes);
            if (!manifest.isObject() || !manifest.path("version").isTextual() || manifest.path("version").asText().isBlank()
                    || !manifest.path("files").isObject()) throw new InvalidSource("INVALID_MANIFEST");
            expected = manifest.path("files");
            observed.put("manifestSha256", manifestSha); observed.put("upstreamVersion", manifest.path("version").asText());
            if (expected.size() != files.size()) throw new NotReady("MANIFEST_SET_MISMATCH");
            for (JsonNode f : files) {
                JsonNode hash = expected.get(f.path("path").asText());
                if (hash == null || !hash.isTextual() || !hash.asText().matches("[a-fA-F0-9]{64}")) throw new InvalidSource("INVALID_EXPECTED_HASH");
                ((ObjectNode) f).put("expectedHash", hash.asText().toLowerCase(Locale.ROOT));
            }
        }
        boolean ready = true;
        String reason = null;
        if (files.isEmpty()) { ready = false; reason = "EMPTY_UNIT"; }
        for (JsonNode f : files) if (f.path("notReady").asBoolean()) { ready = false; reason = "EMPTY_OR_TEMPORARY_FILE"; }
        if (config.path("validation").asText().equals("HASH") && expected == null) { ready = false; reason = "EXPECTED_HASH_REQUIRED"; }
        if (manifestName != null && manifestSha == null) { ready = false; reason = "MANIFEST_MISSING"; }
        if (manifestSha == null) for (JsonNode f : files) if (f.path("modifiedMillis").isNull()) {
            ready = false; reason = "SOURCE_TIME_UNAVAILABLE";
        }
        if (readyName != null) {
            String marker = control(path, file, readyName);
            if (!exists(remote, marker, config.path("remoteRoot").asText())) { ready = false; reason = "READY_MISSING"; }
            else {
                byte[] bytes = controlBytes(remote, marker);
                controlFiles++; controlBytes += bytes.length;
                String text = new String(bytes, StandardCharsets.UTF_8).trim();
                observed.put("readySha256", hex(sha().digest(bytes)));
                if (manifestSha != null && !manifestSha.equals(text)) { ready = false; reason = "READY_VERSION_MISMATCH"; }
            }
        }
        observed.put("ready", ready);
        observed.put("controlFiles", controlFiles); observed.put("controlBytes", controlBytes);
        if (reason != null) observed.put("reason", reason);
        return observed;
    }

    private ObjectNode observeManifest(RemoteFileClient remote, String path, JsonNode config) throws IOException {
        String root = config.path("remoteRoot").asText();
        if (!PullManifest.readyName(path)) throw new InvalidSource("INVALID_READY_NAME");
        safeName(path.substring(path.lastIndexOf('/') + 1));
        if (!exists(remote, path, root)) throw new NotReady("READY_MISSING");
        var marker = remote.lstat(path);
        ordinary(marker);
        if (!marker.regular || marker.size != 0) throw new NotReady("READY_NOT_EMPTY");
        String manifestPath = PullManifest.manifestPath(path);
        if (!exists(remote, manifestPath, root)) throw new NotReady("MANIFEST_MISSING");
        byte[] bytes = controlBytes(remote, manifestPath);
        if (bytes.length == 0) throw new InvalidSource("INVALID_MANIFEST");
        PullManifest manifest = PullManifest.parse(json, manifestPath, bytes);
        if (manifest.files.isEmpty()) throw new InvalidSource("EMPTY_MANIFEST");
        ObjectNode observed = json.createObjectNode();
        ArrayNode files = observed.putArray("files"), directories = observed.putArray("directories");
        Set<String> dirs = new TreeSet<>(), folded = new HashSet<>();
        Map<String, Map<String, RemoteFileClient.Entry>> listings = new HashMap<>();
        int visited = 0;
        boolean ready = true;
        for (var expected : new TreeMap<>(manifest.files).entrySet()) {
            String relative = expected.getKey();
            safeRelative(relative);
            String[] parts = relative.split("/");
            if (parts.length > 33 || PullManifest.controlName(parts[parts.length - 1])) throw new InvalidSource("INVALID_SOURCE_PATH");
            String directory = path.substring(0, Math.max(1, path.lastIndexOf('/')));
            if (child(directory, relative).length() > 1000) throw new InvalidSource("INVALID_SOURCE_PATH");
            String prefix = "";
            for (int i = 0; i < parts.length; i++) {
                var listing = listings.get(directory);
                if (listing == null) {
                    listing = new HashMap<>();
                    for (var entry : remote.list(directory)) {
                        if (++visited > 100000) throw new InvalidSource("SOURCE_TOO_LARGE");
                        listing.put(entry.name, entry);
                    }
                    listings.put(directory, listing);
                }
                var entry = listing.get(parts[i]);
                if (entry == null) throw new NotReady("MANIFEST_FILE_MISSING");
                ordinary(entry);
                directory = child(directory, parts[i]);
                prefix = prefix.isEmpty() ? parts[i] : prefix + "/" + parts[i];
                if (i < parts.length - 1) {
                    if (!entry.directory) throw new InvalidSource("INVALID_SOURCE_PATH");
                    if (dirs.add(prefix) && !folded.add(prefix.toLowerCase(Locale.ROOT))) throw new InvalidSource("CASE_COLLISION");
                } else {
                    if (!folded.add(relative.toLowerCase(Locale.ROOT))) throw new InvalidSource("CASE_COLLISION");
                    addFile(files, relative, remote.lstat(directory));
                    ObjectNode file = (ObjectNode) files.get(files.size() - 1);
                    file.put("expectedHash", expected.getValue());
                    ready &= !file.path("notReady").asBoolean();
                }
                if (dirs.size() + files.size() > 100000) throw new InvalidSource("SOURCE_TOO_LARGE");
            }
        }
        dirs.forEach(directories::add);
        observed.put("manifestSha256", hex(sha().digest(bytes))).put("upstreamVersion", manifest.version);
        observed.put("ready", ready).put("controlFiles", 2).put("controlBytes", bytes.length);
        if (!ready) observed.put("reason", "EMPTY_OR_TEMPORARY_FILE");
        return observed;
    }
    private void scanTree(RemoteFileClient remote, String root, String relative, JsonNode config,
                          ArrayNode files, ArrayNode dirs, int depth) throws IOException {
        if (depth > 32) throw new InvalidSource("SOURCE_TOO_DEEP");
        List<RemoteFileClient.Entry> entries = remote.list(root);
        entries.sort(Comparator.comparing(e -> e.name));
        for (RemoteFileClient.Entry entry : entries) {
            if (!entry.directory && PullManifest.controlName(entry.name)) continue;
            safeName(entry.name); ordinary(entry);
            if (relative.isEmpty() && isControl(entry.name, config)) continue;
            String name = relative.isEmpty() ? entry.name : relative + "/" + entry.name;
            if (entry.directory) {
                dirs.add(name); scanTree(remote, root + "/" + entry.name, name, config, files, dirs, depth + 1);
            } else addFile(files, name, remote.lstat(root + "/" + entry.name));
            if (files.size() + dirs.size() > 100000) throw new InvalidSource("SOURCE_TOO_LARGE");
        }
    }
    private void addFile(ArrayNode files, String name, RemoteFileClient.Entry entry) throws IOException {
        safeRelative(name); ordinary(entry);
        if (!entry.regular || entry.size < 0) throw new InvalidSource("NOT_REGULAR_FILE");
        ObjectNode f = files.addObject(); f.put("path", name); f.put("size", entry.size);
        if ((!settings.isAllowZeroByteFiles() && entry.size == 0)
                || settings.getTemporarySuffixes().stream().anyMatch(s -> s != null && !s.isEmpty() && name.endsWith(s))) f.put("notReady", true);
        if (entry.modifiedMillis == null) f.putNull("modifiedMillis"); else f.put("modifiedMillis", entry.modifiedMillis);
    }

    private String freeze(Task task, String path, JsonNode config, ObjectNode observation, Instant at, String listener) {
        return tx.execute(status -> {
            Version version = version(task.endpointId, path, config, observation);
            if (baselined(listener, version.key)) {
                db.update("DELETE FROM pull_task_unit WHERE task_id=? AND source_path=?", task.taskRecordId, path);
                return null;
            }
            String reason = recordObservation(task.endpointId, path, config, observation, at);
            if (reason != null) {
                db.update("UPDATE pull_task_unit SET error_type=? WHERE task_id=? AND source_path=?", reason, task.taskRecordId, path);
                return null;
            }
            String current = currentDelivery(task.endpointId, path, config, version);
            if (needsTransfer(current))
                current = create(task.taskRecordId, task.endpointId, path, config, observation, version, current);
            link(task.taskRecordId, path, current);
            return current;
        });
    }

    String recordObservation(String endpoint, String path, JsonNode config, ObjectNode observation, Instant at) {
        at = at.truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        String key = candidateKey(endpoint, path, config);
        String observed = observation.toString();
        Timestamp stamp = Timestamp.from(at);
        db.update("INSERT INTO pull_candidate(candidate_key,source_id,source_path,observation,stable_count,observed_at,first_observed_at,last_seen_at) VALUES (?,?,?,?,1,?,?,?) ON CONFLICT DO NOTHING",
                key, config.path("sourceId").asText(), path, observed, stamp, stamp, stamp);
        Map<String, Object> row = db.one("SELECT *,last_seen_at>cast(? AS timestamptz) AS stale FROM pull_candidate WHERE candidate_key=? FOR UPDATE", stamp, key);
        if (Boolean.TRUE.equals(row.get("stale"))) return "NEWER_OBSERVATION_EXISTS";
        int stable = ((Number) row.get("stable_count")).intValue();
        Instant first = row.get("first_observed_at") == null ? at : ((Timestamp) row.get("first_observed_at")).toInstant();
        Instant last = ((Timestamp) row.get("observed_at")).toInstant();
        if (stable == 0 || !observed.equals(row.get("observation"))) {
            stable = 1;
            first = last = at;
        } else if (!at.isBefore(last.plusSeconds(config.path("observationSeconds").asInt()))) {
            stable++;
            last = at;
        }
        String reason = !observation.path("ready").asBoolean() ? observation.path("reason").asText() : null;
        if (reason == null && !observation.has("manifestSha256") && !config.hasNonNull("readyName")
                && (stable < config.path("stableObservations").asInt()
                || at.isBefore(first.plusSeconds(config.path("minimumObservationSeconds").asInt(0))))) reason = "STABILIZING";
        db.update("UPDATE pull_candidate SET observation=?,stable_count=?,observed_at=?,first_observed_at=?,last_seen_at=?,last_error=? WHERE candidate_key=?",
                observed, stable, Timestamp.from(last), Timestamp.from(first), stamp, reason, key);
        return reason;
    }

    void candidateError(String endpoint, String path, JsonNode config, Instant at, String error) {
        Timestamp stamp = Timestamp.from(at);
        db.update("INSERT INTO pull_candidate(candidate_key,source_id,source_path,observation,stable_count,observed_at,last_seen_at,last_error) VALUES (?,?,?,'{}',0,?,?,?) "
                + "ON CONFLICT(candidate_key) DO UPDATE SET last_error=excluded.last_error,last_seen_at=excluded.last_seen_at WHERE pull_candidate.last_seen_at<=excluded.last_seen_at",
                candidateKey(endpoint, path, config), config.path("sourceId").asText(), path, stamp, stamp, error);
    }

    static Version version(String endpoint, String path, JsonNode config, ObjectNode observation) {
        String basis = observation.has("manifestSha256") ? "MANIFEST_SHA256" : "SIZE_MTIME_SET";
        String hash = TaskWorker.sha256(basis + "\n" + (observation.has("manifestSha256") ? observation.path("manifestSha256").asText() : observation.toString()));
        String key = TaskWorker.sha256(endpoint + "\n" + path + "\n" + versionRule(config) + "\n" + basis + "\n" + hash + "\n" + deliveryScope(config));
        return new Version(key, hash, basis);
    }

    boolean baselined(String listener, String key) {
        return listener != null && !db.rows("SELECT 1 AS present FROM pull_listener_baseline WHERE listener_id=? AND delivery_key=?", listener, key).isEmpty();
    }

    String currentDelivery(String endpoint, String path, JsonNode config, Version version) {
        db.update("INSERT INTO pull_delivery_key(delivery_key) VALUES (?) ON CONFLICT DO NOTHING", version.key);
        String current = (String) db.one("SELECT current_transfer_id FROM pull_delivery_key WHERE delivery_key=? FOR UPDATE", version.key).get("current_transfer_id");
        if (current != null) return current;
        // Existing PR-05 keys also included the discovery glob. Adopt their current rounds.
        for (var old : db.rows("SELECT t.id,t.config FROM pull_transfer t JOIN pull_delivery_key k ON k.current_transfer_id=t.id "
                + "WHERE t.endpoint_id=? AND t.source_path=? AND t.source_version=? AND t.version_basis=? ORDER BY t.created_at DESC,t.id",
                endpoint, path, version.hash, version.basis)) {
            JsonNode previous = parseConfig((String) old.get("config"));
            if (versionRule(previous).equals(versionRule(config)) && deliveryScope(previous).equals(deliveryScope(config))) {
                current = (String) old.get("id");
                db.update("UPDATE pull_delivery_key SET current_transfer_id=? WHERE delivery_key=?", current, version.key);
                break;
            }
        }
        return current;
    }

    JsonNode parseConfig(String config) {
        try { return json.readTree(config); }
        catch (com.fasterxml.jackson.core.JsonProcessingException error) { throw new IllegalStateException(error); }
    }

    boolean needsTransfer(String current) {
        if (current == null) return true;
        var delivery = transfer(current);
        return "SOURCE_CHANGED".equals(delivery.get("status"))
                || ("FAILED".equals(delivery.get("status")) && PRECHECK_FAILED.equals(delivery.get("error_type")));
    }

    String create(String task, String endpoint, String path, JsonNode config, ObjectNode observation, Version version, String previous) {
        String id = UUID.randomUUID().toString();
        db.update("INSERT INTO pull_transfer(id,delivery_key,previous_transfer_id,owner_task_id,endpoint_id,source_path,source_version,version_basis,version_strength,observation,config) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                id, version.key, previous, task, endpoint, path, version.hash, version.basis,
                version.basis.equals("MANIFEST_SHA256") ? "STRONG" : "WEAK", observation.toString(), config.toString());
        db.update("UPDATE pull_delivery_key SET current_transfer_id=? WHERE delivery_key=?", id, version.key);
        for (JsonNode f : observation.path("files")) db.update("INSERT INTO pull_file(transfer_id,relative_path,size_bytes,expected_hash) VALUES (?,?,?,?)",
                id, f.path("path").asText(), f.path("size").asLong(), f.path("expectedHash").asText(null));
        return id;
    }
    void link(String task, String path, String transfer) {
        db.update("INSERT INTO pull_task_transfer(task_id,transfer_id) VALUES (?,?) ON CONFLICT DO NOTHING", task, transfer);
        db.update("UPDATE pull_task_unit SET transfer_id=?,status='LINKED',error_type=NULL WHERE task_id=? AND source_path=?", transfer, task, path);
    }
    private static String rule(JsonNode c) {
        if (PullManifest.active(c)) return versionRule(c);
        return c.path("unitType").asText() + "\n" + c.path("filePattern").asText() + "\n" + c.path("manifestName").asText() + "\n" + c.path("readyName").asText();
    }
    static String versionRule(JsonNode c) {
        if (PullManifest.active(c)) return "MANIFEST_OK_MARKER";
        return c.path("unitType").asText() + "\n" + c.path("manifestName").asText() + "\n" + c.path("readyName").asText();
    }
    static String candidateKey(String endpoint, String path, JsonNode config) {
        return TaskWorker.sha256(config.path("sourceId").asText() + "\n" + endpoint + "\n" + path + "\n" + rule(config)
                + "\n" + config.path("stableObservations").asInt() + "\n" + config.path("observationSeconds").asInt());
    }
    static String deliveryScope(JsonNode c) {
        return c.path("localRoot").asText() + "\n" + c.path("accessBase").asText() + "\n" + c.path("recipientId").asText() + "\n" + c.path("validation").asText();
    }

    static final class Version {
        final String key, hash, basis;
        Version(String key, String hash, String basis) { this.key = key; this.hash = hash; this.basis = basis; }
    }

    private void execute(RemoteFileClient remote, Task task, String id, String claim, int concurrency, boolean readOnly) throws Exception {
        boolean acquired = tx.execute(status -> {
            db.one("SELECT id FROM endpoint WHERE id=? FOR UPDATE", task.endpointId);
            var delivery = transfer(id);
            boolean xmlDelivery = Boolean.TRUE.equals(delivery.get("xml_flow"));
            if ((task.schedulerPull || xmlDelivery) && !task.taskRecordId.equals(delivery.get("owner_task_id"))) return false;
            if (xmlDelivery && !precheckPassed(task.taskRecordId)) return false;
            long active = ((Number) db.one("SELECT count(*) AS n FROM pull_transfer WHERE endpoint_id=? AND claim_id IS NOT NULL AND claimed_at>now()-interval '5 minutes'", task.endpointId).get("n")).longValue();
            if (active >= concurrency) return false;
            return db.update("UPDATE pull_transfer SET claim_id=?,claimed_at=now(),attempts=attempts+1 WHERE id=? "
                    + "AND ((? AND status='PUBLISHING' AND publish_intent) OR (NOT ? AND status IN ('DOWNLOADING','PUBLISHING') "
                    + "AND reconcile_attempts<" + TransferJpa.RECONCILE_LIMIT + " AND next_run_at<=now())) "
                    + "AND (claim_id IS NULL OR claimed_at<now()-interval '5 minutes')", claim, id, readOnly, readOnly) == 1;
        });
        if (!acquired) return;
        try {
            Map<String, Object> transfer = transfer(id);
            JsonNode config = json.readTree((String) transfer.get("config"));
            JsonNode observation = json.readTree((String) transfer.get("observation"));
            Path root = ControlledPaths.localDirectory(config.path("localRoot").asText());
            Path pending = root.resolve("pending").resolve(id);
            boolean intent = Boolean.TRUE.equals(transfer.get("publish_intent"));
            String marker = intent ? publishedMarker(transfer, pending, observation) : null;
            if (marker == null) {
                if (readOnly) throw new IOException("PUBLICATION_MARKER_MISSING");
                marker = DeliveryManifest.markerName((String) transfer.get("owner_external_id"));
                checkControlNames(observation, marker);
                Path temporary = directory(directory(root, "tmp"), id);
                directory(root, "pending");
                if (!intent) {
                    verifyObservation(remote, (String) transfer.get("source_path"), config, observation);
                    download(remote, transfer, config, observation, temporary, claim);
                    verifyObservation(remote, (String) transfer.get("source_path"), config, observation);
                    if (db.update("UPDATE pull_transfer SET publish_intent=true,status='PUBLISHING' WHERE id=? AND claim_id=?", id, claim) != 1)
                        throw new IllegalStateException("DELIVERY_CLAIM_LOST");
                }
                publish(transfer, temporary, pending, observation, marker);
            }
            String completionMarker = marker;
            tx.executeWithoutResult(status -> {
                if (db.update("UPDATE pull_transfer SET status='PUBLISHED',acceptance_status=?,published_at=now(),data_location=?,claim_id=NULL,claimed_at=NULL,error_type=NULL,current_file=NULL WHERE id=? AND claim_id=?",
                        Boolean.TRUE.equals(transfer.get("xml_flow")) ? "NOT_STARTED" : "PENDING", location(config, id), id, claim) != 1)
                    throw new IllegalStateException("DELIVERY_CLAIM_LOST");
                notification(id, completionMarker, null);
            });
        } catch (Exception error) {
            Map<String, Object> current = transfer(id);
            if ((Boolean) current.get("publish_intent")) {
                db.update("UPDATE pull_transfer SET claim_id=NULL,claimed_at=NULL,error_type='PUBLICATION_UNKNOWN',"
                        + "next_run_at=now()+least(300,30*power(2,least(reconcile_attempts,4)))*interval '1 second',"
                        + "reconcile_attempts=CASE WHEN ? THEN reconcile_attempts ELSE least(reconcile_attempts+1," + TransferJpa.RECONCILE_LIMIT + ") END "
                        + "WHERE id=? AND claim_id=?", readOnly, id, claim);
            } else if (error instanceof Changed || error instanceof NotReady) {
                tx.executeWithoutResult(status -> {
                    if (db.update("UPDATE pull_transfer SET status='SOURCE_CHANGED',error_type='SOURCE_CHANGED',claim_id=NULL,claimed_at=NULL WHERE id=? AND claim_id=?", id, claim) != 1) return;
                    db.update("UPDATE pull_candidate SET stable_count=0,observed_at=now(),last_error='SOURCE_CHANGED' WHERE source_path=? AND source_id=(SELECT cast(config AS json)->>'sourceId' FROM pull_transfer WHERE id=?)", current.get("source_path"), id);
                    notification(id, null, "SOURCE_CHANGED");
                    db.update("UPDATE pull_task_unit u SET transfer_id=NULL,status='WAITING_SOURCE',error_type='SOURCE_CHANGED' WHERE transfer_id=? "
                            + "AND NOT EXISTS (SELECT 1 FROM transfer_task o WHERE o.id=u.task_id AND (cast(o.pull_config AS json)->>'xmlFeedbackUrl') IS NOT NULL)", id);
                });
            } else if (error instanceof InvalidSource || error instanceof IllegalArgumentException || !(error instanceof IOException)
                    || ((Number) current.get("attempts")).intValue() >= 4) {
                tx.executeWithoutResult(status -> {
                    if (db.update("UPDATE pull_transfer SET status='FAILED',error_type=?,claim_id=NULL,claimed_at=NULL WHERE id=? AND claim_id=?", reason(error), id, claim) != 1) return;
                    notification(id, null, reason(error));
                });
            } else db.update("UPDATE pull_transfer SET error_type=?,claim_id=NULL,claimed_at=NULL,next_run_at=now()+interval '5 seconds' WHERE id=? AND claim_id=?", reason(error), id, claim);
        }
    }

    private void verifyObservation(RemoteFileClient remote, String path, JsonNode config, JsonNode frozen) throws IOException {
        try {
            if (!observe(remote, path, config).toString().equals(frozen.toString())) throw new Changed();
        } catch (InvalidSource error) {
            if (PullManifest.active(config)) throw new Changed();
            throw error;
        }
    }

    private void download(RemoteFileClient remote, Map<String, Object> transfer, JsonNode config, JsonNode observation, Path temporary, String claim) throws IOException {
        String id = (String) transfer.get("id"), source = (String) transfer.get("source_path");
        for (JsonNode dir : observation.path("directories")) local(temporary, dir.asText(), true);
        for (JsonNode f : observation.path("files")) {
            Path path = local(temporary, f.path("path").asText(), false);
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new InvalidSource("LOCAL_SPECIAL_FILE");
            var previous = db.one("SELECT verified,actual_hash FROM pull_file WHERE transfer_id=? AND relative_path=?", id, f.path("path").asText());
            if ((Boolean) previous.get("verified") && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                    && Files.size(path) == f.path("size").asLong() && digest(path).equals(previous.get("actual_hash"))) continue;
            db.fileProgress(id, f.path("path").asText(), claim, 0, null, false);
            // A retry replaces only this transfer's unexposed partial file and checks its whole content again.
            try (DownloadProgress output = new DownloadProgress(Files.newOutputStream(path,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS),
                    id, f.path("path").asText(), claim, f.path("size").asLong())) {
                remote.read(PullManifest.businessPath(config, source, f.path("path").asText()), output);
            }
            long size = Files.size(path);
            String actual = digest(path);
            db.fileProgress(id, f.path("path").asText(), claim, size == f.path("size").asLong() ? size : 0, actual, false);
            if (size != f.path("size").asLong()) throw new InvalidSource("SIZE_MISMATCH");
            String expected = f.path("expectedHash").asText(null);
            if (config.path("validation").asText().equals("HASH") && (expected == null || !actual.equals(expected))) throw new InvalidSource("HASH_MISMATCH");
            db.fileProgress(id, f.path("path").asText(), claim, size, actual, true);
        }
    }

    private final class DownloadProgress extends FilterOutputStream {
        private final String transfer, path, claim;
        private final long size;
        private long bytes, saved, sampled = System.nanoTime();

        DownloadProgress(OutputStream stream, String transfer, String path, String claim, long size) {
            super(stream);
            this.transfer = transfer; this.path = path; this.claim = claim; this.size = size;
        }

        @Override public void write(int value) throws IOException {
            out.write(value);
            bytes++;
            checkpoint(false);
        }

        @Override public void write(byte[] data, int offset, int length) throws IOException {
            out.write(data, offset, length);
            bytes += length;
            checkpoint(false);
        }

        private void checkpoint(boolean force) {
            long now = System.nanoTime();
            if (bytes != saved && (force || bytes - saved >= 8L * 1024 * 1024 || now - sampled >= 1_000_000_000)) {
                db.fileProgress(transfer, path, claim, Math.min(bytes, size), null, false);
                sampled = now;
                saved = bytes;
            }
        }

        @Override public void close() throws IOException {
            try { out.close(); } finally { checkpoint(true); }
        }
    }
    private String publishedMarker(Map<String, Object> transfer, Path pending, JsonNode observation) throws IOException {
        if (!Files.exists(pending, LinkOption.NOFOLLOW_LINKS)) return null;
        ControlledPaths.localDirectory(pending.toString());
        String id = (String) transfer.get("id");
        String legacy = ".sharing-complete";
        if (Files.exists(pending.resolve(legacy), LinkOption.NOFOLLOW_LINKS)) {
            verifyControl(pending.resolve(legacy),
                    (id + "\n" + TaskWorker.sha256(observation.toString()) + "\n").getBytes(StandardCharsets.UTF_8));
            verifyLocal(id, pending, observation, legacy);
            return legacy;
        }
        String marker = DeliveryManifest.markerName((String) transfer.get("owner_external_id"));
        if (!Files.exists(pending.resolve(marker), LinkOption.NOFOLLOW_LINKS)) return null;
        checkControlNames(observation, marker);
        verifyControl(pending.resolve(marker), DeliveryManifest.EMPTY_MARKER);
        verifyControl(pending.resolve(DeliveryManifest.NAME), deliveryManifest(transfer, observation));
        verifyLocal(id, pending, observation, DeliveryManifest.NAME, marker);
        return marker;
    }

    private static void checkControlNames(JsonNode observation, String marker) throws InvalidSource {
        for (JsonNode dir : observation.path("directories")) checkControlName(dir.asText(), marker);
        for (JsonNode file : observation.path("files")) checkControlName(file.path("path").asText(), marker);
    }

    private static void checkControlName(String path, String marker) throws InvalidSource {
        if (path.equalsIgnoreCase(marker) || path.equalsIgnoreCase(DeliveryManifest.NAME))
            throw new InvalidSource("PUBLICATION_CONTROL_NAME_CONFLICT");
    }

    private byte[] deliveryManifest(Map<String, Object> transfer, JsonNode observation) {
        String id = (String) transfer.get("id");
        DeliveryManifest xml = new DeliveryManifest((String) transfer.get("owner_external_id"),
                (String) transfer.get("owner_task_id"), "PULL");
        xml.attribute("transferId", id);
        xml.startEntries();
        List<String> directories = new ArrayList<>();
        for (JsonNode dir : observation.path("directories")) directories.add(dir.asText());
        directories.stream().sorted().forEach(xml::directory);
        for (var file : db.rows("SELECT * FROM pull_file WHERE transfer_id=? ORDER BY relative_path", id))
            xml.file((String) file.get("relative_path"), ((Number) file.get("size_bytes")).longValue(),
                    (String) file.get("actual_hash"), null);
        return xml.bytes();
    }

    private void publish(Map<String, Object> transfer, Path temporary, Path pending, JsonNode observation,
                         String marker) throws IOException {
        String id = (String) transfer.get("id");
        if (!Files.exists(pending, LinkOption.NOFOLLOW_LINKS)) {
            verifyLocal(id, temporary, observation);
            try { Files.move(temporary, pending, StandardCopyOption.ATOMIC_MOVE); }
            catch (AtomicMoveNotSupportedException error) { directory(pending.getParent(), pending.getFileName().toString()); }
        }
        ControlledPaths.localDirectory(pending.toString());
        Path manifest = pending.resolve(DeliveryManifest.NAME);
        Path draft = pending.resolve(".sharing-manifest-" + id);
        byte[] content = deliveryManifest(transfer, observation);
        if (Files.exists(manifest, LinkOption.NOFOLLOW_LINKS)) {
            verifyControl(manifest, content);
            verifyLocal(id, pending, observation, DeliveryManifest.NAME);
            Files.createFile(pending.resolve(marker));
            return;
        }
        if (Files.exists(draft, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(draft, LinkOption.NOFOLLOW_LINKS) || Files.size(draft) > content.length)
                throw new IOException("PUBLICATION_MANIFEST_CONFLICT");
            byte[] prefix = Files.readAllBytes(draft);
            if (prefix.length > content.length || !Arrays.equals(prefix, Arrays.copyOf(content, prefix.length)))
                throw new IOException("PUBLICATION_MANIFEST_CONFLICT");
            Files.delete(draft);
        }
        // The fallback exposes data only when the completion marker is written last and consumed by the recipient.
        boolean complete;
        try { verifyLocal(id, pending, observation); complete = true; }
        catch (IOException error) { complete = false; }
        if (!complete) {
            verifyLocal(id, temporary, observation);
            for (JsonNode dir : observation.path("directories")) local(pending, dir.asText(), true);
            for (JsonNode f : observation.path("files")) {
                Path target = local(pending, f.path("path").asText(), false);
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) throw new IOException("LOCAL_SPECIAL_FILE");
                Path from = local(temporary, f.path("path").asText(), false);
                if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS) || !digest(target).equals(digest(from)))
                    Files.copy(from, target, StandardCopyOption.REPLACE_EXISTING, LinkOption.NOFOLLOW_LINKS);
            }
            verifyLocal(id, pending, observation);
        }
        Files.write(draft, content, StandardOpenOption.CREATE_NEW, LinkOption.NOFOLLOW_LINKS);
        verifyControl(draft, content);
        Files.move(draft, manifest);
        verifyControl(manifest, content);
        Files.createFile(pending.resolve(marker));
    }

    private static void verifyControl(Path path, byte[] content) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) != content.length
                || !Arrays.equals(Files.readAllBytes(path), content)) throw new IOException("PUBLICATION_CONTROL_MISMATCH");
    }
    private void verifyLocal(String id, Path root, JsonNode observation, String... controls) throws IOException {
        ControlledPaths.localDirectory(root.toString());
        Set<String> directories = new HashSet<>();
        for (JsonNode d : observation.path("directories")) directories.add(d.asText());
        Map<String, Map<String, Object>> files = new HashMap<>();
        for (var file : db.rows("SELECT * FROM pull_file WHERE transfer_id=?", id))
            files.put((String) file.get("relative_path"), file);
        Set<String> controlNames = Set.of(controls);
        try (var paths = Files.walk(root)) {
            Iterator<Path> iterator = paths.iterator();
            while (iterator.hasNext()) {
                Path p = iterator.next(); if (p.equals(root)) continue;
                String relative = root.relativize(p).toString().replace('\\', '/');
                var attributes = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attributes.isOther() || attributes.isSymbolicLink()) throw new IOException("PUBLICATION_EXTRA_OR_SPECIAL_FILE");
                if (attributes.isDirectory() && directories.remove(relative)) continue;
                if (!attributes.isRegularFile()) throw new IOException("PUBLICATION_EXTRA_OR_SPECIAL_FILE");
                if (controlNames.contains(relative)) continue;
                var file = files.remove(relative);
                if (file == null) throw new IOException("PUBLICATION_EXTRA_OR_SPECIAL_FILE");
                if (!(Boolean) file.get("verified") || attributes.size() != ((Number) file.get("size_bytes")).longValue()
                        || !digest(p).equals(file.get("actual_hash"))) throw new IOException("PUBLICATION_CONTENT_MISMATCH");
            }
        }
        if (!directories.isEmpty() || !files.isEmpty()) throw new IOException("PUBLICATION_CONTENT_MISMATCH");
    }

    private void notification(String id, String marker, String error) {
        boolean success = marker != null;
        var t = transfer(id);
        if (Boolean.TRUE.equals(t.get("xml_flow"))) return;
        try {
            JsonNode config = json.readTree((String) t.get("config"));
            String noticeId = UUID.randomUUID().toString();
            ObjectNode notice = json.createObjectNode();
            notice.put("notificationId", noticeId); notice.put("taskRecordId", (String) t.get("owner_task_id"));
            notice.put("taskId", (String) t.get("owner_external_id")); notice.put("transferId", id);
            notice.put("sourceVersion", (String) t.get("source_version")); notice.put("stage", "PULL_RESULT");
            notice.put("result", success ? "TECHNICALLY_PASSED" : "FAILED"); notice.put("unitType", config.path("unitType").asText());
            if (success) {
                notice.put("dataLocation", (String) t.get("data_location")); notice.put("validationLevel", config.path("validation").asText());
                notice.put("versionBasis", (String) t.get("version_basis")); notice.put("versionStrength", (String) t.get("version_strength"));
                ArrayNode evidence = notice.putArray("files"); long bytes = 0;
                for (var f : db.rows("SELECT * FROM pull_file WHERE transfer_id=? ORDER BY relative_path", id)) {
                    ObjectNode item = evidence.addObject(); item.put("path", (String) f.get("relative_path"));
                    long size = ((Number) f.get("size_bytes")).longValue(); bytes = Math.addExact(bytes, size); item.put("size", size);
                    item.put("actualHash", (String) f.get("actual_hash")); item.put("expectedHash", (String) f.get("expected_hash"));
                }
                notice.put("totalFiles", evidence.size()); notice.put("totalBytes", bytes);
                JsonNode observed = json.readTree((String) t.get("observation"));
                notice.put("controlFiles", observed.path("controlFiles").asInt()); notice.put("controlBytes", observed.path("controlBytes").asLong());
                notice.put("completionMarker", marker);
            } else notice.put("errorType", error);
            String payload = notice.toString();
            outbox.insertNotification(noticeId, (String) t.get("owner_task_id"), "PULL:" + id, success ? "TECHNICALLY_PASSED" : "FAILED",
                    "JSON", config.path("notificationUrl").asText(), payload, TaskWorker.sha256(payload));
            db.update("UPDATE transfer_notification SET transfer_id=? WHERE task_id=? AND stage=?", id, t.get("owner_task_id"), "PULL:" + id);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException(e); }
    }

    public Map<String, Object> confirm(String recipient, ObjectNode receipt) {
        Set<String> fields = Set.of("transferId", "sourceVersion", "result", "reason", "category");
        receipt.fieldNames().forEachRemaining(field -> { if (!fields.contains(field)) throw TaskService.error(HttpStatus.BAD_REQUEST, "INVALID_CONFIRMATION"); });
        String id = TaskService.required(receipt, "transferId", 36), version = TaskService.required(receipt, "sourceVersion", 64);
        String result = TaskService.required(receipt, "result", 10);
        if (!Set.of("ACCEPTED", "REJECTED").contains(result)) throw TaskService.error(HttpStatus.BAD_REQUEST, "INVALID_CONFIRMATION");
        String reason = receipt.hasNonNull("reason") ? TaskService.required(receipt, "reason", 1000) : null;
        String category = receipt.hasNonNull("category") ? TaskService.required(receipt, "category", 100) : null;
        if (result.equals("REJECTED") && (reason == null || category == null)) throw TaskService.error(HttpStatus.BAD_REQUEST, "INVALID_CONFIRMATION");
        String outcome = tx.execute(status -> {
            List<Map<String, Object>> matches = db.rows("SELECT * FROM pull_transfer WHERE id=?", id);
            if (matches.isEmpty()) throw TaskService.error(HttpStatus.NOT_FOUND, "TRANSFER_NOT_FOUND");
            var transfer = matches.get(0);
            JsonNode config;
            try { config = json.readTree((String) transfer.get("config")); }
            catch (com.fasterxml.jackson.core.JsonProcessingException error) { throw new IllegalStateException(error); }
            if (!recipient.equals(config.path("recipientId").asText())) throw TaskService.error(HttpStatus.FORBIDDEN, "RECIPIENT_FORBIDDEN");
            if (Boolean.TRUE.equals(transfer(id).get("xml_flow")))
                throw TaskService.error(HttpStatus.CONFLICT, "CONFIRMATION_CONFLICT");
            String path = (String) transfer.get("source_path"), endpoint = (String) transfer.get("endpoint_id");
            String current = currentDelivery(endpoint, path, config,
                    version(endpoint, path, config, (ObjectNode) parseConfig((String) transfer.get("observation"))));
            transfer = db.one("SELECT * FROM pull_transfer WHERE id=? FOR UPDATE", id);
            String previous = (String) transfer.get("acceptance_status");
            String disposition;
            if (!version.equals(transfer.get("source_version"))) disposition = "CONFLICT";
            else if (!id.equals(current)) disposition = "HISTORICAL";
            else if (!"PUBLISHED".equals(transfer.get("status")) || transfer.get("published_at") == null) disposition = "CONFLICT";
            else if (previous.equals(result) && Objects.equals(reason, transfer.get("acceptance_reason"))
                    && Objects.equals(category, transfer.get("acceptance_category"))) disposition = "DUPLICATE";
            else if (Set.of("ACCEPTED", "REJECTED").contains(previous)) disposition = "CONFLICT";
            else {
                db.update("UPDATE pull_transfer SET acceptance_status=?,acceptance_reason=?,acceptance_category=? WHERE id=?", result, reason, category, id);
                disposition = "RECEIVED";
            }
            db.update("INSERT INTO pull_receipt(transfer_id,recipient_id,payload,outcome) VALUES (?,?,?,?)", id, recipient, receipt.toString(), disposition);
            List<Map<String, Object>> tasks = db.rows("SELECT task_id FROM pull_task_unit WHERE transfer_id=? ORDER BY task_id", id);
            for (var task : tasks) db.aggregate((String) task.get("task_id"), null, config.path("observationSeconds").asInt());
            return disposition;
        });
        if (outcome.equals("CONFLICT")) throw TaskService.error(HttpStatus.CONFLICT, "CONFIRMATION_CONFLICT");
        return Map.of("received", true, "transferId", id, "outcome", outcome);
    }

    /** Operator-only service entry; transport retries and HTTP endpoints never call this. */
    public String redeliver(String id, String repairReason) throws Exception {
        if (repairReason == null || repairReason.isBlank() || repairReason.length() > 1000) throw new IllegalArgumentException("REPAIR_REASON_REQUIRED");
        var old = transfer(id);
        if (Boolean.TRUE.equals(old.get("xml_flow")))
            throw TaskService.error(HttpStatus.CONFLICT, "REDELIVERY_CONFLICT");
        JsonNode config = json.readTree((String) old.get("config"));
        if ("HASH".equals(config.path("validation").asText()) && !PullManifest.active(config))
            throw TaskService.error(HttpStatus.CONFLICT, PullManifest.CUTOVER);
        ObjectNode frozen = (ObjectNode) json.readTree((String) old.get("observation"));
        String endpointId = (String) old.get("endpoint_id"), path = (String) old.get("source_path");
        Version version = version(endpointId, path, config, frozen);
        var task = db.one("SELECT endpoint_revision_id FROM transfer_task WHERE id=?", old.get("owner_task_id"));
        EndpointRevision endpoint = revisions.findById((String) task.get("endpoint_revision_id")).orElseThrow();
        try (RemoteFileClient remote = clients.connect(endpoint)) {
            if (!observe(remote, (String) old.get("source_path"), config).toString().equals(frozen.toString())) throw new Changed();
        }
        return tx.execute(status -> {
            String current = currentDelivery(endpointId, path, config, version);
            var locked = db.one("SELECT status,claim_id FROM pull_transfer WHERE id=? FOR UPDATE", id);
            if (!id.equals(current) || locked.get("claim_id") != null || !Set.of("PUBLISHED", "FAILED").contains(locked.get("status")))
                throw TaskService.error(HttpStatus.CONFLICT, "REDELIVERY_CONFLICT");
            String next = create((String) old.get("owner_task_id"), endpointId, path, config, frozen, version, id);
            db.update("INSERT INTO pull_receipt(transfer_id,recipient_id,payload,outcome) VALUES (?,'OPERATOR',?,'REDELIVERED')", id, repairReason);
            for (var linked : db.rows("SELECT task_id,source_path FROM pull_task_unit WHERE transfer_id=? ORDER BY task_id", id)) {
                String taskId = (String) linked.get("task_id");
                db.one("SELECT id FROM transfer_task WHERE id=? FOR UPDATE", taskId);
                link(taskId, (String) linked.get("source_path"), next);
                db.aggregate(taskId, null, config.path("observationSeconds").asInt());
                db.update("UPDATE transfer_task SET next_run_at=now() WHERE id=?", taskId);
            }
            return next;
        });
    }

    private void remind(String task, int seconds) {
        db.update("UPDATE pull_transfer SET acceptance_reminded_at=now() WHERE id IN (SELECT transfer_id FROM pull_task_unit WHERE task_id=?) AND acceptance_status='PENDING' AND published_at<now()-(? * interval '1 second') AND acceptance_reminded_at IS NULL", task, seconds);
    }
    private boolean unitFailure(Task task, String path, Exception error) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            db.update("UPDATE pull_task_unit SET attempts=attempts+1,error_type=? WHERE task_id=? AND source_path=?", reason(error), task.taskRecordId, path);
            var unit = db.one("SELECT attempts FROM pull_task_unit WHERE task_id=? AND source_path=?", task.taskRecordId, path);
            if (error instanceof InvalidSource || error instanceof IllegalArgumentException || ((Number) unit.get("attempts")).intValue() >= 4) {
                db.update("UPDATE pull_task_unit SET status='FAILED' WHERE task_id=? AND source_path=?", task.taskRecordId, path);
                if (task.schedulerPull) return true;
                JsonNode config;
                try { config = json.readTree((String) db.one("SELECT pull_config FROM transfer_task WHERE id=?", task.taskRecordId).get("pull_config")); }
                catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException(e); }
                String noticeId = UUID.randomUUID().toString();
                ObjectNode notice = json.createObjectNode().put("notificationId", noticeId).put("taskRecordId", task.taskRecordId)
                        .put("taskId", task.taskId).put("stage", "PULL_RESULT").put("result", "FAILED").put("sourcePath", path).put("errorType", reason(error));
                String payload = notice.toString();
                outbox.insertNotification(noticeId, task.taskRecordId, "PULL_UNIT:" + TaskWorker.sha256(path), "FAILED", "JSON",
                        config.path("notificationUrl").asText(), payload, TaskWorker.sha256(payload));
                return true;
            }
            return false;
        }));
    }
    private Map<String, Object> transfer(String id) {
        return db.one("SELECT t.*,o.external_task_id AS owner_external_id,o.endpoint_revision_id AS owner_revision,(cast(o.pull_config AS json)->>'xmlFeedbackUrl') IS NOT NULL AS xml_flow FROM pull_transfer t "
                + "JOIN transfer_task o ON o.id=t.owner_task_id WHERE t.id=?", id);
    }
    private static String reason(Exception error) { return error.getMessage() != null && error.getMessage().matches("[A-Z][A-Z0-9_]{2,80}") ? error.getMessage() : error.getClass().getSimpleName(); }
    private static String location(JsonNode config, String id) { return config.path("accessBase").asText().replaceAll("/+$", "") + "/pending/" + id + "/"; }
    private static String control(String path, boolean file, String name) { return path + (file ? "." : "/") + name; }
    private static boolean isControl(String name, JsonNode config) {
        return PullManifest.controlName(name) || name.equals(config.path("manifestName").asText()) || name.equals(config.path("readyName").asText())
                || (config.path("unitType").asText().equals("FILE") && ((config.hasNonNull("manifestName") && name.endsWith("." + config.path("manifestName").asText()))
                    || (config.hasNonNull("readyName") && name.endsWith("." + config.path("readyName").asText()))));
    }
    private static boolean exists(RemoteFileClient remote, String path, String root) throws IOException {
        if (!ControlledPaths.within(root, path)) throw new InvalidSource("PATH_OUTSIDE_ROOT");
        if (path.equals(root)) return true;
        String parent = path.substring(0, path.lastIndexOf('/')); if (parent.isEmpty()) parent = "/";
        if (!exists(remote, parent, root)) return false;
        String name = path.substring(path.lastIndexOf('/') + 1);
        for (RemoteFileClient.Entry e : remote.list(parent)) if (e.name.equals(name)) { ordinary(e); return true; }
        return false;
    }
    private static void ordinary(RemoteFileClient.Entry entry) throws InvalidSource {
        if (entry.link || (!entry.regular && !entry.directory)) throw new InvalidSource("LINK_OR_SPECIAL_FILE");
    }
    private static byte[] controlBytes(RemoteFileClient remote, String path) throws IOException {
        var entry = remote.lstat(path); ordinary(entry);
        if (!entry.regular || entry.size > 1048576) throw new InvalidSource("INVALID_CONTROL_FILE");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        remote.read(path, new FilterOutputStream(bytes) {
            int count;
            @Override public void write(int b) throws IOException { if (++count > 1048576) throw new InvalidSource("CONTROL_TOO_LARGE"); out.write(b); }
            @Override public void write(byte[] b, int off, int len) throws IOException { if ((count += len) > 1048576) throw new InvalidSource("CONTROL_TOO_LARGE"); out.write(b, off, len); }
        });
        if (bytes.size() != entry.size) throw new Changed();
        return bytes.toByteArray();
    }
    private static void safeName(String value) throws InvalidSource {
        try { ControlledPaths.relative(value); }
        catch (IllegalArgumentException error) { throw new InvalidSource("INVALID_SOURCE_PATH"); }
        if (value.contains("/") || value.matches(".*[<>:\"|?*].*") || value.endsWith(".") || value.endsWith(" ")
                || value.toLowerCase(Locale.ROOT).startsWith(".sharing-") || value.matches("(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(\\..*)?")) throw new InvalidSource("INVALID_SOURCE_NAME");
    }
    private static void safeRelative(String value) throws InvalidSource { for (String part : value.split("/", -1)) safeName(part); }
    private static Path directory(Path root, String name) throws IOException {
        safeName(name); ControlledPaths.localDirectory(root.toString()); Path path = root.resolve(name);
        try { Files.createDirectory(path); } catch (FileAlreadyExistsException ignored) { }
        return ControlledPaths.localDirectory(path.toString());
    }
    private static Path local(Path root, String relative, boolean dir) throws IOException {
        safeRelative(relative); String[] parts = relative.split("/"); Path path = root;
        ControlledPaths.localDirectory(root.toString());
        for (int i = 0; i < parts.length; i++) {
            if (i < parts.length - 1 || dir) path = directory(path, parts[i]);
            else path = path.resolve(parts[i]);
        }
        if (Files.isSymbolicLink(path)) throw new InvalidSource("LOCAL_LINK");
        return path;
    }
    private static MessageDigest sha() { try { return MessageDigest.getInstance("SHA-256"); } catch (NoSuchAlgorithmException error) { throw new IllegalStateException(error); } }
    private static String hex(byte[] bytes) { StringBuilder result = new StringBuilder(); for (byte b : bytes) result.append(String.format("%02x", b & 255)); return result.toString(); }
    private static String digest(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new InvalidSource("LOCAL_SPECIAL_FILE");
        MessageDigest digest = sha();
        try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = new byte[65536]; int count;
            while ((count = input.read(bytes)) != -1) digest.update(bytes, 0, count);
        }
        return hex(digest.digest());
    }
    static class InvalidSource extends IOException { InvalidSource(String reason) { super(reason); } }
    static class NotReady extends IOException { NotReady(String reason) { super(reason); } }
    static class Changed extends IOException { Changed() { super("SOURCE_CHANGED"); } }
}
