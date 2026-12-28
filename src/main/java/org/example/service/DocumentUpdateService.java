package org.example.service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import org.example.ConfluenceApiException;
import org.example.ConfluenceGateway;
import org.example.confirmation.ConfirmationRequest;
import org.example.confirmation.ConfirmationResult;
import org.example.confirmation.UserConfirmationProvider;
import org.example.model.DocumentUpdateResult;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.example.service.DraftSnapshot.sha256;

/** Creates working copies and applies their content to the original Confluence page. */
public final class DocumentUpdateService {
    private static final String WORKING_COPY_SUFFIX = " [рабочая копия]";
    private static final int MAX_TITLE_LENGTH = 255;

    private final ConfluenceGateway client;
    private final ContentPropertyService properties;
    private final ObjectMapper mapper;
    private final String draftsParentId;

    public DocumentUpdateService(ConfluenceGateway client) {
        this(client, System.getenv("CONFLUENCE_DRAFTS_PARENT_ID"), JsonMapper.shared());
    }

    public DocumentUpdateService(ConfluenceGateway client, String draftsParentId) {
        this(client, draftsParentId, JsonMapper.shared());
    }

    DocumentUpdateService(ConfluenceGateway client, String draftsParentId, ObjectMapper mapper) {
        this.client = client;
        this.properties = new ContentPropertyService(client, mapper);
        this.mapper = mapper;
        this.draftsParentId = draftsParentId == null || draftsParentId.isBlank() ? null : draftsParentId.trim();
    }

    /** Creates a working copy and stores only the immutable source baseline on that copy. */
    public DocumentUpdateResult createDocumentUpdate(String sourcePageId, String changeSummary)
            throws IOException, InterruptedException {
        if (!isPageId(sourcePageId)) return result(false, "INVALID_ARGUMENT", sourcePageId, null, null,
                null, null, false, false, "source_page_id must contain digits only", false, Map.of());
        if (changeSummary == null || changeSummary.isBlank() || changeSummary.length() > 4000)
            return result(false, "INVALID_ARGUMENT", sourcePageId, null, null, null, null, false, false,
                    "change_summary must contain 1-4000 characters", false, Map.of());
        if (!isPageId(draftsParentId)) return result(false, "DRAFTS_PARENT_NOT_CONFIGURED", sourcePageId,
                null, null, null, null, false, false, "CONFLUENCE_DRAFTS_PARENT_ID is not configured", false, Map.of());

        JsonNode source = readPage(sourcePageId);
        if (!"page".equals(source.path("type").asText())) return fail("INVALID_SOURCE_PAGE", sourcePageId, null,
                "Source must be a Confluence page");
        String title = source.path("title").asText("");
        String body = source.path("body").path("storage").path("value").asText(null);
        String spaceKey = source.path("space").path("key").asText("");
        int sourceVersion = pageVersion(source);
        if (title.isBlank() || body == null || spaceKey.isBlank()) return fail("INVALID_SOURCE_PAGE", sourcePageId,
                null, "Source page response is missing title, space or body.storage");

        JsonNode parent = readPage(draftsParentId);
        if (!"page".equals(parent.path("type").asText())
                || !spaceKey.equals(parent.path("space").path("key").asText()))
            return fail("INVALID_DRAFTS_PARENT", sourcePageId, null,
                    "Configured drafts parent must be a page in the same Confluence space as the source");

        String workingTitle = workingTitle(title);
        ObjectNode payload = mapper.createObjectNode();
        payload.put("type", "page");
        payload.put("title", workingTitle);
        payload.putObject("space").put("key", spaceKey);
        payload.putObject("body").putObject("storage").put("value", body).put("representation", "storage");
        payload.putArray("ancestors").addObject().put("id", draftsParentId);

        JsonNode created = mapper.readTree(client.createPage(mapper.writeValueAsString(payload)));
        String workingId = created.path("id").asText("");
        if (!isPageId(workingId) || workingId.equals(sourcePageId) || workingId.equals(draftsParentId)) return result(false, "WORKING_COPY_CREATION_UNCERTAIN", sourcePageId,
                null, sourceVersion, null, null, false, false,
                "Confluence did not return a valid working-copy page ID; inspect the drafts parent before retrying",
                false, Map.of("drafts_parent_page_id", draftsParentId));
        int workingVersion = pageVersion(created);

        ObjectNode baseline = mapper.createObjectNode();
        baseline.put("sourcePageId", sourcePageId);
        baseline.put("sourcePageVersion", sourceVersion);
        baseline.put("sourceTitle", title);
        baseline.put("sourceContentSha256", sha256(body));
        try {
            properties.create(workingId, DraftSnapshot.KEY, baseline);
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return result(false, "WORKING_COPY_PARTIAL_FAILURE", sourcePageId, workingId, workingVersion,
                    null, null, false, false,
                    "Working page was created but its baseline property could not be initialized; retain it for inspection",
                    false, Map.of("failed_step", "create_ai_document_update_property",
                            "error_type", e.getClass().getSimpleName(), "working_copy_retained", true));
        }
        return result(true, "OK", sourcePageId, workingId, workingVersion, null, null, false, false,
                null, false, Map.of("source_page_version", sourceVersion,
                        "change_summary", changeSummary.trim(), "drafts_parent_page_id", draftsParentId));
    }

