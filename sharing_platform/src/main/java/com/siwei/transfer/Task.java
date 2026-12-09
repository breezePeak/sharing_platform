package com.siwei.transfer;

import java.time.Instant;
import java.util.*;

public class Task {
    @com.fasterxml.jackson.annotation.JsonIgnore public String claimId;
    @com.fasterxml.jackson.annotation.JsonIgnore String xmlCompletionUrl, xmlType;
    @com.fasterxml.jackson.annotation.JsonIgnore String pushDeliveryPathBase;
    @com.fasterxml.jackson.annotation.JsonIgnore boolean schedulerPull;
    @com.fasterxml.jackson.annotation.JsonIgnore List<String> selectedFiles = Collections.emptyList();
    public String taskRecordId, callerId, taskId, entryType, direction, endpointId, endpointRevisionId;
    public String canonicalRequest, executionStatus, phase, acceptanceStatus, errorType, errorDetail;
    public String triggerType, listenerId;
    public Integer listenerRevision;
    public String routeVersion;
    public Instant createdAt, updatedAt;
    public Long totalFiles, totalBytes;
    public Long uploadedBytes, verifiedFiles, verifiedBytes;
    public Long uploadTrafficBytes, readbackBytes, retransmittedBytes;
    public Long downloadedBytes;
    public List<Map<String, Object>> deliveries = Collections.emptyList();
    public List<Map<String, Object>> products = Collections.emptyList();
    public List<Map<String, Object>> notifications = Collections.emptyList();

    Collection<Map<String, Object>> productPackages() {
        if (xmlCompletionUrl == null) return products;
        Map<String, Map<String, Object>> unique = new LinkedHashMap<>();
        for (Map<String, Object> product : products) unique.putIfAbsent((String) product.get("product_id"), product);
        return unique.values();
    }

    public String deliveryPath(Map<String, Object> product) {
        if (!"PUSH".equals(direction)) return (String) product.get("product_path");
        try {
            var request = new com.fasterxml.jackson.databind.ObjectMapper().readTree(canonicalRequest);
            String sourceCode = request.has("sourceCode") ? request.get("sourceCode").asText() : callerId;
            String base = pushDeliveryPathBase == null ? request.get("targetPath").asText() : pushDeliveryPathBase;
            return (base.isEmpty() ? "" : base + "/") + sourceCode + "/" + taskRecordId + "/" + product.get("product_id");
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) { throw new IllegalStateException("INVALID_CANONICAL_REQUEST", error); }
    }
}
