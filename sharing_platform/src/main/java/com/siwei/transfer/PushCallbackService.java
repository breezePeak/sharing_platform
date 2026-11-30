package com.siwei.transfer;

import java.net.URI;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PushCallbackService {
    private final PullStore db;
    private final TransferSettings transfers;

    public PushCallbackService(PullStore db, TransferSettings transfers) { this.db = db; this.transfers = transfers; }

    Paths paths(String caller) {
        var rows = db.rows("SELECT * FROM push_callback WHERE caller_id=?", caller);
        if (rows.isEmpty()) return new Paths(null, null, null, 0);
        var row = rows.get(0);
        return new Paths((String) row.get("notify_path"), (String) row.get("feedback_path"), (String) row.get("completion_path"),
                ((Number) row.get("edit_version")).intValue());
    }

    public Map<String, Object> form(String caller) {
        var config = requireCaller(caller);
        var paths = paths(caller);
        return Map.of("caller", caller, "callbackVersion", paths.version,
                "notifyOrigin", origin(config.getNotificationUrl()), "notifyAddress", displayAddress(config.getNotificationUrl(), paths.notify),
                "feedbackOrigin", origin(config.getXmlFeedbackUrl()), "feedbackAddress", displayAddress(config.getXmlFeedbackUrl(), paths.feedback),
                "completionOrigin", origin(config.getXmlCompletionUrl()), "completionAddress", displayAddress(config.getXmlCompletionUrl(), paths.completion));
    }

    public List<String> centerCandidates() {
        return transfers.getCallers().entrySet().stream()
                .filter(entry -> !registeredCenterOrigin(entry.getValue()).isEmpty())
                .map(Map.Entry::getKey).sorted().collect(java.util.stream.Collectors.toList());
    }

    public String centerCaller() {
        var selected = db.rows("SELECT caller_id FROM center_callback");
        if (!selected.isEmpty()) return (String) selected.get(0).get("caller_id");
        var candidates = centerCandidates().stream().filter(id -> complete(centerPair(id)))
                .collect(java.util.stream.Collectors.toList());
        if (candidates.size() == 1) return candidates.get(0);
        String first = candidates.isEmpty() ? null : candidates.get(0);
        return first != null && candidates.stream().allMatch(id -> centerPair(first).equals(centerPair(id))) ? first : null;
    }

    public Map<String, String> centerPair() {
        String caller = centerCaller();
        if (caller == null || !centerCandidates().contains(caller))
            throw TaskService.error(HttpStatus.BAD_REQUEST, "PULL_CENTER_NOT_CONFIGURED");
        var pair = centerPair(caller);
        if (!complete(pair)) throw TaskService.error(HttpStatus.BAD_REQUEST, "PULL_CENTER_NOT_CONFIGURED");
        return pair;
    }

    private Map<String, String> centerPair(String caller) {
        var config = requireCaller(caller);
        var paths = paths(caller);
        return Map.of("feedback", centerAddress(config.getXmlFeedbackUrl(), registeredCenterOrigin(config), paths.feedback),
                "completion", centerAddress(config.getXmlCompletionUrl(), registeredCenterOrigin(config), paths.completion));
    }

    private static boolean complete(Map<String, String> pair) {
        return pair.values().stream().allMatch(url -> ConsoleQueryService.validNotification(url) && url.length() <= 1000);
    }

    private static String registeredCenterOrigin(TransferSettings.Caller config) {
        for (String url : java.util.Arrays.asList(config.getXmlFeedbackUrl(), config.getXmlCompletionUrl(), config.getNotificationUrl())) {
            String registered = origin(url);
            if (!registered.isEmpty()) return registered;
        }
        return "";
    }

    private static String centerAddress(String base, String registered, String path) {
        if (ConsoleQueryService.validNotification(base)) return replacePath(base, path);
        return path == null || registered.isEmpty() ? "" : registered + path;
    }

    public Map<String, Object> centerForm(String caller) {
        var config = requireCaller(caller);
        var pair = centerPair(caller);
        String registered = registeredCenterOrigin(config);
        return Map.of("caller", caller, "callbackVersion", paths(caller).version,
                "feedbackOrigin", registered, "feedbackAddress", displayAddress(pair.get("feedback"), null),
                "completionOrigin", registered, "completionAddress", displayAddress(pair.get("completion"), null));
    }

    @Transactional
    public void saveCenter(String caller, int version, String feedback, String completion) {
        if (!centerCandidates().contains(caller))
            throw TaskService.error(HttpStatus.BAD_REQUEST, "PULL_CENTER_NOT_CONFIGURED");
        var config = requireCaller(caller);
        String registered = registeredCenterOrigin(config);
        String feedbackPath = checkedCenterPath(config.getXmlFeedbackUrl(), registered, feedback);
        String completionPath = checkedCenterPath(config.getXmlCompletionUrl(), registered, completion);
        if (!complete(Map.of("feedback", centerAddress(config.getXmlFeedbackUrl(), registered, feedbackPath),
                "completion", centerAddress(config.getXmlCompletionUrl(), registered, completionPath))))
            throw TaskService.error(HttpStatus.BAD_REQUEST, "PULL_CENTER_NOT_CONFIGURED");
        store(caller, version, paths(caller).notify, feedbackPath, completionPath);
        db.update("INSERT INTO center_callback(singleton,caller_id) VALUES (true,?) "
                + "ON CONFLICT (singleton) DO UPDATE SET caller_id=excluded.caller_id", caller);
    }

    @Transactional
    public void saveJson(String caller, int version, String notify) {
        var old = paths(caller);
        store(caller, version, checkedPath(requireCaller(caller).getNotificationUrl(), notify), old.feedback, old.completion);
    }

    @Transactional
    public void save(String caller, int version, String notify, String feedback, String completion) {
        var config = requireCaller(caller);
        notify = checkedPath(config.getNotificationUrl(), notify);
        feedback = checkedPath(config.getXmlFeedbackUrl(), feedback);
        completion = checkedPath(config.getXmlCompletionUrl(), completion);
        store(caller, version, notify, feedback, completion);
    }

    private void store(String caller, int version, String notify, String feedback, String completion) {
        int changed = version == 0
                ? db.update("INSERT INTO push_callback(caller_id,notify_path,feedback_path,completion_path) VALUES (?,?,?,?) ON CONFLICT DO NOTHING",
                    caller, notify, feedback, completion)
                : db.update("UPDATE push_callback SET notify_path=?,feedback_path=?,completion_path=?,edit_version=edit_version+1 "
                    + "WHERE caller_id=? AND edit_version=?", notify, feedback, completion, caller, version);
        if (changed != 1) throw TaskService.error(HttpStatus.CONFLICT, "STALE_PUSH_CALLBACK");
    }

    private static String checkedCenterPath(String base, String registered, String value) {
        if (ConsoleQueryService.validNotification(base)) return checkedPath(base, value);
        String path = checkedPath(registered, value);
        return path == null && !value.isBlank() ? "/" : path;
    }

    private TransferSettings.Caller requireCaller(String caller) {
        var config = transfers.getCallers().get(caller);
        if (config == null || caller.length() > 100) throw TaskService.error(HttpStatus.NOT_FOUND, "CALLER_NOT_CONFIGURED");
        return config;
    }

    private static String checkedPath(String base, String value) {
        if (value.isBlank()) return null;
        String origin = origin(base);
        if (origin.isEmpty()) throw TaskService.error(HttpStatus.BAD_REQUEST, "INVALID_PUSH_CALLBACK_PATH");
        if (value.equalsIgnoreCase(origin)) value = "/";
        else if (value.regionMatches(true, 0, origin + "/", 0, origin.length() + 1)) value = value.substring(origin.length());
        if (value.equals(effectivePath(base, null))) return null;
        if (!value.matches("/[A-Za-z0-9._~/-]{0,999}") || value.contains("//")
                || value.matches(".*/\\.\\.?(?:/.*)?") || replacePath(base, value).length() > 1000)
            throw TaskService.error(HttpStatus.BAD_REQUEST, "INVALID_PUSH_CALLBACK_PATH");
        return value;
    }

    static String replacePath(String base, String path) {
        if (path == null || !ConsoleQueryService.validNotification(base)) return base;
        URI original = URI.create(base);
        return origin(base) + path + (original.getRawQuery() == null ? "" : "?" + original.getRawQuery());
    }

    private static String origin(String base) {
        if (!ConsoleQueryService.validNotification(base)) return "";
        URI uri = URI.create(base);
        return uri.getScheme() + "://" + uri.getRawAuthority();
    }

    private static String effectivePath(String base, String path) {
        if (origin(base).isEmpty()) return "";
        if (path != null) return path;
        String existing = URI.create(base).getRawPath();
        return existing.isEmpty() ? "/" : existing;
    }

    private static String displayAddress(String base, String path) {
        return origin(base) + effectivePath(base, path);
    }

    static final class Paths {
        final String notify, feedback, completion;
        final int version;
        Paths(String notify, String feedback, String completion, int version) {
            this.notify = notify; this.feedback = feedback; this.completion = completion; this.version = version;
        }
    }
}
