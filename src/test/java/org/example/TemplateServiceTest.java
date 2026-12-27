package org.example;

import com.sun.net.httpserver.HttpServer;
import org.example.config.ConfluenceConfig;
import org.example.service.TemplateService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class TemplateServiceTest {
    private HttpServer server;
    private ConfluenceClient client;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.endsWith("/child/page")) {
                byte[] body = "{\"results\":[{\"id\":\"101\",\"title\":\"Template\"}],\"start\":0,\"limit\":25,\"size\":1}".getBytes();
                exchange.sendResponseHeaders(200, body.length); exchange.getResponseBody().write(body); exchange.close(); return;
            }
            String id = path.substring(path.lastIndexOf('/') + 1);
            String body = "{\"id\":\"" + id + "\",\"type\":\"page\",\"ancestors\":[{\"id\":\"900\"}]}";
            byte[] bytes = body.getBytes(); exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes); exchange.close();
        });
        server.start();
        client = new ConfluenceClient(new ConfluenceConfig("http://127.0.0.1:" + server.getAddress().getPort(),
                "token", Duration.ofSeconds(2), Duration.ofSeconds(2), 10));
    }

    @AfterEach void stopServer() { if (server != null) server.stop(0); }

    @Test void listsDirectChildrenWithoutReadingContentProperties() throws Exception {
        var json = tools.jackson.databind.json.JsonMapper.shared().readTree(new TemplateService(client).listTemplates("900", 0, 25));
        assertEquals(1, json.path("results").size());
        assertEquals("101", json.path("results").get(0).path("id").asText());
    }

    @Test void recognizesPagesByTemplateRootAncestor() throws Exception {
        TemplateService service = new TemplateService(client);
        assertTrue(service.isTemplatePage("101", "900"));
        assertFalse(service.isTemplatePage("101", "901"));
    }
}