    /** Confirms and applies a working copy. A changed source requires explicit overwrite consent. */
    public DocumentUpdateResult approveDocumentUpdate(String workingPageId, UserConfirmationProvider provider)
            throws IOException, InterruptedException {
        if (!isPageId(workingPageId)) return result(false, "INVALID_ARGUMENT", null, workingPageId,
                null, null, null, false, false, "working_page_id must contain digits only", false, Map.of());
        if (provider == null) throw new IllegalArgumentException("Confirmation provider is required");

        Working working;
        Source source;
        try {
            working = loadWorking(workingPageId);
            JsonNode original = readPage(working.sourceId);
            working.snapshot.validateOriginal(original);
            source = parseSource(working.sourceId, original);
        } catch (UpdateNotReady e) {
            return fail(e.code, e.sourceId, workingPageId, e.getMessage());
        } catch (DraftSnapshot.Invalid e) {
            return fail(e.code, null, workingPageId, e.getMessage());
        } catch (IOException | RuntimeException e) {
            return fail("WORKING_COPY_UNAVAILABLE", null, workingPageId, "Cannot verify working copy, original or metadata");
        }

        boolean sourceIsBaseline = working.sourceTitle.equals(source.title)
                && working.sourceHash.equals(sha256(source.body));
        boolean sourceAlreadyUpdated = working.targetTitle.equals(source.title)
                && working.body.equals(source.body);
        // Matching content cannot prove that a previous invocation authorized deletion.
        boolean recovery = sourceAlreadyUpdated && !sourceIsBaseline;
        boolean overwrite = !sourceIsBaseline && !recovery;
        ConfirmationRequest request = recovery ? new ConfirmationRequest(
                "approve_document_update_cleanup", working.id, working.snapshot.title(), working.snapshot.space(),
                "Оригинал уже совпадает с рабочей копией. Удалить рабочую копию?",
                working.snapshot.version(),
                List.of("Оригинал (ID " + source.id + ", версия " + source.version + ") останется без изменений.",
                        "Рабочая копия будет перемещена в корзину Confluence."),
                List.of()) : new ConfirmationRequest(
                overwrite ? "approve_document_update_overwrite" : "approve_document_update",
                source.id, source.title, source.spaceKey,
                overwrite
                        ? "Оригинал изменился после создания рабочей копии. Требуется разрешение на полную замену."
                        : "Применение изменений из рабочей копии",
                source.version,
                overwrite
                        ? List.of("Текущее содержимое оригинала будет полностью заменено содержимым рабочей копии.",
                                  "Изменения, внесённые в оригинал после создания рабочей копии, будут потеряны.",
                                  "Расположение оригинала, его ID и URL сохраняются.",
                                  "После проверки обновления рабочая копия будет удалена.")
                        : List.of("Заголовок и содержимое оригинала будут заменены содержимым рабочей копии.",
                                  "ID, URL, пространство и текущее расположение оригинала сохраняются.",
                                  "После проверки обновления рабочая копия будет удалена."),
                List.of());
        ConfirmationResult confirmation = provider.confirm(request);
        if (!confirmation.isConfirmed()) return result(false, confirmation.outcome().name(), source.id,
                workingPageId, source.version, null, confirmation.outcome().name(), recovery, false,
                recovery ? "Original already matches the copy. Cleanup was not confirmed; no pages were changed."
                : overwrite
                        ? "Overwrite was not confirmed; neither page was changed"
                        : "Applying the update was not confirmed; no Confluence content was changed",
                false, Map.of("source_content_changed", !sourceIsBaseline));

        // Neither recovery nor a no-op has a conditional PUT to detect a concurrent original edit.
        if (sourceAlreadyUpdated) {
            try {
                if (!source.equals(parseSource(source.id, readPage(source.id))))
                    return fail("SOURCE_CONFLICT", source.id, working.id, "Original changed. Review and confirm again.");
            } catch (IOException | RuntimeException e) {
                return fail("SOURCE_CONFLICT", source.id, working.id, "Cannot verify original. Review and confirm again.");
            }
            return deleteWorkingCopy(working, source.version, confirmation, recovery);
        }

        // Keep the confirmed source revision for optimistic locking, even after a long prompt.
        if (source.version == Integer.MAX_VALUE) return fail("PAGE_VERSION_OVERFLOW", source.id,
                workingPageId, "Source page version cannot be incremented");
        ObjectNode pagePayload = mapper.createObjectNode();
        pagePayload.put("id", source.id);
        pagePayload.put("type", "page");
        pagePayload.put("title", working.targetTitle);
        pagePayload.putObject("space").put("key", source.spaceKey);
        pagePayload.putObject("body").putObject("storage").put("value", working.body).put("representation", "storage");
        pagePayload.putObject("version").put("number", source.version + 1);
        // ancestors deliberately omitted: preserve the user's current page location.
        String payload = mapper.writeValueAsString(pagePayload);
        String conflict = conflict(working);
        if (conflict != null) return fail("WORKING_COPY_CONFLICT", source.id, working.id, conflict);
        try {
            client.updatePage(source.id, payload);
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            if (e instanceof ConfluenceApiException api && api.statusCode() == 409)
                return fail("SOURCE_CONFLICT", source.id, working.id, "Original version conflict. Review and confirm again.");
            try {
                Source after = parseSource(source.id, readPage(source.id));
                if (after.version == source.version + 1 && working.targetTitle.equals(after.title) && working.body.equals(after.body))
                    return deleteWorkingCopy(working, after.version, confirmation, true);
            } catch (Exception ignored) {
                if (ignored instanceof InterruptedException) Thread.currentThread().interrupt();
            }
            return result(false, "UPDATE_OUTCOME_UNCERTAIN", source.id, workingPageId, source.version,
                    null, "CONFIRMED", false, false,
                    "The source update outcome could not be verified. The working copy was retained; inspect the source before retrying.",
                    false, Map.of("error_type", e.getClass().getSimpleName()));
        }

        try {
            Source verified = parseSource(source.id, readPage(source.id));
            if (verified.version == source.version + 1 && working.targetTitle.equals(verified.title)
                    && working.body.equals(verified.body))
                return deleteWorkingCopy(working, verified.version, confirmation, true);
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
        }
        return result(false, "APPLIED_VERIFICATION_FAILED", source.id, workingPageId,
                source.version + 1, null, "CONFIRMED", true, false,
                "Confluence acknowledged the update, but verification failed. Working copy deletion skipped.",
                false, Map.of());
    }

