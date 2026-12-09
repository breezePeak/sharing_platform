package com.siwei.transfer;

import com.siwei.endpoint.Endpoint;
import com.siwei.endpoint.EndpointRepository;
import com.siwei.endpoint.EndpointRevision;
import com.siwei.endpoint.EndpointService;
import com.siwei.endpoint.ProbeRunner;
import com.siwei.protocol.ControlledPaths;
import com.siwei.protocol.RemoteFileClient;
import com.siwei.protocol.RemoteFileClientFactory;
import com.siwei.web.ConsoleFormat;
import com.siwei.web.EndpointController;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import org.springframework.stereotype.Service;

/** 执行推送路由与拉取配置的连通性、本地目录及远端读写/列目录实时测试。 */
@Service
public class RouteProbeService {
    private final EndpointRepository endpoints;
    private final EndpointService endpointService;
    private final PushRouteService pushRoutes;
    private final PullListenerService pullListeners;
    private final RemoteFileClientFactory clients;

    public RouteProbeService(EndpointRepository endpoints, EndpointService endpointService,
                             PushRouteService pushRoutes, PullListenerService pullListeners,
                             RemoteFileClientFactory clients) {
        this.endpoints = endpoints;
        this.endpointService = endpointService;
        this.pushRoutes = pushRoutes;
        this.pullListeners = pullListeners;
        this.clients = clients;
    }

    public Map<String, Object> testPush(String type, String endpointId, String sourceRoot, String targetRoot) {
        if (type != null && !type.isBlank()) {
            var entry = pushRoutes.entry(type.trim());
            if (entry.route == null || entry.archived) {
                return failure("未找到该推送路由，请刷新后重试。");
            }
            endpointId = entry.route.getEndpointId();
            sourceRoot = entry.route.getSourceRoot();
            targetRoot = entry.route.getTargetRoot();
        }
        List<Map<String, Object>> checks = new ArrayList<>();
        checkLocalDirectory(checks, "本地源目录", sourceRoot, false);

        EndpointRevision revision = loadEnabledRevision(endpointId, checks);
        if (revision == null) return response(checks, null);

        EndpointRevision scoped;
        String probeRoot;
        try {
            String destination = PushRouteService.destination(revision.writeRoot, targetRoot);
            scoped = revision.forPushRoute(destination);
            probeRoot = scoped.pushProbeRoot();
        } catch (IllegalArgumentException error) {
            checks.add(check("远程目标目录", false, "远程目标目录格式无效（须以 / 开头，且不能包含 ..）。"));
            return response(checks, null);
        }

        String capacityText = null;
        try (RemoteFileClient client = clients.connect(scoped)) {
            checks.add(check("远端连接与认证", true, scoped.name + "（" + scoped.protocol + "）"));
            if (!checkRemoteDirectory(client, probeRoot)) {
                checks.add(check("远程目标目录", false, probeRoot + " 不是有效目录。"));
                return response(checks, null);
            }
            checks.add(check("远程目标目录", true, probeRoot));

            Map<String, String> stageErrors = new LinkedHashMap<>();
            Set<String> residuals = new LinkedHashSet<>();
            ProbeRunner.WriteProbeOutcome outcome = ProbeRunner.probeWriteBase(client, probeRoot, residuals, (stage, action) -> {
                try {
                    action.run();
                    return true;
                } catch (IOException | IllegalArgumentException e) {
                    stageErrors.put(stage, describeStageError(stage, ProbeRunner.reason(e)));
                    return false;
                }
            }, () -> {});

            if (stageErrors.containsKey("MKDIR")) {
                checks.add(check("写入文件", false, stageErrors.get("MKDIR")));
            } else {
                checks.add(check("写入文件", outcome.canWrite,
                        outcome.canWrite ? "临时探测文件写入成功" : stageErrors.getOrDefault("WRITE", "写入测试失败")));
                if (outcome.canWrite) {
                    checks.add(check("完整性回读", outcome.verified,
                            outcome.verified ? "文件大小与 SHA-256 校验一致" : stageErrors.getOrDefault("SIZE_AND_READBACK_SHA256", "完整性回读校验失败")));
                    boolean cleanupClean = residuals.isEmpty() && !stageErrors.containsKey("CLEANUP_FILE") && !stageErrors.containsKey("CLEANUP_DIRECTORY");
                    boolean renameAndClean = outcome.canRename && cleanupClean;
                    String detail = !outcome.canRename
                            ? stageErrors.getOrDefault("RENAME", "重命名测试失败")
                            : (cleanupClean ? "重命名及临时目录清理完成" : "重命名成功，但清理临时路径失败：" + String.join(", ", residuals));
                    checks.add(check("重命名与清理", renameAndClean, detail));
                }
            }
            capacityText = ConsoleFormat.INSTANCE.capacity(client.capacity());
        } catch (IOException | RuntimeException e) {
            String message = describeStageError("CONNECT", ProbeRunner.reason(e));
            if (checks.stream().noneMatch(c -> "远端连接与认证".equals(c.get("name")))) {
                checks.add(check("远端连接与认证", false, message));
            } else {
                checks.add(check("远程目标目录", false, describeStageError("PROBE_DIRECTORY", ProbeRunner.reason(e))));
            }
        }
        return response(checks, capacityText);
    }

