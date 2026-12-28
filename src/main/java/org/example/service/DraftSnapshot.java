package org.example.service;

import org.example.ConfluenceApiException;
import org.example.ConfluenceGateway;
import org.example.model.ContentPropertyRecord;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/** Only stable fields participate in equality. A property has its own independent revision. */
record DraftSnapshot(String id, int version, String title, String body, String space,
                     List<String> ancestors, ContentPropertyRecord property) {
    static final String KEY = "ai-document-update";

    static DraftSnapshot read(ConfluenceGateway client, ObjectMapper mapper, ContentPropertyService properties,
                              String root, String id) throws IOException, InterruptedException {
        if (!validId(root)) throw new Invalid("DRAFTS_PARENT_NOT_CONFIGURED", "Invalid drafts root");
        if (!validId(id) || id.equals(root)) throw outside();

        JsonNode parent = mapper.readTree(client.getPage(root));
        String space = parent.path("space").path("key").asText("");
        if (!isPage(parent, root) || space.isBlank()) throw outside();

        ContentPropertyRecord property;
        try {
            property = properties.get(id, KEY);
        } catch (ConfluenceApiException e) {
            if (e.statusCode() != 404) throw e;
            property = null;
        }
        if (property != null) {
            JsonNode value = property.value();
            JsonNode source = value.path("sourcePageId");
            if (value.size() != 4 || !source.isTextual() || !validId(source.asText()) || id.equals(source.asText())
                    || !validVersion(value.path("sourcePageVersion"))
                    || !value.path("sourceTitle").isTextual() || value.path("sourceTitle").asText().isBlank()
                    || !value.path("sourceContentSha256").isTextual()
                    || !value.path("sourceContentSha256").asText().matches("[0-9a-f]{64}"))
                throw invalidMetadata();
        }

        // Read the page last to minimize the window before PUT/DELETE.
        JsonNode page = mapper.readTree(client.getPage(id));
        if (!isPage(page, id)) throw new Invalid("NOT_A_PAGE", "Unexpected draft page identity or type");
        if (!space.equals(page.path("space").path("key").asText()) || !page.path("ancestors").isArray())
            throw outside();
        List<String> path = new ArrayList<>();
        for (JsonNode ancestor : page.path("ancestors")) {
            String ancestorId = ancestor.path("id").asText("");
            if (!validId(ancestorId) || id.equals(ancestorId)) throw outside();
            path.add(ancestorId);
        }
        if (!path.contains(root)) throw outside();
        JsonNode version = page.path("version").path("number");
        JsonNode title = page.path("title");
        JsonNode body = page.path("body").path("storage").path("value");
        if (!validVersion(version) || !title.isTextual() || title.asText().isBlank()
                || title.asText().length() > 255 || !body.isTextual())
            throw new Invalid("INVALID_WORKING_PAGE", "Invalid draft version, title or body.storage");
        return new DraftSnapshot(id, version.intValue(), title.asText(), body.asText(), space,
                List.copyOf(path), property);
    }

    static String sha256(String value) throws IOException {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception e) { throw new IOException("Could not calculate content fingerprint", e); }
    }

    void validateOriginal(JsonNode source) throws IOException {
        JsonNode value = property.value();
        int baseline = value.path("sourcePageVersion").intValue();
        JsonNode version = source.path("version").path("number");
        JsonNode body = source.path("body").path("storage").path("value");
        if (!isPage(source, sourceId()) || !validVersion(version) || !body.isTextual()
                || !source.path("title").isTextual() || source.path("title").asText().isBlank()
                || source.path("space").path("key").asText("").isBlank()
                || baseline > version.intValue()) throw invalidMetadata();
        if (baseline == version.intValue() && (!source.path("title").equals(value.path("sourceTitle"))
                || !sha256(body.asText()).equals(value.path("sourceContentSha256").asText())))
            throw invalidMetadata();
    }

    String sourceId() {
        return property.value().path("sourcePageId").asText();
    }

    private static boolean isPage(JsonNode page, String id) {
        return id.equals(page.path("id").asText()) && "page".equals(page.path("type").asText())
                && "current".equals(page.path("status").asText("current"));
    }

    private static boolean validId(String id) {
        return id != null && id.matches("[1-9][0-9]*");
    }

    private static boolean validVersion(JsonNode n) {
        return n.isIntegralNumber() && n.canConvertToInt() && n.intValue() > 0;
    }

    private static Invalid invalidMetadata() {
        return new Invalid("INVALID_UPDATE_METADATA", "Invalid or inconsistent working-copy baseline");
    }

    private static Invalid outside() {
        return new Invalid("NOT_A_DRAFT_PAGE", "Only descendants of the configured drafts root are eligible");
    }

    static final class Invalid extends IOException {
        final String code;

        Invalid(String code, String message) {
            super(message);
            this.code = code;
        }
    }
}
