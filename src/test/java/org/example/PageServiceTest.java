package org.example;

import com.sun.net.httpserver.HttpServer;
import org.example.config.ConfluenceConfig;
import org.example.service.PageService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class PageServiceTest {
    private HttpServer server;
    private String baseUrl;
    private final AtomicInteger postCount = new AtomicInteger();
    private final AtomicReference<String> lastMethod = new AtomicReference<>();
    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private volatile String parentResponse;

    @BeforeEach
    void startServer() throws IOException {
        postCount.set(0);
        parentResponse = """
                {"id":"123","title":"Parent","space":{"key":"DEV"},"version":{"number":2}}
                """;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/rest/api/content", exchange -> {
            lastMethod.set(exchange.getRequestMethod());
            if ("GET".equals(exchange.getRequestMethod())) {
                byte[] bytes = parentResponse.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                try (var out = exchange.getResponseBody()) { out.write(bytes); }
                return;
            }
            if ("POST".equals(exchange.getRequestMethod())) {
                postCount.incrementAndGet();
                lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                String responseSpaceKey;
                try {
                    responseSpaceKey = tools.jackson.databind.json.JsonMapper.shared()
                            .readTree(lastBody.get()).path("space").path("key").asText();
                } catch (tools.jackson.core.JacksonException e) {
                    throw new IOException("Invalid create-page request fixture", e);
                }
                String responseJson = """
                        {"id":"456","title":"New page","space":{"key":"%s"},"version":{"number":1},"_links":{"webui":"/display/%s/New+page"}}
                        """.formatted(responseSpaceKey, responseSpaceKey);
                byte[] bytes = responseJson.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                try (var out = exchange.getResponseBody()) { out.write(bytes); }
                return;
            }
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/confluence";
        // The mock's API context has no context prefix, so use root base for HTTP calls.
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    @Test
    void createsPageWithStorageBodyAndReturnsNormalizedResult() throws Exception {
        PageService service = service();
        var result = service.createPage("New page", "<p>Hello</p>", false);

        assertTrue(result.created());
        assertEquals("456", result.id());
        assertEquals("New page", result.title());
        assertEquals("DEV", result.spaceKey());
        assertEquals(1, result.version());
        assertEquals("http://127.0.0.1:" + server.getAddress().getPort() + "/display/DEV/New+page", result.url());
        assertEquals(1, postCount.get());
        assertTrue(lastBody.get().contains("\"representation\":\"storage\""));
        assertTrue(lastBody.get().contains("<p>Hello</p>"));
        assertTrue(lastBody.get().contains("\"ancestors\":[{\"id\":\"123\"}]"));
    }

    @Test
    void dryRunDoesNotPostAndValidatesParent() throws Exception {
        var result = service().createPage("Child", "<p>Body</p>", true);
        assertFalse(result.created());
        assertNull(result.id());
        assertEquals(0, postCount.get());
        assertEquals("GET", lastMethod.get());
    }

    @Test
    void derivesSpaceFromConfiguredParentAndCreatesUnderThatParent() throws Exception {
        service().createPage("Child", "<p>Body</p>", false);
        assertTrue(lastBody.get().contains("\"space\":{\"key\":\"DEV\"}"));
        assertTrue(lastBody.get().contains("\"ancestors\":[{\"id\":\"123\"}]"));

        postCount.set(0);
        parentResponse = "{\"id\":\"123\",\"space\":{\"key\":\"OTHER\"}}";
        var result = service().createPage("Child", "<p>Body</p>", false);
        assertTrue(result.created());
        assertEquals("OTHER", result.spaceKey());
        assertEquals(1, postCount.get());
        assertTrue(lastBody.get().contains("\"space\":{\"key\":\"OTHER\"}"));
    }

    @Test
    void validatesInputBeforeMakingRequests() {
        assertThrows(IllegalArgumentException.class,
                () -> service().createPage(" ", "<p>Body</p>", false));
        assertThrows(IllegalStateException.class,
                () -> service("../1").createPage("Title", "<p>Body</p>", false));
        assertEquals(0, postCount.get());
    }


    @Test
    void refusesToCreateDraftWhenConfiguredParentIsMissing() {
        assertThrows(IllegalStateException.class,
                () -> service(null).createPage("Title", "<p>Body</p>", false));
        assertEquals(0, postCount.get());
    }

    private PageService service() {
        return service("123");
    }

    private PageService service(String draftsParentId) {
        var config = new ConfluenceConfig(baseUrl, "test-token",
                Duration.ofSeconds(2), Duration.ofSeconds(2), 10);
        return new PageService(new ConfluenceClient(config), draftsParentId);
    }
}
