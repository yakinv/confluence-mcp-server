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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.EnumSource;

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

    private static FakeGateway recovery() throws Exception {
        FakeGateway gw = prepared();
        gw.edit("200", "Updated", "<p>updated</p>");
        gw.edit(SOURCE, "Updated", "<p>updated</p>");
        return gw;
    }

    @Test
    void recoveryConfirmsOnlyDeletionOfTheCurrentCopy() throws Exception {
        FakeGateway gw = recovery();
        AtomicInteger prompts = new AtomicInteger();
        var result = service(gw).approveDocumentUpdate("200", request -> {
            prompts.incrementAndGet();
            assertEquals("approve_document_update_cleanup", request.operationType());
            assertEquals("200", request.pageId());
            assertEquals("Updated", request.pageTitle());
            assertEquals(version(gw.page("200")), request.pageVersion());
            assertEquals(0, gw.deleteCalls);
            return confirmed();
        });
        assertTrue(result.success(), result.error_message());
        assertTrue(result.applied());
        assertTrue(result.working_copy_deleted());
        assertEquals(1, prompts.get());
        assertEquals(0, gw.updatePageCalls);
        assertEquals(1, gw.deleteCalls);
        assertTrue(gw.trashed.contains("200"));
    }

    @ParameterizedTest
    @EnumSource(value = ConfirmationOutcome.class, mode = EnumSource.Mode.EXCLUDE, names = "CONFIRMED")
    void recoveryRequiresExplicitConsent(ConfirmationOutcome outcome) throws Exception {
        FakeGateway gw = recovery();
        var result = service(gw).approveDocumentUpdate("200", request -> ConfirmationResult.of(outcome));
        assertFalse(result.success());
        assertEquals(outcome.name(), result.confirmation_outcome());
        assertTrue(result.applied());
        assertFalse(result.working_copy_deleted());
        assertEquals(0, gw.updatePageCalls);
        assertEquals(0, gw.deleteCalls);
    }

    @ParameterizedTest
    @ValueSource(strings = {"title", "body", "version", "move", "space", "property", "revision", "missing", "self", "gone"})
    void recoveryRejectsStaleWorkingCopy(String mutation) throws Exception {
        FakeGateway gw = recovery();
        var result = service(gw).approveDocumentUpdate("200", request -> {
            change(gw, mutation);
            return confirmed();
        });
        assertEquals("APPLIED_CLEANUP_FAILED", result.code());
        assertTrue(result.applied());
        assertFalse(result.working_copy_deleted());
        assertEquals(0, gw.updatePageCalls);
        assertEquals(0, gw.deleteCalls);
    }

    @ParameterizedTest
    @ValueSource(strings = {"edit", "move", "gone"})
    void recoveryRechecksOriginalAfterPrompt(String mutation) throws Exception {
        FakeGateway gw = recovery();
        var result = service(gw).approveDocumentUpdate("200", request -> {
            switch (mutation) {
                case "edit" -> gw.edit(SOURCE, "External", "keep");
                case "move" -> gw.moveParent(SOURCE, "31");
                case "gone" -> gw.pages.remove(SOURCE);
            }
            return confirmed();
        });
        assertEquals("SOURCE_CONFLICT", result.code());
        assertEquals(0, gw.updatePageCalls);
        assertEquals(0, gw.deleteCalls);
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
        assertEquals(1, gw.updatePageCalls);
        assertEquals(1, gw.deleteCalls);
        assertTrue(result.error_message().contains("HTTP 503"));
        assertEquals("Updated", gw.page(SOURCE).path("title").asText());
        assertFalse(gw.trashed.contains("200"));
    }

    private static void change(FakeGateway gw, String change) {
        ObjectNode page = gw.pages.get("200");
        ObjectNode property = gw.props.get("200").get("ai-document-update");
        ObjectNode value = (ObjectNode) property.path("value");
        switch (change) {
            case "title" -> page.put("title", "Later");
            case "body" -> page.putObject("body").putObject("storage").put("value", "Later");
            case "version" -> page.putObject("version").put("number", 9);
            case "move" -> gw.moveParent("200", "25");
            case "nested" -> page.withArray("ancestors").addObject().put("id", "35");
            case "space" -> page.putObject("space").put("key", "OTHER");
            case "revision" -> property.putObject("version").put("number", 2);
            case "property" -> value.put("sourceTitle", "Changed");
            case "missing" -> gw.props.clear();
            case "extra" -> value.put("unexpected", true);
            case "type" -> value.put("sourcePageVersion", "5");
            case "future" -> value.put("sourcePageVersion", 8);
            case "self" -> value.put("sourcePageId", "200");
            case "alias" -> value.put("sourcePageId", "0200");
            case "source" -> gw.pages.remove(SOURCE);
            case "gone" -> gw.pages.remove("200");
            default -> fail(change);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"title", "body", "version", "move", "nested", "space", "revision", "property", "missing", "gone"})
    void rejectsChangesDuringConfirmation(String change) throws Exception {
        FakeGateway gw = prepared();
        gw.edit("200", "Edited", "new");
        var result = service(gw).approveDocumentUpdate("200", request -> {
            change(gw, change);
            return confirmed();
        });
        assertEquals("WORKING_COPY_CONFLICT", result.code());
        assertFalse(result.applied());
        assertEquals(0, gw.updatePageCalls);
        assertEquals(0, gw.deleteCalls);
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "extra", "type", "future", "self", "alias", "source", "move", "space", "property"})
    void invalidCopyNeverReachesConfirmation(String change) throws Exception {
        FakeGateway gw = prepared();
        change(gw, change);
        assertFalse(service(gw).approveDocumentUpdate("200", request -> fail()).success());
        assertEquals(0, gw.updatePageCalls);
        assertEquals(0, gw.deleteCalls);
    }

    @ParameterizedTest
    @ValueSource(strings = {"title", "body", "version", "move", "revision", "property", "extra", "gone"})
    void cleanupConflictAfterVerifiedPut(String change) throws Exception {
        FakeGateway gw = prepared();
        gw.edit("200", "Approved", "new");
        gw.afterPut = () -> change(gw, change);
        var result = service(gw).approveDocumentUpdate("200", request -> confirmed());
        assertEquals("APPLIED_CLEANUP_FAILED", result.code());
        assertTrue(result.applied());
        assertFalse(result.working_copy_deleted());
        assertTrue(result.error_message().contains("Original updated"));
        assertEquals(1, gw.updatePageCalls);
        assertEquals(0, gw.deleteCalls);
        assertEquals("new", body(gw.page(SOURCE)));
    }

    @Test
    void changedSourcePreventsNoOpCleanup() throws Exception {
        FakeGateway gw = prepared();
        var result = service(gw).approveDocumentUpdate("200", request -> {
            gw.edit(SOURCE, "External", "keep");
            return confirmed();
        });
        assertEquals("SOURCE_CONFLICT", result.code());
        assertEquals(0, gw.updatePageCalls);
        assertEquals(0, gw.deleteCalls);
    }

    @Test
    void verificationFailureDoesNotRepeatPutOrDelete() throws Exception {
        FakeGateway gw = prepared();
        gw.edit("200", "Approved", "new");
        gw.afterPut = () -> gw.unreadable = SOURCE;
        var result = service(gw).approveDocumentUpdate("200", request -> confirmed());
        assertEquals("APPLIED_VERIFICATION_FAILED", result.code());
        assertTrue(result.applied());
        assertEquals(1, gw.updatePageCalls);
        assertEquals(0, gw.deleteCalls);
        gw.unreadable = null;
        assertTrue(service(gw).approveDocumentUpdate("200", request -> {
            assertEquals("approve_document_update_cleanup", request.operationType());
            return confirmed();
        }).success());
        assertEquals(1, gw.updatePageCalls);
        assertEquals(1, gw.deleteCalls);
    }

    @Test
    void neverApproveRootEvenWithWorkingCopyProperty() throws Exception {
        FakeGateway gw = prepared();
        gw.props.put(DRAFTS, gw.props.get("200"));
        gw.moveParent(DRAFTS, DRAFTS);
        var result = service(gw).approveDocumentUpdate(DRAFTS, request -> fail());
        assertEquals("NOT_A_DRAFT_PAGE", result.code());
        assertEquals(0, gw.updatePageCalls);
        assertEquals(0, gw.deleteCalls);
    }

    @Test
    void concurrentSourceEditRejectsStalePut() throws Exception {
        FakeGateway gw = prepared();
        gw.edit("200", "Approved", "new");
        var result = service(gw).approveDocumentUpdate("200", request -> {
            gw.edit(SOURCE, "External", "keep");
            return confirmed();
        });
        assertFalse(result.applied());
        assertEquals("SOURCE_CONFLICT", result.code());
        assertEquals("keep", body(gw.page(SOURCE)));
        assertEquals(1, gw.updatePageCalls);
        assertEquals(0, gw.deleteCalls);
    }

    @Test
    void creationRequiresSameSpaceButExistingCopyCanSurviveSourceMove() throws Exception {
        FakeGateway gw = prepared();
        gw.pages.get(SOURCE).putObject("space").put("key", "OTHER");
        assertEquals("INVALID_DRAFTS_PARENT", service(gw).createDocumentUpdate(SOURCE, "again").code());
        assertEquals(201, gw.nextId);
        change(gw, "nested");
        gw.edit("200", "New title", "updated");
        assertTrue(service(gw).approveDocumentUpdate("200", request -> confirmed()).success());
        assertEquals(1, gw.updatePageCalls);
        assertEquals(1, gw.deleteCalls);
    }

    @ParameterizedTest
    @ValueSource(ints = {5, 238, 239, 240, 255})
    void generatedAndLegacyTitlesRestoreFullOriginal(int length) throws Exception {
        String title = "Я".repeat(length);
        String suffix = " [рабочая копия]";
        FakeGateway gw = prepared(title);
        String legacy = title.substring(0, Math.min(title.length(), 255 - suffix.length())) + suffix;
        assertEquals(legacy, gw.page("200").path("title").asText());
        gw.edit("200", legacy, "updated");
        assertTrue(service(gw).approveDocumentUpdate("200", request -> confirmed()).success());
        assertEquals(title, gw.page(SOURCE).path("title").asText());
    }

    @Test
    void truncationDoesNotSplitSurrogatePair() throws Exception {
        String suffix = " [рабочая копия]";
        String prefix = "Ж".repeat(254 - suffix.length());
        String title = prefix + "🚀 конец";
        FakeGateway gw = prepared(title);
        assertEquals(prefix + suffix, gw.page("200").path("title").asText());
        assertTrue(service(gw).approveDocumentUpdate("200", request -> confirmed()).success());
        assertEquals(0, gw.updatePageCalls);
        assertEquals(title, gw.page(SOURCE).path("title").asText());
    }

    private static FakeGateway prepared() throws Exception {
        return prepared("Source title");
    }

    private static FakeGateway prepared(String title) throws Exception {
        FakeGateway gw = new FakeGateway();
        gw.addPage(SOURCE, title, "<p>source</p>", 5, "20", "DOC");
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
        int deleteCalls;
        Runnable afterPut = () -> {};
        String unreadable;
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
            if (id.equals(unreadable)) throw new ConfluenceApiException(503);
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
            assertEquals(SOURCE, id);
            updatePageCalls++;
            JsonNode in = M.readTree(payload); ObjectNode page = pages.get(id);
            if (version(in) != version(page) + 1) throw new ConfluenceApiException(409);
            page.put("title", in.path("title").asText());
            ((ObjectNode) page.path("body").path("storage")).put("value", body(in));
            ((ObjectNode) page.path("version")).put("number", in.path("version").path("number").asInt());
            afterPut.run();
            return json(page);
        }
        @Override public String deletePage(String id) throws IOException {
            deleteCalls++;
            assertEquals("200", id);
            if (failDelete) throw new ConfluenceApiException(503);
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
