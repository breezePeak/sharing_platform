package com.siwei.transfer;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.siwei.endpoint.*;
import com.siwei.protocol.ControlledPaths;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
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
    private static final Set<String> FIELDS = Set.of("taskId", "direction", "endpointId", "sourceCode", "sourcePath", "targetPath", "products", "fileCount", "listenerId");
    private static final Set<String> PRODUCT_FIELDS = Set.of("productId", "productPath", "productName");
    private static final DateTimeFormatter XML_DATE = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss").withResolverStyle(ResolverStyle.STRICT);
    private final ObjectMapper json;
    private final TransferJpa db;
    private final TransferTaskRepository taskRecords;
    private final TransferProductRepository productRecords;
    private final TransferNotificationRepository notificationRecords;
    private final TransactionTemplate tx;
    private final TransferSettings settings;
    private final TransferCallers registry;
    private final EndpointRepository endpoints;
    private final EndpointRevisionRepository revisions;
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
                       TransferSettings settings, TransferCallers registry, EndpointRepository endpoints, EndpointRevisionRepository revisions,
                       List<TaskProcessor> processors, PullSettings pulls, PullStore pullStore, PullListenerService listeners,
                       PushRouteService pushRoutes, PushCallbackService pushCallbacks, PullSchedulerCallbacks pullCallbacks) {
        this.json = json; this.db = db; this.taskRecords = taskRecords; this.productRecords = productRecords;
        this.notificationRecords = notificationRecords; this.tx = new TransactionTemplate(transactionManager);
        this.settings = settings; this.registry = registry; this.endpoints = endpoints; this.revisions = revisions;
        this.processors = processors;
        this.pulls = pulls; this.pullStore = pullStore;
        this.listeners = listeners;
        this.pushRoutes = pushRoutes;
        this.pushCallbacks = pushCallbacks;
        this.pullCallbacks = pullCallbacks;
    }

    public String resolveCaller(String callerId) {
        var callers = registry.all();
        if (callers.isEmpty()) throw error(HttpStatus.SERVICE_UNAVAILABLE, "CALLER_NOT_CONFIGURED");
        if (callerId == null || callerId.isBlank()) {
            if (callers.size() == 1) return callers.keySet().iterator().next();
            throw error(HttpStatus.BAD_REQUEST, "CALLER_REQUIRED");
        }
        if (!callers.containsKey(callerId)) throw error(HttpStatus.BAD_REQUEST, "CALLER_NOT_CONFIGURED");
        return callerId;
    }

    public String resolveOptionalCaller(String callerId) {
        if (callerId != null && !callerId.isBlank()) return resolveCaller(callerId);
        var callers = registry.all();
        return callers.size() == 1 ? callers.keySet().iterator().next() : null;
    }

    public List<Map<String, String>> pushEndpoints(String sourceCode) {
        var route = pushRoutes.find(sourceCode);
        if (!availablePushRoute(route)) return List.of();
        var options = new ArrayList<Map<String, String>>();
        for (var revision : revisions.findCurrentPushCandidates(Set.of(route.getEndpointId()), absolutePushRoute(route))) {
            if (revision.needsPasswordReentry()) continue;
            options.add(Map.of("endpointId", revision.endpointId, "name", revision.name, "protocol", revision.protocol.name()));
        }
        return options;
    }

    public List<Map<String, String>> pushProductTypes() {
        var routes = new TreeMap<String, TransferSettings.Route>();
        var ids = new HashSet<String>();
        pushRoutes.list().forEach((sourceCode, entry) -> {
            if (availablePushRoute(entry.route)) {
                routes.put(sourceCode, entry.route);
                ids.add(entry.route.getEndpointId());
            }
        });
        if (ids.isEmpty()) return List.of();
        var candidates = new HashMap<String, EndpointRevision>();
        for (var revision : revisions.findCurrentPushCandidates(ids, true)) {
            if (!revision.needsPasswordReentry()) candidates.put(revision.endpointId, revision);
        }
        var types = new ArrayList<Map<String, String>>();
        routes.forEach((sourceCode, route) -> {
            var revision = candidates.get(route.getEndpointId());
            if (revision == null || (!absolutePushRoute(route) && (revision.writeRoot == null || revision.probeDirectory == null))) return;
            String target = PushRouteService.displayDestination(revision.writeRoot, route.getTargetRoot());
            if (target != null) types.add(Map.of("sourceCode", sourceCode, "routeVersion", route.getVersion(),
                    "endpointId", revision.endpointId, "endpointName", revision.name, "protocol", revision.protocol.name(), "targetPath", target));
        });
        return types;
    }

    private static boolean availablePushRoute(TransferSettings.Route route) {
        if (route == null || !route.isEnabled() || route.getEndpointId() == null
                || route.getSourceRoot() == null || route.getTargetRoot() == null
                || route.getVersion() == null || route.getVersion().isBlank()) return false;
        try {
            if (absolutePushRoute(route)) ControlledPaths.remoteRoot(route.getTargetRoot());
            else ControlledPaths.relative(route.getTargetRoot());
            return true;
        } catch (IllegalArgumentException error) { return false; }
    }

    public Map<String, Object> pushSourceTree(String sourceCode, String path, boolean recursive) {
        if (sourceCode == null || !sourceCode.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,99}"))
            throw error(HttpStatus.BAD_REQUEST, "INVALID_SOURCE_CODE");
        try {
            if (!path.isEmpty()) PushSource.relative(path);
        } catch (IllegalArgumentException invalid) { throw error(HttpStatus.BAD_REQUEST, "INVALID_SOURCE_PATH"); }
        var route = pushRoutes.find(sourceCode);
        if (route == null) throw error(HttpStatus.NOT_FOUND, "ROUTE_NOT_CONFIGURED");
        if (!route.isEnabled()) throw error(HttpStatus.BAD_REQUEST, "ROUTE_DISABLED");
        var endpoint = endpoints.findById(route.getEndpointId())
                .orElseThrow(() -> error(HttpStatus.BAD_REQUEST, "ENDPOINT_NOT_FOUND"));
        if (!endpoint.enabled) throw error(HttpStatus.BAD_REQUEST, "ENDPOINT_DISABLED");
        if (route.getSourceRoot() == null || route.getVersion() == null)
            throw error(HttpStatus.NOT_FOUND, "ROUTE_NOT_CONFIGURED");
        Path root;
        try { root = ControlledPaths.routeDirectory(route.getSourceRoot(), false); }
        catch (IllegalArgumentException | IOException e) { throw error(HttpStatus.SERVICE_UNAVAILABLE, "SOURCE_UNAVAILABLE"); }
        try {
            return Map.of("routeVersion", route.getVersion(), "entries", PushSource.tree(root, path, recursive));
        } catch (PushSource.TreeLimitExceeded e) {
            throw error(HttpStatus.UNPROCESSABLE_ENTITY, "SOURCE_TREE_LIMIT");
        } catch (NoSuchFileException | NotDirectoryException e) {
            throw error(HttpStatus.NOT_FOUND, "SOURCE_PATH_NOT_FOUND");
        } catch (AccessDeniedException e) {
            throw error(HttpStatus.FORBIDDEN, "SOURCE_ACCESS_DENIED");
        } catch (IOException e) {
            throw error(HttpStatus.SERVICE_UNAVAILABLE, "SOURCE_UNAVAILABLE");
        }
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
            onlyChildren(root, Set.of("taskId", "type", "fileCount", "satellite", "orbitId", "sensorId", "createTime",
                    "rtaskId", "productList", "routeVersion"));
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
                onlyChildren(product, Set.of("productId", "productPath", "productName", "fileList"));
                ObjectNode item = products.addObject();
                String productId = child(product, "productId");
                if (productId.length() != 32 && !productId.matches("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"))
                    throw invalid();
                item.put("productId", productId);
                item.put("productPath", child(product, "productPath"));
                item.put("productName", child(product, "productName"));
                Element fileList = element(product, "fileList", false);
                if (fileList != null) {
                    if (node.has("selectedFiles") || !item.get("productPath").asText().equals(".")) throw invalid();
                    readSelectedFiles(fileList).forEach(node.putArray("selectedFiles")::add);
                }
            }
            String count = child(root, "fileCount");
            if (!count.matches("[0-9]+") || Integer.parseInt(count) != products.size() || products.isEmpty()) throw invalid();
            boolean versioned = element(root, "routeVersion", false) != null;
            if (versioned != node.has("selectedFiles") || (versioned && products.size() != 1)) throw invalid();
            if (versioned) node.put("routeVersion", child(root, "routeVersion"));
            return node;
        } catch (ResponseStatusException e) { throw e; }
        catch (Exception e) { throw invalid(); }
    }

    private static List<String> readSelectedFiles(Element list) {
        if (list.hasAttributes()) throw invalid();
        Set<String> seen = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (Node child = list.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof Element) {
                Element file = (Element) child;
                if (!file.getTagName().equals("file") || file.hasAttributes()) throw invalid();
                onlyChildren(file, Set.of());
                if (!seen.add(PushSource.relative(file.getTextContent())) || seen.size() > 1000) throw invalid();
            } else if (child instanceof Text && !child.getTextContent().isBlank()) throw invalid();
        }
        if (seen.isEmpty()) throw invalid();
        var sorted = new ArrayList<>(seen);
        Collections.sort(sorted);
        return sorted;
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
        TransferSettings.Caller config = registry.all().get(caller);
        String taskId = required(input, "taskId", 100);
        String direction = required(input, "direction", 4);
        if (!direction.equals("PUSH") && !direction.equals("PULL")) throw invalid();
        boolean push = direction.equals("PUSH");
        if (push) {
            if (input.has("listenerId") || input.has("sourcePath")) throw invalid();
            required(input, xml ? "type" : "sourceCode", 100);
        } else {
            if (xml || input.has("sourceCode") || input.has("targetPath") || input.has("products")) throw invalid();
            required(input, "listenerId", 36);
        }
        for (Iterator<String> fields = input.fieldNames(); fields.hasNext();) {
            String field = fields.next();
            if (!FIELDS.contains(field) && !(xml && Set.of("type", "xmlMetadata", "selectedFiles", "routeVersion").contains(field))) throw invalid();
        }
        Task previous = findByExternal(caller, taskId);
        if (previous == null) {
            try { DeliveryManifest.markerName(taskId); }
            catch (IllegalArgumentException error) { throw invalid(); }
        }
        String type = input.hasNonNull("type") ? required(input, "type", 100)
                : input.hasNonNull("sourceCode") ? required(input, "sourceCode", 100) : null;
        var routeEntry = push ? pushRoutes.entry(type) : null;
        TransferSettings.Route route = routeEntry == null ? null : routeEntry.route;
        if (previous == null && input.has("selectedFiles") && (route == null
                || !required(input, "routeVersion", 100).equals(route.getVersion())))
            throw error(HttpStatus.CONFLICT, "ROUTE_VERSION_CHANGED");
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
                if (original.has("sourceRoot")) request.set("sourceRoot", original.get("sourceRoot"));
                request.set("targetPath", original.get("targetPath"));
            } else {
                request.put("targetPath", route.getTargetRoot());
            }
        }
        String canonical = canonical(request, endpointId);
        if (previous != null) return compare(previous, canonical);
        if (config == null) throw error(HttpStatus.BAD_REQUEST, "CALLER_NOT_CONFIGURED");
        if (push && route == null) throw error(HttpStatus.BAD_REQUEST, "ROUTE_NOT_CONFIGURED");
        if (route != null) {
            if (!direction.equals("PUSH") || !route.isEnabled()) throw error(HttpStatus.BAD_REQUEST, "ROUTE_DISABLED");
            if (!endpointId.equals(route.getEndpointId()) || route.getVersion() == null || route.getVersion().isBlank()
                    || route.getSourceRoot() == null || route.getTargetRoot() == null) throw error(HttpStatus.BAD_REQUEST, "ROUTE_NOT_CONFIGURED");
        }
        if (direction.equals("PUSH") && !settings.isPushIntakeEnabled()) throw error(HttpStatus.SERVICE_UNAVAILABLE, "ENGINE_NOT_READY");
        if (direction.equals("PULL") && !pulls.isIntakeEnabled()) throw error(HttpStatus.SERVICE_UNAVAILABLE, "ENGINE_NOT_READY");
        if (processors.stream().noneMatch(p -> p.direction().equals(direction))) throw error(HttpStatus.SERVICE_UNAVAILABLE, "ENGINE_NOT_READY");
        String override = routeEntry == null ? null : routeEntry.notificationUrl(caller);
        String recipient = override == null ? config.getNotificationUrl() : override;
        var center = xml ? pushCallbacks.centerPair() : Map.<String, String>of();
        String notificationUrl = xml ? notificationUrl(center.get("feedback")) : direction.equals("PUSH")
                ? notificationUrl(PushCallbackService.replacePath(recipient, pushCallbacks.paths(caller).notify)) : null;
        String completionUrl = xml ? notificationUrl(center.get("completion")) : null;
        ObjectNode routed = request;
        java.sql.Timestamp now = java.sql.Timestamp.from(Instant.now()); String id = UUID.randomUUID().toString();
        int inserted = tx.execute(status -> {
            Endpoint endpoint = endpoints.lockById(endpointId).orElseThrow(() -> error(HttpStatus.BAD_REQUEST, "ENDPOINT_NOT_FOUND"));
            if (!endpoint.enabled) throw error(HttpStatus.BAD_REQUEST, "ENDPOINT_DISABLED");
            if (route != null && pushRoutes.archived(type))
                throw error(HttpStatus.BAD_REQUEST, "ROUTE_DISABLED");
            EndpointRevision revision = revisions.findByEndpointIdAndRevision(endpointId, endpoint.revision).orElseThrow();
            ObjectNode listener = push ? null : listeners.resolveApi(input, caller, revision);
            String resolvedTarget = null;
            try {
                if (push) {
                    validateProducts(routed);
                    resolvedTarget = resolvePushTarget(revision, route, required(routed, "targetPath", 1000));
                }
            }
            catch (IllegalArgumentException e) { throw invalid(); }
            String sourceRoot = null;
            if (push) try {
                sourceRoot = ControlledPaths.routeDirectory(route.getSourceRoot(), false).toString();
            } catch (java.io.IOException | IllegalArgumentException e) { throw invalid(); }
            ObjectNode pullConfig = null;
            int listenerRevision = 0;
            if (!push) {
                listenerRevision = listener.remove("listenerRevision").asInt();
                pullConfig = pullCallbacks.snapshot(listener);
            }
            int count = db.insertTask(id, caller, taskId, entry, direction, endpointId, revision.id,
                    pullConfig == null ? notificationUrl : pullFeedbackUrl(pullConfig), canonical, raw, sourceRoot, now);
            if (count == 1 && direction.equals("PUSH")) {
                ObjectNode snapshot = json.createObjectNode().put("callerId", caller).put("type", type)
                        .put("enabled", true).put("version", route.getVersion())
                        .put("endpointId", endpointId).put("endpointRevisionId", revision.id)
                        .put("sourceRoot", sourceRoot)
                        .put("targetRoot", PushRouteService.destination(revision.writeRoot, route.getTargetRoot()))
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
                pullStore.snapshot(id, pullConfig.path("sourceId").asText(), pullConfig.toString());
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
                .put("endpointId", endpoint.endpointId).put("listenerId", listenerId).put("sourcePath", scope);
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
        if (input.has("selectedFiles")) {
            value.set("selectedFiles", input.get("selectedFiles"));
            value.put("routeVersion", required(input, "routeVersion", 100));
        }
        if (input.hasNonNull("sourceCode") || input.hasNonNull("type")) {
            String code = required(input, input.has("type") ? "type" : "sourceCode", 100);
            if (!code.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,99}")) throw invalid();
            value.put("sourceCode", code);
        }
        for (String field : List.of("sourceRoot", "sourcePath", "targetPath", "listenerId")) {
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
                if (!product.isObject()) throw invalid();
                for (Iterator<String> fields = product.fieldNames(); fields.hasNext();)
                    if (!PRODUCT_FIELDS.contains(fields.next())) throw invalid();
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

    private void validateProducts(ObjectNode input) {
        JsonNode products = input.get("products");
        if (products == null || !products.isArray() || products.isEmpty()) throw invalid();
        for (JsonNode product : products) {
            String id = required(product, "productId", 100);
            if (!id.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,99}")) throw invalid();
            String path = required(product, "productPath", 1000);
            if (!input.has("selectedFiles") || !path.equals(".")) ControlledPaths.relative(path);
        }
    }

    private static boolean absolutePushRoute(TransferSettings.Route route) {
        return route != null && route.getTargetRoot() != null && route.getTargetRoot().startsWith("/");
    }

    private static String resolvePushTarget(EndpointRevision revision, TransferSettings.Route route, String requested) {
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
                if (request.has("selectedFiles")) {
                    List<String> files = new ArrayList<>();
                    request.get("selectedFiles").forEach(path -> files.add(path.asText()));
                    t.selectedFiles = files;
                }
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
