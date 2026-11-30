package com.siwei.transfer;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.StringReader;
import java.util.List;
import java.util.Map;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.xml.sax.InputSource;
import org.xml.sax.SAXParseException;

final class LegacyXml {
    static final String SCHEDULER_PROTOCOL = "SCHED_XML";
    private LegacyXml() { }

    static String schedulerNotification(Task task, String stage, TaskProcessor.Result result) {
        StringBuilder xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?><root>");
        field(xml, "taskId", task.taskId);
        field(xml, "type", task.xmlType);
        if (stage.equals("PRECHECK")) {
            field(xml, "result", result.status.equals("WAITING_FEEDBACK") ? "0" : "1");
            field(xml, "rejectrason", result.errorDetail);
        } else {
            String status;
            switch (result.status) {
                case "SUCCEEDED": status = "0"; break;
                case "VOIDED": status = "2"; break;
                case "CHANGED": status = "3"; break;
                default: status = "1";
            }
            field(xml, "status", status);
            xml.append("<ProductList>");
            for (var product : task.products) {
                xml.append("<product>");
                field(xml, "productId", (String) product.get("product_id"));
                field(xml, "productName", (String) product.get("product_name"));
                field(xml, "productPath", task.deliveryPath(product));
                field(xml, "status", status);
                field(xml, "reason", result.errorDetail == null ? result.errorType : result.errorDetail);
                xml.append("</product>");
            }
            xml.append("</ProductList>");
        }
        return xml.append("</root>").toString();
    }

    private static void field(StringBuilder xml, String name, String value) {
        xml.append('<').append(name).append('>');
        if (value != null) xml.append(escape(value));
        xml.append("</").append(name).append('>');
    }

    static String pullPrecheck(Task task, JsonNode config, List<Map<String, Object>> files, String reason) {
        StringBuilder xml = pullHeader(task, config);
        field(xml, "result", reason == null ? "0" : "1");
        field(xml, "rejectrason", reason);
        String root = config.path("remoteRoot").asText();
        boolean singleFile = "FILE".equals(config.path("unitType").asText());
        xml.append("<pullInfo><fileList>");
        for (var file : files) {
            String source = (String) file.get("source_path");
            String path = singleFile ? source : (source.equals("/") ? "" : source) + "/" + file.get("relative_path");
            xml.append("<file>");
            field(xml, "path", path.substring(root.equals("/") ? 1 : root.length() + 1));
            field(xml, "sizeBytes", file.get("size_bytes").toString());
            if (file.get("expected_hash") != null) field(xml, "sha256", (String) file.get("expected_hash"));
            xml.append("</file>");
        }
        return xml.append("</fileList></pullInfo></root>").toString();
    }

    static String pullComplete(Task task, JsonNode config, List<Map<String, Object>> deliveries, String state) {
        StringBuilder xml = pullHeader(task, config);
        field(xml, "status", "SUCCEEDED".equals(state) ? "0" : "1");
        xml.append("<ProductList>");
        for (var delivery : deliveries) {
            String source = (String) delivery.get("source_path");
            xml.append("<product>");
            field(xml, "productId", (String) delivery.get("transfer_id"));
            field(xml, "productName", source.equals("/") ? source : source.substring(source.lastIndexOf('/') + 1));
            field(xml, "productPath", (String) delivery.get("data_location"));
            field(xml, "status", "PUBLISHED".equals(delivery.get("status")) ? "0" : "1");
            field(xml, "reason", (String) delivery.get("error_type"));
            xml.append("</product>");
        }
        return xml.append("</ProductList></root>").toString();
    }

    private static StringBuilder pullHeader(Task task, JsonNode config) {
        StringBuilder xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?><root>");
        field(xml, "taskId", task.taskId);
        field(xml, "type", config.path("taskType").asText());
        return xml;
    }

    static String notification(String notificationId, Task task, String stage, TaskProcessor.Result result) {
        StringBuilder xml = new StringBuilder("<").append(stage.equals("PRECHECK") ? "doAsk" : "doComplete")
                .append("><notificationId>").append(escape(notificationId)).append("</notificationId><taskRecordId>")
                .append(escape(task.taskRecordId)).append("</taskRecordId><taskId>").append(escape(task.taskId)).append("</taskId>");
        if (stage.equals("PRECHECK")) {
            xml.append("<result>").append(result.status.equals("WAITING_FEEDBACK") ? "0" : "1").append("</result>");
            if (result.errorDetail != null) xml.append("<rejectrason>").append(escape(result.errorDetail)).append("</rejectrason>");
        } else {
            xml.append("<status>").append(result.status.equals("SUCCEEDED") ? "0" : "1").append("</status>")
                    .append("<fileCount>").append(task.products.size()).append("</fileCount><ProductList>");
            for (java.util.Map<String, Object> product : task.products) {
                xml.append("<product><productId>").append(escape((String) product.get("product_id")))
                        .append("</productId><productPath>").append(escape(task.deliveryPath(product)))
                        .append("</productPath>");
                if (product.get("product_name") != null)
                    xml.append("<productName>").append(escape((String) product.get("product_name"))).append("</productName>");
                xml.append("</product>");
            }
            xml.append("</ProductList>");
        }
        if (result.errorType != null) xml.append("<errorType>").append(escape(result.errorType)).append("</errorType>");
        if (!stage.equals("PRECHECK") && result.errorDetail != null)
            xml.append("<errorDetail>").append(escape(result.errorDetail)).append("</errorDetail>");
        return xml.append("</").append(stage.equals("PRECHECK") ? "doAsk" : "doComplete").append('>').toString();
    }

    static boolean ack(String raw, String notificationId, String taskRecordId) {
        if (raw == null || raw.length() > 4096) return false;
        try {
            Element root = parse(raw);
            return root.getTagName().equals("ack") && value(root, "accepted").equals("true")
                    && value(root, "notificationId").equals(notificationId)
                    && value(root, "taskRecordId").equals(taskRecordId);
        } catch (Exception e) { return false; }
    }

    static Element parse(String raw) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        factory.setExpandEntityReferences(false); factory.setXIncludeAware(false);
        var builder = factory.newDocumentBuilder();
        builder.setErrorHandler(new org.xml.sax.helpers.DefaultHandler() {
            @Override public void fatalError(SAXParseException error) throws SAXParseException { throw error; }
        });
        return builder.parse(new InputSource(new StringReader(raw))).getDocumentElement();
    }

    private static String value(Element root, String name) {
        var nodes = root.getElementsByTagName(name);
        if (nodes.getLength() != 1 || nodes.item(0).getParentNode() != root) return "";
        return nodes.item(0).getTextContent();
    }

    private static String escape(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }
}
