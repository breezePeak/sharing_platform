package com.siwei.transfer;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.siwei.protocol.ControlledPaths;
import java.util.*;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "platform.pulls")
public class PullSettings {
    static final int RECURSIVE_SCAN = -1;
    static final String DEFAULT_TASK_TYPE = "PULL";
    private boolean intakeEnabled = true;
    private Map<String, Source> sources = new HashMap<>();
    public boolean isIntakeEnabled() { return intakeEnabled; }
    public void setIntakeEnabled(boolean value) { intakeEnabled = value; }
    public Map<String, Source> getSources() { return sources; }
    public void setSources(Map<String, Source> value) { sources = value; }

    static com.fasterxml.jackson.databind.node.ObjectNode configuredSnapshot(com.fasterxml.jackson.databind.ObjectMapper json,
            String id, Source source, String path, com.siwei.endpoint.EndpointRevision endpoint,
            TransferSettings.Caller recipient) {
        return configuredSnapshot(json, id, source, path, endpoint, recipient, false);
    }

    static com.fasterxml.jackson.databind.node.ObjectNode configuredSnapshot(com.fasterxml.jackson.databind.ObjectMapper json,
            String id, Source source, String path, com.siwei.endpoint.EndpointRevision endpoint,
            TransferSettings.Caller recipient, boolean managed) {
        try {
            if (!endpoint.endpointId.equals(source.endpointId))
                throw new IllegalArgumentException();
            resolveScope(endpoint.readRoot, source.sourcePath);
            if (resolveScope(endpoint.readRoot, path).length() > 1000) throw new IllegalArgumentException();
            if (!within(path, source.sourcePath)) throw new IllegalArgumentException();
            boolean hash = "HASH".equals(source.validation);
            if (!hash && source.scanDepth == 0 && "/".equals(path) && (!managed || "/".equals(endpoint.readRoot)))
                throw TaskService.error(org.springframework.http.HttpStatus.BAD_REQUEST, "ROOT_REQUIRES_DIRECTORY_SCAN");
            if (!hash && source.scanDepth == RECURSIVE_SCAN && !"FILE".equals(source.unitType))
                throw TaskService.error(org.springframework.http.HttpStatus.BAD_REQUEST, "RECURSIVE_SCAN_REQUIRES_FILES");
            if (!Set.of("FILE", "PACKAGE_DIR").contains(source.unitType) || !Set.of("BASIC", "HASH").contains(source.validation)
                    || source.scanDepth < RECURSIVE_SCAN || source.scanDepth > 8 || source.stableObservations < 1
                    || source.observationSeconds < 1 || source.acceptanceSeconds < 1
                    || (source.minimumObservationSeconds != null && source.minimumObservationSeconds < 0)) throw new IllegalArgumentException();
            java.nio.file.FileSystems.getDefault().getPathMatcher("glob:" + source.filePattern);
            for (String control : Arrays.asList(source.manifestName, source.readyName))
                if (control != null && (!control.matches("[A-Za-z_][A-Za-z0-9._-]{0,99}") || control.startsWith(".sharing-"))) throw new IllegalArgumentException();
            if (source.manifestName != null && source.manifestName.equals(source.readyName)) throw new IllegalArgumentException();
            java.net.URI access = java.net.URI.create(source.accessBase);
            if (!Set.of("https", "http", "smb").contains(access.getScheme()) || access.getHost() == null
                    || access.getUserInfo() != null || access.getQuery() != null || access.getFragment() != null
                    || access.getRawPath().contains("..")) throw new IllegalArgumentException();
            if (!managed && (recipient == null || !recipient.getEndpointIds().contains(endpoint.endpointId))) throw new IllegalArgumentException();
            if (source.taskType != null && !source.taskType.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,99}")) throw new IllegalArgumentException();
            var config = json.valueToTree(source);
            var result = (com.fasterxml.jackson.databind.node.ObjectNode) config;
            result.remove(List.of("callerIds", "targetRef", "targetSubdirectory"));
            if (source.taskType == null) result.remove("taskType");
            result.put("sourceId", id);
            result.put("accessBase", access.normalize().toASCIIString().replaceAll("/+$", ""));
            result.put("localRoot", ControlledPaths.routeDirectory(source.localRoot, true).toString());
            result.put("remoteRoot", endpoint.readRoot);
            if (!managed && ConsoleQueryService.validNotification(recipient.getNotificationUrl())) result.put("notificationUrl", recipient.getNotificationUrl());
            return result;
        } catch (java.io.IOException | IllegalArgumentException | NullPointerException error) {
            throw TaskService.error(org.springframework.http.HttpStatus.BAD_REQUEST, "INVALID_PULL_CONFIG");
        }
    }

