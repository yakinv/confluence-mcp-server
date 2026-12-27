package org.example;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import org.example.config.ConfluenceConfig;
import org.example.model.ContentPropertyRecord;
import org.example.service.ContentPropertyService;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class ContentPropertyServiceTest {

    private static final ObjectMapper MAPPER = JsonMapper.shared();

    @Test
    void readsContentPropertyAndCapturesItsVersion() throws Exception {
        TestClient client = new TestClient();
        client.getResponse = propertyJson("321", "ai-document", 4,
                "{\"schemaVersion\":1,\"status\":\"draft\"}");

        ContentPropertyRecord result = new ContentPropertyService(client).get("123", "ai-document");

        assertEquals("321", result.id());
        assertEquals("ai-document", result.key());
        assertEquals(4, result.version());
        assertEquals("draft", result.value().path("status").asText());
    }

    @Test
    void createsPropertyWithKeyAndObjectValue() throws Exception {
        TestClient client = new TestClient();
        client.createResponse = propertyJson("321", "ai-document", 1,
                "{\"schemaVersion\":1,\"status\":\"draft\"}");
        JsonNode value = MAPPER.readTree("{\"schemaVersion\":1,\"status\":\"draft\"}");

        ContentPropertyRecord result = new ContentPropertyService(client).create("123", "ai-document", value);

        assertEquals("321", result.id());
        assertEquals(1, result.version());
        JsonNode sent = MAPPER.readTree(client.createPayload);
        assertEquals("ai-document", sent.path("key").asText());
        assertEquals("draft", sent.path("value").path("status").asText());
    }

    @Test
    void updatesUsingExpectedPropertyIdAndNextVersion() throws Exception {
        TestClient client = new TestClient();
        client.updateResponse = propertyJson("321", "ai-document", 5,
                "{\"schemaVersion\":1,\"status\":\"draft\"}");
        ContentPropertyRecord expected = new ContentPropertyRecord(
                "321", "ai-document", 4,
                MAPPER.readTree("{\"schemaVersion\":1,\"status\":\"draft\"}"));
        JsonNode newValue = MAPPER.readTree("{\"schemaVersion\":1,\"status\":\"draft\"}");

        ContentPropertyRecord result = new ContentPropertyService(client).update("123", expected, newValue);

        assertEquals(5, result.version());
        assertEquals("ai-document", client.updateKey);
        JsonNode sent = MAPPER.readTree(client.updatePayload);
        assertEquals("321", sent.path("id").asText());
        assertEquals("ai-document", sent.path("key").asText());
        assertEquals(5, sent.path("version").path("number").asInt());
        assertEquals("draft", sent.path("value").path("status").asText());
    }

    @Test
    void rejectsMalformedPropertyResponse() {
        TestClient client = new TestClient();
        client.getResponse = "{\"id\":\"321\",\"key\":\"ai-document\",\"value\":{},\"version\":{\"number\":0}}";
        assertThrows(IOException.class,
                () -> new ContentPropertyService(client).get("123", "ai-document"));
    }

    @Test
    void rejectsResponseWithoutId() {
        TestClient client = new TestClient();
        client.getResponse = "{\"key\":\"ai-document\",\"value\":{},\"version\":{\"number\":1}}";
        assertThrows(IOException.class,
                () -> new ContentPropertyService(client).get("123", "ai-document"));
    }

    @Test
    void rejectsResponseWithEmptyId() {
        TestClient client = new TestClient();
        client.getResponse = "{\"id\":\"\",\"key\":\"ai-document\",\"value\":{},\"version\":{\"number\":1}}";
        assertThrows(IOException.class,
                () -> new ContentPropertyService(client).get("123", "ai-document"));
    }

    @Test
    void rejectsResponseWithBlankId() {
        TestClient client = new TestClient();
        client.getResponse = "{\"id\":\"   \",\"key\":\"ai-document\",\"value\":{},\"version\":{\"number\":1}}";
        assertThrows(IOException.class,
                () -> new ContentPropertyService(client).get("123", "ai-document"));
    }

    @Test
    void rejectsResponseWithBlankKey() {
        TestClient client = new TestClient();
        client.getResponse = "{\"id\":\"321\",\"key\":\" \",\"value\":{},\"version\":{\"number\":1}}";
        assertThrows(IOException.class,
                () -> new ContentPropertyService(client).get("123", "ai-document"));
    }

    @Test
    void rejectsResponseWithoutKey() {
        TestClient client = new TestClient();
        client.getResponse = "{\"id\":\"321\",\"value\":{},\"version\":{\"number\":1}}";
        assertThrows(IOException.class,
                () -> new ContentPropertyService(client).get("123", "ai-document"));
    }

    @Test
    void rejectsResponseWithMismatchedKey() {
        TestClient client = new TestClient();
        client.getResponse = propertyJson("321", "other-key", 1, "{}");
        assertThrows(IOException.class,
                () -> new ContentPropertyService(client).get("123", "ai-document"));
    }

    @Test
    void rejectsResponseWithoutValue() {
        TestClient client = new TestClient();
        client.getResponse = "{\"id\":\"321\",\"key\":\"ai-document\",\"version\":{\"number\":1}}";
        assertThrows(IOException.class,
                () -> new ContentPropertyService(client).get("123", "ai-document"));
    }

    @Test
    void rejectsResponseWithNonObjectValue() {
        TestClient client = new TestClient();
        client.getResponse = "{\"id\":\"321\",\"key\":\"ai-document\","
                + "\"value\":[1,2],\"version\":{\"number\":1}}";
        assertThrows(IOException.class,
                () -> new ContentPropertyService(client).get("123", "ai-document"));
    }

    @Test
    void rejectsResponseWithoutVersionNumber() {
        TestClient client = new TestClient();
        client.getResponse = "{\"id\":\"321\",\"key\":\"ai-document\",\"value\":{},\"version\":{}}";
        assertThrows(IOException.class,
                () -> new ContentPropertyService(client).get("123", "ai-document"));
    }

    @Test
    void rejectsNullVersionNumber() {
        TestClient client = new TestClient();
        client.getResponse = "{\"id\":\"321\",\"key\":\"ai-document\","
                + "\"value\":{},\"version\":{\"number\":null}}";
        assertThrows(IOException.class,
                () -> new ContentPropertyService(client).get("123", "ai-document"));
    }

    @Test
    void rejectsStringVersionNumber() {
        TestClient client = new TestClient();
        client.getResponse = "{\"id\":\"321\",\"key\":\"ai-document\","
                + "\"value\":{},\"version\":{\"number\":\"4\"}}";
        assertThrows(IOException.class,
                () -> new ContentPropertyService(client).get("123", "ai-document"));
    }

    @Test
    void rejectsFractionalVersionNumber() {
        TestClient client = new TestClient();
        client.getResponse = "{\"id\":\"321\",\"key\":\"ai-document\","
                + "\"value\":{},\"version\":{\"number\":4.5}}";
        assertThrows(IOException.class,
                () -> new ContentPropertyService(client).get("123", "ai-document"));
    }

    @Test
    void rejectsNegativeVersionNumber() {
        TestClient client = new TestClient();
        client.getResponse = propertyJson("321", "ai-document", -1, "{}");
        assertThrows(IOException.class,
                () -> new ContentPropertyService(client).get("123", "ai-document"));
    }

    @Test
    void rejectsVersionNumberOverflowingInt() {
        TestClient client = new TestClient();
        client.getResponse = "{\"id\":\"321\",\"key\":\"ai-document\","
                + "\"value\":{},\"version\":{\"number\":99999999999}}";
        assertThrows(IOException.class,
                () -> new ContentPropertyService(client).get("123", "ai-document"));
    }

    @Test
    void rejectsNonObjectPropertyValuesBeforeHttpCall() throws Exception {
        TestClient client = new TestClient();
        JsonNode invalid = MAPPER.readTree("[1,2,3]");
        assertThrows(IllegalArgumentException.class,
                () -> new ContentPropertyService(client).create("123", "ai-document", invalid));
        assertNull(client.createPayload);
    }

    private static String propertyJson(String id, String key, int version, String value) {
        return "{\"id\":\"" + id + "\",\"key\":\"" + key
                + "\",\"version\":{\"number\":" + version + "},\"value\":" + value + "}";
    }

    private static final class TestClient extends ConfluenceClient {
        private String getResponse;
        private String createResponse;
        private String updateResponse;
        private String createPayload;
        private String updatePayload;
        private String updateKey;

        private TestClient() {
            super(new ConfluenceConfig("http://localhost", "test-token",
                    Duration.ofSeconds(1), Duration.ofSeconds(1), 10));
        }

        @Override
        public String getContentProperty(String pageId, String propertyKey) {
            return getResponse;
        }

        @Override
        public String createContentProperty(String pageId, String jsonPayload) {
            createPayload = jsonPayload;
            return createResponse;
        }

        @Override
        public String updateContentProperty(String pageId, String propertyKey, String jsonPayload) {
            updateKey = propertyKey;
            updatePayload = jsonPayload;
            return updateResponse;
        }
    }
}