    public Map<String, Object> testPull(String listenerId, String endpointId, String sourcePath, String localRoot) {
        if (listenerId != null && !listenerId.isBlank()) {
            var form = pullListeners.routeForm(listenerId.trim(), null);
            var source = (PullSettings.Source) form.get("definition");
            if (source == null) return failure("未找到该拉取配置，请刷新后重试。");
            endpointId = source.getEndpointId();
            sourcePath = source.getSourcePath();
            localRoot = source.getLocalRoot();
        }
        List<Map<String, Object>> checks = new ArrayList<>();
        checkLocalDirectory(checks, "本地落地目录", localRoot, true);

        EndpointRevision revision = loadEnabledRevision(endpointId, checks);
        if (revision == null) return response(checks, null);

        String remoteRoot;
        EndpointRevision scoped;
        try {
            remoteRoot = revision.readRoot == null
                    ? ControlledPaths.remoteRoot(sourcePath)
                    : PullSettings.resolveScope(revision.readRoot, sourcePath);
            if (remoteRoot == null) throw new IllegalArgumentException();
            scoped = revision.forPullRoute(remoteRoot);
        } catch (IllegalArgumentException error) {
            checks.add(check("远端监听目录", false, "远端监听目录格式无效（须以 / 开头且不能包含 ..）。"));
            return response(checks, null);
        }

        try (RemoteFileClient client = clients.connect(scoped)) {
            checks.add(check("远端连接与认证", true, scoped.name + "（" + scoped.protocol + "）"));
            if (!checkRemoteDirectory(client, remoteRoot)) {
                checks.add(check("远端监听目录", false, remoteRoot + " 不是有效目录。"));
            } else {
                List<RemoteFileClient.Entry> entries = client.list(remoteRoot);
                checks.add(check("远端监听目录", true, remoteRoot + "（可正常读取，当前含 " + entries.size() + " 项）"));
            }
        } catch (IOException | RuntimeException e) {
            String reason = ProbeRunner.reason(e);
            if (checks.stream().noneMatch(c -> "远端连接与认证".equals(c.get("name")))) {
                checks.add(check("远端连接与认证", false, describeStageError("CONNECT", reason)));
            } else {
                checks.add(check("远端监听目录", false, describeStageError("LIST", reason)));
            }
        }
        return response(checks, null);
    }

    private EndpointRevision loadEnabledRevision(String endpointId, List<Map<String, Object>> checks) {
        if (endpointId == null || endpointId.isBlank()) {
            checks.add(check("远端连接与认证", false, "请先选择连接。"));
            return null;
        }
        Optional<Endpoint> found = endpoints.findById(endpointId.trim());
        if (found.isEmpty()) {
            checks.add(check("远端连接与认证", false, "所选连接不存在。"));
            return null;
        }
        if (!found.get().enabled) {
            checks.add(check("远端连接与认证", false, "所选连接已停用，请先在连接管理中启用。"));
            return null;
        }
        return endpointService.current(found.get().id);
    }

    private static void checkLocalDirectory(List<Map<String, Object>> checks, String label, String path, boolean writable) {
        if (path == null || path.isBlank()) {
            checks.add(check(label, false, "未填写目录路径。"));
            return;
        }
        try {
            Path resolved = ControlledPaths.routeDirectory(path.trim(), writable);
            checks.add(check(label, true, resolved + (writable ? "（存在且可写）" : "（存在且可读）")));
        } catch (IOException | IllegalArgumentException error) {
            checks.add(check(label, false, writable ? "目录不存在、不是目录或不可写。" : "目录不存在、不是目录或不可读。"));
        }
    }

    private static boolean checkRemoteDirectory(RemoteFileClient client, String remoteDir) throws IOException {
        if ("/".equals(remoteDir)) {
            client.list(remoteDir);
            return true;
        }
        return client.lstat(remoteDir).directory;
    }

    private static String describeStageError(String stage, String code) {
        if ("SFTP_STATUS_2".equals(code)) return "目标目录或路径不存在。";
        if ("SFTP_STATUS_3".equals(code)) return "远端权限不足，被服务器拒绝访问。";
        if ("NOT_DIRECTORY".equals(code)) return "目标路径存在但不是目录。";
        String mapped = EndpointController.ProbeResult.describeFailureDetails("FAILED", stage + ": " + code);
        return mapped != null ? mapped : "操作失败（" + code + "）。";
    }

    private static Map<String, Object> check(String name, boolean passed, String detail) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("name", name);
        item.put("passed", passed);
        item.put("detail", detail);
        return item;
    }

    private static Map<String, Object> failure(String summary) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", false);
        result.put("summary", summary);
        result.put("checks", List.of());
        return result;
    }

    private static Map<String, Object> response(List<Map<String, Object>> checks, String capacity) {
        boolean ok = !checks.isEmpty() && checks.stream().allMatch(c -> Boolean.TRUE.equals(c.get("passed")));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", ok);
        result.put("summary", ok ? "测试全部通过" : "测试未完全通过，请核对失败项");
        if (capacity != null) result.put("capacity", capacity);
        result.put("checks", checks);
        return result;
    }
}
