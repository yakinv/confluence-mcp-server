package org.example.service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import org.example.ConfluenceApiException;
import org.example.ConfluenceGateway;
import org.example.confirmation.ConfirmationOutcome;
import org.example.confirmation.ConfirmationResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DraftDiscardServiceTest {
    private static final ObjectMapper M = JsonMapper.shared();

    @Test
    void deletesOrdinaryDraftWithoutLifecycleMetadataAfterConfirmation() throws Exception {
        FakeGateway gw = new FakeGateway(); gw.addPage("10", "Ordinary draft", "99");
        var result = new DraftDiscardService(gw, "99").discard("10", request -> {
            assertEquals("Отмена обычного черновика", request.reason());
            return confirmed();
        });
        assertTrue(result.success());
        assertEquals("draft", result.pageKind());
        assertFalse(gw.pages.containsKey("10"));
    }

    @Test
    void deletingWorkingCopyDoesNotTouchOriginal() throws Exception {
        FakeGateway gw = new FakeGateway(); gw.addPage("10", "Original", null); gw.addPage("20", "Working copy", "99");
        gw.addUpdateProperty("20");
        var result = new DraftDiscardService(gw, "99").discard("20", request -> {
            assertEquals("Отмена рабочей копии обновления", request.reason());
            return confirmed();
        });
        assertTrue(result.success());
        assertEquals("working_copy", result.pageKind());
        assertTrue(gw.pages.containsKey("10"));
        assertFalse(gw.pages.containsKey("20"));
    }

    @Test
    void refusesToDiscardPageMovedOutOfDraftsHierarchy() throws Exception {
        FakeGateway gw = new FakeGateway(); gw.addPage("10", "Moved document", "30");
        var result = new DraftDiscardService(gw, "99").discard("10", request -> {
            fail("A page outside the drafts hierarchy must not trigger deletion confirmation");
            return confirmed();
        });
        assertFalse(result.success());
        assertEquals("NOT_A_DRAFT_PAGE", result.code());
        assertTrue(gw.pages.containsKey("10"));
        assertEquals(0, gw.deleteCalls);
    }

    @Test
    void declineDoesNotDeletePage() throws Exception {
        FakeGateway gw = new FakeGateway(); gw.addPage("10", "Draft", "99");
        var result = new DraftDiscardService(gw, "99").discard("10",
                request -> ConfirmationResult.of(ConfirmationOutcome.DECLINED_BY_USER));
        assertFalse(result.success());
        assertTrue(gw.pages.containsKey("10"));
        assertEquals(0, gw.deleteCalls);
    }

    @ParameterizedTest
    @ValueSource(strings = {"title", "body", "version", "move", "property", "revision", "removed", "source", "ordinary"})
    void refusesStaleDeletion(String change) throws Exception {
        FakeGateway gw = new FakeGateway();
        gw.addPage("10", "Original", null);
        gw.addPage("20", "Draft", "99");
        if (!change.equals("ordinary")) gw.addUpdateProperty("20");
        var result = new DraftDiscardService(gw, "99").discard("20", request -> {
            ObjectNode page = gw.pages.get("20");
            ObjectNode property = gw.properties.get("20");
            switch (change) {
                case "title" -> page.put("title", "changed");
                case "body", "ordinary" -> page.putObject("body").putObject("storage").put("value", "changed");
                case "version" -> page.putObject("version").put("number", 3);
                case "move" -> page.putArray("ancestors").addObject().put("id", "35");
                case "property" -> ((ObjectNode) property.path("value")).put("sourceTitle", "changed");
                case "revision" -> property.putObject("version").put("number", 2);
                case "removed" -> gw.properties.clear();
                case "source" -> gw.pages.remove("10");
            }
            return confirmed();
        });
        assertEquals("DRAFT_CONFLICT", result.code());
        assertEquals(0, gw.deleteCalls);
        assertTrue(gw.pages.containsKey("20"));
    }

    @Test
    void rootCannotBeDiscardedEvenWithInconsistentAncestors() throws Exception {
        FakeGateway gw = new FakeGateway();
        gw.addPage("99", "Root", "99");
        var result = new DraftDiscardService(gw, "99").discard("99", request -> fail());
        assertEquals("NOT_A_DRAFT_PAGE", result.code());
        assertEquals(0, gw.deleteCalls);
    }

    private static ConfirmationResult confirmed() {
        return ConfirmationResult.of(ConfirmationOutcome.CONFIRMED, "accept", Map.of("decision", "confirm"));
    }

    private static final class FakeGateway implements ConfluenceGateway {
        final Map<String, ObjectNode> pages = new HashMap<>();
        final Map<String, ObjectNode> properties = new HashMap<>();
        int deleteCalls;
        FakeGateway() { addPage("99", "Drafts", null); }
        void addPage(String id, String title, String parentId) {
            ObjectNode page=M.createObjectNode(); page.put("id",id); page.put("type","page"); page.put("title",title);
            page.putObject("space").put("key","DOC"); page.putObject("version").put("number",1);
            page.putObject("body").putObject("storage").put("value", "");
            if (parentId != null) page.putArray("ancestors").addObject().put("id", parentId);
            pages.put(id,page);
        }
        void addUpdateProperty(String id) {
            ObjectNode p=M.createObjectNode(); p.put("id","1"); p.put("key","ai-document-update");
            p.putObject("version").put("number",1);
            ObjectNode value=p.putObject("value"); value.put("sourcePageId","10"); value.put("sourcePageVersion",1);
            value.put("sourceTitle","Original"); value.put("sourceContentSha256","e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
            properties.put(id,p);
        }
        @Override public String getPage(String id) throws IOException {
            ObjectNode page=pages.get(id); if(page==null) throw new ConfluenceApiException(404);
            return json(page);
        }
        @Override public String getContentProperty(String id,String key) throws IOException {
            ObjectNode p=properties.get(id); if(p==null) throw new ConfluenceApiException(404); return json(p);
        }
        @Override public String deletePage(String id) { deleteCalls++; pages.remove(id); return "{}"; }
        @Override public String getPageVersion(String id,int version) { throw new UnsupportedOperationException(); }
        @Override public String createContentProperty(String id,String payload) { throw new UnsupportedOperationException(); }
        @Override public String updateContentProperty(String id,String key,String payload) { throw new UnsupportedOperationException(); }
        @Override public String createPage(String payload) { throw new UnsupportedOperationException(); }
        @Override public String updatePage(String id,String payload) { throw new UnsupportedOperationException(); }
        @Override public String listChildPages(String p,int s,int l) { return "{\"results\":[]}"; }
        @Override public String listAttachments(String p,int s,int l) { return "{\"results\":[]}"; }
        @Override public String absoluteConfluenceUrl(String url) { return url; }
        private static String json(JsonNode node) throws IOException { return M.writeValueAsString(node); }
    }
}
