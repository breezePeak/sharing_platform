package com.siwei.transfer;

import com.siwei.protocol.ControlledPaths;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

final class DeliveryManifest {
    static final String NAME = "_manifest.xml";
    static final byte[] EMPTY_MARKER = new byte[0];
    private static final Pattern RESERVED = Pattern.compile(
            "(?i)(?:CON|PRN|AUX|NUL|CONIN\\$|CONOUT\\$|COM[1-9¹²³]|LPT[1-9¹²³]) *\\..*");

    private final StringBuilder xml = new StringBuilder("<manifest version=\"2\"");

    DeliveryManifest(String taskId, String taskRecordId, String direction) {
        attribute("taskId", taskId);
        attribute("taskRecordId", taskRecordId);
        attribute("direction", direction);
    }

    static String markerName(String taskId) {
        if (taskId == null || taskId.isBlank() || !taskId.equals(taskId.strip()))
            throw new IllegalArgumentException("INVALID_TASK_ID");
        String name = ControlledPaths.relative(taskId + ".ok");
        if (name.contains("/") || name.matches(".*[<>:\"|?*].*") || RESERVED.matcher(name).matches()
                || name.regionMatches(true, 0, ".sharing-", 0, 9) || name.getBytes(StandardCharsets.UTF_8).length > 255
                || !taskId.codePoints().allMatch(c -> c >= 32 && c != 0xfffe && c != 0xffff
                        && (c < 0xd800 || c > 0xdfff))) throw new IllegalArgumentException("INVALID_TASK_ID");
        return name;
    }

    void attribute(String name, String value) {
        xml.append(' ').append(name).append("=\"").append(escape(value)).append('"');
    }

    void startEntries() { xml.append('>'); }

    void directory(String path) {
        xml.append("<directory");
        attribute("path", path);
        xml.append("/>");
    }

    void file(String path, long size, String sha256, String productId) {
        xml.append("<file");
        attribute("path", path);
        attribute("size", Long.toString(size));
        attribute("sha256", sha256);
        if (productId != null) attribute("productId", productId);
        xml.append("/>");
    }

    byte[] bytes() { return xml.append("</manifest>").toString().getBytes(StandardCharsets.UTF_8); }

    private static String escape(String value) {
        return value.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
