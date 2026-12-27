package org.example.service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import org.example.ConfluenceApiException;
import org.example.ConfluenceGateway;
import org.example.confirmation.ConfirmationOutcome;
import org.example.confirmation.ConfirmationRequest;
import org.example.confirmation.ConfirmationResult;
import org.example.confirmation.UserConfirmationProvider;
import org.example.model.DocumentUpdateResult;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class DocumentUpdateServiceTest {
    private static final ObjectMapper M = JsonMapper.shared();
    private static final String SOURCE = "100";
    private static final String DRAFTS = "99";

    @Test
    void createsWorkingCopyWithOnlyMinimalBaselineProperty() throws Exception {
        FakeGateway gw = prepared();
        JsonNode baseline = gw.property("200", "ai-document-update");
        assertEquals(4, baseline.size());
        assertEquals(SOURCE, baseline.path("sourcePageId").asText());
        assertEquals(5, baseline.path("sourcePageVersion").asInt());
        assertEquals("Source title", baseline.path("sourceTitle").asText());
        assertEquals(sha256("<p>source</p>"), baseline.path("sourceContentSha256").asText());
        assertFalse(gw.hasProperty(SOURCE, "ai-document"));
        assertFalse(gw.hasProperty("200", "ai-document"));
        assertFalse(gw.hasProperty("200", "ai-document-status-history"));
        assertEquals("Source title [рабочая копия]", gw.page("200").path("title").asText());
    }

    @Test
    void appliesEditedCopyAndPreservesCurrentParent() throws Exception {
        FakeGateway gw = prepared();
        gw.edit("200", "Updated title", "<p>updated</p>");
        gw.moveParent(SOURCE, "31"); // a move changes page version, not content
        AtomicInteger prompts = new AtomicInteger();
        DocumentUpdateResult result = service(gw).approveDocumentUpdate("200", request -> {
            prompts.incrementAndGet();
            assertEquals("approve_document_update", request.operationType());
            return confirmed();
        });
        assertTrue(result.success(), result.error_message());
        assertEquals(1, prompts.get());
        assertEquals(7, gw.page(SOURCE).path("version").path("number").asInt());
        assertEquals("Updated title", gw.page(SOURCE).path("title").asText());
        assertEquals("<p>updated</p>", body(gw.page(SOURCE)));
        assertEquals("31", gw.page(SOURCE).path("ancestors").get(0).path("id").asText());
        assertTrue(gw.trashed.contains("200"));
    }

    @Test
    void changedSourceRequiresOneExplicitOverwriteConfirmation() throws Exception {
        FakeGateway gw = prepared();
        gw.edit("200", "Replacement", "<p>from copy</p>");
        gw.edit(SOURCE, "Someone changed source", "<p>external</p>");
        AtomicInteger prompts = new AtomicInteger();
        DocumentUpdateResult result = service(gw).approveDocumentUpdate("200", request -> {
            prompts.incrementAndGet();
            assertEquals("approve_document_update_overwrite", request.operationType());
            assertTrue(request.consequences().stream().anyMatch(x -> x.contains("будут потеряны")));
            return confirmed();
        });
        assertTrue(result.success(), result.error_message());
        assertEquals(1, prompts.get(), "Overwrite approval is the only confirmation request");
        assertEquals("Replacement", gw.page(SOURCE).path("title").asText());
        assertEquals("<p>from copy</p>", body(gw.page(SOURCE)));
        assertTrue(gw.trashed.contains("200"));
    }

    @Test
    void overwriteApprovalReplacesChangedSourceEvenWhenWorkingCopyWasNotEdited() throws Exception {
        FakeGateway gw = prepared();
        gw.edit(SOURCE, "External", "<p>external</p>");
        DocumentUpdateResult result = service(gw).approveDocumentUpdate("200", request -> {
            assertEquals("approve_document_update_overwrite", request.operationType());
            return confirmed();
        });
        assertTrue(result.success(), result.error_message());
        assertTrue(result.applied());
        assertEquals("Source title", gw.page(SOURCE).path("title").asText());
        assertEquals("<p>source</p>", body(gw.page(SOURCE)));
        assertTrue(gw.trashed.contains("200"));
    }

    @Test
    void decliningOverwriteLeavesBothPagesUntouched() throws Exception {
        FakeGateway gw = prepared();
        gw.edit("200", "Replacement", "<p>from copy</p>");
        gw.edit(SOURCE, "External", "<p>external</p>");
        int version = version(gw.page(SOURCE));
        DocumentUpdateResult result = service(gw).approveDocumentUpdate("200",
                request -> ConfirmationResult.of(ConfirmationOutcome.DECLINED_BY_USER));
        assertFalse(result.success());
        assertEquals("DECLINED_BY_USER", result.code());
        assertEquals(version, version(gw.page(SOURCE)));
        assertEquals("External", gw.page(SOURCE).path("title").asText());
        assertFalse(gw.trashed.contains("200"));
    }

    @Test
    void alreadyAppliedUpdateSkipsPutAndOnlyDeletesCopy() throws Exception {
        FakeGateway gw = prepared();
        gw.edit("200", "Updated", "<p>updated</p>");
        gw.edit(SOURCE, "Updated", "<p>updated</p>");
        int before = gw.updatePageCalls;
        DocumentUpdateResult result = service(gw).approveDocumentUpdate("200", request -> {
            fail("Already-applied update must not ask for confirmation again");
            return confirmed();
        });
        assertTrue(result.success(), result.error_message());
        assertEquals(before, gw.updatePageCalls);
        assertTrue(gw.trashed.contains("200"));
    }

    @Test
    void unchangedWorkingCopyIsConfirmedNoOp() throws Exception {
        FakeGateway gw = prepared();
        int beforeVersion = version(gw.page(SOURCE));
        DocumentUpdateResult result = service(gw).approveDocumentUpdate("200", request -> confirmed());
        assertTrue(result.success(), result.error_message());
        assertFalse(result.applied());
        assertEquals(beforeVersion, version(gw.page(SOURCE)));
        assertEquals(0, gw.updatePageCalls);
        assertTrue(gw.trashed.contains("200"));
    }

    @Test
    void failedCleanupRetainsCopyAfterVerifiedUpdate() throws Exception {
        FakeGateway gw = prepared();
        gw.edit("200", "Updated", "<p>updated</p>");
        gw.failDelete = true;
        DocumentUpdateResult result = service(gw).approveDocumentUpdate("200", request -> confirmed());
        assertFalse(result.success());
        assertEquals("APPLIED_CLEANUP_FAILED", result.code());
        assertTrue(result.applied());
        assertEquals("Updated", gw.page(SOURCE).path("title").asText());
        assertFalse(gw.trashed.contains("200"));
    }

    private static FakeGateway prepared() throws Exception {
        FakeGateway gw = new FakeGateway();
        gw.addPage(SOURCE, "Source title", "<p>source</p>", 5, "20", "DOC");
        gw.addPage(DRAFTS, "Drafts", "<p>drafts</p>", 1, null, "DOC");
        DocumentUpdateResult created = service(gw).createDocumentUpdate(SOURCE, "Add a capability");
        assertTrue(created.success(), created.error_message());
        return gw;
    }

    private static DocumentUpdateService service(FakeGateway gw) { return new DocumentUpdateService(gw, DRAFTS); }
    private static ConfirmationResult confirmed() {
        return ConfirmationResult.of(ConfirmationOutcome.CONFIRMED, "accept", Map.of("decision", "confirm"));
    }
    private static String body(JsonNode page) { return page.path("body").path("storage").path("value").asText(); }
    private static int version(JsonNode page) { return page.path("version").path("number").asInt(); }
    private static String sha256(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    private static final class FakeGateway implements ConfluenceGateway {
        final Map<String, ObjectNode> pages = new HashMap<>();
        final Map<String, Map<String, ObjectNode>> props = new HashMap<>();
        final java.util.Set<String> trashed = new java.util.HashSet<>();
        int nextId = 200;
        int updatePageCalls;
        boolean failDelete;

        void addPage(String id, String title, String body, int version, String parent, String space) {
            ObjectNode page = M.createObjectNode();
            page.put("id", id); page.put("type", "page"); page.put("title", title);
            page.putObject("space").put("key", space); page.putObject("version").put("number", version);
            page.putObject("body").putObject("storage").put("value", body).put("representation", "storage");
            if (parent != null) page.putArray("ancestors").addObject().put("id", parent);
            pages.put(id, page);
        }
        void edit(String id, String title, String body) {
            ObjectNode page = pages.get(id); page.put("title", title);
            ((ObjectNode) page.path("body").path("storage")).put("value", body);
            ((ObjectNode) page.path("version")).put("number", version(page) + 1);
        }
        void moveParent(String id, String parent) {
            ObjectNode page = pages.get(id); page.putArray("ancestors").addObject().put("id", parent);
            ((ObjectNode) page.path("version")).put("number", version(page) + 1);
        }
        boolean hasProperty(String id, String key) { return props.getOrDefault(id, Map.of()).containsKey(key); }
        JsonNode page(String id) { return pages.get(id); }
        JsonNode property(String id, String key) { return props.get(id).get(key).path("value"); }
        private void putProperty(String id, String key, JsonNode value) {
            ObjectNode property = M.createObjectNode();
            property.put("id", String.valueOf(props.values().stream().mapToInt(Map::size).sum() + 1));
            property.put("key", key); property.putObject("version").put("number", 1);
            property.set("value", value.deepCopy());
            props.computeIfAbsent(id, ignored -> new HashMap<>()).put(key, property);
        }
        @Override public String getPage(String id) throws IOException {
            if (!pages.containsKey(id) || trashed.contains(id)) throw new ConfluenceApiException(404);
            return json(pages.get(id));
        }
        @Override public String createPage(String payload) throws IOException {
            JsonNode in = M.readTree(payload); String id = String.valueOf(nextId++);
            addPage(id, in.path("title").asText(), body(in), 1,
                    in.path("ancestors").path(0).path("id").asText(), in.path("space").path("key").asText());
            return json(pages.get(id));
        }
        @Override public String updatePage(String id, String payload) throws IOException {
            updatePageCalls++;
            JsonNode in = M.readTree(payload); ObjectNode page = pages.get(id);
            page.put("title", in.path("title").asText());
            ((ObjectNode) page.path("body").path("storage")).put("value", body(in));
            ((ObjectNode) page.path("version")).put("number", in.path("version").path("number").asInt());
            return json(page);
        }
        @Override public String deletePage(String id) throws IOException {
            if (failDelete) throw new IOException("delete failed");
            pages.remove(id); trashed.add(id); return "{}";
        }
        @Override public String getContentProperty(String id, String key) throws IOException {
            ObjectNode property = props.getOrDefault(id, Map.of()).get(key);
            if (property == null) throw new ConfluenceApiException(404);
            return json(property);
        }
        @Override public String createContentProperty(String id, String payload) throws IOException {
            JsonNode in = M.readTree(payload); putProperty(id, in.path("key").asText(), in.path("value"));
            return getContentProperty(id, in.path("key").asText());
        }
        @Override public String updateContentProperty(String id, String key, String payload) { throw new UnsupportedOperationException(); }
        @Override public String listChildPages(String p, int s, int l) { return "{\"results\":[]}"; }
        @Override public String listAttachments(String p, int s, int l) { return "{\"results\":[]}"; }
        @Override public String absoluteConfluenceUrl(String url) { return url; }
        private static String json(JsonNode node) throws IOException { return M.writeValueAsString(node); }
    }
}
