package org.example.model;

import tools.jackson.databind.JsonNode;

/** A Content Property together with the Confluence property version used for optimistic locking. */
public record ContentPropertyRecord(
        String id,
        String key,
        int version,
        JsonNode value
) {
    public ContentPropertyRecord {
        if (id == null || !id.matches("\\d+")) {
            throw new IllegalArgumentException("Content Property ID must contain digits only");
        }
        if (key == null || !key.matches("[A-Za-z0-9._-]{1,255}")) {
            throw new IllegalArgumentException("Invalid Content Property key");
        }
        if (version < 1) {
            throw new IllegalArgumentException("Content Property version must be positive");
        }
        if (value == null || !value.isObject()) {
            throw new IllegalArgumentException("Content Property value must be a JSON object");
        }
        value = value.deepCopy();
    }

    @Override
    public JsonNode value() {
        return value.deepCopy();
    }
}
