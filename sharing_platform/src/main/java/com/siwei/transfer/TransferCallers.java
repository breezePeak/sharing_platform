package com.siwei.transfer;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class TransferCallers {
    private final JdbcTemplate db;

    public TransferCallers(JdbcTemplate db) { this.db = db; }

    public Map<String, TransferSettings.Caller> all() {
        Map<String, TransferSettings.Caller> callers = new TreeMap<>();
        db.query("SELECT * FROM transfer_caller", row -> {
            var caller = new TransferSettings.Caller();
            var ids = row.getArray("endpoint_ids");
            try { caller.setEndpointIds(new HashSet<>(List.of((String[]) ids.getArray()))); }
            finally { ids.free(); }
            caller.setNotificationUrl(row.getString("notification_url"));
            caller.setXmlFeedbackUrl(row.getString("xml_feedback_url"));
            caller.setXmlCompletionUrl(row.getString("xml_completion_url"));
            callers.put(row.getString("id"), caller);
        });
        return callers;
    }
}
