package com.siwei.web;

import com.siwei.transfer.ConsoleQueryService;
import com.siwei.transfer.TaskStatistics;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import javax.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@Controller
public class PageController {
    private static final Set<String> STATES = Set.of("QUEUED", "RUNNING", "WAITING_FEEDBACK", "RECONCILING", "WAITING_SOURCE",
            "WAITING_ACCEPTANCE", "SUCCEEDED", "FAILED", "REJECTED", "NO_NEW_DATA");
    private final ConsoleQueryService console;
    private final ConsoleOperations operations;
    private final int refresh;

    public PageController(ConsoleQueryService console, ConsoleOperations operations,
                          @Value("${platform.console.refresh-millis:2000}") int refresh) {
        this.console = console; this.operations = operations;
        this.refresh = Math.max(1000, Math.min(refresh, 60000));
    }

    @ModelAttribute("csrfToken")
    Object csrf(HttpServletRequest request) {
        var session = request.getSession(false);
        return session == null ? null : session.getAttribute(EndpointCsrfFilter.TOKEN);
    }

    @ModelAttribute("operationNonce")
    String nonce() { return UUID.randomUUID().toString(); }

    @GetMapping("/")
    public String home() {
        return "redirect:/services";
    }

    @GetMapping("/services")
    public String services(@RequestParam(defaultValue = "0") int taskPage,
                           @RequestParam(defaultValue = "0") int discoveryPage, Model model) {
        addActivity(taskPage, discoveryPage, model);
        List<Map<String, Object>> services = console.services();
        if (services == null) services = List.of();
        Map<String, Object> taskSummary = console.taskSummary();
        if (taskSummary == null) taskSummary = Map.of();
        int enabledEndpoints = 0, healthyEndpoints = 0, warnEndpoints = 0, totalListeners = 0, enabledListeners = 0;
        for (var s : services) {
            boolean enabled = Boolean.TRUE.equals(s.get("enabled"));
            if (enabled) enabledEndpoints++;
            Object probeStatus = s.get("probe_status");
            boolean stale = Boolean.TRUE.equals(s.get("stale"));
            if ("COMPLETED".equals(probeStatus) && !stale) healthyEndpoints++;
            else if (enabled) warnEndpoints++;
            Object ls = s.get("listeners");
            if (ls instanceof List<?>) {
                for (Object item : (List<?>) ls) {
                    totalListeners++;
                    if (item instanceof Map<?, ?> && Boolean.TRUE.equals(((Map<?, ?>) item).get("enabled"))) enabledListeners++;
                }
            }
        }
        Map<String, Object> stats = new java.util.LinkedHashMap<>();
        stats.put("totalEndpoints", services.size());
        stats.put("enabledEndpoints", enabledEndpoints);
        stats.put("healthyEndpoints", healthyEndpoints);
        stats.put("warnEndpoints", warnEndpoints);
        stats.put("totalListeners", totalListeners);
        stats.put("enabledListeners", enabledListeners);
        stats.put("activeTasks", taskSummary.getOrDefault("active", 0L));
        stats.put("attentionTasks", taskSummary.getOrDefault("attention", 0L));
        stats.put("failedTasks", taskSummary.getOrDefault("failed", 0L));
        stats.put("pendingNotices", taskSummary.getOrDefault("pending_notices", 0L));
        model.addAttribute("services", services);
        model.addAttribute("stats", stats);
        return "services";
    }

    @GetMapping("/services/activity")
    String activity(@RequestParam(defaultValue = "0") int taskPage,
                    @RequestParam(defaultValue = "0") int discoveryPage, Model model) {
        addActivity(taskPage, discoveryPage, model);
        return "service-activity :: lists";
    }

