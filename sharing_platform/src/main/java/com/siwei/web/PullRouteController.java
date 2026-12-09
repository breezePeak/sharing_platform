package com.siwei.web;

import com.siwei.endpoint.EndpointService;
import com.siwei.transfer.PullListenerService;
import com.siwei.transfer.PullSettings;
import com.siwei.transfer.RouteProbeService;
import java.io.IOException;
import java.util.Map;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Controller;
import org.springframework.http.ResponseEntity;
import org.springframework.ui.Model;
import org.springframework.validation.BindingResult;
import org.springframework.web.bind.WebDataBinder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@Controller
@RequestMapping("/config/routes/pull")
public class PullRouteController {
    private static final String LIST = "redirect:/config/routes#pull-config";
    private final PullListenerService listeners;
    private final EndpointService endpoints;
    private final RouteProbeService routeProbes;

    public PullRouteController(PullListenerService listeners, EndpointService endpoints, RouteProbeService routeProbes) {
        this.listeners = listeners;
        this.endpoints = endpoints;
        this.routeProbes = routeProbes;
    }

    @InitBinder("source")
    void bind(WebDataBinder binder) {
        binder.setAllowedFields("endpointId", "sourcePath", "localRoot", "taskType", "accessBase", "unitType", "validation",
                "filePattern", "scanDepth", "stableObservations", "observationSeconds",
                "minimumObservationSeconds");
        binder.registerCustomEditor(String.class, new org.springframework.beans.propertyeditors.StringTrimmerEditor(true));
    }

    @ModelAttribute("csrfToken")
    Object csrf(HttpServletRequest request) { return request.getSession().getAttribute(EndpointCsrfFilter.TOKEN); }

    @GetMapping({"/new", "/{id}/edit"})
    String edit(@PathVariable(required = false) String id, @RequestParam(required = false) String legacySource, Model model) {
        var row = listeners.routeForm(id, legacySource);
        var source = (PullSettings.Source) row.get("definition");
        model.addAttribute("source", source);
        return form(model, id, legacySource, (String) row.get("name"), ((Number) row.get("period_seconds")).intValue(),
                (String) row.get("initial_mode"), Boolean.TRUE.equals(row.get("enabled")), ((Number) row.get("edit_version")).intValue(),
                row.get("initialized_at") != null);
    }

    @PostMapping({"", "/{id}"})
    String save(@PathVariable(required = false) String id, @RequestParam(required = false) String legacySource,
                @RequestParam(defaultValue = "0") int editVersion, @RequestParam String name, @RequestParam(defaultValue = "30") int period,
                @RequestParam(defaultValue = "BASELINE_ONLY") String mode, @RequestParam(defaultValue = "false") boolean enabled,
                @ModelAttribute("source") PullSettings.Source source, BindingResult errors, Model model,
                HttpServletRequest request, HttpServletResponse response) {
        if (errors.hasErrors()) {
            response.setStatus(400);
            model.addAttribute("validationMessage", "请检查监听周期和校验参数。");
        } else try {
            listeners.savePullRoute(id, legacySource, editVersion, name, period, mode, enabled, source);
            return LIST;
        } catch (ResponseStatusException error) {
            response.setStatus(error.getRawStatusCode());
            model.addAttribute("validationMessage", message(error.getReason()));
        } catch (IllegalArgumentException error) {
            response.setStatus(400);
            model.addAttribute("validationMessage", "请输入 FTP 绝对目录，并选择可用的本地落地目录。");
        }
        return form(model, id, legacySource, name, period, mode, enabled, editVersion, false);
    }

    @PostMapping("/{id}/archive")
    String archive(@PathVariable String id, @RequestParam int editVersion) {
        listeners.archiveListener(id, editVersion);
        return LIST;
    }

    @PostMapping("/test")
    @ResponseBody
    ResponseEntity<Map<String, Object>> testPullRoute(@RequestParam(required = false) String routeId,
                                                      @RequestParam(required = false) String endpointId,
                                                      @RequestParam(required = false) String sourcePath,
                                                      @RequestParam(required = false) String localRoot) {
        return ResponseEntity.ok(routeProbes.testPull(routeId, endpointId, sourcePath, localRoot));
    }

    @PostMapping("/directories")
    @ResponseBody
    ResponseEntity<Map<String, Object>> directories(@RequestParam String endpointId, @RequestParam(required = false) String path) {
        try {
            return ResponseEntity.ok(endpoints.routeDirectories(endpointId, path, false));
        } catch (IllegalArgumentException error) {
            return ResponseEntity.badRequest().body(Map.of("message", "请检查来源连接和目录范围。"));
        } catch (IOException error) {
            return ResponseEntity.status(502).body(Map.of("message", "无法读取目录，请检查连接、目录是否存在以及读取权限。"));
        }
    }

    @PostMapping("/source/archive")
    String archiveSource(@RequestParam String sourceId, @RequestParam int editVersion) {
        listeners.archiveSource(sourceId, editVersion);
        return LIST;
    }

    private String form(Model model, String id, String legacySource, String name, int period, String mode, boolean enabled, int version,
                        boolean initialized) {
        model.addAttribute("routeId", id); model.addAttribute("legacySource", legacySource);
        model.addAttribute("routeName", name); model.addAttribute("period", period); model.addAttribute("mode", mode);
        model.addAttribute("enabled", enabled); model.addAttribute("editVersion", version);
        model.addAttribute("initialized", initialized);
        model.addAttribute("endpoints", listeners.routeEndpoints());
        return "config/pull-route-edit";
    }

    private static String message(String reason) {
        switch (reason == null ? "" : reason) {
            case "PULL_CENTER_NOT_CONFIGURED": return "请先在路由配置顶部补齐中心平台的预检和完成回调。";
            case "LISTENER_SCOPE_MISMATCH": return "FTP 监听目录须在连接的读取根范围内。";
            case "OVERLAPPING_VERSION_RULES": return "监听范围重叠且校验规则不兼容，请调整监听目录或规则。";
            case "STALE_LISTENER":
            case "STALE_SOURCE": return "配置已更新，请刷新后重试。";
            case "LISTENER_IDENTITY_FIXED": return "现有规则保留原连接，首次扫描完成后保留已执行的策略。";
            default: return "请检查连接、FTP 目录、本地落地目录、交付地址和校验规则。";
        }
    }
}
