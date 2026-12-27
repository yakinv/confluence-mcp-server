package org.example;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import org.example.model.CreateDocumentResult;
import org.example.service.DocumentCreationService;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DocumentCreationServiceTest {
    private static final ObjectMapper M = JsonMapper.shared();

    @Test
    void createsOrdinaryPageWithoutLifecycleOrTemplateProvenanceProperties() throws Exception {
        FakeGateway gateway = new FakeGateway();
        gateway.addPage("99", "Templates root", 1, null, "DOC");
        gateway.addPage("10", "Template", 3, "99", "DOC");
        gateway.addPage("20", "Drafts", 1, null, "DOC");
        DocumentCreationService service = new DocumentCreationService(gateway, "20", "99");
        CreateDocumentResult result = service.createDocument("New spec", "10", 3,
                "<p>Prepared content</p>", false);

        assertTrue(result.success(), result.error_message());
        assertEquals("200", result.page_id());
        assertTrue(gateway.pages.containsKey("200"));
        assertTrue(gateway.properties.getOrDefault("200", Map.of()).isEmpty(),
                "Ordinary created pages must not receive MCP Content Properties");
        assertEquals("20", gateway.pages.get("200").path("ancestors").path(0).path("id").asText());
    }

    @Test
    void dryRunDoesNotCreatePageOrProperties() throws Exception {
        FakeGateway gateway = new FakeGateway();
        gateway.addPage("99", "Templates root", 1, null, "DOC");
        gateway.addPage("10", "Template", 3, "99", "DOC");
        gateway.addPage("20", "Drafts", 1, null, "DOC");
        CreateDocumentResult result = new DocumentCreationService(gateway, "20", "99")
                .createDocument("New spec", "10", 3, "<p>Content</p>", true);

        assertTrue(result.valid(), result.error_message());
        assertFalse(result.success());
        assertEquals(3, gateway.pages.size());
        assertFalse(gateway.properties.containsKey("20"));
    }

    private static final class FakeGateway implements ConfluenceGateway {
        final Map<String, ObjectNode> pages = new HashMap<>();
        final Map<String, Map<String, ObjectNode>> properties = new HashMap<>();
        int nextId = 200;

        void addPage(String id, String title, int version, String parent, String space) {
            ObjectNode page = M.createObjectNode(); page.put("id", id); page.put("type", "page"); page.put("title", title);
            page.putObject("space").put("key", space); page.putObject("version").put("number", version);
            page.putObject("body").putObject("storage").put("value", "<p>template</p>").put("representation", "storage");
            if (parent != null) {
                page.putArray("ancestors").addObject().put("id", parent);
                if (!"99".equals(parent)) page.withArray("ancestors").addObject().put("id", "99");
            }
            pages.put(id, page);
        }
        void putProperty(String pageId, String key, String json) throws Exception {
            JsonNode value = M.readTree(json);
            ObjectNode property = M.createObjectNode(); property.put("id", "1"); property.put("key", key);
            property.putObject("version").put("number", 1); property.set("value", value);
            properties.computeIfAbsent(pageId, ignored -> new HashMap<>()).put(key, property);
        }
        @Override public String getPage(String id) throws IOException {
            ObjectNode page = pages.get(id); if (page == null) throw new ConfluenceApiException(404);
            return M.writeValueAsString(page);
        }
        @Override public String getContentProperty(String id, String key) throws IOException {
            ObjectNode property = properties.getOrDefault(id, Map.of()).get(key);
            if (property == null) throw new ConfluenceApiException(404);
            return M.writeValueAsString(property);
        }
        @Override public String createPage(String payload) throws IOException {
            JsonNode in = M.readTree(payload); String id = String.valueOf(nextId++);
            ObjectNode page = M.createObjectNode(); page.put("id", id); page.put("type", "page"); page.put("title", in.path("title").asText());
            page.set("space", in.path("space").deepCopy()); page.putObject("version").put("number", 1);
            page.set("body", in.path("body").deepCopy()); page.set("ancestors", in.path("ancestors").deepCopy());
            page.putObject("_links").put("webui", "/pages/viewpage.action?pageId=" + id);
            pages.put(id, page); return M.writeValueAsString(page);
        }
        @Override public String createContentProperty(String id, String payload) { throw new UnsupportedOperationException(); }
        @Override public String updateContentProperty(String id, String key, String payload) { throw new UnsupportedOperationException(); }
        @Override public String updatePage(String id, String payload) { throw new UnsupportedOperationException(); }
        @Override public String deletePage(String id) { throw new UnsupportedOperationException(); }
        @Override public String listChildPages(String p, int s, int l) { return "{\"results\":[]}"; }
        @Override public String listAttachments(String p, int s, int l) { return "{\"results\":[]}"; }
        @Override public String absoluteConfluenceUrl(String url) { return "http://localhost:8090" + url; }
    }
}
