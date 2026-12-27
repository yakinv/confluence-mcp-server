package org.example;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpSchema;
import org.example.config.ConfluenceConfig;
import org.example.service.PageService;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class UpdatePageToolDiagnosticsTest {
    private static final ObjectMapper MAPPER = JsonMapper.shared();

    @Test
    void versionConflictReturnsDiagnosticJsonWithErrorFlag() throws Exception {
        McpServerFeatures.SyncToolSpecification spec = ConfluenceMcpServer.createUpdatePageTool(
                new PageService(new FailingClient(new ConfluenceApiException(409))));

        McpSchema.CallToolResult result = invoke(spec, Map.of("page_id", "123", "content", "<p>x</p>"));

        assertTrue(result.isError());
        JsonNode diagnostic = MAPPER.readTree(((McpSchema.TextContent) result.content().get(0)).text());
        assertEquals("VERSION_CONFLICT", diagnostic.path("error_code").asText());
        assertEquals("123", diagnostic.path("page_id").asText());
        assertFalse(diagnostic.path("retryable").asBoolean(true));
        assertTrue(diagnostic.path("message").asText().contains("409"));
    }

    @Test
    void networkFailureOnPutReturnsUpdateOutcomeUnknownDiagnostic() throws Exception {
        McpServerFeatures.SyncToolSpecification spec = ConfluenceMcpServer.createUpdatePageTool(
                new PageService(new FailingClient(new IOException("connection reset"))));

        McpSchema.CallToolResult result = invoke(spec, Map.of("page_id", "123", "content", "<p>x</p>"));

        assertTrue(result.isError());
        JsonNode diagnostic = MAPPER.readTree(((McpSchema.TextContent) result.content().get(0)).text());
        assertEquals("UPDATE_OUTCOME_UNKNOWN", diagnostic.path("error_code").asText());
        assertEquals("123", diagnostic.path("page_id").asText());
        assertFalse(diagnostic.path("retryable").asBoolean(true));
    }

    @Test
    void genericValidationFailureKeepsPlainErrorText() {
        McpServerFeatures.SyncToolSpecification spec = ConfluenceMcpServer.createUpdatePageTool(
                new PageService(new FailingClient(new IOException("unused"))));

        McpSchema.CallToolResult result = invoke(spec, Map.of("page_id", "abc", "content", "<p>x</p>"));

        assertTrue(result.isError());
        String text = ((McpSchema.TextContent) result.content().get(0)).text();
        assertTrue(text.contains("Confluence MCP error"));
    }

    private static McpSchema.CallToolResult invoke(McpServerFeatures.SyncToolSpecification spec, Map<String, Object> args) {
        McpSchema.CallToolRequest request = McpSchema.CallToolRequest.builder("update_page")
                .arguments(args)
                .build();
        return spec.callHandler().apply(null, request);
    }

    private static final class FailingClient extends ConfluenceClient {
        private final IOException putFailure;

        private FailingClient(IOException putFailure) {
            super(new ConfluenceConfig("http://localhost", "test-token",
                    Duration.ofSeconds(1), Duration.ofSeconds(1), 10));
            this.putFailure = putFailure;
        }

        @Override
        public String getPage(String pageId) throws IOException {
            return "{\"id\":\"123\",\"title\":\"Existing title\",\"space\":{\"key\":\"DEV\"},\"version\":{\"number\":4}}";
        }

        @Override
        public String getContentProperty(String pageId, String propertyKey) throws IOException {
            throw new ConfluenceApiException(404);
        }

        @Override
        public String updatePage(String pageId, String jsonPayload) throws IOException {
            throw putFailure;
        }
    }
}
