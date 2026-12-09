package com.siwei.web;

import com.siwei.transfer.*;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import javax.servlet.http.HttpServletRequest;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api")
public class TransferController {
    static final String CALLER_HEADER = "X-Caller-Id";
    private final TaskService service;
    public TransferController(TaskService service) { this.service = service; }

    @GetMapping("/transfers/push-endpoints")
    public ResponseEntity<Map<String, List<Map<String, String>>>> pushEndpoints(
            @RequestHeader(value = CALLER_HEADER, required = false) String callerId,
            @RequestParam(required = false) String sourceCode) {
        service.resolveOptionalCaller(callerId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(Map.of("endpoints", service.pushEndpoints(sourceCode)));
    }

    @GetMapping("/transfers/push-product-types")
    public ResponseEntity<Map<String, Object>> pushProductTypes(
            @RequestHeader(value = CALLER_HEADER, required = false) String callerId) {
        String caller = service.resolveOptionalCaller(callerId);
        var body = new java.util.LinkedHashMap<String, Object>();
        if (caller != null) body.put("callerId", caller);
        body.put("productTypes", service.pushProductTypes());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    @GetMapping("/transfers/push-source-tree")
    public ResponseEntity<Map<String, Object>> pushSourceTree(
            @RequestHeader(value = CALLER_HEADER, required = false) String callerId,
            @RequestParam(required = false) String sourceCode, @RequestParam(defaultValue = "") String path,
            @RequestParam(defaultValue = "true") boolean recursive) {
        service.resolveOptionalCaller(callerId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(service.pushSourceTree(sourceCode, path, recursive));
    }

    @PostMapping(value = "/transfers/tasks", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<TaskService.Accepted> create(@RequestHeader(value = CALLER_HEADER, required = false) String callerId,
                                                         HttpServletRequest request) {
        String caller = service.resolveCaller(callerId);
        String body = body(request);
        TaskService.Accepted result = service.accept(caller, service.parseJson(body), body, "JSON");
        return ResponseEntity.status(result.reused ? HttpStatus.OK : HttpStatus.ACCEPTED).body(result);
    }

    @PostMapping(value = {"/transfers/tasks", "/legacy/task-notices"}, consumes = {MediaType.APPLICATION_XML_VALUE, MediaType.TEXT_XML_VALUE})
    public ResponseEntity<Void> taskNotice(@RequestHeader(value = CALLER_HEADER, required = false) String callerId,
                                           HttpServletRequest request) {
        String caller = service.resolveCaller(callerId);
        String body = body(request);
        TaskService.Accepted result = service.accept(caller, service.parseXml(body), body, "XML");
        URI location = URI.create(request.getContextPath() + "/api/transfers/tasks/" + result.taskRecordId);
        return ResponseEntity.status(result.reused ? HttpStatus.OK : HttpStatus.ACCEPTED).location(location).build();
    }

    @GetMapping("/transfers/tasks/{id}")
    public Task get(@RequestHeader(value = CALLER_HEADER, required = false) String callerId, @PathVariable String id) {
        return service.get(service.resolveCaller(callerId), id);
    }

    @GetMapping("/transfers/tasks/{id}/files")
    public Map<String, Object> files(@RequestHeader(value = CALLER_HEADER, required = false) String callerId,
                                      @PathVariable String id, @RequestParam(defaultValue = "0") int page,
                                      @RequestParam(defaultValue = "50") int size) {
        return service.files(service.resolveCaller(callerId), id, page, size);
    }

    static String body(HttpServletRequest request) {
        if (request.getContentLengthLong() > 32768) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "REQUEST_TOO_LARGE");
        try {
            byte[] bytes = request.getInputStream().readNBytes(32769);
            if (bytes.length > 32768) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "REQUEST_TOO_LARGE");
            return StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
        } catch (IOException e) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_TASK", e); }
    }
}
