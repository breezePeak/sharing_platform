package com.siwei.web;

import com.siwei.endpoint.EndpointService;
import com.siwei.endpoint.EndpointSettings;
import com.siwei.transfer.PushCallbackService;
import com.siwei.transfer.PushRouteService;
import com.siwei.transfer.TransferSettings;
import java.util.TreeMap;
import java.util.stream.Collectors;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@Controller
@RequestMapping("/config")
public class TransferConfigController {
    private final EndpointService endpoints;
    private final EndpointSettings local;
    private final TransferSettings transfers;
    private final PushRouteService routes;
    private final PushCallbackService callbacks;

    public TransferConfigController(EndpointService endpoints, EndpointSettings local, TransferSettings transfers, PushRouteService routes,
                                    PushCallbackService callbacks) {
        this.endpoints = endpoints; this.local = local; this.transfers = transfers; this.routes = routes; this.callbacks = callbacks;
    }

    @ModelAttribute("csrfToken")
    Object csrf(HttpServletRequest request) { return request.getSession().getAttribute(EndpointCsrfFilter.TOKEN); }

    @GetMapping("/pull/directories/{id}")
    String directories(@PathVariable String id, Model model) {
        var form = endpoints.form(id);
        model.addAttribute("remoteRoot", form.readRoot);
        model.addAttribute("localRoot", form.localTargetRef);
        model.addAttribute("probePath", form.readTestFile);
        model.addAttribute("revision", form.revision);
        return directoryForm(id, form.name, model);
    }

    @PostMapping("/pull/directories/{id}")
    String saveDirectories(@PathVariable String id, @RequestParam long revision,
                           @RequestParam String remoteRoot, @RequestParam(defaultValue = "") String localRoot,
                           @RequestParam(defaultValue = "") String probePath, Model model, HttpServletResponse response) {
        if (remoteRoot.length() > 1000 || localRoot.length() > 100 || probePath.length() > 500)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        try {
            endpoints.savePullDirectories(id, revision, remoteRoot.trim(), localRoot.trim(), probePath.trim());
            return "redirect:/config/routes#pull-config";
        } catch (IllegalArgumentException error) {
            response.setStatus(400);
            model.addAttribute("validationMessage", error.getMessage());
            model.addAttribute("remoteRoot", remoteRoot);
            model.addAttribute("localRoot", localRoot);
            model.addAttribute("probePath", probePath);
            model.addAttribute("revision", revision);
            return directoryForm(id, endpoints.current(id).name, model);
        }
    }

    private String directoryForm(String id, String name, Model model) {
        model.addAttribute("endpointId", id);
        model.addAttribute("endpointName", name);
        model.addAttribute("localRoots", new TreeMap<>(local.getLocalRoots()));
        return "config/transfer-directories";
    }

    @GetMapping("/push/callbacks/edit")
    String editCallbacks(@RequestParam String caller, @RequestParam(defaultValue = "false") boolean jsonOnly, Model model) {
        model.addAllAttributes(callbacks.form(caller));
        model.addAttribute("jsonOnly", jsonOnly);
        return "config/push-callback-edit";
    }

    @GetMapping("/routes/center/edit")
    String editCenter(@RequestParam(required = false) String caller, Model model) {
        var candidates = callbacks.centerCandidates();
        if (caller == null) caller = callbacks.centerCaller();
        if (caller == null && candidates.size() == 1) caller = candidates.get(0);
        if (caller != null && candidates.contains(caller)) model.addAllAttributes(callbacks.centerForm(caller));
        model.addAttribute("center", true);
        model.addAttribute("centerCandidates", candidates);
        return "config/push-callback-edit";
    }

    @PostMapping("/routes/center")
    String saveCenter(@RequestParam String caller, @RequestParam int callbackVersion,
                      @RequestParam(defaultValue = "") String feedbackPath, @RequestParam(defaultValue = "") String completionPath,
                      Model model, HttpServletResponse response) {
        try {
            callbacks.saveCenter(caller, callbackVersion, feedbackPath.trim(), completionPath.trim());
            return "redirect:/config/routes#callbacks";
        } catch (ResponseStatusException error) {
            response.setStatus(error.getRawStatusCode());
            model.addAttribute("validationMessage", "请核对已登记的中心主机、回调地址和配置版本。");
            return editCenter(caller, model);
        }
    }

