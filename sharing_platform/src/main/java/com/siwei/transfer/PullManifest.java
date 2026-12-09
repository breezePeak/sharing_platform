package com.siwei.transfer;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

final class PullManifest {
    static final String CUTOVER = "HASH_MANIFEST_UPGRADED";
    static final String MARKER_MODE = "emptyManifestMarker";
    private static final String JSON = "_manifest.json";
    private static final String XML = "_manifest.xml";
    private static final String OK = ".ok";

    static boolean active(JsonNode config) { return config.path(MARKER_MODE).asBoolean(); }
    static boolean readyName(String name) { return name.endsWith(JSON + OK) || name.endsWith(XML + OK); }
    static boolean controlName(String name) { return readyName(name) || name.endsWith(JSON) || name.endsWith(XML); }
    static String manifestPath(String readyPath) { return readyPath.substring(0, readyPath.length() - OK.length()); }

    static String businessPath(JsonNode config, String unit, String relative) {
        if (active(config) || config.path("renamedManifest").asBoolean()) return unit.substring(0, unit.lastIndexOf('/') + 1) + relative;
        if ("FILE".equals(config.path("unitType").asText())) return unit;
        return (unit.equals("/") ? "" : unit) + "/" + relative;
    }

    final String version;
    final Map<String, String> files = new LinkedHashMap<>();

    private PullManifest(String version) throws PullProcessor.InvalidSource {
        if (version.isBlank()) throw new PullProcessor.InvalidSource("INVALID_MANIFEST");
        this.version = version;
    }

    static PullManifest parse(ObjectMapper json, String name, byte[] bytes) throws PullProcessor.InvalidSource {
        try {
            String contents = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            if (contents.startsWith("\uFEFF")) contents = contents.substring(1);
            if (name.endsWith(XML)) return parseXml(contents);
            JsonNode root = json.reader().with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(contents);
            if (!root.isObject() || !root.path("version").isTextual() || !root.path("files").isObject())
                throw new PullProcessor.InvalidSource("INVALID_MANIFEST");
            PullManifest manifest = new PullManifest(root.path("version").textValue());
            var files = root.path("files").fields();
            while (files.hasNext()) {
                var file = files.next();
                manifest.add(file.getKey(), file.getValue().textValue());
            }
            return manifest;
        } catch (PullProcessor.InvalidSource error) {
            throw error;
        } catch (Exception error) {
            throw new PullProcessor.InvalidSource("INVALID_MANIFEST");
        }
    }

    private static PullManifest parseXml(String contents) throws Exception {
        Element root = LegacyXml.parse(contents);
        if (!root.getTagName().equals("manifest") || root.getAttributes().getLength() != 1)
            throw new PullProcessor.InvalidSource("INVALID_MANIFEST");
        PullManifest manifest = new PullManifest(root.getAttribute("version"));
        for (Node node = root.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node.getNodeType() == Node.COMMENT_NODE || (node.getNodeType() == Node.TEXT_NODE && node.getNodeValue().isBlank())) continue;
            if (!(node instanceof Element)) throw new PullProcessor.InvalidSource("INVALID_MANIFEST");
            Element file = (Element) node;
            if (!file.getTagName().equals("file") || file.getAttributes().getLength() != 2 || !file.hasAttribute("path")
                    || !file.hasAttribute("sha256") || file.hasChildNodes()) throw new PullProcessor.InvalidSource("INVALID_MANIFEST");
            manifest.add(file.getAttribute("path"), file.getAttribute("sha256"));
        }
        return manifest;
    }

    private void add(String path, String hash) throws PullProcessor.InvalidSource {
        if (hash == null || !hash.matches("[a-fA-F0-9]{64}")) throw new PullProcessor.InvalidSource("INVALID_EXPECTED_HASH");
        if (files.putIfAbsent(path, hash.toLowerCase(Locale.ROOT)) != null)
            throw new PullProcessor.InvalidSource("DUPLICATE_MANIFEST_PATH");
    }
}
