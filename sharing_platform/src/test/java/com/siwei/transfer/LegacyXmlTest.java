package com.siwei.transfer;

import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class LegacyXmlTest {
    @Test void schedulerRepliesContainOnlyDocumentFieldsAndMarkEveryProduct() {
        Task task = new Task();
        task.taskId = "external"; task.xmlType = "P6A"; task.direction = "PUSH"; task.taskRecordId = "internal";
        task.canonicalRequest = "{\"targetPath\":\"batch\",\"sourceCode\":\"P6A\"}";
        task.products = java.util.List.of(Map.of("product_id", "one", "product_name", "A&B"),
                Map.of("product_id", "two", "product_name", "第二景"));
        String declaration = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>";
        assertThat(LegacyXml.schedulerNotification(task, "PRECHECK", new TaskProcessor.Result("REJECTED", "PRECHECK", "PATH", "bad <path>")))
                .isEqualTo(declaration + "<root><taskId>external</taskId><type>P6A</type><result>1</result><rejectrason>bad &lt;path&gt;</rejectrason></root>");
        for (String[] outcome : new String[][]{{"SUCCEEDED", "0"}, {"FAILED", "1"}, {"VOIDED", "2"}, {"CHANGED", "3"}}) {
            String status = "<status>" + outcome[1] + "</status>";
            String reason = outcome[0].equals("SUCCEEDED") ? "" : "reason";
            assertThat(LegacyXml.schedulerNotification(task, "COMPLETE", new TaskProcessor.Result(outcome[0], "COMPLETE", null, reason)))
                    .isEqualTo(declaration + "<root><taskId>external</taskId><type>P6A</type>" + status
                            + "<ProductList><product><productId>one</productId><productName>A&amp;B</productName>"
                            + "<productPath>batch/P6A/internal/one</productPath>" + status + "<reason>" + reason + "</reason></product>"
                            + "<product><productId>two</productId><productName>第二景</productName><productPath>batch/P6A/internal/two</productPath>"
                            + status + "<reason>" + reason + "</reason></product></ProductList></root>");
        }
    }
    @Test void provisionalNoticeEscapesValuesAndAckRequiresBothIds() {
        Task task = new Task(); task.taskRecordId = "internal"; task.taskId = "external";
        task.products = java.util.List.of(Map.of("product_id", "a", "product_path", "a&b"));
        String xml = LegacyXml.notification("notice", task, "COMPLETE",
                new TaskProcessor.Result("FAILED", "COMPLETE", "PATH", "bad <path>"));
        assertThat(xml).contains("<status>1</status>", "<fileCount>1</fileCount>", "a&amp;b")
                .doesNotContain("a&b");
        assertThat(LegacyXml.ack("<ack><accepted>true</accepted><notificationId>notice</notificationId><taskRecordId>internal</taskRecordId></ack>", "notice", "internal")).isTrue();
        assertThat(LegacyXml.ack("<ack><accepted>true</accepted><notificationId>wrong</notificationId><taskRecordId>internal</taskRecordId></ack>", "notice", "internal")).isFalse();
    }

    @Test void pushCompletionListsAllProductsAtDeliveryLocation() {
        Task task = new Task(); task.taskRecordId = "internal"; task.taskId = "external";
        task.callerId = "caller"; task.direction = "PUSH";
        task.canonicalRequest = "{\"targetPath\":\"batch\",\"sourceCode\":\"weather\"}";
        task.products = java.util.List.of(Map.of("product_id", "one", "product_path", "source/one"),
                Map.of("product_id", "two", "product_path", "source/two"));
        String xml = LegacyXml.notification("notice", task, "COMPLETE",
                new TaskProcessor.Result("FAILED", "COMPLETE", "NETWORK_TEMP", null));
        assertThat(xml).contains("<fileCount>2</fileCount>", "batch/weather/internal/one", "batch/weather/internal/two");
    }
}