    static com.fasterxml.jackson.databind.node.ObjectNode forScanning(com.fasterxml.jackson.databind.node.ObjectNode stored) {
        var config = stored.deepCopy();
        for (String field : List.of("manifestName", "readyName")) if (config.hasNonNull(field)) config.putNull(field);
        if ("HASH".equals(config.path("validation").asText()))
            config.put(PullManifest.MARKER_MODE, true).put("unitType", "PACKAGE_DIR");
        return config;
    }

    static boolean within(String path, String scope) {
        return path.equals(scope) || path.startsWith(scope + "/") || scope.equals("/");
    }

    static String resolveScope(String readRoot, String path) {
        if (!"/".equals(path)) return ControlledPaths.resolve(readRoot, path);
        String root = ControlledPaths.remoteRoot(readRoot);
        if (root == null) throw new IllegalArgumentException();
        return root;
    }

    static int pathDepth(String path) {
        if ("/".equals(path)) return 0;
        return (path.startsWith("/") ? path.substring(1) : path).split("/").length;
    }

    public static class Source {
        private String endpointId, sourcePath, localRoot, targetRef, recipientId, accessBase, taskType;
        private String unitType = "FILE", validation = "BASIC", filePattern = "*", manifestName, readyName;
        private int scanDepth, stableObservations = 3, observationSeconds = 60, acceptanceSeconds = 86400;
        private Integer minimumObservationSeconds;
        private Set<String> callerIds = new HashSet<>();
        public String getEndpointId() { return endpointId; }
        public String getTaskType() { return taskType; }
        public void setTaskType(String value) { taskType = value; }
        public void setEndpointId(String v) { endpointId = v; }
        public String getSourcePath() { return sourcePath; }
        public void setSourcePath(String v) { sourcePath = v; }
        public String getTargetRef() { return targetRef; }
        public void setTargetRef(String v) { targetRef = v; }
        @JsonInclude(JsonInclude.Include.NON_NULL)
        public String getLocalRoot() { return localRoot; }
        public void setLocalRoot(String v) { localRoot = v; }
        public String getRecipientId() { return recipientId; }
        public void setRecipientId(String v) { recipientId = v; }
        public String getAccessBase() { return accessBase; }
        public void setAccessBase(String v) { accessBase = v; }
        public String getUnitType() { return unitType; }
        public void setUnitType(String v) { unitType = v; }
        public String getValidation() { return validation; }
        public void setValidation(String v) { validation = v; }
        public String getFilePattern() { return filePattern; }
        public void setFilePattern(String v) { filePattern = v; }
        public String getManifestName() { return manifestName; }
        public void setManifestName(String v) { manifestName = v; }
        public String getReadyName() { return readyName; }
        public void setReadyName(String v) { readyName = v; }
        public int getScanDepth() { return scanDepth; }
        public void setScanDepth(int v) { scanDepth = v; }
        public int getStableObservations() { return stableObservations; }
        public void setStableObservations(int v) { stableObservations = v; }
        public int getObservationSeconds() { return observationSeconds; }
        public void setObservationSeconds(int v) { observationSeconds = v; }
        public Integer getMinimumObservationSeconds() { return minimumObservationSeconds; }
        public void setMinimumObservationSeconds(Integer v) { minimumObservationSeconds = v; }
        public int getAcceptanceSeconds() { return acceptanceSeconds; }
        public void setAcceptanceSeconds(int v) { acceptanceSeconds = v; }
        public Set<String> getCallerIds() { return callerIds; }
        public void setCallerIds(Set<String> v) { callerIds = v; }
    }
}