    private void addActivity(int taskPage, int discoveryPage, Model model) {
        if (taskPage < 0 || discoveryPage < 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_PAGE");
        model.addAllAttributes(console.activity(taskPage, discoveryPage));
        model.addAttribute("taskPage", taskPage);
        model.addAttribute("discoveryPage", discoveryPage);
        model.addAttribute("refresh", refresh);
    }

    @GetMapping("/config")
    public String config() {
        return "redirect:/config/endpoints";
    }

    @GetMapping("/config/routes")
    String routes(Model model) {
        model.addAllAttributes(console.configuration());
        return "config/routes";
    }

    @GetMapping("/config/push")
    String previousPushConfiguration() {
        return "redirect:/config/routes#push-config";
    }

    @GetMapping("/config/pull")
    String previousPullConfiguration() {
        return "redirect:/config/routes#pull-config";
    }

    @GetMapping("/tasks")
    public String tasks(@RequestParam(defaultValue = "") String direction, @RequestParam(defaultValue = "") String endpoint,
                        @RequestParam(defaultValue = "") String status,
                        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate since,
                        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate until,
                        @RequestParam(defaultValue = "day") String period,
                        @RequestParam(defaultValue = "0") int page, Model model, javax.servlet.http.HttpServletResponse response) {
        until = until == null ? LocalDate.now(TaskStatistics.ZONE) : until;
        try {
            since = since == null ? until.minusDays(29) : since;
            TaskStatistics.periods(since, until, period);
        } catch (java.time.DateTimeException | IllegalArgumentException exception) {
            response.setStatus(400);
            model.addAttribute("status", 400);
            model.addAttribute("safeMessage", exception instanceof IllegalArgumentException ? exception.getMessage() : "日期范围无效，请检查起始与截止日期。");
            return "error";
        }
        if (page < 0 || endpoint.length() > 36 || !(direction.isEmpty() || Set.of("PUSH", "PULL").contains(direction))
                || !(status.isEmpty() || STATES.contains(status)))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_FILTER");
        model.addAttribute("services", console.connections());
        model.addAttribute("states", new java.util.TreeSet<>(STATES));
        model.addAllAttributes(Map.of("direction", direction, "endpoint", endpoint, "status", status,
                "since", since.toString(), "until", until.toString(), "period", period));
        model.addAttribute("statistics", console.statistics(direction, endpoint, status, since, until, period));
        var rows = console.tasks(direction, endpoint, status, since.atStartOfDay(TaskStatistics.ZONE).toInstant(),
                until.plusDays(1).atStartOfDay(TaskStatistics.ZONE).toInstant(), page);
        page(model, rows, page);
        return "tasks";
    }

    @GetMapping("/tasks/{id}")
    String task(@PathVariable String id, @RequestParam(defaultValue = "files") String view,
                @RequestParam(defaultValue = "0") int page, Model model) {
        if (page < 0 || !Set.of("files", "units", "timeline").contains(view))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_PAGE");
        var task = console.task(id);
        model.addAttribute("task", task);
        model.addAttribute("view", view);
        model.addAttribute("refresh", refresh);
        page(model, console.details(id, (String) task.get("direction"), view, page), page);
        return "task";
    }

    @GetMapping("/tasks/{id}/status")
    String snapshot(@PathVariable String id, Model model) {
        model.addAttribute("task", console.task(id));
        return "task :: summary";
    }

    @GetMapping("/tasks/{id}/timeline")
    String timeline(@PathVariable String id, @RequestParam(defaultValue = "0") int page, Model model) {
        if (page < 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_PAGE");
        var task = console.task(id);
        model.addAttribute("task", task);
        page(model, console.details(id, (String) task.get("direction"), "timeline", page), page);
        return "task :: timelineRows";
    }

    @PostMapping("/tasks/{id}/notifications/{notice}/resend")
    String resend(@PathVariable String id, @PathVariable String notice, @RequestParam String nonce, HttpServletRequest request) {
        String before = console.notificationState(id, notice);
        operations.run((String) request.getAttribute(EndpointCsrfFilter.ACTOR), notice, "RESEND", nonce, before, () -> {
            if (!console.resend(id, notice)) throw new ResponseStatusException(HttpStatus.CONFLICT, "NOTIFICATION_NOT_RETRYABLE");
            return "PENDING";
        });
        return "redirect:/tasks/" + id + "?view=timeline";
    }

    @PostMapping("/tasks/{id}/recheck")
    String recheck(@PathVariable String id, @RequestParam String nonce, HttpServletRequest request) {
        String before = (String) console.task(id).get("status");
        operations.run((String) request.getAttribute(EndpointCsrfFilter.ACTOR), id, "RECHECK", nonce, before, () -> {
            if (!console.recheck(id)) throw new ResponseStatusException(HttpStatus.CONFLICT, "TASK_NOT_RECHECKABLE");
            return "RECHECK_QUEUED";
        });
        return "redirect:/tasks/" + id;
    }

    private static void page(Model model, List<Map<String, Object>> rows, int page) {
        model.addAttribute("rows", rows.subList(0, Math.min(rows.size(), ConsoleQueryService.PAGE_SIZE)));
        model.addAttribute("page", page);
        model.addAttribute("more", rows.size() > ConsoleQueryService.PAGE_SIZE);
    }
}
