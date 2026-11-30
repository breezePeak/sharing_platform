package com.siwei.transfer;

import com.siwei.endpoint.EndpointSettings;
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
    private final TransferSettings transfers;
    private final EndpointSettings local;
    private final EndpointRepository endpoints;

    public PushRouteService(PullStore db, TransferSettings transfers, EndpointSettings local, EndpointRepository endpoints) {
        this.db = db; this.transfers = transfers; this.local = local; this.endpoints = endpoints;
    }

    public TransferSettings.Route find(String caller, String type) {
        if (type == null) return null;
        return entry(caller, type).route;
    }

    boolean archived(String caller, String type) { return entry(caller, type).archived; }

    Map<String, Entry> list(String caller) {
        Map<String, TransferSettings.Route> fallback = transfers.getCallers().get(caller).getRoutes();
        Map<String, Entry> routes = new TreeMap<>();
        fallback.forEach((type, route) -> routes.put(type, new Entry(route, 0, false)));
        for (var row : db.rows("SELECT * FROM push_route WHERE caller_id=?", caller)) {
            String type = (String) row.get("route_type");
            if (Boolean.TRUE.equals(row.get("archived"))) routes.remove(type);
            else routes.put(type, entry(row, fallback.get(type)));
        }
        return routes;
    }

    public Entry entry(String caller, String type) {
        var config = transfers.getCallers().get(caller);
        if (config == null) return new Entry(null, 0, false);
        var fallback = config.getRoutes().get(type);
        var rows = db.rows("SELECT * FROM push_route WHERE caller_id=? AND route_type=?", caller, type);
        if (rows.isEmpty()) return new Entry(fallback, 0, false);
        return entry(rows.get(0), fallback);
    }

    private static Entry entry(Map<String, Object> row, TransferSettings.Route fallback) {
        int version = ((Number) row.get("edit_version")).intValue();
        boolean archived = Boolean.TRUE.equals(row.get("archived"));
        var route = new TransferSettings.Route();
        route.setEndpointId((String) row.get("endpoint_id"));
        route.setSourceRoot((String) row.get("source_ref"));
        route.setTargetRoot((String) row.get("target_root"));
        route.setEnabled(Boolean.TRUE.equals(row.get("enabled")) && !archived);
        route.setVersion("web-" + version);
        if (fallback != null) route.setNotificationUrl(fallback.getNotificationUrl());
        return new Entry(route, version, archived);
    }

    @Transactional
    public void save(String caller, String type, String endpointId, String source, String target, boolean enabled, boolean editing, int version) {
        if (!type.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,99}") || caller.length() > 100 || endpointId.length() > 36
                || source.length() > 100 || target.length() > 1000)
            throw TaskService.error(HttpStatus.BAD_REQUEST, "INVALID_PUSH_ROUTE");
        var config = transfers.getCallers().get(caller);
        if (config == null || !config.getEndpointIds().contains(endpointId) || !endpoints.existsById(endpointId))
            throw TaskService.error(HttpStatus.BAD_REQUEST, "ENDPOINT_FORBIDDEN");
        var existing = entry(caller, type);
        if (existing.archived ? editing || version != 0 : existing.editVersion != version || editing != (existing.route != null))
            throw TaskService.error(HttpStatus.CONFLICT, "STALE_PUSH_ROUTE");
        String destination;
        try {
            if (local.getLocalRoots().get(source) == null) throw new IllegalArgumentException();
            ControlledPaths.localDirectory(local.getLocalRoots().get(source));
            destination = ControlledPaths.remoteRoot(target);
            if (destination == null) throw new IllegalArgumentException();
        } catch (IllegalArgumentException | IOException error) {
            throw TaskService.error(HttpStatus.BAD_REQUEST, "INVALID_PUSH_ROUTE_PATH");
        }
        int changed = existing.editVersion == 0
                ? db.update("INSERT INTO push_route(caller_id,route_type,endpoint_id,source_ref,target_root,enabled) VALUES (?,?,?,?,?,?) ON CONFLICT DO NOTHING",
                    caller, type, endpointId, source, destination, enabled)
                : db.update("UPDATE push_route SET endpoint_id=?,source_ref=?,target_root=?,enabled=?,archived=false,edit_version=edit_version+1 "
                    + "WHERE caller_id=? AND route_type=? AND edit_version=?", endpointId, source, destination, enabled, caller, type, existing.editVersion);
        if (changed != 1) throw TaskService.error(HttpStatus.CONFLICT, "STALE_PUSH_ROUTE");
    }

    @Transactional
    public void archive(String caller, String type, int version) {
        var entry = entry(caller, type);
        if (entry.route == null || entry.archived || entry.editVersion != version)
            throw TaskService.error(HttpStatus.CONFLICT, "STALE_PUSH_ROUTE");
        endpoints.lockById(entry.route.getEndpointId()).orElseThrow(() -> TaskService.error(HttpStatus.NOT_FOUND, "ENDPOINT_NOT_FOUND"));
        int changed = version == 0
                ? db.update("INSERT INTO push_route(caller_id,route_type,endpoint_id,source_ref,target_root,enabled,archived) "
                        + "VALUES (?,?,?,?,?,false,true) ON CONFLICT DO NOTHING", caller, type, entry.route.getEndpointId(),
                        entry.route.getSourceRoot(), entry.route.getTargetRoot())
                : db.update("UPDATE push_route SET enabled=false,archived=true,edit_version=edit_version+1 "
                        + "WHERE caller_id=? AND route_type=? AND edit_version=?", caller, type, version);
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
        Entry(TransferSettings.Route route, int editVersion, boolean archived) {
            this.route = route; this.editVersion = editVersion; this.archived = archived;
        }
    }
}
