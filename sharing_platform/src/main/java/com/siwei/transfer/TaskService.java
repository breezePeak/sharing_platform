package com.siwei.transfer;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.siwei.endpoint.*;
import com.siwei.protocol.ControlledPaths;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.w3c.dom.*;

@Service
public class TaskService {
    private static final Set<String> FIELDS = Set.of("taskId", "direction", "endpointId", "sourceId", "sourceCode", "sourceRoot", "sourcePath", "targetPath", "products", "fileCount", "listenerId");
    private static final DateTimeFormatter XML_DATE = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss").withResolverStyle(ResolverStyle.STRICT);
    private final ObjectMapper json;
    private final TransferJpa db;
    private final TransferTaskRepository taskRecords;
    private final TransferProductRepository productRecords;
    private final TransferNotificationRepository notificationRecords;
    private final TransactionTemplate tx;
    private final TransferSettings settings;
    private final EndpointRepository endpoints;
    private final EndpointRevisionRepository revisions;
    private final EndpointSettings endpointSettings;
    private final List<TaskProcessor> processors;
    private final PullSettings pulls;
    private final PullStore pullStore;
    private final PullListenerService listeners;
    private final PushRouteService pushRoutes;
    private final PushCallbackService pushCallbacks;
    private final PullSchedulerCallbacks pullCallbacks;

    public TaskService(ObjectMapper json, TransferJpa db, TransferTaskRepository taskRecords,
                       TransferProductRepository productRecords, TransferNotificationRepository notificationRecords,
                       org.springframework.transaction.PlatformTransactionManager transactionManager,
                       TransferSettings settings, EndpointRepository endpoints, EndpointRevisionRepository revisions,
                       EndpointSettings endpointSettings,
                       List<TaskProcessor> processors, PullSettings pulls, PullStore pullStore, PullListenerService listeners,
                       PushRouteService pushRoutes, PushCallbackService pushCallbacks, PullSchedulerCallbacks pullCallbacks) {
        this.json = json; this.db = db; this.taskRecords = taskRecords; this.productRecords = productRecords;
        this.notificationRecords = notificationRecords; this.tx = new TransactionTemplate(transactionManager);
        this.settings = settings; this.endpoints = endpoints; this.revisions = revisions;
        this.endpointSettings = endpointSettings; this.processors = processors;
        this.pulls = pulls; this.pullStore = pullStore;
        this.listeners = listeners;
        this.pushRoutes = pushRoutes;
        this.pushCallbacks = pushCallbacks;
        this.pullCallbacks = pullCallbacks;
    }

    public String resolveCaller(String callerId) {
        var callers = settings.getCallers();
        if (callers.isEmpty()) throw error(HttpStatus.SERVICE_UNAVAILABLE, "CALLER_NOT_CONFIGURED");
        if (callerId == null || callerId.isBlank()) {
            if (callers.size() == 1) return callers.keySet().iterator().next();
            throw error(HttpStatus.BAD_REQUEST, "CALLER_REQUIRED");
        }
        if (!callers.containsKey(callerId)) throw error(HttpStatus.BAD_REQUEST, "CALLER_NOT_CONFIGURED");
        return callerId;
    }

    public List<Map<String, String>> pushEndpoints(String caller, String sourceCode) {
        var config = settings.getCallers().get(caller);
        var ids = config.getEndpointIds();
        var route = pushRoutes.find(caller, sourceCode);
        boolean routeScoped = absolutePushRoute(route);
        if (ids.isEmpty()) return List.of();
        if (route != null) {
            String endpointId = route.getEndpointId();
            if (!route.isEnabled() || endpointId == null || !ids.contains(endpointId)
                    || route.getTargetRoot() == null || route.getVersion() == null || route.getVersion().isBlank()) return List.of();
            try {
                if (routeScoped) ControlledPaths.remoteRoot(route.getTargetRoot());
                else ControlledPaths.relative(route.getTargetRoot());
            } catch (IllegalArgumentException error) { return List.of(); }
            ids = Set.of(endpointId);
        }
        var options = new ArrayList<Map<String, String>>();
        for (var revision : revisions.findCurrentPushCandidates(ids, routeScoped)) {
            if (revision.needsPasswordReentry()) continue;
            String sourceRoot = route == null ? revision.localSourceRef : route.getSourceRoot();
            if (sourceRoot != null && endpointSettings.getLocalRoots().containsKey(sourceRoot)) {
                options.add(Map.of("endpointId", revision.endpointId, "name", revision.name,
                        "protocol", revision.protocol.name(), "sourceRoot", sourceRoot));
            }
        }
        return options;
    }

