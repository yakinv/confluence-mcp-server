package org.example;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import org.example.config.ConfluenceConfig;
import org.example.confirmation.ConfirmationOutcome;
import org.example.confirmation.ConfirmationResult;
import org.example.confirmation.UserConfirmationProvider;
import org.example.model.DocumentUpdateResult;
import org.example.service.DocumentUpdateService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** Live test for the simplified working-copy update workflow. */
class ConfluenceDocumentUpdateIT {
    private static final ObjectMapper M = JsonMapper.shared();

    @Test
    @EnabledIfEnvironmentVariable(named = "CONFLUENCE_INTEGRATION_TEST", matches = "true")
    void explicitlyOverwritesChangedSourceAndCleansWorkingCopy() throws Exception {
        String spaceKey = requiredEnv("CONFLUENCE_TEST_SPACE_KEY");
        String draftsParentId = requiredEnv("CONFLUENCE_TEST_DRAFTS_PARENT_ID");
        ConfluenceClient client = new ConfluenceClient(ConfluenceConfig.fromEnvironment());
        JsonNode parent = M.readTree(client.getPage(draftsParentId));
        assertEquals("page", parent.path("type").asText());
        assertEquals(spaceKey, parent.path("space").path("key").asText());

        String run = UUID.randomUUID().toString();
        String sourceId = null;
        String workingId = null;
        boolean verified = false;
        try {
            ObjectNode create = M.createObjectNode();
            create.put("type", "page");
            create.put("title", "MCP update flow IT " + run);
            create.putObject("space").put("key", spaceKey);
            create.putObject("body").putObject("storage").put("value", "<p>Baseline " + run + "</p>")
                    .put("representation", "storage");
            create.putArray("ancestors").addObject().put("id", draftsParentId);
            JsonNode sourceCreated = M.readTree(client.createPage(M.writeValueAsString(create)));
            sourceId = sourceCreated.path("id").asText();
            assertTrue(sourceId.matches("\\d+"));

            DocumentUpdateService service = new DocumentUpdateService(client, draftsParentId);
            DocumentUpdateResult created = service.createDocumentUpdate(sourceId, "Live overwrite confirmation test");
            workingId = created.working_page_id();
            assertTrue(created.success(), created.error_message());
            assertTrue(workingId != null && workingId.matches("\\d+"));

            JsonNode working = M.readTree(client.getPage(workingId));
            ObjectNode workingEdit = pageUpdatePayload(working, "Updated title " + run,
                    "<p>Approved copy " + run + "</p>");
            client.updatePage(workingId, M.writeValueAsString(workingEdit));

            JsonNode currentSource = M.readTree(client.getPage(sourceId));
            ObjectNode externalEdit = pageUpdatePayload(currentSource, "External source edit " + run,
                    "<p>External source content " + run + "</p>");
            client.updatePage(sourceId, M.writeValueAsString(externalEdit));

            AtomicInteger confirmations = new AtomicInteger();
            UserConfirmationProvider provider = request -> {
                confirmations.incrementAndGet();
                assertEquals("approve_document_update_overwrite", request.operationType());
                assertTrue(request.consequences().stream().anyMatch(x -> x.contains("будут потеряны")));
                return ConfirmationResult.of(ConfirmationOutcome.CONFIRMED, "accept", Map.of("decision", "confirm"));
            };
            DocumentUpdateResult applied = service.approveDocumentUpdate(workingId, provider);
            assertTrue(applied.success(), applied.error_message());
            assertTrue(applied.applied());
            assertTrue(applied.working_copy_deleted());
            assertEquals(1, confirmations.get(), "Only one overwrite confirmation is requested");

            JsonNode finalSource = M.readTree(client.getPage(sourceId));
            assertEquals("Updated title " + run, finalSource.path("title").asText());
            assertEquals("<p>Approved copy " + run + "</p>",
                    finalSource.path("body").path("storage").path("value").asText());
            assertTrue(containsAncestor(finalSource, draftsParentId), "The original's parent hierarchy must be preserved");
            assertPageMissing(client, workingId);
            verified = true;
        } finally {
            if (verified && sourceId != null) {
                client.deletePage(sourceId);
                assertPageMissing(client, sourceId);
            } else {
                System.err.println("ConfluenceDocumentUpdateIT retained pages for diagnosis: source_page_id="
                        + sourceId + ", working_page_id=" + workingId);
            }
        }
    }

    private static ObjectNode pageUpdatePayload(JsonNode current, String title, String body) {
        ObjectNode payload = M.createObjectNode();
        payload.put("id", current.path("id").asText());
        payload.put("type", "page");
        payload.put("title", title);
        payload.set("space", current.path("space").deepCopy());
        payload.putObject("body").putObject("storage").put("value", body).put("representation", "storage");
        payload.putObject("version").put("number", current.path("version").path("number").asInt() + 1);
        // ancestors deliberately omitted to preserve the existing hierarchy.
        return payload;
    }

    private static boolean containsAncestor(JsonNode page, String parentId) {
        JsonNode ancestors = page.path("ancestors");
        if (!ancestors.isArray()) return false;
        for (JsonNode ancestor : ancestors) if (parentId.equals(ancestor.path("id").asText())) return true;
        return false;
    }

    private static void assertPageMissing(ConfluenceClient client, String pageId) throws Exception {
        try {
            client.getPage(pageId);
            fail("Expected page " + pageId + " to be in the Confluence trash");
        } catch (ConfluenceApiException e) {
            assertEquals(404, e.statusCode());
        }
    }

    private static String requiredEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException("Missing environment variable " + name);
        return value.trim();
    }
}
