package com.siwei.web;

import java.util.*;
import javax.servlet.http.HttpServletRequest;
import javax.validation.Valid;
import com.siwei.endpoint.*;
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
                nonce == null ? nonce() : nonce, before, () -> { runner.start(id, revision); return "RUNNING"; });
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
                case "COMPLETED": return "检测完成";
                case "FAILED": return "检测失败";
                case "TIMED_OUT": return "检测超时";
                case "INTERRUPTED": return "检测中断";
                case "BUSY": return "检测繁忙";
                default: return probe.status;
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