    public ObjectNode parseJson(String raw) {
        limit(raw);
        try (var parser = json.getFactory().createParser(raw)) {
            int depth = 0;
            for (var token = parser.nextToken(); token != null; token = parser.nextToken()) {
                if (token.isStructStart() && ++depth > 32) throw invalid();
                if (token.isStructEnd()) depth--;
            }
            JsonNode node = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readTree(raw);
            if (node == null || !node.isObject()) throw invalid();
            return (ObjectNode) node;
        } catch (java.io.IOException e) { throw invalid(); }
    }

    public ObjectNode parseXml(String raw) {
        limit(raw);
        try {
            Element root = LegacyXml.parse(raw);
            if (xmlTooComplex(root, 1, new int[] {0})) throw invalid();
            if (!root.getTagName().equals("root")) throw invalid();
            onlyChildren(root, Set.of("taskId", "type", "fileCount", "satellite", "orbitId", "sensorId", "createTime", "rtaskId", "productList"));
            ObjectNode node = json.createObjectNode();
            node.put("taskId", child(root, "taskId")); node.put("direction", "PUSH");
            node.put("type", child(root, "type"));
            ObjectNode metadata = node.putObject("xmlMetadata");
            String createTime = child(root, "createTime");
            LocalDateTime.parse(createTime, XML_DATE);
            metadata.put("createTime", createTime);
            for (String field : List.of("satellite", "orbitId", "sensorId", "rtaskId"))
                metadata.put(field, optionalChild(root, field));
            ArrayNode products = node.putArray("products");
            NodeList children = element(root, "productList", true).getChildNodes();
            for (int i = 0; i < children.getLength(); i++) if (children.item(i) instanceof Element) {
                Element product = (Element) children.item(i);
                if (!product.getTagName().equals("product")) throw invalid();
                onlyChildren(product, Set.of("productId", "productPath", "productName"));
                ObjectNode item = products.addObject();
                String productId = child(product, "productId");
                if (productId.length() != 32 && !productId.matches("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"))
                    throw invalid();
                item.put("productId", productId);
                item.put("productPath", child(product, "productPath"));
                item.put("productName", child(product, "productName"));
            }
            String count = child(root, "fileCount");
            if (!count.matches("[0-9]+") || Integer.parseInt(count) != products.size() || products.isEmpty()) throw invalid();
            return node;
        } catch (ResponseStatusException e) { throw e; }
        catch (Exception e) { throw invalid(); }
    }

    private static boolean xmlTooComplex(Node node, int depth, int[] count) {
        if (depth > 16 || ++count[0] > 4096) return true;
        for (Node child = node.getFirstChild(); child != null; child = child.getNextSibling())
            if (xmlTooComplex(child, depth + 1, count)) return true;
        return false;
    }