    @PostMapping("/push/callbacks")
    String saveCallbacks(@RequestParam String caller, @RequestParam int callbackVersion,
                         @RequestParam(defaultValue = "") String notifyPath,
                         @RequestParam(defaultValue = "") String feedbackPath,
                         @RequestParam(defaultValue = "") String completionPath,
                         @RequestParam(defaultValue = "false") boolean jsonOnly, Model model, HttpServletResponse response) {
        try {
            if (jsonOnly) callbacks.saveJson(caller, callbackVersion, notifyPath.trim());
            else callbacks.save(caller, callbackVersion, notifyPath.trim(), feedbackPath.trim(), completionPath.trim());
            return "redirect:/config/routes#callbacks";
        } catch (ResponseStatusException error) {
            if (error.getStatus() == HttpStatus.NOT_FOUND) throw error;
            response.setStatus(error.getRawStatusCode());
            model.addAllAttributes(callbacks.form(caller));
            model.addAttribute("validationMessage", error.getStatus() == HttpStatus.CONFLICT
                    ? "回调配置已更新，请刷新后再保存。" : "请填写完整的 HTTP 或 HTTPS 回调地址，使用已登记的协议、主机和端口。");
            model.addAttribute("notifyAddress", notifyPath);
            model.addAttribute("feedbackAddress", feedbackPath);
            model.addAttribute("completionAddress", completionPath);
            model.addAttribute("callbackVersion", callbackVersion);
            model.addAttribute("jsonOnly", jsonOnly);
            return "config/push-callback-edit";
        }
    }

    @GetMapping("/push/routes/new")
    String newRoute(Model model) {
        model.addAttribute("enabled", true);
        return routeForm(model, false);
    }

    @GetMapping("/push/routes/edit")
    String editRoute(@RequestParam String caller, @RequestParam String type, Model model) {
        var current = routes.entry(caller, type);
        if (current.route == null || current.archived) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        String writeRoot = current.route.getEndpointId() == null ? null : endpoints.current(current.route.getEndpointId()).writeRoot;
        routeValues(model, caller, type, current.route.getEndpointId(), current.route.getSourceRoot(),
                PushRouteService.displayDestination(writeRoot, current.route.getTargetRoot()), current.route.isEnabled(), current.editVersion);
        return routeForm(model, true);
    }

    @PostMapping("/push/routes/archive")
    String archiveRoute(@RequestParam String caller, @RequestParam String type, @RequestParam int editVersion) {
        routes.archive(caller, type, editVersion);
        return "redirect:/config/routes#push-config";
    }

    @PostMapping("/push/routes")
    String saveRoute(@RequestParam String caller, @RequestParam String type, @RequestParam String endpointId,
                     @RequestParam String sourceRoot, @RequestParam String targetRoot,
                     @RequestParam(defaultValue = "false") boolean enabled, @RequestParam(defaultValue = "false") boolean editing,
                     @RequestParam(defaultValue = "0") int editVersion, Model model, HttpServletResponse response) {
        try {
            routes.save(caller, type.trim(), endpointId, sourceRoot, targetRoot.trim(), enabled, editing, editVersion);
            return "redirect:/config/routes#push-config";
        } catch (ResponseStatusException error) {
            response.setStatus(error.getRawStatusCode());
            String message;
            switch (error.getReason() == null ? "" : error.getReason()) {
                case "STALE_PUSH_ROUTE": message = "路由已存在或已更新，请刷新配置后再保存。"; break;
                case "ENDPOINT_FORBIDDEN": message = "所选调用方未获该连接授权。"; break;
                case "INVALID_PUSH_ROUTE_PATH": message = "请选择可用的本地源目录，并填写以 / 开头的 FTP 目标目录。"; break;
                default: message = "请检查任务单 type、连接和目录。";
            }
            model.addAttribute("validationMessage", message);
            routeValues(model, caller, type, endpointId, sourceRoot, targetRoot, enabled, editVersion);
            return routeForm(model, editing);
        }
    }

    private String routeForm(Model model, boolean editing) {
        model.addAttribute("editing", editing);
        model.addAttribute("callers", new TreeMap<>(transfers.getCallers()));
        model.addAttribute("endpoints", endpoints.list().stream().map(endpoint -> endpoints.current(endpoint.id)).collect(Collectors.toList()));
        model.addAttribute("localRoots", new TreeMap<>(local.getLocalRoots()));
        return "config/push-route-edit";
    }

    private void routeValues(Model model, String caller, String type, String endpointId, String sourceRoot, String targetRoot,
                             boolean enabled, int editVersion) {
        model.addAttribute("caller", caller);
        model.addAttribute("routeType", type);
        model.addAttribute("endpointId", endpointId);
        model.addAttribute("sourceRoot", sourceRoot);
        model.addAttribute("targetRoot", targetRoot);
        model.addAttribute("enabled", enabled);
        model.addAttribute("editVersion", editVersion);
    }
}
