package org.example.service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import org.example.ConfluenceClient;

import java.io.IOException;

public final class TemplateService {

    private final ConfluenceClient client;
    private final ObjectMapper mapper;

    public TemplateService(ConfluenceClient client) {
        this(client, JsonMapper.shared());
    }

    TemplateService(ConfluenceClient client, ObjectMapper mapper) {
        this.client = client;
        this.mapper = mapper;
    }

    /** Returns direct child pages of the configured template root. The hierarchy is the sole template marker. */
    public String listTemplates(String catalogRootPageId, int start, int limit)
            throws IOException, InterruptedException {
        return client.listChildPages(catalogRootPageId, start, limit);
    }

    /** A template is any page below the configured root; no Content Property is required. */
    public boolean isTemplatePage(String pageId, String catalogRootPageId)
            throws IOException, InterruptedException {
        JsonNode page = mapper.readTree(client.getPage(pageId));
        if (page == null || !page.isObject() || !"page".equals(page.path("type").asText())) return false;
        if (catalogRootPageId.equals(page.path("id").asText())) return false;
        JsonNode ancestors = page.path("ancestors");
        if (!ancestors.isArray()) return false;
        for (JsonNode ancestor : ancestors) {
            if (catalogRootPageId.equals(ancestor.path("id").asText())) return true;
        }
        return false;
    }

}