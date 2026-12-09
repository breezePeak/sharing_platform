package com.siwei.web;

import com.siwei.transfer.PullListenerService;
import com.siwei.transfer.PullSettings;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.validation.BindingResult;
import org.springframework.web.bind.WebDataBinder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

@Controller
@RequestMapping("/config/routes/pull-sources")
public class PullSourceController {
    private final PullListenerService listeners;

    public PullSourceController(PullListenerService listeners) {
        this.listeners = listeners;
    }

    @InitBinder("source")
    void bind(WebDataBinder binder) {
        binder.setAllowedFields("endpointId", "sourcePath", "localRoot", "recipientId", "taskType", "accessBase", "unitType", "validation", "filePattern",
                "scanDepth", "stableObservations", "observationSeconds", "acceptanceSeconds",
                "minimumObservationSeconds", "callerIds");
        binder.registerCustomEditor(String.class, new org.springframework.beans.propertyeditors.StringTrimmerEditor(true));
    }

    @ModelAttribute("csrfToken")
    Object csrf(HttpServletRequest request) { return request.getSession().getAttribute(EndpointCsrfFilter.TOKEN); }

    @GetMapping({"/new", "/{id}/edit"})
    String form(@PathVariable(required = false) String id, @RequestParam(name = "listener", defaultValue = "false") boolean fromListener,
                Model model) {
        if (id == null) {
            var source = new PullSettings.Source();
            source.setScanDepth(1);
            source.setMinimumObservationSeconds(120);
            model.addAttribute("source", source);
        } else {
            var row = listeners.sourceForm(id);
            model.addAttribute("source", row.get("source"));
            model.addAttribute("editVersion", row.get("edit_version"));
        }
        return render(model, id, id, fromListener);
    }

    @PostMapping({"", "/{id}"})
    String save(@PathVariable(required = false) String id, @RequestParam(defaultValue = "") String sourceId,
                @RequestParam(defaultValue = "0") int editVersion, @RequestParam(name = "listener", defaultValue = "false") boolean fromListener,
                @ModelAttribute("source") PullSettings.Source source, BindingResult errors, Model model,
                HttpServletResponse response, RedirectAttributes redirect) {
        String key = id == null ? sourceId.trim() : id;
        if (errors.hasErrors()) {
            response.setStatus(400);
            model.addAttribute("validationMessage", "请检查扫描深度、观察次数和各项时间是否为有效整数。");
        } else try {
            listeners.saveSource(key, id == null, editVersion, source);
            if (fromListener) {
                redirect.addAttribute("sourceId", key);
                return "redirect:/config/listeners/new";
            }
            return "redirect:/config/routes#pull-config";
        } catch (ResponseStatusException error) {
            response.setStatus(error.getRawStatusCode());
            model.addAttribute("validationMessage", message(error.getReason()));
        }
        model.addAttribute("editVersion", editVersion);
        return render(model, id, key, fromListener);
    }

    private String render(Model model, String id, String key, boolean fromListener) {
        model.addAttribute("sourceKey", id);
        model.addAttribute("sourceId", key);
        model.addAttribute("fromListener", fromListener);
        model.addAttribute("endpoints", listeners.sourceEndpoints());
        model.addAttribute("recipients", listeners.sourceRecipients());
        model.addAttribute("callers", listeners.sourceCallers());
        return "config/pull-source-edit";
    }

    private static String message(String code) {
        switch (code == null ? "" : code) {
            case "SOURCE_ID_EXISTS": return "来源标识已存在，请使用另一个标识。";
            case "STALE_SOURCE": return "来源已被更新，请刷新后再编辑。";
            case "SOURCE_ENDPOINT_FIXED": return "已有来源的连接固定。请选择原连接或新建来源。";
            case "SOURCE_CALLER_NOT_ALLOWED": return "接收方须配置中心预检和完成回调。接收方及调用方均须获得所选连接的授权。";
            case "SOURCE_SCOPE_IN_USE": return "新来源目录未覆盖某个现有监听。请先调整该监听的扫描目录。";
            case "EDIT_RULE_LOCAL_DIRECTORY": return "请在对应的拉取规则中修改本地落地目录。";
            case "ROOT_REQUIRES_DIRECTORY_SCAN": return "来源目录填 / 时，请选择 1 到 8 层，或选择包含子目录。";
            case "RECURSIVE_SCAN_REQUIRES_FILES": return "包含子目录适用于单文件。目录包请选择固定层级。";
            case "OVERLAPPING_VERSION_RULES": return "扫描和交付范围与现有规则重叠，但单元或版本依据不同。";
            case "ENDPOINT_NOT_FOUND": return "所选连接已不存在。";
            default: return "拉取来源配置无效，请检查目录、任务类型、文件规则、校验参数和交付访问地址。";
        }
    }
}
