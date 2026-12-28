package org.example;

import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpSchema;
import org.example.confirmation.ConfirmationOutcome;
import org.example.confirmation.ConfirmationResult;
import org.example.confirmation.UserConfirmationProvider;
import org.example.service.DraftDiscardService;
import org.example.service.DocumentUpdateService;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Exercises the document-update and draft-discard tool factories: argument
 * parsing and the wiring of the confirmation provider.
 */
class UpdateToolsTest {

    private static McpSchema.CallToolResult invoke(McpServerFeatures.SyncToolSpecification spec,
                                                   String toolName, Map<String, Object> args) {
        McpSchema.CallToolRequest request =
                McpSchema.CallToolRequest.builder(toolName).arguments(args).build();
        return spec.callHandler().apply(null, request);
    }

    private static String text(McpSchema.CallToolResult result) {
        return ((McpSchema.TextContent) result.content().get(0)).text();
    }

    private static UserConfirmationProvider provider(ConfirmationResult result) {
        return request -> result;
    }

    // --- create_document_update ---

    @Test
    void createDocumentUpdateRejectsMissingSourcePageId() {
        TestConfluenceClient client = new TestConfluenceClient();
        DocumentUpdateService service = new DocumentUpdateService(client, "555001");

        McpSchema.CallToolResult result =
                invoke(ConfluenceMcpServer.createCreateDocumentUpdateTool(service),
                        "create_document_update", Map.of("change_summary", "Fix typo"));

        assertTrue(result.isError());
        assertTrue(text(result).contains("source_page_id"));
    }

    @Test
    void createDocumentUpdateRejectsMissingChangeSummary() {
        TestConfluenceClient client = new TestConfluenceClient();
        DocumentUpdateService service = new DocumentUpdateService(client, "555001");

        McpSchema.CallToolResult result =
                invoke(ConfluenceMcpServer.createCreateDocumentUpdateTool(service),
                        "create_document_update", Map.of("source_page_id", "123"));

        assertTrue(result.isError());
        assertTrue(text(result).contains("change_summary"));
    }

    @Test
    void createDocumentUpdateRejectsNonNumericSourcePageId() {
        TestConfluenceClient client = new TestConfluenceClient();
        DocumentUpdateService service = new DocumentUpdateService(client, "555001");

        McpSchema.CallToolResult result =
                invoke(ConfluenceMcpServer.createCreateDocumentUpdateTool(service),
                        "create_document_update",
                        Map.of("source_page_id", "abc", "change_summary", "Fix typo"));

        // Reaches the service, which validates the id and reports INVALID_ARGUMENT.
        assertFalse(result.isError());
        assertTrue(text(result).contains("INVALID_ARGUMENT"));
    }

    // --- approve_document_update ---

    @Test
    void approveDocumentUpdateRejectsMissingWorkingPageId() {
        TestConfluenceClient client = new TestConfluenceClient();
        DocumentUpdateService service = new DocumentUpdateService(client, "555001");

        McpSchema.CallToolResult result =
                invoke(ConfluenceMcpServer.createApproveDocumentUpdateTool(service,
                                exchange -> provider(ConfirmationResult.of(ConfirmationOutcome.DECLINED_BY_USER))),
                        "approve_document_update", Map.of());

        assertTrue(result.isError());
        assertTrue(text(result).contains("working_page_id"));
    }

    // --- discard_document_draft ---

    @Test
    void discardDocumentDraftRejectsMissingPageId() {
        TestConfluenceClient client = new TestConfluenceClient();
        DraftDiscardService service = new DraftDiscardService(client, "555001");

        McpSchema.CallToolResult result =
                invoke(ConfluenceMcpServer.createDiscardDocumentDraftTool(service,
                                exchange -> provider(ConfirmationResult.of(ConfirmationOutcome.DECLINED_BY_USER))),
                        "discard_document_draft", Map.of());

        assertTrue(result.isError());
        assertTrue(text(result).contains("page_id"));
    }

    @Test
    void discardDocumentDraftStopsWithoutDeletingWhenDeclined() {
        TestConfluenceClient client = new TestConfluenceClient();
        client.stubPage("555001", "{\"id\":\"555001\",\"type\":\"page\",\"space\":{\"key\":\"DEV\"}}");
        client.stubPage("777", "{\"type\":\"page\",\"id\":\"777\",\"title\":\"Draft\","
                + "\"body\":{\"storage\":{\"value\":\"draft\"}},\"space\":{\"key\":\"DEV\"},\"version\":{\"number\":1},\"ancestors\":[{\"id\":\"555001\"}]}");
        client.stubError("getContentProperty", 404);
        DraftDiscardService service = new DraftDiscardService(client, "555001");

        McpSchema.CallToolResult result =
                invoke(ConfluenceMcpServer.createDiscardDocumentDraftTool(service,
                                exchange -> provider(ConfirmationResult.of(ConfirmationOutcome.DECLINED_BY_USER))),
                        "discard_document_draft", Map.of("page_id", "777"));

        assertFalse(result.isError());
        assertTrue(text(result).contains("DECLINED_BY_USER"), text(result));
        assertNull(client.calls.get("deletePage"), "a declined confirmation must not delete the page");
    }
}
