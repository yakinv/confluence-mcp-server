package org.example.service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import org.example.ConfluenceApiException;
import org.example.ConfluenceGateway;
import org.example.confirmation.ConfirmationRequest;
import org.example.confirmation.ConfirmationResult;
import org.example.confirmation.UserConfirmationProvider;

import java.io.IOException;
import java.util.List;

/** Deletes an ordinary draft or an update working copy after explicit user confirmation. */
public final class DraftDiscardService {
    private static final String UPDATE_PROPERTY = "ai-document-update";
    private final ConfluenceGateway client;
    private final ObjectMapper mapper;
    private final ContentPropertyService properties;
    private final String draftsParentId;

    public DraftDiscardService(ConfluenceGateway client) {
        this(client, System.getenv("CONFLUENCE_DRAFTS_PARENT_ID"), JsonMapper.shared());
    }
    public DraftDiscardService(ConfluenceGateway client, String draftsParentId) {
        this(client, draftsParentId, JsonMapper.shared());
    }
    DraftDiscardService(ConfluenceGateway client, String draftsParentId, ObjectMapper mapper) {
        this.client = client;
        this.mapper = mapper;
        this.properties = new ContentPropertyService(client, mapper);
        this.draftsParentId = draftsParentId == null || draftsParentId.isBlank() ? null : draftsParentId.trim();
    }

    public Result discard(String pageId, UserConfirmationProvider provider)
            throws IOException, InterruptedException {
        if (pageId == null || !pageId.matches("\\d+"))
            return result(false, "INVALID_ARGUMENT", pageId, null, null, "page_id must contain digits only");
        if (provider == null) throw new IllegalArgumentException("Confirmation provider is required");
        JsonNode page;
        try { page = mapper.readTree(client.getPage(pageId)); }
        catch (ConfluenceApiException e) {
            if (e.statusCode() == 404 || e.statusCode() == 403)
                return result(false, "PAGE_NOT_FOUND", pageId, null, null, "The page is unavailable");
            throw e;
        }
        if (!"page".equals(page.path("type").asText()))
            return result(false, "NOT_A_PAGE", pageId, null, null, "The target is not a Confluence page");
        if (draftsParentId == null || !draftsParentId.matches("\\d+"))
            return result(false, "DRAFTS_PARENT_NOT_CONFIGURED", pageId, null, null,
                    "CONFLUENCE_DRAFTS_PARENT_ID is not configured");
        boolean underDrafts = false;
        JsonNode ancestors = page.path("ancestors");
        if (ancestors.isArray()) {
            for (JsonNode ancestor : ancestors) {
                if (draftsParentId.equals(ancestor.path("id").asText())) { underDrafts = true; break; }
            }
        }
        if (!underDrafts)
            return result(false, "NOT_A_DRAFT_PAGE", pageId, null, null,
                    "Only pages inside the configured drafts hierarchy can be discarded");
        int version = page.path("version").path("number").asInt(0);
        if (version < 1) throw new IOException("Confluence page has an invalid version number");
        String title = page.path("title").asText("Untitled");
        String space = page.path("space").path("key").asText("unknown");
        boolean workingCopy;
        try { properties.get(pageId, UPDATE_PROPERTY); workingCopy = true; }
        catch (ConfluenceApiException e) {
            if (e.statusCode() != 404) throw e;
            workingCopy = false;
        }

        ConfirmationRequest request = new ConfirmationRequest(
                "discard_document_draft", pageId, title, space,
                workingCopy ? "Отмена рабочей копии обновления" : "Отмена обычного черновика",
                version,
                workingCopy
                        ? List.of("Рабочая копия будет перемещена в корзину Confluence.",
                                  "Исходная страница останется без изменений.")
                        : List.of("Страница-черновик будет перемещена в корзину Confluence.",
                                  "Операцию нельзя будет отменить средствами этого MCP-инструмента."),
                List.of());
        ConfirmationResult confirmation = provider.confirm(request);
        if (!confirmation.isConfirmed())
            return result(false, confirmation.outcome().name(), pageId, workingCopy ? "working_copy" : "draft",
                    version, "Deletion was not confirmed; the page was not changed");

        try { client.deletePage(pageId); }
        catch (IOException e) {
            if (!(e instanceof ConfluenceApiException api && api.statusCode() == 404))
                return result(false, "DELETE_FAILED", pageId, workingCopy ? "working_copy" : "draft",
                        version, safe(e));
        }
        try {
            client.getPage(pageId);
            return result(false, "DELETE_NOT_VERIFIED", pageId, workingCopy ? "working_copy" : "draft",
                    version, "The page is still readable after DELETE");
        } catch (ConfluenceApiException e) {
            if (e.statusCode() == 404)
                return result(true, "OK", pageId, workingCopy ? "working_copy" : "draft", version, null);
            return result(false, "DELETE_VERIFICATION_FAILED", pageId,
                    workingCopy ? "working_copy" : "draft", version, safe(e));
        }
    }

    private static String safe(Exception e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
    private static Result result(boolean success, String code, String page, String kind, Integer version, String message) {
        return new Result(success, code, page, kind, version, message);
    }
    public record Result(boolean success, String code, String pageId, String pageKind, Integer pageVersion, String message) { }
}
