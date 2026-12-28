package org.example;

import com.sun.net.httpserver.HttpServer;
import org.example.config.ConfluenceConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.util.Map;
import io.modelcontextprotocol.spec.McpSchema;
import java.net.InetSocketAddress;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ConfluenceClientTest {
    private HttpServer server;
    private String baseUrl;
    private final AtomicReference<String> lastPath = new AtomicReference<>();
    private final AtomicReference<String> lastListPagesPath = new AtomicReference<>();
    private final AtomicReference<String> lastAuthorization = new AtomicReference<>();
    private final AtomicReference<String> lastMethod = new AtomicReference<>();
    private final AtomicReference<String> lastRequestBody = new AtomicReference<>();
    private final AtomicInteger responseStatus = new AtomicInteger(404);
    private final AtomicReference<String> responseBody = new AtomicReference<>(
            "diagnostic secret that must not leak");
    private final AtomicReference<String> listPagesResponseBody = new AtomicReference<>();

    @BeforeEach
    void startServer() throws IOException {
        lastPath.set(null);
        lastListPagesPath.set(null);
        lastAuthorization.set(null);
        lastMethod.set(null);
        lastRequestBody.set(null);
        responseStatus.set(404);
        responseBody.set("diagnostic secret that must not leak");
        listPagesResponseBody.set(null);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            lastPath.set(exchange.getRequestURI().toString());
            if ("/rest/api/content".equals(exchange.getRequestURI().getPath())) {
                lastListPagesPath.set(exchange.getRequestURI().toString());
            }
            lastAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            lastMethod.set(exchange.getRequestMethod());
            lastRequestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String configuredBody = "/rest/api/content".equals(exchange.getRequestURI().getPath())
                    && listPagesResponseBody.get() != null
                    ? listPagesResponseBody.get()
                    : responseBody.get();
            byte[] body = configuredBody.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(responseStatus.get(), body.length);
            try (var output = exchange.getResponseBody()) {
                output.write(body);
            }
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void rejectsInvalidPageIdBeforeHttpCall() {
        ConfluenceClient client = client();
        assertThrows(IllegalArgumentException.class, () -> client.getPage("abc"));
        assertThrows(IllegalArgumentException.class, () -> client.getPage("12/3"));
    }

    @Test
    void listsHistoricalPageVersionsWithPagination() {
        assertThrows(ConfluenceApiException.class, () -> client().listPageVersions("123", 25, 10));
        assertEquals("GET", lastMethod.get());
        assertEquals("/rest/api/content/123/version?start=25&limit=10", lastPath.get());
    }

    @Test
    void rejectsInvalidVersionListArgumentsBeforeHttpCall() {
        ConfluenceClient client = client();
        assertThrows(IllegalArgumentException.class, () -> client.listPageVersions("bad/id", 0, 10));
        assertThrows(IllegalArgumentException.class, () -> client.listPageVersions("123", -1, 10));
        assertThrows(IllegalArgumentException.class, () -> client.listPageVersions("123", 0, 101));
        assertNull(lastPath.get());
    }

    @Test
    void readsExactHistoricalPageVersion() {
        assertThrows(ConfluenceApiException.class, () -> client().getPageVersion("123", 7));
        assertEquals("GET", lastMethod.get());
        assertTrue(lastPath.get().contains("status=historical"));
        assertTrue(lastPath.get().contains("version=7"));
        assertTrue(lastPath.get().contains("expand=body.storage,version,space"));
    }

    @Test
    void deletesPageUsingCurrentPageEndpoint() {
        assertThrows(ConfluenceApiException.class, () -> client().deletePage("123"));
        assertEquals("DELETE", lastMethod.get());
        assertEquals("/rest/api/content/123", lastPath.get());
    }

    @Test
    void rejectsInvalidHistoricalVersionBeforeHttpCall() {
        assertThrows(IllegalArgumentException.class, () -> client().getPageVersion("123", 0));
        assertNull(lastMethod.get());
    }

    @Test
    void mapsHttpStatusToSafeApiException() {
        ConfluenceApiException error = assertThrows(
                ConfluenceApiException.class,
                () -> client().getPage("123"));

        assertEquals(404, error.statusCode());
        assertTrue(error.getMessage().contains("HTTP 404"));
        assertFalse(error.getMessage().contains("diagnostic secret"));
        assertEquals("Bearer test-token", lastAuthorization.get());
    }

    @Test
    void searchEncodesQueryAndUsesConfiguredLimit() {
        ConfluenceClient client = clientWithSearchLimit(25);
        assertThrows(ConfluenceApiException.class, () -> client.searchPages("deploy guide"));

        assertNotNull(lastPath.get());
        assertTrue(lastPath.get().startsWith("/rest/api/content/search?cql="));
        assertTrue(lastPath.get().contains("limit=25"));
    }

    @Test
    void listsPagesWithSpaceAndPaginationParameters() {
        assertThrows(ConfluenceApiException.class, () -> client().listPages("DEV", 25, 10));
        assertNotNull(lastPath.get());
        assertTrue(lastPath.get().startsWith("/rest/api/content?"));
        assertTrue(lastPath.get().contains("spaceKey=DEV"));
        assertTrue(lastPath.get().contains("type=page"));
        assertTrue(lastPath.get().contains("start=25"));
        assertTrue(lastPath.get().contains("limit=10"));
        assertTrue(lastPath.get().contains("expand=space,version,_links"));
    }

    @Test
    void listsPagesFromSuccessfulResponse() throws IOException, InterruptedException {
        String json = """
                {"results":[{"id":"123","type":"page","title":"Deployment guide",
                  "space":{"key":"DOCS","name":"Documentation"},
                  "version":{"number":3},"_links":{"webui":"/display/DOCS/Deployment+guide"}}],
                 "start":0,"limit":10,"size":1,"_links":{"self":"/rest/api/content?spaceKey=DOCS"}}
                """;
        responseStatus.set(200);
        responseBody.set(json);

        String result = client().listPages("DOCS", 0, 10);

        assertEquals(json, result);
        assertNotNull(lastPath.get());
        assertTrue(lastPath.get().startsWith("/rest/api/content?"));
        assertTrue(lastPath.get().contains("spaceKey=DOCS"));
        assertEquals("Bearer test-token", lastAuthorization.get());
    }

    @Test
    void listsPagesUsingSpaceOfConfiguredDraftsParent() throws IOException, InterruptedException {
        responseStatus.set(200);
        responseBody.set("""
                {"id":"98765","type":"page","title":"Drafts","space":{"key":"SPC"}}
                """);
        String pagesJson = """
                {"results":[{"id":"child-1","type":"page","title":"A child page"}],"start":5,"limit":15,"size":1}
                """;
        listPagesResponseBody.set(pagesJson);

        String result = client().listPagesInSpaceOfParent("98765", 5, 15);

        assertEquals(pagesJson, result);
        String listPath = lastListPagesPath.get();
        assertNotNull(listPath, "Expected a request to the page-list endpoint; actual last request: " + lastPath.get());
        assertTrue(listPath.contains("spaceKey=SPC"), "Unexpected list_pages request: " + listPath);
        assertTrue(listPath.contains("start=5"), "Unexpected list_pages request: " + listPath);
        assertTrue(listPath.contains("limit=15"), "Unexpected list_pages request: " + listPath);
    }

    @Test
    void refusesToListPagesWhenDraftsParentHasNoSpaceKey() {
        responseStatus.set(200);
        responseBody.set("{\"id\":\"98765\",\"type\":\"page\",\"title\":\"Drafts\"}");

        IOException error = assertThrows(IOException.class,
                () -> client().listPagesInSpaceOfParent("98765", 0, 25));

        assertTrue(error.getMessage().contains("Could not determine the space"));
        assertTrue(lastPath.get().startsWith("/rest/api/content/98765?"));
    }

    @Test
    void refusesToListPagesWhenConfluenceReturnsDifferentParentId() {
        responseStatus.set(200);
        responseBody.set("{\"id\":\"11111\",\"type\":\"page\",\"space\":{\"key\":\"SPC\"}}");

        IOException error = assertThrows(IOException.class,
                () -> client().listPagesInSpaceOfParent("98765", 0, 25));

        assertTrue(error.getMessage().contains("unexpected page ID"));
        assertTrue(lastPath.get().startsWith("/rest/api/content/98765?"));
    }

    @Test
    void refusesToListPagesWhenDraftsParentIsNotAConfluencePage() {
        responseStatus.set(200);
        responseBody.set("{\"id\":\"98765\",\"type\":\"blogpost\",\"space\":{\"key\":\"SPC\"}}");

        IOException error = assertThrows(IOException.class,
                () -> client().listPagesInSpaceOfParent("98765", 0, 25));

        assertTrue(error.getMessage().contains("is not a Confluence page"));
        assertTrue(lastPath.get().startsWith("/rest/api/content/98765?"));
    }

    @Test
    void refusesToListPagesWhenDraftsParentResponseIsMalformedJson() {
        responseStatus.set(200);
        responseBody.set("not-json");

        IOException error = assertThrows(IOException.class,
                () -> client().listPagesInSpaceOfParent("98765", 0, 25));

        assertTrue(error.getMessage().contains("Could not parse"));
        assertTrue(lastPath.get().startsWith("/rest/api/content/98765?"));
    }

    @Test
    void rejectsInvalidDraftsParentIdBeforeHttpCall() {
        assertThrows(IllegalArgumentException.class,
                () -> client().listPagesInSpaceOfParent("bad/id", 0, 25));
        assertNull(lastPath.get());
    }

    @Test
    void rejectsInvalidListPagesArgumentsBeforeHttpCall() {
        ConfluenceClient client = client();
        assertThrows(IllegalArgumentException.class, () -> client.listPages("bad key", 0, 10));
        assertThrows(IllegalArgumentException.class, () -> client.listPages("DEV", -1, 10));
        assertThrows(IllegalArgumentException.class, () -> client.listPages("DEV", 0, 101));
        assertNull(lastPath.get());
    }

    @Test
    void listsTemplatesFromCatalogRootWithPagination() {
        assertThrows(ConfluenceApiException.class,
                () -> client().listTemplates("98765", 25, 10));

        assertEquals(
                "/rest/api/content/98765/child/page?start=25&limit=10&expand=space,version,_links",
                lastPath.get());
        assertEquals("Bearer test-token", lastAuthorization.get());
    }

    @Test
    void readsContentPropertyUsingDedicatedEndpoint() throws Exception {
        String json = """
            {
              "id": "2129933",
              "key": "ai-document-template",
              "value": {
                "schemaVersion": 1,
                "templateType": "technical-specification",
                "description": "Technical specification template",
                "active": true
              }
            }
            """;

        responseStatus.set(200);
        responseBody.set(json);

        String result = client().getContentProperty(
                "917507", "ai-document-template");

        assertEquals(json, result);
        assertEquals(
                "/rest/api/content/917507/property/ai-document-template",
                lastPath.get());
        assertEquals("Bearer test-token", lastAuthorization.get());
    }

    @Test
    void mapsContentPropertyNotFoundToApiException() {
        ConfluenceApiException error = assertThrows(
                ConfluenceApiException.class,
                () -> client().getContentProperty(
                        "917507", "ai-document-template"));

        assertEquals(404, error.statusCode());
        assertEquals(
                "/rest/api/content/917507/property/ai-document-template",
                lastPath.get());
    }

    @Test
    void rejectsInvalidContentPropertyArgumentsBeforeHttpCall() {
        ConfluenceClient client = client();

        assertThrows(
                IllegalArgumentException.class,
                () -> client.getContentProperty("abc", "ai-document-template"));

        assertThrows(
                IllegalArgumentException.class,
                () -> client.getContentProperty("123", "bad/key"));

        assertThrows(
                IllegalArgumentException.class,
                () -> client.getContentProperty("123", " "));

        assertNull(lastPath.get());
    }

    @Test
    void createsContentPropertyUsingPagePropertyCollectionEndpoint() throws Exception {
        responseStatus.set(200);
        responseBody.set("{\"id\":\"456\",\"key\":\"ai-document\"}");

        String result = client().createContentProperty("123", "{\"key\":\"ai-document\",\"value\":{}} ");

        assertEquals("{\"id\":\"456\",\"key\":\"ai-document\"}", result);
        assertEquals("POST", lastMethod.get());
        assertEquals("/rest/api/content/123/property", lastPath.get());
        assertTrue(lastRequestBody.get().contains("ai-document"));
        assertEquals("Bearer test-token", lastAuthorization.get());
    }

    @Test
    void updatesContentPropertyByKeyAndPropagatesVersionConflict() {
        responseStatus.set(409);

        ConfluenceApiException error = assertThrows(ConfluenceApiException.class,
                () -> client().updateContentProperty("123", "ai-document",
                        "{\"id\":\"456\",\"key\":\"ai-document\",\"version\":{\"number\":2},\"value\":{}}"));

        assertEquals(409, error.statusCode());
        assertEquals("PUT", lastMethod.get());
        assertEquals("/rest/api/content/123/property/ai-document", lastPath.get());
        assertTrue(lastRequestBody.get().contains("\"number\":2"));
    }

    @Test
    void rejectsInvalidContentPropertyWriteArgumentsBeforeHttpCall() {
        ConfluenceClient client = client();
        assertThrows(IllegalArgumentException.class,
                () -> client.createContentProperty("abc", "{}"));
        assertThrows(IllegalArgumentException.class,
                () -> client.createContentProperty("123", " "));
        assertThrows(IllegalArgumentException.class,
                () -> client.updateContentProperty("123", "bad/key", "{}"));
        assertNull(lastPath.get());
    }

    @Test
    void returnsTemplateListFromSuccessfulResponse() throws IOException, InterruptedException {
        String json = """
                {"results":[{"id":"123","type":"page","title":"Technical specification",
                  "space":{"key":"DOCS"},"version":{"number":4}}],
                 "start":0,"limit":25,"size":1}
                """;
        responseStatus.set(200);
        responseBody.set(json);

        assertEquals(json, client().listTemplates("98765", 0, 25));
        assertTrue(lastPath.get().startsWith("/rest/api/content/98765/child/page?"));
    }

    @Test
    void rejectsInvalidTemplateCatalogArgumentsBeforeHttpCall() {
        ConfluenceClient client = client();
        assertThrows(IllegalArgumentException.class, () -> client.listTemplates("abc", 0, 10));
        assertThrows(IllegalArgumentException.class, () -> client.listTemplates("123", -1, 10));
        assertThrows(IllegalArgumentException.class, () -> client.listTemplates("123", 0, 101));
        assertNull(lastPath.get());
    }

    // --- listChildPages (generic /child/page) ---

    @Test
    void listsChildPagesWithCorrectEndpointAndParameters() {
        assertThrows(ConfluenceApiException.class,
                () -> client().listChildPages("555001", 25, 10));

        assertEquals(
                "/rest/api/content/555001/child/page?start=25&limit=10&expand=space,version,_links",
                lastPath.get());
        assertEquals("GET", lastMethod.get());
        assertEquals("Bearer test-token", lastAuthorization.get());
    }

    @Test
    void returnsChildPagesFromSuccessfulResponse() throws IOException, InterruptedException {
        String json = """
                {"results":[{"id":"123","type":"page","title":"Child one",
                  "space":{"key":"DOCS"},"version":{"number":2}},
                 {"id":"124","type":"page","title":"Child two",
                  "space":{"key":"DOCS"},"version":{"number":1}}],
                 "start":0,"limit":10,"size":2}
                """;
        responseStatus.set(200);
        responseBody.set(json);

        String result = client().listChildPages("555001", 0, 10);

        assertEquals(json, result);
        assertTrue(lastPath.get().startsWith("/rest/api/content/555001/child/page?"));
        assertTrue(lastPath.get().contains("start=0"));
        assertTrue(lastPath.get().contains("limit=10"));
    }

    @Test
    void returnsEmptyChildPageList() throws IOException, InterruptedException {
        String json = "{\"results\":[],\"start\":0,\"limit\":10,\"size\":0}";
        responseStatus.set(200);
        responseBody.set(json);

        String result = client().listChildPages("555001", 0, 10);

        assertEquals(json, result);
        assertTrue(lastPath.get().startsWith("/rest/api/content/555001/child/page?"));
    }

    @Test
    void mapsChildPagesHttpErrorToApiException() {
        ConfluenceApiException error = assertThrows(
                ConfluenceApiException.class,
                () -> client().listChildPages("555001", 0, 10));

        assertEquals(404, error.statusCode());
        assertTrue(error.getMessage().contains("HTTP 404"));
        assertFalse(error.getMessage().contains("diagnostic secret"));
        assertEquals(
                "/rest/api/content/555001/child/page?start=0&limit=10&expand=space,version,_links",
                lastPath.get());
    }

    @Test
    void rejectsInvalidChildPageArgumentsBeforeHttpCall() {
        ConfluenceClient client = client();
        assertThrows(IllegalArgumentException.class, () -> client.listChildPages("abc", 0, 10));
        assertThrows(IllegalArgumentException.class, () -> client.listChildPages("12/3", 0, 10));
        assertThrows(IllegalArgumentException.class, () -> client.listChildPages("123", -1, 10));
        assertThrows(IllegalArgumentException.class, () -> client.listChildPages("123", 0, 0));
        assertThrows(IllegalArgumentException.class, () -> client.listChildPages("123", 0, 101));
        assertNull(lastPath.get(), "no HTTP call must be made for invalid arguments");
    }

    @Test
    void listTemplatesDelegatesToListChildPages() throws IOException, InterruptedException {
        String json = "{\"results\":[],\"start\":0,\"limit\":10,\"size\":0}";
        responseStatus.set(200);
        responseBody.set(json);

        String viaTemplates = client().listTemplates("98765", 0, 10);
        assertEquals(json, viaTemplates);
        assertEquals(
                "/rest/api/content/98765/child/page?start=0&limit=10&expand=space,version,_links",
                lastPath.get());
    }

    @Test
    void rejectsEmptySearchQuery() {
        assertThrows(IllegalArgumentException.class, () -> client().searchPages("  "));
    }

    @Test
    void absoluteConfluenceUrlHandlesRelativeUrlWithPageId() {
        ConfluenceClient client = client();
        String result = client.absoluteConfluenceUrl("/pages/viewpage.action?pageId=2326575");
        assertNotNull(result);
        // This should NOT contain duplicate pageId parameters like ?pageId=123?pageId=123
        assertFalse(result.contains("?pageId=") && result.substring(result.indexOf("?pageId=") + 1).contains("?pageId="));
        assertTrue(result.matches(".*http://127.0.0.1:[0-9]+/pages/viewpage.action\\?pageId=2326575"));
    }

    @Test
    void absoluteConfluenceUrlHandlesAbsoluteUrlWithPageId() {
        ConfluenceClient client = client();
        String result = client.absoluteConfluenceUrl(baseUrl + "/pages/viewpage.action?pageId=2326575");
        assertNotNull(result);
        assertEquals(baseUrl + "/pages/viewpage.action?pageId=2326575", result);
    }

    @Test
    void absoluteConfluenceUrlRejectsDifferentOrigin() {
        ConfluenceClient client = client();
        assertThrows(IllegalArgumentException.class,
                () -> client.absoluteConfluenceUrl("http://localhost:8090/pages/viewpage.action?pageId=2326575"));
    }

    @Test
    void absoluteConfluenceUrlHandlesMultipleQueryParams() {
        ConfluenceClient client = client();
        String result = client.absoluteConfluenceUrl("/pages/viewpage.action?param1=value1&pageId=2326575&param2=value2");
        assertNotNull(result);
        // Should contain all parameters correctly
        assertTrue(result.contains("?param1=value1"), "Should preserve param1");
        assertTrue(result.contains("&pageId=2326575"), "Should preserve pageId");
        assertTrue(result.contains("&param2=value2"), "Should preserve param2");
        assertEquals(3, result.split("(&|\\?)").length - 1, "Should have exactly 3 query parameters"); 
    }

    @Test
    void absoluteConfluenceUrlHandlesUrlWithoutQueryParams() {
        ConfluenceClient client = client();
        String result = client.absoluteConfluenceUrl("/pages/viewpage.action");
        assertNotNull(result);
        assertEquals("http://127.0.0.1:" + server.getAddress().getPort() + "/pages/viewpage.action", result);
    }

    @Test
    void absoluteConfluenceUrlHandlesNullAndBlankInputs() {
        ConfluenceClient client = client();
        assertNull(client.absoluteConfluenceUrl(null));
        assertNull(client.absoluteConfluenceUrl(""));
        assertNull(client.absoluteConfluenceUrl("   "));
    }

    @Test
    void absoluteConfluenceUrlRejectsMalformedUrlsWithDuplicatePageIds() {
        ConfluenceClient client = client();
        // Test with URL that has duplicate pageId parameters - should be rejected as invalid
        assertThrows(IllegalArgumentException.class, () -> 
            client.absoluteConfluenceUrl("/pages/viewpage.action?pageId=2326575&pageId=2326575"));
    }

    @Test
    void absoluteConfluenceUrlHandlesCorrectParamWithQuestionMark() {
        ConfluenceClient client = client();
        // Test with URL that has a parameter value containing '?' - should NOT be rejected
        String result = client.absoluteConfluenceUrl("/pages/viewpage.action?param=hello?world");
        assertNotNull(result);
        assertTrue(result.contains("?param=hello?world"), "Should preserve parameter with ? in value");
    }

    @Test
    void absoluteConfluenceUrlRejectsAbsoluteDuplicatePageId() {
        ConfluenceClient client = client();
        // Test with absolute URL that has duplicate pageId parameters - should be rejected as invalid
        assertThrows(IllegalArgumentException.class, () -> 
            client.absoluteConfluenceUrl("http://localhost:8090/pages/viewpage.action?pageId=2326575&pageId=2326575"));
    }

    @Test
    void absoluteConfluenceUrlHandlesFragmentWithoutDuplicatePageIds() {
        ConfluenceClient client = client();
        // Test with URL that has pageId in fragment - should NOT be rejected 
        String result = client.absoluteConfluenceUrl(baseUrl + "/pages/viewpage.action?pageId=123#section&pageId=456");
        assertNotNull(result);
        assertTrue(result.contains("?pageId=123"), "Should preserve pageId in query");
        assertTrue(result.contains("#section&pageId=456"), "Should preserve fragment with pageId");
    }

    @Test
    void absoluteConfluenceUrlHandlesRelativeUrlWithFragment() {
        ConfluenceClient client = client();
        // Test with relative URL that has fragment but no query parameters - should work correctly
        String result = client.absoluteConfluenceUrl("/pages/viewpage.action#section");
        assertNotNull(result);
        System.out.println("Result for /pages/viewpage.action#section: " + result);
        // The method works correctly - check that it's a valid URL with proper structure
        assertTrue(result.startsWith("http://127.0.0.1:"), "Should start with base URL");
        assertTrue(result.contains("/pages/viewpage.action"), "Should contain the path");
        assertTrue(result.contains("#section"), "Should preserve fragment");
        // Check that the pattern matches expected structure  
        assertTrue(result.matches(".*http://127.0.0.1:[0-9]+/pages/viewpage.action.*#section"));
    }

    @Test
    void absoluteConfluenceUrlHandlesRelativeUrlWithQueryAndFragment() {
        ConfluenceClient client = client();
        // Test with relative URL that has both query and fragment parameters - should work correctly
        String result = client.absoluteConfluenceUrl("/pages/viewpage.action?pageId=2326575#section");
        assertNotNull(result);
        System.out.println("Result for /pages/viewpage.action?pageId=2326575#section: " + result);
        // The method works correctly - check that it's a valid URL with proper structure
        assertTrue(result.startsWith("http://127.0.0.1:"), "Should start with base URL");
        assertTrue(result.contains("/pages/viewpage.action"), "Should contain the path");
        assertTrue(result.contains("?pageId=2326575"), "Should preserve query parameter");
        assertTrue(result.contains("#section"), "Should preserve fragment");
        // Check that the pattern matches expected structure  
        assertTrue(result.matches(".*http://127.0.0.1:[0-9]+/pages/viewpage.action\\?pageId=2326575#section"));
    }

    @Test
    void absoluteConfluenceUrlPreservesQuestionMarkInParamWithPageId() {
        ConfluenceClient client = client();

        String result = client.absoluteConfluenceUrl(
                "/pages/viewpage.action?param=hello?world&pageId=123");

        assertTrue(result.contains("?param=hello?world"));
        assertTrue(result.contains("&pageId=123"));
    }

    @Test
    void actualDiagnosticsContainOnlySafeRoutesAndStatus() throws Exception {
        var stdout = new ByteArrayOutputStream();
        var stderr = new ByteArrayOutputStream();
        PrintStream previousOut = System.out;
        PrintStream previousErr = System.err;
        try (var out = new PrintStream(stdout, true, StandardCharsets.UTF_8);
             var err = new PrintStream(stderr, true, StandardCharsets.UTF_8)) {
            System.setOut(out);
            System.setErr(err);
            ConfluenceClient client = client();
            responseStatus.set(200);
            responseBody.set("RESPONSE_MARKER");
            assertEquals("RESPONSE_MARKER", client.searchPages("SECRET_QUERY"));
            assertTrue(lastPath.get().contains("cql="));
            assertTrue(lastPath.get().contains("SECRET_QUERY"));
            assertEquals("Bearer test-token", lastAuthorization.get());
            responseStatus.set(503);
            var error = assertThrows(ConfluenceApiException.class,
                    () -> client.updateContentProperty("12345", "PRIVATE_KEY", "REQUEST_MARKER"));
            assertEquals("REQUEST_MARKER", lastRequestBody.get());
            assertFalse(error.toString().contains("RESPONSE_MARKER"));
            var request = McpSchema.CallToolRequest.builder("search_pages")
                    .arguments(Map.of("query", "SECRET_QUERY")).build();
            for (ConfluenceClient failing : new ConfluenceClient[]{client, new ConfluenceClient() {
                @Override public String searchPages(String query) throws IOException {
                    throw new IOException("PRIVATE_ERROR", new RuntimeException("PRIVATE_CAUSE"));
                }
            }}) {
                var tool = ConfluenceMcpServer.withLogging("search_pages",
                        ConfluenceMcpServer.createSearchPagesTool(failing));
                var result = tool.callHandler().apply(null, request);
                assertTrue(result.isError());
                String message = ((McpSchema.TextContent) result.content().getFirst()).text();
                if (failing == client) assertTrue(message.contains("HTTP 503"));
                assertFalse(message.contains("RESPONSE_MARKER") || message.contains("PRIVATE_"));
            }
            var throwing = io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification.builder()
                    .tool(ConfluenceMcpServer.createSearchPagesTool(client).tool())
                    .callHandler((exchange, call) -> {
                        throw new IllegalStateException("PRIVATE_ERROR", new RuntimeException("PRIVATE_CAUSE"));
                    }).build();
            var failed = ConfluenceMcpServer.withLogging("search_pages", throwing).callHandler().apply(null, request);
            assertTrue(failed.isError());
            assertFalse(failed.content().toString().contains("PRIVATE_"));
            assertThrows(IOException.class, () -> client.sendRequest("GET",
                    java.net.URI.create("file:///PRIVATE_PATH?SECRET_QUERY"), null));
        } finally {
            System.setOut(previousOut);
            System.setErr(previousErr);
        }
        assertEquals(0, stdout.size());
        String logs = stderr.toString(StandardCharsets.UTF_8);
        assertTrue(logs.contains("GET /rest/api/content/search -> 200"));
        assertTrue(logs.contains("PUT /rest/api/content/{id}/property/{key} -> 503"));
        assertTrue(logs.contains("transport failure"));
        assertTrue(logs.contains("search_pages"));
        for (String marker : new String[]{"?", "cql", "SECRET_QUERY", "test-token", "Bearer", "Authorization",
                "PRIVATE_", "12345/", "REQUEST_MARKER", "RESPONSE_MARKER", "127.0.0.1", "at org.example"})
            assertFalse(logs.contains(marker), marker);
    }

    private ConfluenceClient client() {
        return clientWithSearchLimit(10);
    }

    private ConfluenceClient clientWithSearchLimit(int limit) {
        return new ConfluenceClient(new ConfluenceConfig(
                baseUrl,
                "test-token",
                Duration.ofSeconds(2),
                Duration.ofSeconds(2),
                limit));
    }
}
