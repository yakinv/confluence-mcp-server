package org.example.service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.BigIntegerNode;
import tools.jackson.databind.node.IntNode;
import tools.jackson.databind.node.LongNode;
import tools.jackson.databind.node.ObjectNode;
import org.example.model.ContentPropertyRecord;
import org.example.ConfluenceGateway;

import java.io.IOException;
import java.math.BigInteger;

/** Reads and writes Confluence Content Properties with explicit optimistic locking. */
public final class ContentPropertyService {

    private final ConfluenceGateway client;
    private final ObjectMapper mapper;

    public ContentPropertyService(ConfluenceGateway client) {
        this(client, JsonMapper.shared());
    }

    ContentPropertyService(ConfluenceGateway client, ObjectMapper mapper) {
        this.client = client;
        this.mapper = mapper;
    }

    public ContentPropertyRecord get(String pageId, String key)
            throws IOException, InterruptedException {
        JsonNode root = parse(client.getContentProperty(pageId, key), "Content Property response");
        return toRecord(root, key);
    }

    public ContentPropertyRecord create(String pageId, String key, JsonNode value)
            throws IOException, InterruptedException {
        validateKey(key);
        validateValue(value);

        ObjectNode payload = mapper.createObjectNode();
        payload.put("key", key);
        payload.set("value", value.deepCopy());

        JsonNode response = parse(
                client.createContentProperty(pageId, mapper.writeValueAsString(payload)),
                "created Content Property response");
        return toRecord(response, key);
    }

    /**
     * Updates the exact property revision supplied by the caller. Confluence performs
     * the final compare-and-set using the next version number and returns HTTP 409
     * when another writer has changed the property. This method never retries blindly.
     */
    public ContentPropertyRecord update(
            String pageId,
            ContentPropertyRecord expected,
            JsonNode newValue
    ) throws IOException, InterruptedException {
        if (expected == null) {
            throw new IllegalArgumentException("Expected Content Property revision is required");
        }
        validateValue(newValue);
        if (expected.version() == Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Content Property version cannot be incremented further");
        }

        ObjectNode payload = mapper.createObjectNode();
        payload.put("id", expected.id());
        payload.put("key", expected.key());
        payload.set("value", newValue.deepCopy());
        payload.putObject("version").put("number", expected.version() + 1);

        JsonNode response = parse(
                client.updateContentProperty(pageId, expected.key(), mapper.writeValueAsString(payload)),
                "updated Content Property response");
        return toRecord(response, expected.key());
    }

    private ContentPropertyRecord toRecord(JsonNode root, String expectedKey) throws IOException {
        if (root == null || !root.isObject()) {
            throw new IOException("Confluence returned an invalid Content Property object");
        }

        JsonNode idNode = root.get("id");
        if (!isNonBlankText(idNode)) {
            throw new IOException("Confluence response is missing a non-blank Content Property id");
        }
        String id = idNode.asText();

        JsonNode keyNode = root.get("key");
        if (!isNonBlankText(keyNode)) {
            throw new IOException("Confluence response is missing a non-blank Content Property key");
        }
        String key = keyNode.asText();
        if (!expectedKey.equals(key)) {
            throw new IOException("Confluence returned a Content Property with an unexpected key: " + key);
        }

        JsonNode value = root.get("value");
        if (value == null || !value.isObject()) {
            throw new IOException("Confluence response is missing a Content Property value object");
        }

        int version = readVersionNumber(root.path("version").path("number"));

        try {
            return new ContentPropertyRecord(id, key, version, value);
        } catch (IllegalArgumentException e) {
            throw new IOException("Confluence returned incomplete Content Property metadata", e);
        }
    }

    private static boolean isNonBlankText(JsonNode node) {
        return node != null && node.isTextual() && !node.asText().isBlank();
    }

    /** Accepts only integral JSON numbers that fit in an int and are positive. */
    private static int readVersionNumber(JsonNode versionNode) throws IOException {
        BigInteger number;
        if (versionNode instanceof IntNode) {
            number = BigInteger.valueOf(((IntNode) versionNode).longValue());
        } else if (versionNode instanceof LongNode) {
            number = BigInteger.valueOf(((LongNode) versionNode).longValue());
        } else if (versionNode instanceof BigIntegerNode) {
            number = ((BigIntegerNode) versionNode).bigIntegerValue();
        } else {
            throw new IOException("Confluence returned a non-integer Content Property version number: " + versionNode);
        }
        if (number.compareTo(BigInteger.valueOf(Integer.MAX_VALUE)) > 0
                || number.compareTo(BigInteger.valueOf(Integer.MIN_VALUE)) < 0) {
            throw new IOException(
                    "Confluence returned a Content Property version number that does not fit in an int: " + number);
        }
        int value = number.intValue();
        if (value < 1) {
            throw new IOException("Confluence returned a non-positive Content Property version number: " + value);
        }
        return value;
    }

    private JsonNode parse(String json, String description) throws IOException {
        try {
            return mapper.readTree(json);
        } catch (Exception e) {
            throw new IOException("Could not parse " + description, e);
        }
    }

    private static void validateKey(String key) {
        if (key == null || !key.matches("[A-Za-z0-9._-]{1,255}")) {
            throw new IllegalArgumentException("Invalid Content Property key");
        }
    }

    private static void validateValue(JsonNode value) {
        if (value == null || !value.isObject()) {
            throw new IllegalArgumentException("Content Property value must be a JSON object");
        }
    }
}