    private static Element element(Element parent, String name, boolean required) {
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling())
            if (node instanceof Element && name.equals(node.getNodeName())) return (Element) node;
        if (required) throw invalid();
        return null;
    }

    private static String optionalChild(Element parent, String name) {
        Element value = element(parent, name, false);
        if (value == null) return "";
        onlyChildren(value, Set.of());
        return value.getTextContent().trim();
    }

    private static String child(Element parent, String name) {
        String value = optionalChild(parent, name);
        if (value.isBlank()) throw invalid();
        return value;
    }

    private static void onlyChildren(Element parent, Set<String> allowed) {
        NodeList children = parent.getChildNodes();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < children.getLength(); i++) if (children.item(i) instanceof Element) {
            Element child = (Element) children.item(i);
            if (!allowed.contains(child.getTagName()) || !seen.add(child.getTagName())) throw invalid();
        }
    }

    public Accepted accept(String caller, ObjectNode input, String raw, String entry) {
        limit(raw);
        boolean xml = entry.equals("XML");
        TransferSettings.Caller config = settings.getCallers().get(caller);
        String taskId = required(input, "taskId", 100);
        if (!xml && !taskId.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,99}")) throw invalid();
        String direction = required(input, "direction", 4);
        if (!direction.equals("PUSH") && !direction.equals("PULL")) throw invalid();
        if (input.has("listenerId") && (!direction.equals("PULL") || !input.path("listenerId").isTextual())) throw invalid();
        for (Iterator<String> fields = input.fieldNames(); fields.hasNext();) {
            String field = fields.next();
            if (!FIELDS.contains(field) && !(xml && Set.of("type", "xmlMetadata").contains(field))) throw invalid();
        }
        Task previous = findByExternal(caller, taskId);
        String type = input.hasNonNull("type") ? required(input, "type", 100)
                : input.hasNonNull("sourceCode") ? required(input, "sourceCode", 100) : null;
        TransferSettings.Route route = direction.equals("PUSH") ? pushRoutes.find(caller, type) : null;
        String endpointId = xml
                ? previous == null ? route == null ? null : route.getEndpointId() : previous.endpointId
                : required(input, "endpointId", 36);
        if (endpointId == null) throw error(HttpStatus.BAD_REQUEST, "ROUTE_NOT_CONFIGURED");
        ObjectNode request = input;
        if (xml) {
            request = input.deepCopy();
            if (previous != null) {
                JsonNode original;
                try { original = json.readTree(previous.canonicalRequest); }
                catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException("INVALID_CANONICAL_REQUEST", e); }
                if (!original.has("xmlMetadata")) throw error(HttpStatus.CONFLICT, "TASK_ID_CONFLICT");
                request.set("sourceRoot", original.get("sourceRoot"));
                request.set("targetPath", original.get("targetPath"));
            } else {
                request.put("sourceRoot", route.getSourceRoot());
                request.put("targetPath", route.getTargetRoot());
            }
        }
        String canonical = canonical(request, endpointId);
        if (previous != null) return compare(previous, canonical);
        if (route != null) {
            if (!direction.equals("PUSH") || !route.isEnabled()) throw error(HttpStatus.BAD_REQUEST, "ROUTE_DISABLED");
            if (!endpointId.equals(route.getEndpointId()) || route.getVersion() == null || route.getVersion().isBlank()
                    || route.getSourceRoot() == null || route.getTargetRoot() == null) throw error(HttpStatus.BAD_REQUEST, "ROUTE_NOT_CONFIGURED");
        }
        if (!config.getEndpointIds().contains(endpointId)) throw error(HttpStatus.FORBIDDEN, "ENDPOINT_FORBIDDEN");
        if (direction.equals("PUSH") && !settings.isPushIntakeEnabled()) throw error(HttpStatus.SERVICE_UNAVAILABLE, "ENGINE_NOT_READY");
        if (direction.equals("PULL") && !pulls.isIntakeEnabled()) throw error(HttpStatus.SERVICE_UNAVAILABLE, "ENGINE_NOT_READY");
        if (processors.stream().noneMatch(p -> p.direction().equals(direction))) throw error(HttpStatus.SERVICE_UNAVAILABLE, "ENGINE_NOT_READY");
        String recipient = route != null && route.getNotificationUrl() != null ? route.getNotificationUrl() : config.getNotificationUrl();
        var center = xml ? pushCallbacks.centerPair() : Map.<String, String>of();
        String notificationUrl = xml ? notificationUrl(center.get("feedback")) : direction.equals("PUSH")
                ? notificationUrl(PushCallbackService.replacePath(recipient, pushCallbacks.paths(caller).notify)) : null;
        String completionUrl = xml ? notificationUrl(center.get("completion")) : null;
        ObjectNode routed = request;
        java.sql.Timestamp now = java.sql.Timestamp.from(Instant.now()); String id = UUID.randomUUID().toString();
        int inserted = tx.execute(status -> {
            Endpoint endpoint = endpoints.lockById(endpointId).orElseThrow(() -> error(HttpStatus.BAD_REQUEST, "ENDPOINT_NOT_FOUND"));
            if (!endpoint.enabled) throw error(HttpStatus.BAD_REQUEST, "ENDPOINT_DISABLED");
            if (route != null && pushRoutes.archived(caller, type))
                throw error(HttpStatus.BAD_REQUEST, "ROUTE_DISABLED");
            EndpointRevision revision = revisions.findByEndpointIdAndRevision(endpointId, endpoint.revision).orElseThrow();
            ObjectNode listener = input.has("listenerId") ? listeners.resolveApi(input, caller, revision) : null;
            ObjectNode effective = routed;
            if (listener != null) effective = input.deepCopy().put("sourceId", listener.path("sourceId").asText())
                    .put("sourcePath", listener.path("requestPath").asText()).put("targetPath", listener.path("targetRef").asText());
            String resolvedTarget = null;
            try {
                if (listener == null) validateScope(effective, direction, revision, route);
                else if (effective.has("products") || effective.has("sourceRoot")) throw invalid();
                if (direction.equals("PUSH")) resolvedTarget = resolvePushTarget(revision, route, required(effective, "targetPath", 1000));
            }
            catch (IllegalArgumentException e) { throw invalid(); }
            String sourceRoot = null;
            if (direction.equals("PUSH")) try {
                sourceRoot = ControlledPaths.localDirectory(endpointSettings.getLocalRoots().get(route == null ? revision.localSourceRef : route.getSourceRoot())).toString();
            } catch (java.io.IOException | IllegalArgumentException e) { throw invalid(); }
            ObjectNode pullConfig = null;
            int listenerRevision = 0;
            if (direction.equals("PULL")) {
                if (listener == null) {
                    pullConfig = listeners.resolveSourceApi(effective, caller, revision);
                    listeners.rejectConflictingListeners(null, endpointId, required(effective, "sourcePath", 1000), pullConfig);
                } else {
                    listenerRevision = listener.remove("listenerRevision").asInt();
                    pullConfig = listener;
                }
                pullConfig = pullCallbacks.snapshot(pullConfig);
            }
            int count = db.insertTask(id, caller, taskId, entry, direction, endpointId, revision.id,
                    pullConfig == null ? notificationUrl : pullFeedbackUrl(pullConfig), canonical, raw, sourceRoot, now);
            if (count == 1 && direction.equals("PUSH")) {
                ObjectNode snapshot = json.createObjectNode().put("callerId", caller).put("type", type)
                        .put("enabled", true).put("version", route == null ? "legacy-1" : route.getVersion())
                        .put("endpointId", endpointId).put("endpointRevisionId", revision.id)
                        .put("sourceRoot", sourceRoot).put("sourceRef", route == null ? revision.localSourceRef : route.getSourceRoot())
                        .put("targetRoot", route == null ? revision.writeRoot : PushRouteService.destination(revision.writeRoot, route.getTargetRoot()))
                        .put("notificationUrl", notificationUrl);
                if (absolutePushRoute(route)) snapshot.put("absoluteTargetPath", resolvedTarget)
                        .put("deliveryPathBase", relativeDeliveryBase(revision.writeRoot, resolvedTarget));
                if (xml) snapshot.put("xmlCompletionUrl", completionUrl);
                TransferTaskRecord insertedTask = taskRecords.findById(id).orElseThrow();
                insertedTask.pushRouteSnapshot = snapshot.toString();
                taskRecords.save(insertedTask);
            }
            if (count == 1 && input.has("products")) {
                JsonNode products = input.get("products");
                for (int i = 0; i < products.size(); i++) {
                    JsonNode product = products.get(i);
                    TransferProductRecord record = new TransferProductRecord();
                    record.taskId = id; record.position = i; record.productId = product.get("productId").asText();
                    record.productPath = product.get("productPath").asText();
                    record.productName = product.has("productName") ? product.get("productName").asText() : null;
                    productRecords.save(record);
                }
            }
            if (count == 1 && direction.equals("PULL")) {
                pullStore.snapshot(id, required(effective, "sourceId", 100), pullConfig.toString());
                if (listener != null)
                    pullStore.update("UPDATE transfer_task SET listener_id=?,listener_revision=? WHERE id=?",
                            required(input, "listenerId", 36), listenerRevision, id);
            }
            return count;
        });
        if (inserted == 0) {
            Task winner = findByExternal(caller, taskId);
            if (winner == null) throw error(HttpStatus.SERVICE_UNAVAILABLE, "INTAKE_RETRY");
            return compare(winner, canonical);
        }
        return new Accepted(id, taskId, true, false, "QUEUED");
    }

    String acceptScanned(String listenerId, int listenerRevision, String trigger, String scope,
                         ObjectNode config, EndpointRevision endpoint) {
        String id = UUID.randomUUID().toString();
        config = pullCallbacks.snapshot(config);
        String source = config.path("sourceId").asText();
        ObjectNode input = json.createObjectNode().put("taskId", id).put("direction", "PULL")
                .put("endpointId", endpoint.endpointId).put("listenerId", listenerId).put("sourceId", source)
                .put("sourcePath", scope).put("targetPath", config.path("targetRef").asText());
        if (db.insertTask(id, config.path("recipientId").asText(), id, "JSON", "PULL", endpoint.endpointId,
                endpoint.id, pullFeedbackUrl(config), canonical(input, endpoint.endpointId),
                input.toString(), null, java.sql.Timestamp.from(Instant.now())) != 1)
            throw new IllegalStateException("SCAN_TASK_CONFLICT");
        pullStore.snapshot(id, source, config.toString());
        pullStore.update("UPDATE transfer_task SET pull_scan_complete=true,trigger_type=?,listener_id=?,listener_revision=? WHERE id=?",
                trigger, listenerId, listenerRevision, id);
        return id;
    }

    private static String pullFeedbackUrl(JsonNode config) {
        return notificationUrl(config.path("xmlFeedbackUrl").asText(config.path("notificationUrl").asText(null)));
    }

    private Accepted compare(Task task, String canonical) {
        if (!task.canonicalRequest.equals(canonical)) throw error(HttpStatus.CONFLICT, "TASK_ID_CONFLICT");
        return new Accepted(task.taskRecordId, task.taskId, true, true, task.executionStatus);
    }

    private String canonical(ObjectNode input, String endpointId) {
        ObjectNode value = json.createObjectNode();
        value.put("direction", required(input, "direction", 4)); value.put("endpointId", endpointId);
        if (input.has("xmlMetadata")) value.set("xmlMetadata", input.get("xmlMetadata"));
        if (input.hasNonNull("sourceCode") || input.hasNonNull("type")) {
            String code = required(input, input.has("type") ? "type" : "sourceCode", 100);
            if (!code.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,99}")) throw invalid();
            value.put("sourceCode", code);
        }
        for (String field : List.of("sourceId", "sourceRoot", "sourcePath", "targetPath", "listenerId")) {
            JsonNode node = input.get(field);
            if (node != null && !node.isNull()) value.put(field, required(input, field, 1000));
        }
        JsonNode products = input.get("products");
        if (input.has("fileCount") && products == null) throw invalid();
        if (products != null) {
            if (!products.isArray() || products.size() > 1000) throw invalid();
            if (input.has("fileCount") && (!input.get("fileCount").isIntegralNumber() || input.get("fileCount").asInt(-1) != products.size())) throw invalid();
            ArrayNode normalized = value.putArray("products");
            List<ObjectNode> sorted = new ArrayList<>();
            Map<String, ObjectNode> productIds = new HashMap<>();
            for (JsonNode product : products) {
                if (!product.isObject() || product.size() > 3) throw invalid();
                ObjectNode p = json.createObjectNode();
                String productId = required(product, "productId", 100);
                p.put("productId", productId);
                p.put("productPath", required(product, "productPath", 1000));
                if (product.hasNonNull("productName")) p.put("productName", required(product, "productName", 200));
                ObjectNode original = productIds.putIfAbsent(productId, p);
                if (original != null && (!input.has("xmlMetadata") || !original.equals(p))) throw invalid();
                sorted.add(p);
            }
            sorted.sort(Comparator.comparing(p -> p.get("productId").asText()));
            sorted.forEach(normalized::add);
        }
        return value.toString();
    }

    private void validateScope(ObjectNode input, String direction, EndpointRevision revision, TransferSettings.Route route) {
        if (direction.equals("PUSH")) {
            if (input.has("sourceId") || input.has("sourcePath")) throw invalid();
            if (route == null && revision.localSourceRef == null) throw invalid();
            if (!required(input, "sourceRoot", 100).equals(route == null ? revision.localSourceRef : route.getSourceRoot())) throw invalid();
            JsonNode products = input.get("products");
            if (products == null || !products.isArray() || products.isEmpty()) throw invalid();
            for (JsonNode product : products) {
                String id = required(product, "productId", 100);
                if (!id.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,99}")) throw invalid();
                ControlledPaths.relative(required(product, "productPath", 1000));
            }
        } else {
            required(input, "sourceId", 100);
            if (revision.readRoot == null || revision.localTargetRef == null) throw invalid();
            PullSettings.resolveScope(revision.readRoot, required(input, "sourcePath", 1000));
            if (!required(input, "targetPath", 100).equals(revision.localTargetRef)) throw invalid();
            if (input.has("products") || input.has("sourceRoot")) throw invalid();
        }
    }

    private static boolean absolutePushRoute(TransferSettings.Route route) {
        return route != null && route.getTargetRoot() != null && route.getTargetRoot().startsWith("/");
    }

    private static String resolvePushTarget(EndpointRevision revision, TransferSettings.Route route, String requested) {
        if (route == null) return ControlledPaths.resolve(revision.writeRoot, requested);
        String bound = PushRouteService.destination(revision.writeRoot, route.getTargetRoot());
        boolean scoped = absolutePushRoute(route);
        String target = scoped && requested.startsWith("/") ? ControlledPaths.remoteRoot(requested)
                : ControlledPaths.resolve(revision.writeRoot == null && scoped ? bound : revision.writeRoot, requested);
        if (!ControlledPaths.within(bound, target)) throw new IllegalArgumentException();
        return target;
    }

    private static String relativeDeliveryBase(String endpointRoot, String target) {
        String root = ControlledPaths.within(endpointRoot, target) ? endpointRoot : "/";
        if (target.equals(root)) return "";
        return target.substring(root.equals("/") ? 1 : root.length() + 1);
    }

    public Task get(String caller, String id) {
        TransferTaskRecord record = taskRecords.findByIdAndCallerId(id, caller)
                .orElseThrow(() -> error(HttpStatus.NOT_FOUND, "TASK_NOT_FOUND"));
        Task task = task(record);
        task.products = new ArrayList<>();
        for (TransferProductRecord product : productRecords.findByTaskIdOrderByPosition(id)) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("position", product.position); row.put("product_id", product.productId);
            row.put("product_path", product.productPath); row.put("product_name", product.productName);
            task.products.add(row);
        }
        task.notifications = new ArrayList<>();
        for (TransferNotificationRecord notice : notificationRecords.findByTaskIdOrderByCreatedAt(id)) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", notice.id); row.put("stage", notice.stage); row.put("status", notice.status);
            row.put("attempts", notice.attempts); row.put("last_error", notice.lastError);
            task.notifications.add(row);
        }
        if (record.pullConfig != null) {
            task.deliveries = pullStore.deliveries(id);
            task.notifications = pullStore.notifications(id);
            Map<String, Object> progress = pullStore.progress(id);
            if (record.pullScanComplete && task.deliveries.stream().allMatch(u -> u.get("transfer_id") != null)) {
                task.totalFiles = ((Number) progress.get("total_files")).longValue();
                task.totalBytes = ((Number) progress.get("total_bytes")).longValue();
            }
            task.verifiedFiles = ((Number) progress.get("verified_files")).longValue();
            task.verifiedBytes = ((Number) progress.get("verified_bytes")).longValue();
            task.downloadedBytes = ((Number) progress.get("downloaded_bytes")).longValue();
        }
        if (record.pushManifestSha256 != null) {
            Map<String, Object> progress = db.pushProgress(id);
            task.totalFiles = ((Number) progress.get("total_files")).longValue();
            task.totalBytes = ((Number) progress.get("total_bytes")).longValue();
            task.uploadedBytes = ((Number) progress.get("uploaded_bytes")).longValue();
            task.uploadTrafficBytes = ((Number) progress.get("upload_traffic_bytes")).longValue();
            task.readbackBytes = ((Number) progress.get("readback_bytes")).longValue();
            task.retransmittedBytes = ((Number) progress.get("retransmitted_bytes")).longValue();
            task.verifiedFiles = ((Number) progress.get("verified_files")).longValue();
            task.verifiedBytes = ((Number) progress.get("verified_bytes")).longValue();
        }
        return task;
    }

    public Map<String, Object> files(String caller, String id, int page, int size) {
        Task task = get(caller, id);
        if (page < 0 || size < 1 || size > 100) throw invalid();
        boolean frozen = task.totalFiles != null;
        if (task.direction.equals("PULL")) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("taskRecordId", id); result.put("page", page); result.put("size", size);
            result.put("manifestFrozen", frozen); result.put("totalFilesKnown", frozen);
            if (frozen) result.put("totalFiles", task.totalFiles);
            result.put("files", pullStore.files(id, size, (long) page * size));
            return result;
        }
        if (!frozen) return Map.of("taskRecordId", id, "page", page, "size", size, "manifestFrozen", false,
                "totalFilesKnown", false, "files", List.of());
        long count = db.fileCount(id);
        List<Map<String, Object>> rows = db.filePage(id, size, (long) page * size);
        return Map.of("taskRecordId", id, "page", page, "size", size, "manifestFrozen", true,
                "totalFilesKnown", true, "totalFiles", count, "files", rows);
    }

    private Task findByExternal(String caller, String id) {
        return taskRecords.findByCallerIdAndExternalTaskId(caller, id).map(this::task).orElse(null);
    }
    private Task task(TransferTaskRecord row) {
        Task t = new Task(); t.taskRecordId = row.id; t.callerId = row.callerId;
        t.taskId = row.externalTaskId; t.entryType = row.entryType; t.direction = row.direction;
        t.endpointId = row.endpointId; t.endpointRevisionId = row.endpointRevisionId;
        t.triggerType = row.triggerType; t.listenerId = row.listenerId; t.listenerRevision = row.listenerRevision;
        t.claimId = row.claimId;
        t.canonicalRequest = row.canonicalRequest; t.executionStatus = row.status; t.phase = row.phase;
        t.acceptanceStatus = row.acceptanceStatus; t.errorType = row.errorType;
        t.errorDetail = row.errorDetail; t.createdAt = row.createdAt; t.updatedAt = row.updatedAt;
        if (row.pullConfig != null) try { t.schedulerPull = json.readTree(row.pullConfig).hasNonNull("xmlFeedbackUrl"); }
        catch (com.fasterxml.jackson.core.JsonProcessingException error) { throw new IllegalStateException("INVALID_PULL_SNAPSHOT", error); }
        if (row.pushRouteSnapshot != null) try {
            JsonNode snapshot = json.readTree(row.pushRouteSnapshot);
            t.routeVersion = snapshot.path("version").asText();
            t.pushDeliveryPathBase = snapshot.path("deliveryPathBase").asText(null);
            if (snapshot.hasNonNull("xmlCompletionUrl")) {
                t.xmlCompletionUrl = snapshot.get("xmlCompletionUrl").asText();
                JsonNode request = json.readTree(row.canonicalRequest);
                t.xmlType = request.path("sourceCode").asText();
            }
        }
        catch (com.fasterxml.jackson.core.JsonProcessingException error) { throw new IllegalStateException("INVALID_ROUTE_SNAPSHOT", error); }
        return t;
    }

    static String required(JsonNode node, String field, int max) {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank() || value.asText().length() > max) throw invalid();
        return value.asText();
    }
    private static String notificationUrl(String value) {
        if (value != null && value.length() <= 1000) try {
            java.net.URI url = java.net.URI.create(value);
            if (url.getHost() != null && ("http".equals(url.getScheme()) || "https".equals(url.getScheme()))
                    && url.getUserInfo() == null && url.getFragment() == null) return url.toString();
        } catch (IllegalArgumentException ignored) { }
        throw error(HttpStatus.SERVICE_UNAVAILABLE, "NOTIFICATION_NOT_CONFIGURED");
    }
    private static void limit(String raw) { if (raw == null || raw.getBytes(StandardCharsets.UTF_8).length > 32768) throw invalid(); }
    private static ResponseStatusException invalid() { return error(HttpStatus.BAD_REQUEST, "INVALID_TASK"); }
    static ResponseStatusException error(HttpStatus status, String code) { return new ResponseStatusException(status, code); }

    public static class Accepted {
        public final String taskRecordId, taskId, executionStatus;
        public final boolean accepted, reused;
        Accepted(String taskRecordId, String taskId, boolean accepted, boolean reused, String executionStatus) {
            this.taskRecordId = taskRecordId; this.taskId = taskId; this.accepted = accepted;
            this.reused = reused; this.executionStatus = executionStatus;
        }
    }
}
