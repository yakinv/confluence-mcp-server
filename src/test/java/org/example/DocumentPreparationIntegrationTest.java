package org.example;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import org.example.config.ConfluenceConfig;
import org.example.service.PageService;
import org.example.service.DocumentCreationService;
import org.example.service.TemplateService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Opt-in end-to-end integration test for template discovery and the draft
 * create/update workflow. The deterministic test content stands in for the
 * document that an LLM would prepare from the selected template instructions.
 */
class DocumentPreparationIntegrationTest {
    private static final ObjectMapper MAPPER = JsonMapper.shared();

    @Test
    @EnabledIfEnvironmentVariable(named = "CONFLUENCE_INTEGRATION_TEST", matches = "true")
    void discoversTemplateCreatesOrdinaryPageUpdatesAndCleansItUp() throws Exception {
        String spaceKey = requiredEnv("CONFLUENCE_TEST_SPACE_KEY");
        String catalogRootId = requiredEnv("CONFLUENCE_TEST_TEMPLATES_ROOT_ID");
        String draftsParentId = requiredEnv("CONFLUENCE_TEST_DRAFTS_PARENT_ID");

        ConfluenceClient client = new ConfluenceClient(ConfluenceConfig.fromEnvironment());
        TemplateService templateService = new TemplateService(client);
        JsonNode catalog = MAPPER.readTree(templateService.listTemplates(catalogRootId, 0, 100));
        JsonNode results = catalog.path("results");
        assertTrue(results.isArray(), "Template catalog response must contain a results array");
        assertFalse(results.isEmpty(), "No templates were found in the configured test catalog");

        List<JsonNode> matchingTemplates = new ArrayList<>();
        for (JsonNode candidate : results) {
            String templateId = candidate.path("id").asText("");
            assertFalse(templateId.isBlank(), "Catalog entry must have a page ID");
            assertTrue(templateService.isTemplatePage(templateId, catalogRootId),
                    "TemplateService returned a page outside the templates hierarchy: " + templateId);
            matchingTemplates.add(candidate);
        }
        assertFalse(matchingTemplates.isEmpty(), "No template is available in the configured hierarchy");

        JsonNode selectedTemplate = matchingTemplates.get(0);
        String templateId = selectedTemplate.path("id").asText();
        String templateTitle = selectedTemplate.path("title").asText("");
        JsonNode templatePage = MAPPER.readTree(client.getPage(templateId));
        int templateVersion = templatePage.path("version").path("number").asInt();
        String templateInstructions = templatePage.path("body").path("storage").path("value").asText("");
        assertFalse(templateTitle.isBlank());
        assertFalse(templateInstructions.isBlank());
        assertEquals(spaceKey, templatePage.path("space").path("key").asText());

        String suffix = Long.toString(System.currentTimeMillis());
        String draftTitle = "MCP document preparation integration test " + suffix;
        String initialContent = "<h1>Integration test document</h1>"
                + "<p>Prepared using template: " + escapeXml(templateTitle) + "</p>"
                + "<p>Initial deterministic test content " + suffix + "</p>";
        String updatedContent = initialContent
                + "<h2>Verification</h2><p>Updated deterministic test content " + suffix + "</p>";

        String pageId = null;
        boolean verified = false;
        try {
            DocumentCreationService creation = new DocumentCreationService(client, draftsParentId, catalogRootId);
            var created = creation.createDocument(draftTitle, templateId, templateVersion, initialContent, false);
            assertTrue(created.success(), created.error_message());
            pageId = created.page_id();
            assertNotNull(pageId);
            assertEquals(spaceKey, created.space_key());
            assertNotNull(created.page_version());

            JsonNode createdPage = MAPPER.readTree(client.getPage(pageId));
            assertEquals(pageId, createdPage.path("id").asText());
            assertEquals(draftTitle, createdPage.path("title").asText());
            assertEquals(spaceKey, createdPage.path("space").path("key").asText());
            assertTrue(createdPage.path("body").path("storage").path("value").asText()
                    .contains("Prepared using template: " + escapeXml(templateTitle)));
            assertPropertyMissing(client, pageId, "ai-document");
            assertPropertyMissing(client, pageId, "ai-document-status-history");

            PageService pageService = new PageService(client, draftsParentId);
            var updated = pageService.updatePage(pageId, null, updatedContent, false);
            assertTrue(updated.updated());
            assertEquals(pageId, updated.pageId());
            assertEquals(created.page_version() + 1, updated.version());

            JsonNode finalPage = MAPPER.readTree(client.getPage(pageId));
            assertEquals(updated.version().intValue(), finalPage.path("version").path("number").asInt());
            String finalContent = finalPage.path("body").path("storage").path("value").asText();
            assertTrue(finalContent.contains("Updated deterministic test content " + suffix));
            assertTrue(finalContent.contains("<h2>Verification</h2>"));
            verified = true;
        } finally {
            if (verified && pageId != null) {
                client.deletePage(pageId);
                try {
                    client.getPage(pageId);
                    fail("Created test page should be deleted after a successful test");
                } catch (ConfluenceApiException e) {
                    assertEquals(404, e.statusCode());
                }
            } else if (pageId != null) {
                System.err.println("DocumentPreparationIntegrationTest retained page for diagnosis: page_id=" + pageId);
            }
        }
    }

    private static void assertPropertyMissing(ConfluenceClient client, String pageId, String key) throws Exception {
        try {
            client.getContentProperty(pageId, key);
            fail("Expected page " + pageId + " not to contain Content Property " + key);
        } catch (ConfluenceApiException e) {
            assertEquals(404, e.statusCode());
        }
    }

    private static String requiredEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Set " + name + " to run this integration test");
        }
        return value.trim();
    }

    private static String escapeXml(String value) {
        return value.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }
}
