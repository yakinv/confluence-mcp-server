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

    private static ConfirmationResult confirmed() {
        return ConfirmationResult.of(ConfirmationOutcome.CONFIRMED, "accept", Map.of("decision", "confirm"));
    }

    private static final class FakeGateway implements ConfluenceGateway {
        final Map<String, ObjectNode> pages = new HashMap<>();
        final Map<String, ObjectNode> properties = new HashMap<>();
        int deleteCalls;
        void addPage(String id, String title, String parentId) {
            ObjectNode page=M.createObjectNode(); page.put("id",id); page.put("type","page"); page.put("title",title);
            page.putObject("space").put("key","DOC"); page.putObject("version").put("number",1);
            if (parentId != null) page.putArray("ancestors").addObject().put("id", parentId);
            pages.put(id,page);
        }
        void addUpdateProperty(String id) {
            ObjectNode p=M.createObjectNode(); p.put("id","1"); p.put("key","ai-document-update");
            p.putObject("version").put("number",1);
            ObjectNode value=p.putObject("value"); value.put("sourcePageId","10"); value.put("sourcePageVersion",1);
            value.put("sourceTitle","Original"); value.put("sourceContentSha256","0".repeat(64));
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
