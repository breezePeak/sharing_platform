package com.siwei.web;

import java.io.IOException;
import java.util.*;
import javax.servlet.http.HttpServletRequest;
import javax.validation.Valid;
import com.siwei.endpoint.*;
import com.siwei.protocol.RemoteFileClientFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.validation.BindingResult;
import org.springframework.web.bind.WebDataBinder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@Controller
@RequestMapping("/config/endpoints")
public class EndpointController {
    private final EndpointService service;
    private final EndpointProbeRepository probes;
    private final ProbeRunner runner;
    private final ConsoleOperations operations;
    private final int refresh;
    public EndpointController(EndpointService service, EndpointProbeRepository probes, ProbeRunner runner, ConsoleOperations operations,
                              @Value("${platform.console.refresh-millis:2000}") int refresh) {
        this.service = service; this.probes = probes; this.runner = runner; this.operations = operations;
        this.refresh = Math.max(1000, Math.min(refresh, 60000));
    }

    @InitBinder("form")
    void bind(WebDataBinder binder) {
        binder.initDirectFieldAccess();
        binder.setAllowedFields("revision", "name", "protocol", "host", "port", "username", "auth", "password",
                "fingerprint",
                "timeoutSeconds", "concurrency", "passive", "isolatedFtpRoot", "enabled");
    }
    @ModelAttribute("csrfToken")
    Object csrf(HttpServletRequest request) { return request.getSession().getAttribute(EndpointCsrfFilter.TOKEN); }

    @ModelAttribute("operationNonce")
    String nonce() { return UUID.randomUUID().toString(); }

