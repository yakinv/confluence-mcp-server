
package org.example;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import io.modelcontextprotocol.spec.McpSchema;
import org.example.service.TemplateService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ListTemplatesToolIntegrationTest {

    private static final ObjectMapper MAPPER = JsonMapper.shared();

    @Test
    @EnabledIfEnvironmentVariable(
            named = "CONFLUENCE_INTEGRATION_TEST",
            matches = "true"
    )
    void listsTemplatesByHierarchyThroughMcpHandler() throws Exception {

        String rootPageId =
                System.getenv("CONFLUENCE_TEST_TEMPLATES_ROOT_ID");

        assertNotNull(rootPageId,
                "CONFLUENCE_TEST_TEMPLATES_ROOT_ID must be configured");

        assertFalse(rootPageId.isBlank(),
                "CONFLUENCE_TEST_TEMPLATES_ROOT_ID must not be blank");

        ConfluenceClient client = new ConfluenceClient();
        TemplateService templateService = new TemplateService(client);

        var specification =
                ConfluenceMcpServer.createListTemplatesTool(
                        () -> rootPageId,
                        templateService::listTemplates
                );

        McpSchema.CallToolRequest request =
                McpSchema.CallToolRequest.builder("list_templates")
                        .arguments(Map.of(
                                "start", 0,
                                "limit", 25
                        ))
                        .build();

        McpSchema.CallToolResult result =
                specification.callHandler().apply(null, request);

        assertFalse(result.isError(),
                "MCP tool returned an error: " + result.content());

        assertFalse(result.content().isEmpty(),
                "MCP tool returned empty content");

        String response =
                ((McpSchema.TextContent) result.content().get(0)).text();

        JsonNode json = MAPPER.readTree(response);
        JsonNode templates = json.path("results");

        assertTrue(templates.isArray(),
                "Response must contain a results array");

        assertTrue(templates.size() > 0,
                "No templates found in the catalog");

        boolean expectedTemplateFound = false;

        for (JsonNode template : templates) {
            if ("2129923".equals(template.path("id").asText())) {
                expectedTemplateFound = true;
                break;
            }
        }

        assertTrue(expectedTemplateFound,
                "Expected template 2129923 was not found");

    }
}
