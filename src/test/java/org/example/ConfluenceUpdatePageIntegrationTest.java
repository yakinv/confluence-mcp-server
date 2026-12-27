package org.example;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import org.example.config.ConfluenceConfig;
import org.example.service.PageService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import static org.junit.jupiter.api.Assertions.*;

/** Opt-in integration test. Creates and updates a real page in the configured test space. */
class ConfluenceUpdatePageIntegrationTest {
    private final ObjectMapper mapper = JsonMapper.shared();

    @Test
    @EnabledIfEnvironmentVariable(named = "CONFLUENCE_INTEGRATION_TEST", matches = "true")
    void createsUpdatesReadsBackAndCleansPage() throws Exception {
        ConfluenceClient client = new ConfluenceClient(ConfluenceConfig.fromEnvironment());
        PageService service = new PageService(client, requiredEnv("CONFLUENCE_TEST_DRAFTS_PARENT_ID"));
        String suffix = Long.toString(System.currentTimeMillis());
        String title = "MCP update integration test " + suffix;
        String initialContent = "<p>Initial integration content " + suffix + "</p>";
        String updatedContent = "<p>Updated integration content " + suffix + "</p>";
        String pageId = null;
        boolean verified = false;
        try {
            var created = service.createPage(title, initialContent, false);
            assertTrue(created.created()); assertNotNull(created.id());
            pageId = created.id();
            assertNotNull(created.version(), "Confluence should return the initial page version");
            var updated = service.updatePage(pageId, null, updatedContent, false);
            assertTrue(updated.updated()); assertEquals(pageId, updated.pageId());
            assertEquals(created.version() + 1, updated.version());
            JsonNode page = mapper.readTree(client.getPage(pageId));
            assertEquals(pageId, page.path("id").asText());
            assertEquals(updated.version().intValue(), page.path("version").path("number").asInt());
            assertEquals(title, page.path("title").asText());
            assertTrue(page.path("body").path("storage").path("value").asText().contains(updatedContent));
            verified = true;
        } finally {
            cleanup(client, pageId, verified);
        }
    }

    private static void cleanup(ConfluenceClient client, String pageId, boolean verified) throws Exception {
        if (pageId == null) return;
        if (!verified) {
            System.err.println("ConfluenceUpdatePageIntegrationTest retained page for diagnosis: page_id=" + pageId);
            return;
        }
        client.deletePage(pageId);
        try { client.getPage(pageId); fail("Expected successful test page to be deleted"); }
        catch (ConfluenceApiException e) { assertEquals(404, e.statusCode()); }
    }

    private static String requiredEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Set " + name + " to run the integration test");
        }
        return value.trim();
    }
}
