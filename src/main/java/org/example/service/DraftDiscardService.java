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
        DraftSnapshot draft;
        try {
            draft = DraftSnapshot.read(client, mapper, properties, draftsParentId, pageId);
            if (draft.property() != null)
                draft.validateOriginal(mapper.readTree(client.getPage(draft.sourceId())));
        } catch (DraftSnapshot.Invalid e) {
            return result(false, e.code, pageId, null, null, e.getMessage());
        } catch (IOException | RuntimeException e) {
            String code = e instanceof ConfluenceApiException api && (api.statusCode() == 403 || api.statusCode() == 404)
                    ? "PAGE_NOT_FOUND" : "DRAFT_VERIFICATION_FAILED";
            return result(false, code, pageId, null, null, "Cannot verify draft, metadata or original");
        }
        int version = draft.version();
        boolean workingCopy = draft.property() != null;
        String kind = workingCopy ? "working_copy" : "draft";

        ConfirmationRequest request = new ConfirmationRequest(
                "discard_document_draft", pageId, draft.title(), draft.space(),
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
            return result(false, confirmation.outcome().name(), pageId, kind,
                    version, "Deletion was not confirmed; the page was not changed");

        try {
            if (workingCopy) draft.validateOriginal(mapper.readTree(client.getPage(draft.sourceId())));
            if (!draft.equals(DraftSnapshot.read(client, mapper, properties, draftsParentId, pageId)))
                return result(false, "DRAFT_CONFLICT", pageId, kind, version,
                        "Draft, location or metadata changed. Review it and confirm again.");
        } catch (IOException | RuntimeException e) {
            return result(false, "DRAFT_CONFLICT", pageId, kind, version,
                    "Cannot verify draft, metadata or original. Review and confirm again.");
        }
        try { client.deletePage(pageId); }
        catch (IOException e) {
            if (!(e instanceof ConfluenceApiException api && api.statusCode() == 404))
                return result(false, "DELETE_FAILED", pageId, kind,
                        version, safe(e));
        }
        try {
            client.getPage(pageId);
            return result(false, "DELETE_NOT_VERIFIED", pageId, kind,
                    version, "The page is still readable after DELETE");
        } catch (ConfluenceApiException e) {
            if (e.statusCode() == 404)
                return result(true, "OK", pageId, kind, version, null);
            return result(false, "DELETE_VERIFICATION_FAILED", pageId,
                    kind, version, safe(e));
        }
    }

    private static String safe(Exception e) {
        return e instanceof ConfluenceApiException api ? api.getMessage() : "Confluence request failed";
    }
    private static Result result(boolean success, String code, String page, String kind, Integer version, String message) {
        return new Result(success, code, page, kind, version, message);
    }
    public record Result(boolean success, String code, String pageId, String pageKind, Integer pageVersion, String message) { }
}
