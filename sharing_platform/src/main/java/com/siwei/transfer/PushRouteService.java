package com.siwei.transfer;

import com.siwei.endpoint.EndpointRepository;
import com.siwei.protocol.ControlledPaths;
import java.io.IOException;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PushRouteService {
    private final PullStore db;
    private final EndpointRepository endpoints;

    public PushRouteService(PullStore db, EndpointRepository endpoints) {
        this.db = db; this.endpoints = endpoints;
    }

    public TransferSettings.Route find(String type) {
        if (type == null) return null;
        return entry(type).route;
    }

    boolean archived(String type) { return entry(type).archived; }

    Map<String, Entry> list() {
        Map<String, Entry> routes = new TreeMap<>();
        for (var row : db.rows("SELECT * FROM push_route WHERE NOT archived")) {
            routes.put((String) row.get("route_type"), entry(row));
        }
        return routes;
    }

    public Entry entry(String type) {
        var rows = db.rows("SELECT * FROM push_route WHERE route_type=?", type);
        return rows.isEmpty() ? new Entry(null, 0, false, null) : entry(rows.get(0));
    }

    private static Entry entry(Map<String, Object> row) {
        int version = ((Number) row.get("edit_version")).intValue();
        boolean archived = Boolean.TRUE.equals(row.get("archived"));
        var route = new TransferSettings.Route();
        route.setEndpointId((String) row.get("endpoint_id"));
        route.setSourceRoot((String) row.get("source_directory"));
        route.setTargetRoot((String) row.get("target_root"));
        route.setEnabled(Boolean.TRUE.equals(row.get("enabled")) && !archived);
        String legacyVersion = (String) row.get("legacy_version");
        route.setVersion(legacyVersion == null ? "web-" + version : legacyVersion);
        route.setNotificationUrl((String) row.get("notification_url"));
        return new Entry(route, version, archived, (String) row.get("legacy_caller_id"));
    }

    @Transactional
    public void save(String type, String endpointId, String source, String target, boolean enabled,
                     boolean editing, int version) {
        if (!type.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,99}") || endpointId.length() > 36
                || source.length() > 1000 || target.length() > 1000)
            throw TaskService.error(HttpStatus.BAD_REQUEST, "INVALID_PUSH_ROUTE");
        if (!endpoints.existsById(endpointId))
            throw TaskService.error(HttpStatus.BAD_REQUEST, "ENDPOINT_NOT_FOUND");
        var existing = entry(type);
        if (existing.archived ? editing || version != 0 : existing.editVersion != version || editing != (existing.route != null))
            throw TaskService.error(HttpStatus.CONFLICT, "STALE_PUSH_ROUTE");
        String destination, sourceDirectory;
        try {
            sourceDirectory = ControlledPaths.routeDirectory(source, false).toString();
            destination = ControlledPaths.remoteRoot(target);
            if (destination == null) throw new IllegalArgumentException();
        } catch (IllegalArgumentException | IOException error) {
            throw TaskService.error(HttpStatus.BAD_REQUEST, "INVALID_PUSH_ROUTE_PATH");
        }
        int changed = existing.editVersion == 0
                ? db.update("INSERT INTO push_route(route_type,endpoint_id,source_directory,target_root,enabled) VALUES (?,?,?,?,?) ON CONFLICT DO NOTHING",
                    type, endpointId, sourceDirectory, destination, enabled)
                : db.update("UPDATE push_route SET endpoint_id=?,source_directory=?,target_root=?,enabled=?,archived=false,legacy_version=NULL,edit_version=edit_version+1 "
                    + "WHERE route_type=? AND edit_version=?", endpointId, sourceDirectory, destination, enabled, type, existing.editVersion);
        if (changed != 1) throw TaskService.error(HttpStatus.CONFLICT, "STALE_PUSH_ROUTE");
    }

    @Transactional
    public void archive(String type, int version) {
        var entry = entry(type);
        if (entry.route == null || entry.archived || entry.editVersion != version)
            throw TaskService.error(HttpStatus.CONFLICT, "STALE_PUSH_ROUTE");
        endpoints.lockById(entry.route.getEndpointId()).orElseThrow(() -> TaskService.error(HttpStatus.NOT_FOUND, "ENDPOINT_NOT_FOUND"));
        int changed = db.update("UPDATE push_route SET enabled=false,archived=true,edit_version=edit_version+1 "
                + "WHERE route_type=? AND edit_version=?", type, version);
        if (changed != 1) throw TaskService.error(HttpStatus.CONFLICT, "STALE_PUSH_ROUTE");
    }

    public static String destination(String endpointWriteRoot, String configuredTarget) {
        if (configuredTarget == null || configuredTarget.isBlank()) throw new IllegalArgumentException();
        return configuredTarget.startsWith("/") ? ControlledPaths.remoteRoot(configuredTarget)
                : ControlledPaths.resolve(endpointWriteRoot, configuredTarget);
    }

    public static String displayDestination(String endpointWriteRoot, String configuredTarget) {
        try { return destination(endpointWriteRoot, configuredTarget); }
        catch (IllegalArgumentException error) { return configuredTarget; }
    }

    public static final class Entry {
        public final TransferSettings.Route route;
        public final int editVersion;
        public final boolean archived;
        private final String legacyCaller;
        Entry(TransferSettings.Route route, int editVersion, boolean archived, String legacyCaller) {
            this.route = route; this.editVersion = editVersion; this.archived = archived; this.legacyCaller = legacyCaller;
        }

        public String notificationUrl(String caller) {
            return route != null && caller.equals(legacyCaller) ? route.getNotificationUrl() : null;
        }
    }
}
