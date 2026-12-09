package com.siwei.web;

import com.siwei.transfer.ConsoleQueryService;
import com.siwei.transfer.PullListenerService;
import javax.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;

@Controller
@RequestMapping("/config/listeners")
public class PullListenerController {
    private static final String DEFAULT_PERIOD_SECONDS = "30";
    private final PullListenerService listeners;
    private final ConsoleOperations operations;

    public PullListenerController(PullListenerService listeners, ConsoleOperations operations) {
        this.listeners = listeners; this.operations = operations;
    }

    @ModelAttribute("csrfToken")
    Object csrf(HttpServletRequest request) { return request.getSession().getAttribute(EndpointCsrfFilter.TOKEN); }

    @ModelAttribute("operationNonce")
    String nonce() { return java.util.UUID.randomUUID().toString(); }

    @GetMapping
    String list() {
        return "redirect:/config/routes#pull-config";
    }

    @GetMapping({"/new", "/{id}"})
    String form(@PathVariable(required = false) String id, @RequestParam(required = false) String sourceId,
                Model model) {
        model.addAttribute("listener", id == null ? null : listeners.form(id));
        var sources = listeners.sourceDetails();
        model.addAttribute("sourceDetails", sources);
        model.addAttribute("defaultPeriod", DEFAULT_PERIOD_SECONDS);
        if (id == null && sourceId != null) for (var source : sources) {
            if (!sourceId.equals(source.get("id"))) continue;
            model.addAttribute("selectedSource", sourceId);
            model.addAttribute("selectedPath", source.get("sourcePath"));
            break;
        }
        return "config/listener-edit";
    }

    @PostMapping({"", "/{id}"})
    String save(@PathVariable(required = false) String id, @RequestParam(defaultValue = "0") int editVersion,
                @RequestParam String name, @RequestParam String sourceId, @RequestParam String sourcePath,
                @RequestParam(defaultValue = DEFAULT_PERIOD_SECONDS) int period, @RequestParam String mode,
                @RequestParam(defaultValue = "false") boolean inherit) {
        listeners.save(id, editVersion, name, sourceId, sourcePath, period, mode, inherit);
        return "redirect:/config/routes#pull-config";
    }

    @PostMapping("/{id}/toggle")
    String toggle(@PathVariable String id, @RequestParam int editVersion, @RequestParam(required = false) String nonce,
                  HttpServletRequest request) {
        boolean enabled = Boolean.TRUE.equals(listeners.form(id).get("enabled"));
        operations.run((String) request.getAttribute(EndpointCsrfFilter.ACTOR), id, "LISTENER_TOGGLE",
                nonce == null ? nonce() : nonce, enabled ? "ENABLED" : "DISABLED", () -> {
                    listeners.toggle(id, editVersion);
                    return enabled ? "DISABLED" : "ENABLED";
                });
        return "redirect:/config/routes#pull-config";
    }

    @PostMapping("/{id}/run")
    String run(@PathVariable String id, @RequestParam(required = false) String nonce, HttpServletRequest request) {
        boolean pending = Boolean.TRUE.equals(listeners.form(id).get("manual_pending"));
        operations.run((String) request.getAttribute(EndpointCsrfFilter.ACTOR), id, "LISTENER_RUN",
                nonce == null ? nonce() : nonce, pending ? "MANUAL_QUEUED" : "IDLE", () -> {
                    listeners.manual(id);
                    return Boolean.TRUE.equals(listeners.form(id).get("manual_pending")) ? "MANUAL_QUEUED" : "MANUAL_COALESCED";
                });
        return "redirect:/config/listeners/" + id + "/runs";
    }

    @GetMapping("/{id}/runs")
    String history(@PathVariable String id, Model model) {
        model.addAttribute("listener", listeners.form(id));
        model.addAttribute("runs", listeners.history(id));
        model.addAttribute("tasks", listeners.apiTasks(id));
        return "config/listener-runs";
    }

    @GetMapping("/{id}/runs/{runId}/tasks")
    String runTasks(@PathVariable String id, @PathVariable String runId,
                    @RequestParam(defaultValue = "false") boolean all, Model model) {
        if (!all) {
            var run = listeners.discoveryRun(id, runId);
            if (run.get("task_id") != null) return "redirect:/tasks/" + run.get("task_id");
            if (((Number) run.get("discovered_file_count")).intValue() > 0)
                return "redirect:/config/listeners/" + id + "/runs/" + runId + "/discoveries?page=0";
        }
        model.addAttribute("listener", listeners.form(id));
        model.addAttribute("tasks", listeners.runTasks(id, runId));
        return "config/listener-runs";
    }

    @GetMapping("/{id}/runs/{runId}/discoveries")
    String discoveries(@PathVariable String id, @PathVariable String runId,
                       @RequestParam(required = false) Integer page, Model model) {
        var run = listeners.discoveryRun(id, runId);
        if (page == null && run.get("task_id") != null) return "redirect:/tasks/" + run.get("task_id");
        int index = page == null ? 0 : page;
        if (index < 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_PAGE");
        int size = ConsoleQueryService.PAGE_SIZE;
        var files = listeners.discoveredFiles(runId, size + 1, (long) index * size);
        model.addAttribute("listener", listeners.form(id));
        model.addAttribute("discoveryRun", run);
        model.addAttribute("discoveries", files.subList(0, Math.min(size, files.size())));
        model.addAttribute("page", index);
        model.addAttribute("hasNext", files.size() > size);
        return "config/listener-runs";
    }

    @ExceptionHandler(ResponseStatusException.class)
    ModelAndView invalid(ResponseStatusException error) {
        String message;
        switch (error.getReason() == null ? "" : error.getReason()) {
            case "OVERLAPPING_VERSION_RULES":
                message = "扫描范围和交付范围重叠，但单元边界或版本依据不同。请选择互不重叠的目录，或统一来源规则。";
                break;
            case "CONFIRM_SCOPE_CHANGE":
                message = "来源或范围已变化。请返回编辑页，确认保留历史并按新范围扫描后重新保存。";
                break;
            case "STALE_LISTENER":
                message = "监听配置已更新。请刷新页面后重试。";
                break;
            case "ENDPOINT_DISABLED":
                message = "连接已停用。启用连接后才可执行扫描。";
                break;
            case "ENGINE_NOT_READY":
                message = "当前部署已关闭新拉取任务受理。";
                break;
            case "PULL_CENTER_NOT_CONFIGURED":
                message = "请先在路由配置顶部补齐中心平台的预检和完成回调。";
                break;
            case "ROOT_REQUIRES_DIRECTORY_SCAN":
                message = "扫描连接读取根时，请将来源的扫描深度设为 1 到 8 层，或选择包含子目录。";
                break;
            default:
                message = "监听或来源配置无效。请检查来源、目录、扫描周期与初始化方式。";
        }
        ModelAndView view = new ModelAndView("error");
        view.setStatus(error.getStatus());
        view.addObject("status", error.getRawStatusCode());
        view.addObject("safeMessage", message);
        view.addObject("ui", ConsoleFormat.INSTANCE);
        return view;
    }
}