    private static String workingTitle(String title) {
        int end = Math.min(title.length(), MAX_TITLE_LENGTH - WORKING_COPY_SUFFIX.length());
        if (end < title.length() && Character.isHighSurrogate(title.charAt(end - 1))) end--;
        return title.substring(0, end) + WORKING_COPY_SUFFIX;
    }

    private Working loadWorking(String id) throws IOException, InterruptedException {
        DraftSnapshot draft = DraftSnapshot.read(client, mapper, properties, draftsParentId, id);
        if (draft.property() == null)
            throw new UpdateNotReady("NOT_A_WORKING_COPY", null, "Missing ai-document-update baseline");
        JsonNode value = draft.property().value();
        String sourceTitle = value.path("sourceTitle").asText();
        String targetTitle = draft.title().equals(workingTitle(sourceTitle)) ? sourceTitle : draft.title();
        return new Working(id, draft.sourceId(), sourceTitle, value.path("sourceContentSha256").asText(),
                targetTitle, draft.body(), draft);
    }

    private String conflict(Working working) {
        try {
            DraftSnapshot current = DraftSnapshot.read(client, mapper, properties, draftsParentId, working.id);
            if (working.snapshot.equals(current)) return null;
            return "Working copy, location or metadata changed. Review it and confirm again.";
        } catch (DraftSnapshot.Invalid e) {
            return e.getMessage() + ". Review the working copy and confirm again.";
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return "Cannot recheck working copy or metadata (" + failureType(e) + "). Review and confirm again.";
        }
    }

    private static String failureType(Exception e) {
        return e instanceof ConfluenceApiException api ? "HTTP " + api.statusCode() : e.getClass().getSimpleName();
    }

