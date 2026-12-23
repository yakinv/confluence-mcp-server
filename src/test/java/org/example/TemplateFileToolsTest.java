package org.example;

import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpSchema;
import org.example.confirmation.ConfirmationOutcome;
import org.example.confirmation.ConfirmationResult;
import org.example.confirmation.UserConfirmationProvider;
import org.example.service.TemplateFileService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Exercises the template file tool factories: argument parsing and the
 * export success path against a temporary files directory.
 */
class TemplateFileToolsTest {

    private static McpSchema.CallToolResult invoke(McpServerFeatures.SyncToolSpecification spec,
                                                   String toolName, Map<String, Object> args) {
        McpSchema.CallToolRequest request =
                McpSchema.CallToolRequest.builder(toolName).arguments(args).build();
        return spec.callHandler().apply(null, request);
    }

    private static String text(McpSchema.CallToolResult result) {
        return ((McpSchema.TextContent) result.content().get(0)).text();
    }

    private static UserConfirmationProvider declined() {
        return request -> ConfirmationResult.of(ConfirmationOutcome.DECLINED_BY_USER);
    }

    // --- export_template ---

    @Test
    void exportTemplateWritesFileForTemplatePage(@TempDir Path dir) throws Exception {
        TestConfluenceClient client = new TestConfluenceClient();
        client.stubPage("10", "{\"type\":\"page\",\"id\":\"10\",\"title\":\"T\","
                + "\"body\":{\"storage\":{\"value\":\"<p>x</p>\"}},\"ancestors\":[{\"id\":\"99\"}]}");
        TemplateFileService service = new TemplateFileService(client, "99", dir.toString());

        McpSchema.CallToolResult result =
                invoke(ConfluenceMcpServer.createExportTemplateTool(service), "export_template",
                        Map.of("page_id", "10", "file_path", "out.json"));

        assertFalse(result.isError());
        assertTrue(text(result).contains("\"success\":true"));
        assertTrue(Files.exists(dir.resolve("out.json")));
    }

    @Test
    void exportTemplateRejectsMissingPageId(@TempDir Path dir) throws Exception {
        TestConfluenceClient client = new TestConfluenceClient();
        TemplateFileService service = new TemplateFileService(client, "99", dir.toString());

        McpSchema.CallToolResult result =
                invoke(ConfluenceMcpServer.createExportTemplateTool(service), "export_template",
                        Map.of("file_path", "out.json"));

        assertTrue(result.isError());
        assertTrue(text(result).contains("page_id"));
    }

    @Test
    void exportTemplateRejectsMissingFilePath(@TempDir Path dir) throws Exception {
        TestConfluenceClient client = new TestConfluenceClient();
        TemplateFileService service = new TemplateFileService(client, "99", dir.toString());

        McpSchema.CallToolResult result =
                invoke(ConfluenceMcpServer.createExportTemplateTool(service), "export_template",
                        Map.of("page_id", "10"));

        assertTrue(result.isError());
        assertTrue(text(result).contains("file_path"));
    }

    // --- import_template ---

    @Test
    void importTemplateRejectsMissingFilePath(@TempDir Path dir) throws Exception {
        TestConfluenceClient client = new TestConfluenceClient();
        TemplateFileService service = new TemplateFileService(client, "99", dir.toString());

        McpSchema.CallToolResult result =
                invoke(ConfluenceMcpServer.createImportTemplateTool(service, exchange -> declined()),
                        "import_template", Map.of("mode", "create"));

        assertTrue(result.isError());
        assertTrue(text(result).contains("file_path"));
    }

    @Test
    void importTemplateRejectsMissingMode(@TempDir Path dir) throws Exception {
        TestConfluenceClient client = new TestConfluenceClient();
        TemplateFileService service = new TemplateFileService(client, "99", dir.toString());

        McpSchema.CallToolResult result =
                invoke(ConfluenceMcpServer.createImportTemplateTool(service, exchange -> declined()),
                        "import_template", Map.of("file_path", "in.json"));

        assertTrue(result.isError());
        assertTrue(text(result).contains("mode"));
    }
}
