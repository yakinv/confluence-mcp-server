package org.example;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import org.example.confirmation.ConfirmationOutcome;
import org.example.confirmation.ConfirmationResult;
import org.example.service.TemplateFileService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class TemplateFileServiceTest {
    private static final ObjectMapper M = JsonMapper.shared();
    @TempDir Path temp;

    @Test void exportsOnlyTemplateTitleAndStorageBody() throws Exception {
        FakeGateway gateway = new FakeGateway();
        gateway.addPage("10", "Example template", 2, "900", "DOC", "<p>Template body</p>");
        TemplateFileService service = new TemplateFileService(gateway, "900", temp.toString());
        service.exportTemplate("10", "examples/example.json");
        JsonNode file = M.readTree(temp.resolve("examples/example.json").toFile());
        assertEquals("confluence-template", file.path("format").asText());
        assertEquals(1, file.path("version").asInt());
        assertEquals("Example template", file.path("title").asText());
        assertEquals("<p>Template body</p>", file.path("body").path("storage").asText());
        assertFalse(file.has("page_id"));
        assertFalse(file.has("metadata"));
    }

    @Test void rejectsPathTraversalAndAbsolutePaths() throws Exception {
        TemplateFileService service = new TemplateFileService(new FakeGateway(), "900", temp.toString());
        assertThrows(IOException.class, () -> service.exportTemplate("10", "../escape.json"));
        assertThrows(IOException.class, () -> service.exportTemplate("10", temp.resolve("absolute.json").toString()));
    }

    @Test void createsTemplateUnderRequestedParent() throws Exception {
        FakeGateway gateway = new FakeGateway();
        gateway.addPage("900", "Templates", 1, null, "DOC", "");
        Files.writeString(temp.resolve("new.json"), """
                {"format":"confluence-template","version":1,"title":"Imported","body":{"storage":"<p>Imported</p>"}}
                """);
        TemplateFileService service = new TemplateFileService(gateway, "900", temp.toString());
        JsonNode result = M.readTree(service.importTemplate("create", "new.json", "900", null, null));
        assertTrue(result.path("success").asBoolean());
        JsonNode created = gateway.pages.get(result.path("page_id").asText());
        assertEquals("900", created.path("ancestors").get(0).path("id").asText());
        assertEquals("<p>Imported</p>", created.path("body").path("storage").path("value").asText());
    }

    @Test void updateRequiresConfirmationAndPreservesLocation() throws Exception {
        FakeGateway gateway = new FakeGateway();
        gateway.addPage("900", "Templates", 1, null, "DOC", "");
        gateway.addPage("10", "Old title", 4, "900", "DOC", "<p>Old</p>");
        Files.writeString(temp.resolve("replacement.json"), """
                {"format":"confluence-template","version":1,"title":"New title","body":{"storage":"<p>New</p>"}}
                """);
        TemplateFileService service = new TemplateFileService(gateway, "900", temp.toString());
        var declined = service.importTemplate("update", "replacement.json", null, "10",
                request -> ConfirmationResult.of(ConfirmationOutcome.DECLINED_BY_USER));
        assertFalse(M.readTree(declined).path("success").asBoolean());
        assertEquals("Old title", gateway.pages.get("10").path("title").asText());

        var confirmed = service.importTemplate("update", "replacement.json", null, "10",
                request -> ConfirmationResult.of(ConfirmationOutcome.CONFIRMED, "accept", Map.of("decision", "confirm")));
        assertTrue(M.readTree(confirmed).path("success").asBoolean());
        JsonNode updated = gateway.pages.get("10");
        assertEquals("New title", updated.path("title").asText());
        assertEquals("<p>New</p>", updated.path("body").path("storage").path("value").asText());
        assertEquals("900", updated.path("ancestors").get(0).path("id").asText());
        assertEquals(5, updated.path("version").path("number").asInt());
        assertFalse(M.readTree(gateway.lastUpdatePayload).has("ancestors"), "Update must preserve the existing page location");
    }

    private static final class FakeGateway implements ConfluenceGateway {
        final Map<String, ObjectNode> pages = new HashMap<>(); int nextId = 100; String lastUpdatePayload;
        void addPage(String id, String title, int version, String parent, String space, String body) {
            ObjectNode p = M.createObjectNode(); p.put("id", id).put("type", "page").put("title", title);
            p.putObject("space").put("key", space); p.putObject("version").put("number", version);
            p.putObject("body").putObject("storage").put("value", body).put("representation", "storage");
            if (parent != null) p.putArray("ancestors").addObject().put("id", parent);
            pages.put(id, p);
        }
        @Override public String getPage(String id) throws IOException { ObjectNode p=pages.get(id); if(p==null) throw new IOException("404"); return M.writeValueAsString(p); }
        @Override public String createPage(String payload) throws IOException {
            JsonNode in=M.readTree(payload); String id=String.valueOf(nextId++); ObjectNode p=(ObjectNode)in.deepCopy();
            p.put("id",id); p.putObject("version").put("number",1); pages.put(id,p); return M.writeValueAsString(p);
        }
        @Override public String updatePage(String id,String payload) throws IOException { lastUpdatePayload=payload; JsonNode in=M.readTree(payload); ObjectNode old=pages.get(id); old.put("title",in.path("title").asText()); if(in.has("space")) old.set("space",in.path("space").deepCopy()); old.set("body",in.path("body").deepCopy()); old.set("version",in.path("version").deepCopy()); return M.writeValueAsString(old); }
        @Override public String getContentProperty(String p,String k) { throw new UnsupportedOperationException(); }
        @Override public String createContentProperty(String p,String x) { throw new UnsupportedOperationException(); }
        @Override public String updateContentProperty(String p,String k,String x) { throw new UnsupportedOperationException(); }
        @Override public String deletePage(String p) { throw new UnsupportedOperationException(); }
        @Override public String listChildPages(String p,int s,int l) { return "{\"results\":[]}"; }
        @Override public String listAttachments(String p,int s,int l) { return "{\"results\":[]}"; }
        @Override public String absoluteConfluenceUrl(String u) { return u; }
    }
}