    private Source parseSource(String id, JsonNode page) throws IOException {
        if (!"page".equals(page.path("type").asText())) throw new UpdateNotReady("INVALID_SOURCE_PAGE", id,
                "Original source is not a Confluence page");
        JsonNode body = page.path("body").path("storage").path("value");
        if (!body.isTextual()) throw new UpdateNotReady("INVALID_SOURCE_PAGE", id, "Original page has no body.storage");
        return new Source(id, page.path("title").asText(""), page.path("space").path("key").asText(""),
                pageVersion(page), body.asText());
    }

    private DocumentUpdateResult deleteWorkingCopy(Working working, int sourceVersion,
                                                    ConfirmationResult approval, boolean applied) {
        if (!approval.isConfirmed()) throw new IllegalStateException("Working copy deletion requires confirmation");
        String confirmation = approval.outcome().name();
        String prefix = applied ? "Original updated. " : "Original unchanged. ";
        String conflict = conflict(working);
        if (conflict != null)
            return result(false, applied ? "APPLIED_CLEANUP_FAILED" : "WORKING_COPY_CONFLICT",
                    working.sourceId, working.id, sourceVersion, null, confirmation, applied, false,
                    prefix + "Working copy deletion skipped. " + conflict, false, Map.of("delete_attempted", false));
        boolean acknowledged = false;
        try {
            client.deletePage(working.id);
            acknowledged = true;
            try {
                client.getPage(working.id);
                return result(false, applied ? "APPLIED_CLEANUP_FAILED" : "CLEANUP_FAILED", working.sourceId, working.id, sourceVersion,
                        null, confirmation, applied, false,
                        prefix + "Working copy still readable after DELETE",
                        false, Map.of("working_copy_retained", true));
            } catch (ConfluenceApiException e) {
                if (e.statusCode() != 404) throw e;
            }
            return result(true, "OK", working.sourceId, working.id, sourceVersion, null,
                    confirmation, applied, true, null, false,
                    Map.of("working_copy_deleted", true, "parent_preserved", true));
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return result(false, applied ? "APPLIED_CLEANUP_FAILED" : "CLEANUP_FAILED", working.sourceId, working.id, sourceVersion,
                    null, confirmation, applied, false,
                    prefix + (acknowledged ? "Working copy deletion could not be verified" : "Working copy DELETE failed or outcome unknown")
                            + " (" + failureType(e) + ")",
                    false, Map.of("error_type", e.getClass().getSimpleName()));
        }
    }

    private JsonNode readPage(String id) throws IOException, InterruptedException {
        try {
            JsonNode page = mapper.readTree(client.getPage(id));
            if (!id.equals(page.path("id").asText()))
                throw new UpdateNotReady("INVALID_PAGE_ID", id, "Unexpected Confluence page ID");
            return page;
        }
        catch (ConfluenceApiException e) {
            if (e.statusCode() == 404 || e.statusCode() == 403)
                throw new UpdateNotReady("PAGE_NOT_FOUND", id, "The requested Confluence page is unavailable");
            throw e;
        }
    }

    private int pageVersion(JsonNode page) throws IOException {
        JsonNode n = page.path("version").path("number");
        if (!n.isIntegralNumber() || !n.canConvertToInt() || n.intValue() < 1)
            throw new IOException("Confluence page response has an invalid version number");
        return n.intValue();
    }

    private static boolean isPageId(String value) { return value != null && value.matches("\\d+"); }
    private DocumentUpdateResult fail(String code, String source, String working, String message) {
        return result(false, code, source, working, null, null, null, false, false, message, false, Map.of());
    }
    private DocumentUpdateResult result(boolean success, String code, String source, String working, Integer version,
                                        String updateId, String confirmation, boolean applied, boolean deleted,
                                        String message, boolean retryable, Map<String, Object> details) {
        return new DocumentUpdateResult(success, code, source, working, version, confirmation,
                applied, deleted, message, retryable, details);
    }

    private record Working(String id, String sourceId, String sourceTitle, String sourceHash,
                           String targetTitle, String body, DraftSnapshot snapshot) { }
    private record Source(String id, String title, String spaceKey, int version, String body) { }
    private static final class UpdateNotReady extends IOException {
        private static final long serialVersionUID = 1L;
        final String code; final String sourceId;
        UpdateNotReady(String code, String sourceId, String message) { super(message); this.code = code; this.sourceId = sourceId; }
    }
}
