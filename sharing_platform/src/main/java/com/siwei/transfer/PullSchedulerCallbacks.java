package com.siwei.transfer;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class PullSchedulerCallbacks {
    private final PushCallbackService callbacks;

    public PullSchedulerCallbacks(PushCallbackService callbacks) { this.callbacks = callbacks; }

    public ObjectNode snapshot(ObjectNode source) {
        var center = callbacks.centerPair();
        String feedback = center.get("feedback"), completion = center.get("completion");
        if (!validAddress(feedback) || !validAddress(completion))
            throw TaskService.error(HttpStatus.BAD_REQUEST, "PULL_CENTER_NOT_CONFIGURED");
        var snapshot = source.deepCopy();
        snapshot.remove("notificationUrl");
        snapshot.put("xmlFeedbackUrl", feedback).put("xmlCompletionUrl", completion);
        snapshot.put("taskType", source.path("taskType").asText(PullSettings.DEFAULT_TASK_TYPE));
        return snapshot;
    }

    static boolean configured(TransferSettings.Caller caller) {
        return validAddress(caller.getXmlFeedbackUrl()) && validAddress(caller.getXmlCompletionUrl());
    }

    private static boolean validAddress(String value) {
        return ConsoleQueryService.validNotification(value) && value.length() <= 1000;
    }
}
