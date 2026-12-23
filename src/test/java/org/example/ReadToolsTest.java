package org.example;

import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpSchema;
import org.example.service.TemplateService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Exercises the read-only MCP tool factories through their call handlers:
 * argument parsing, delegation to the gateway and error handling.
 */
class ReadToolsTest {

    private static McpSchema.CallToolResult invoke(McpServerFeatures.SyncToolSpecification spec,
                                                   String toolName, Map<String, Object> args) {
        McpSchema.CallToolRequest request =
                McpSchema.CallToolRequest.builder(toolName).arguments(args).build();
        return spec.callHandler().apply(null, request);
    }

    private static String text(McpSchema.CallToolResult result) {
        return ((McpSchema.TextContent) result.content().get(0)).text();
    }

    // --- search_pages ---

    @Test
    void searchPagesDelegatesQueryAndReturnsResult() {
        TestConfluenceClient client = new TestConfluenceClient();
        client.stub("searchPages", "{\"results\":[]}");

        McpSchema.CallToolResult result =
                invoke(ConfluenceMcpServer.createSearchPagesTool(client), "search_pages", Map.of("query", "roadmap"));

        assertFalse(result.isError());
        assertEquals("roadmap", client.calls.get("searchPages"));
        assertEquals("{\"results\":[]}", text(result));
    }

    @Test
    void searchPagesRejectsMissingQuery() {
        TestConfluenceClient client = new TestConfluenceClient();

        McpSchema.CallToolResult result =
                invoke(ConfluenceMcpServer.createSearchPagesTool(client), "search_pages", Map.of());

        assertTrue(result.isError());
        assertTrue(text(result).contains("query"));
    }

    // --- list_pages ---

    @Test
    void listPagesDelegatesPagination() {
        TestConfluenceClient client = new TestConfluenceClient();
        client.stub("listPagesInSpaceOfParent", "{\"results\":[]}");

        McpSchema.CallToolResult result =
                invoke(ConfluenceMcpServer.createListPagesTool(client, "555001"), "list_pages",
                        Map.of("start", 5, "limit", 10));

        assertFalse(result.isError());
        assertEquals(List.of("555001", 5, 10), client.calls.get("listPagesInSpaceOfParent"));
    }

    @Test
    void listPagesUsesDefaultPagination() {
        TestConfluenceClient client = new TestConfluenceClient();
        client.stub("listPagesInSpaceOfParent", "{}");

        McpSchema.CallToolResult result =
                invoke(ConfluenceMcpServer.createListPagesTool(client, "555001"), "list_pages", Map.of());

        assertFalse(result.isError());
        assertEquals(List.of("555001", 0, 25), client.calls.get("listPagesInSpaceOfParent"));
    }

    @Test
    void listPagesRejectsUnconfiguredParent() {
        TestConfluenceClient client = new TestConfluenceClient();

        McpSchema.CallToolResult result =
                invoke(ConfluenceMcpServer.createListPagesTool(client, null), "list_pages", Map.of());

        assertTrue(result.isError());
    }

    @Test
    void listPagesRejectsNonIntegerLimit() {
        TestConfluenceClient client = new TestConfluenceClient();

        McpSchema.CallToolResult result =
                invoke(ConfluenceMcpServer.createListPagesTool(client, "555001"), "list_pages",
                        Map.of("limit", "ten"));

        assertTrue(result.isError());
        assertTrue(text(result).contains("limit"));
    }

    // --- get_page ---

    @Test
    void getPageDelegatesPageId() {
        TestConfluenceClient client = new TestConfluenceClient();
        client.stub("getPage", "{\"id\":\"123\"}");

        McpSchema.CallToolResult result =
                invoke(ConfluenceMcpServer.createGetPageTool(client), "get_page", Map.of("page_id", "123"));

        assertFalse(result.isError());
        assertEquals("123", client.calls.get("getPage"));
    }

    @Test
    void getPageRejectsMissingId() {
        TestConfluenceClient client = new TestConfluenceClient();

        McpSchema.CallToolResult result =
                invoke(ConfluenceMcpServer.createGetPageTool(client), "get_page", Map.of());

        assertTrue(result.isError());
        assertTrue(text(result).contains("page_id"));
    }

    // --- list_page_versions ---

    @Test
    void listPageVersionsDelegatesArguments() {
        TestConfluenceClient client = new TestConfluenceClient();
        client.stub("listPageVersions", "{\"results\":[]}");

        McpSchema.CallToolResult result =
                invoke(ConfluenceMcpServer.createListPageVersionsTool(client), "list_page_versions",
                        Map.of("page_id", "123", "start", 2, "limit", 7));

        assertFalse(result.isError());
        assertEquals(List.of("123", 2, 7), client.calls.get("listPageVersions"));
    }

    @Test
    void listPageVersionsRejectsMissingPageId() {
        TestConfluenceClient client = new TestConfluenceClient();

        McpSchema.CallToolResult result =
                invoke(ConfluenceMcpServer.createListPageVersionsTool(client), "list_page_versions", Map.of());

        assertTrue(result.isError());
    }

    // --- get_page_version ---

    @Test
    void getPageVersionDelegatesArguments() {
        TestConfluenceClient client = new TestConfluenceClient();
        client.stub("getPageVersion", "{\"id\":\"123\"}");

        McpSchema.CallToolResult result =
                invoke(ConfluenceMcpServer.createGetPageVersionTool(client), "get_page_version",
                        Map.of("page_id", "123", "version", 4));

        assertFalse(result.isError());
        assertEquals(List.of("123", 4), client.calls.get("getPageVersion"));
    }

    @Test
    void getPageVersionRejectsNonPositiveVersion() {
        TestConfluenceClient client = new TestConfluenceClient();

        McpSchema.CallToolResult result =
                invoke(ConfluenceMcpServer.createGetPageVersionTool(client), "get_page_version",
                        Map.of("page_id", "123", "version", 0));

        assertTrue(result.isError());
        assertTrue(text(result).contains("version"));
    }

    // --- get_page_template ---

    @Test
    void getPageTemplateReturnsPageInsideHierarchy() {
        TestConfluenceClient client = new TestConfluenceClient();
        client.stub("getPage", "{\"type\":\"page\",\"id\":\"777\",\"ancestors\":[{\"id\":\"100\"}]}");

        McpSchema.CallToolResult result =
                invoke(ConfluenceMcpServer.createGetPageTemplateTool(client, new TemplateService(client), () -> "100"),
                        "get_page_template", Map.of("page_id", "777"));

        assertFalse(result.isError());
        assertEquals("777", client.calls.get("getPage"));
    }

    @Test
    void getPageTemplateRejectsPageOutsideHierarchy() {
        TestConfluenceClient client = new TestConfluenceClient();
        client.stub("getPage", "{\"type\":\"page\",\"id\":\"777\",\"ancestors\":[{\"id\":\"999\"}]}");

        McpSchema.CallToolResult result =
                invoke(ConfluenceMcpServer.createGetPageTemplateTool(client, new TemplateService(client), () -> "100"),
                        "get_page_template", Map.of("page_id", "777"));

        assertTrue(result.isError());
    }

    @Test
    void getPageTemplateRejectsMissingPageId() {
        TestConfluenceClient client = new TestConfluenceClient();

        McpSchema.CallToolResult result =
                invoke(ConfluenceMcpServer.createGetPageTemplateTool(client, new TemplateService(client), () -> "100"),
                        "get_page_template", Map.of());

        assertTrue(result.isError());
    }
}