    @GetMapping
    String list(Model model) {
        List<Row> rows = new ArrayList<>();
        for (Endpoint e : service.list()) rows.add(new Row(e, service.current(e.id), probes.findFirstByEndpointIdOrderByStartedAtDesc(e.id).orElse(null)));
        model.addAttribute("rows", rows);
        model.addAttribute("refresh", refresh);
        return "config/endpoints";
    }
    @GetMapping("/{id}/probe-status")
    String probeStatus(@PathVariable String id, Model model) {
        EndpointRevision revision = service.current(id);
        EndpointProbe probe = probes.findFirstByEndpointIdOrderByStartedAtDesc(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        model.addAttribute("result", new ProbeResult(revision, probe));
        return "config/endpoints :: probeResult";
    }
    @GetMapping("/new")
    String create(Model model) { model.addAttribute("form", new EndpointForm()); return "config/endpoint-edit"; }
    @GetMapping("/{id}")
    String edit(@PathVariable String id, Model model) {
        model.addAttribute("form", service.form(id)); model.addAttribute("endpointId", id);
        model.addAttribute("hasCredential", service.current(id).hasSecret());
        return "config/endpoint-edit";
    }
    @PostMapping({"", "/{id}"})
    String save(@PathVariable(required = false) String id, @Valid @ModelAttribute("form") EndpointForm form,
                BindingResult errors, Model model, HttpServletRequest request, javax.servlet.http.HttpServletResponse response) {
        if (request.getParameterMap().containsKey("id") || Arrays.stream(errors.getSuppressedFields())
                .anyMatch(name -> !name.equals("_csrf") && !name.equals("id"))) errors.reject("parameters");
        if (!errors.hasErrors()) {
            try { service.saveConnection(id, form); return "redirect:/config/endpoints"; }
            catch (IllegalArgumentException e) { model.addAttribute("validationMessage", e.getMessage()); }
        }
        form.password = "";
        model.addAttribute("endpointId", id);
        response.setStatus(400);
        return "config/endpoint-edit";
    }

    @PostMapping("/sftp-host-fingerprint")
    @ResponseBody
    Map<String, String> sftpHostFingerprint(@RequestParam String host, @RequestParam int port) {
        if (!host.matches(EndpointForm.HOST_PATTERN) || port < 1 || port > 65535) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        try {
            return Map.of("fingerprint", RemoteFileClientFactory.readSftpHostFingerprint(host, port));
        } catch (IOException failure) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY);
        }
    }
    @PostMapping("/{id}/toggle")
    String toggle(@PathVariable String id, @RequestParam long revision, @RequestParam(required = false) String nonce,
                  HttpServletRequest request) {
        boolean enabled = service.form(id).enabled;
        operations.run((String) request.getAttribute(EndpointCsrfFilter.ACTOR), id, "ENDPOINT_TOGGLE",
                nonce == null ? nonce() : nonce, enabled ? "ENABLED" : "DISABLED", () -> {
                    service.toggle(id, revision);
                    return enabled ? "DISABLED" : "ENABLED";
                });
        return "redirect:/config/endpoints";
    }
    @PostMapping("/{id}/clear-credential")
    String clear(@PathVariable String id, @RequestParam long revision, @RequestParam String confirmation) {
        if (!confirmation.equals("CLEAR")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        service.clearCredential(id, revision); return "redirect:/config/endpoints/" + id;
    }
    @PostMapping("/{id}/probe")
    String probe(@PathVariable String id, @RequestParam long revision, @RequestParam(required = false) String nonce,
                 HttpServletRequest request) {
        String before = probes.findFirstByEndpointIdOrderByStartedAtDesc(id).map(p -> p.status).orElse("UNKNOWN");
        operations.run((String) request.getAttribute(EndpointCsrfFilter.ACTOR), id, "ENDPOINT_PROBE",
                nonce == null ? nonce() : nonce, before, () -> { runner.startConnectivityCheck(id, revision); return "RUNNING"; });
        return "redirect:/config/endpoints";
    }
    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    String invalid(Model model) { model.addAttribute("safeMessage", "连接参数或当前状态不允许此操作，请刷新后检查。"); model.addAttribute("status", 400); return "error"; }

    public static class Row {
        public final String id, name, protocol, host;
        public final int port;
        public final long revision;
        public final boolean enabled;
        public final ProbeResult result;
        Row(Endpoint e, EndpointRevision r, EndpointProbe p) {
            id = e.id; name = r.name; protocol = r.protocol.name(); host = r.host; port = r.port;
            revision = r.revision; enabled = e.enabled; result = p == null ? null : new ProbeResult(r, p);
        }
    }

    public static class ProbeResult {
        private static final Map<String, String> PROBE_STAGES = Map.ofEntries(
                Map.entry("CONNECT_OR_SESSION", "连接或会话"), Map.entry("CONNECT", "建立连接和登录"),
                Map.entry("SESSION", "已连接后的会话"), Map.entry("LIST", "列出源目录"), Map.entry("READ", "读取测试文件"),
                Map.entry("PROBE_DIRECTORY", "检查写入测试目录"), Map.entry("MKDIR", "创建测试目录"),
                Map.entry("WRITE", "写入测试文件"), Map.entry("SIZE_AND_READBACK_SHA256", "校验和回读测试文件"),
                Map.entry("RENAME", "重命名测试文件"), Map.entry("CLEANUP_FILE", "清理测试文件"),
                Map.entry("CLEANUP_DIRECTORY", "清理测试目录"));
        public final EndpointProbe probe;
        public final boolean stale, running, completed;

        ProbeResult(EndpointRevision revision, EndpointProbe probe) {
            this.probe = probe;
            stale = !probe.revisionId.equals(revision.id);
            running = "RUNNING".equals(probe.status);
            completed = "COMPLETED".equals(probe.status);
        }

        public String getStatusLabel() {
            switch (probe.status) {
                case "RUNNING": return "检测中";
                case "COMPLETED": return "连接成功";
                case "FAILED": return "连接失败";
                case "TIMED_OUT": return "连接超时";
                case "INTERRUPTED": return "检测中断";
                case "BUSY": return "检测繁忙";
                default: return probe.status;
            }
        }

        public String getFailureReason() {
            return describeFailureDetails(probe.status, probe.details);
        }

        public static String describeFailureDetails(String status, String details) {
            switch (status) {
                case "FAILED":
                case "COMPLETED":
                    var reasons = (details == null ? "" : details).lines()
                            .map(ProbeResult::describeFailure).filter(Objects::nonNull);
                    return "COMPLETED".equals(status) ? reasons.findFirst().orElse(null)
                            : reasons.reduce((earlier, later) -> later).orElse("连接未能完成，请检查主机、端口、凭据与指纹配置。");
                case "TIMED_OUT": return "连接等待响应超时，请检查网络可达性与超时设置。";
                case "INTERRUPTED": return "检测进程中断，请重新检测。";
                case "BUSY": return "检测线程已满，请稍后重试。";
                default: return null;
            }
        }

        private static String describeFailure(String line) {
            int separator = line.indexOf(": ");
            if (separator < 0) return null;
            String stageCode = line.substring(0, separator);
            String stage = PROBE_STAGES.get(stageCode);
            String reason = line.substring(separator + 2);
            if (stage == null || reason.equals("OK") || reason.startsWith("NOT_TESTED")) return null;
            switch (reason) {
                case "TIMEOUT":
                case "NO_PROGRESS_TIMEOUT": return stageCode.equals("CONNECT_OR_SESSION")
                        ? "连接或会话等待响应超时，诊断未记录具体阶段。" : stage + "时等待服务器响应超时。";
                case "FTP_CONNECT_TIMEOUT": return "连接目标地址或等待 FTP 服务端欢迎响应超时。";
                case "FTPS_TCP_CONNECT_TIMEOUT": return "建立到目标 FTPS 地址和端口的 TCP 连接超时。";
                case "FTP_WELCOME_TIMEOUT": return "TCP 已连接，等待 FTP 服务端欢迎响应超时。";
                case "FTPS_AUTH_TLS_TIMEOUT": return "等待服务器响应 FTPS 的 AUTH TLS 命令超时。";
                case "FTPS_TLS_HANDSHAKE_TIMEOUT": return "服务器已接受 AUTH TLS，但 TLS 握手超时。";
                case "FTPS_DATA_PROTECTION_TIMEOUT": return "登录成功后，协商 FTPS 数据通道加密超时。";
                case "FTP_LOGIN_TIMEOUT": return "等待 FTP 服务端返回登录结果超时。";
                case "FTP_SESSION_SETUP_TIMEOUT": return "登录成功后，设置 FTP 传输模式超时。";
                case "DNS_FAILED": return "无法解析配置的主机名。";
                case "CONNECTION_FAILED": return "无法建立 TCP 连接，请检查目标地址和端口是否提供服务。";
                case "CREDENTIAL_MISSING": return "尚未保存连接的登录凭据。";
                case "PASSWORD_REENTRY_REQUIRED": return "已保存的密码需要重新录入。";
                case "HOST_KEY_REJECTED": return "SFTP 服务端主机密钥与配置的指纹不符。";
                case "AUTHENTICATION_OR_HANDSHAKE_FAILED": return "SFTP 未能完成握手或登录验证。";
                case "FTP_ISOLATED_ACCOUNT_REQUIRED": return "FTP 或 FTPS 需要使用已隔离目录的账号。";
                case "FTPS_AUTH_TLS_REJECTED": return "服务器拒绝 AUTH TLS，无法建立显式 FTPS 连接。";
                case "FTPS_DATA_PROTECTION_REJECTED": return "服务器拒绝加密 FTPS 数据通道。";
                case "FTPS_CERTIFICATE_PIN_REQUIRED": return "缺少有效的 FTPS 服务端证书指纹。";
                case "FTPS_CERTIFICATE_PIN_MISMATCH": return "FTPS 服务端证书与配置的指纹不符。";
                case "FTPS_CERTIFICATE_EXPIRED": return "FTPS 服务端证书已过期。";
                case "FTPS_CERTIFICATE_NOT_YET_VALID": return "FTPS 服务端证书尚未生效。";
                case "SSLHandshakeException":
                case "TLS_HANDSHAKE_FAILED": return "TLS 握手失败，诊断未记录更具体的原因。";
                case "LINK_OR_SPECIAL_FILE": return stage + "失败，路径包含链接或特殊文件。";
                case "SIZE_MISMATCH": return stage + "失败，文件大小与预期不一致。";
                case "CONTENT_MISMATCH": return stage + "失败，回读内容与写入内容不一致。";
                default:
                    if (reason.matches("AUTHENTICATION_FTP_[0-9]{3}"))
                        return "服务器拒绝登录（FTP " + reason.substring(reason.length() - 3) + "）。";
                    if (reason.matches("[A-Z_]+_FTP_[0-9]{3}"))
                        return stage + "失败，服务器返回 FTP " + reason.substring(reason.length() - 3) + "。";
                    return stage + "失败，详情见诊断日志。";
            }
        }

        public String metric(boolean passed, String stage) {
            if (passed) return "通过";
            String prefix = stage + ": ";
            return probe.details.lines().anyMatch(line -> line.startsWith(prefix) && !line.startsWith(prefix + "NOT_TESTED"))
                    ? "未通过" : "未检测";
        }
    }
}
