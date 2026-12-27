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
import org.example.model.ContentPropertyRecord;
import org.example.model.DocumentUpdateResult;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/** Creates working copies and applies their content to the original Confluence page. */
public final class DocumentUpdateService {
    private static final String UPDATE_PROPERTY = "ai-document-update";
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

        String workingTitle = title + WORKING_COPY_SUFFIX;
        if (workingTitle.length() > MAX_TITLE_LENGTH)
            workingTitle = title.substring(0, MAX_TITLE_LENGTH - WORKING_COPY_SUFFIX.length()) + WORKING_COPY_SUFFIX;
        ObjectNode payload = mapper.createObjectNode();
        payload.put("type", "page");
        payload.put("title", workingTitle);
        payload.putObject("space").put("key", spaceKey);
        payload.putObject("body").putObject("storage").put("value", body).put("representation", "storage");
        payload.putArray("ancestors").addObject().put("id", draftsParentId);

        JsonNode created = mapper.readTree(client.createPage(mapper.writeValueAsString(payload)));
        String workingId = created.path("id").asText("");
        if (!isPageId(workingId)) return result(false, "WORKING_COPY_CREATION_UNCERTAIN", sourcePageId,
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
            properties.create(workingId, UPDATE_PROPERTY, baseline);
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
        try { working = loadWorking(workingPageId); }
        catch (UpdateNotReady e) { return fail(e.code, e.sourceId, workingPageId, e.getMessage()); }
        Source source;
        try { source = loadSource(working.sourceId); }
        catch (UpdateNotReady e) { return fail(e.code, working.sourceId, workingPageId, e.getMessage()); }

        boolean sourceIsBaseline = working.sourceTitle.equals(source.title)
                && working.sourceHash.equals(sha256(source.body));
        boolean sourceAlreadyUpdated = working.targetTitle.equals(source.title)
                && working.body.equals(source.body);
        if (sourceAlreadyUpdated && !sourceIsBaseline) {
            // Recovery after a successful PUT whose response or cleanup outcome was uncertain.
            return deleteWorkingCopy(working, source.version, "CONFIRMED", true);
        }

        boolean workingIsUnchanged = working.targetTitle.equals(working.sourceTitle)
                && working.sourceHash.equals(sha256(working.body));
        boolean overwrite = !sourceIsBaseline;
        ConfirmationRequest request = new ConfirmationRequest(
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
                workingPageId, source.version, null, confirmation.outcome().name(), false, false,
                overwrite
                        ? "Overwrite was not confirmed; neither page was changed"
                        : "Applying the update was not confirmed; no Confluence content was changed",
                false, Map.of("source_content_changed", overwrite));

        // An unchanged copy is a confirmed no-op: no needless page version is created.
        if (workingIsUnchanged && sourceIsBaseline)
            return deleteWorkingCopy(working, source.version, "CONFIRMED", false);

        // The user explicitly approved this snapshot. Per the agreed operating model there is no
        // second baseline/conflict check after confirmation; Confluence's page version remains CAS.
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
        try {
            client.updatePage(source.id, mapper.writeValueAsString(pagePayload));
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            try {
                Source after = loadSource(source.id);
                if (working.targetTitle.equals(after.title) && working.body.equals(after.body))
                    return deleteWorkingCopy(working, after.version, "CONFIRMED", true);
            } catch (Exception ignored) {
                if (ignored instanceof InterruptedException) Thread.currentThread().interrupt();
            }
            return result(false, "UPDATE_OUTCOME_UNCERTAIN", source.id, workingPageId, source.version,
                    null, "CONFIRMED", false, false,
                    "The source update outcome could not be verified. The working copy was retained; inspect the source before retrying.",
                    false, Map.of("error_type", e.getClass().getSimpleName()));
        }

        JsonNode verified = readPage(source.id);
        if (pageVersion(verified) != source.version + 1
                || !working.targetTitle.equals(verified.path("title").asText())
                || !working.body.equals(verified.path("body").path("storage").path("value").asText(null)))
            return result(false, "APPLIED_VERIFICATION_FAILED", source.id, workingPageId,
                    pageVersion(verified), null, "CONFIRMED", true, false,
                    "The source update could not be independently verified; the working copy was retained",
                    false, Map.of());
        return deleteWorkingCopy(working, source.version + 1, "CONFIRMED", true);
    }

    private Working loadWorking(String id) throws IOException, InterruptedException {
        JsonNode page = readPage(id);
        if (!"page".equals(page.path("type").asText())) throw new UpdateNotReady("INVALID_WORKING_PAGE", null,
                "Working copy must be a Confluence page");
        ContentPropertyRecord property;
        try { property = properties.get(id, UPDATE_PROPERTY); }
        catch (ConfluenceApiException e) {
            if (e.statusCode() == 404) throw new UpdateNotReady("NOT_A_WORKING_COPY", null,
                    "The page has no ai-document-update baseline property");
            throw e;
        }
        JsonNode value = property.value();
        JsonNode sourceIdNode = value.get("sourcePageId");
        JsonNode sourceVersionNode = value.get("sourcePageVersion");
        JsonNode sourceTitleNode = value.get("sourceTitle");
        JsonNode sourceHashNode = value.get("sourceContentSha256");
        String sourceId = sourceIdNode != null && sourceIdNode.isTextual() ? sourceIdNode.asText() : "";
        String sourceTitle = sourceTitleNode != null && sourceTitleNode.isTextual() ? sourceTitleNode.asText() : "";
        String sourceHash = sourceHashNode != null && sourceHashNode.isTextual() ? sourceHashNode.asText() : "";
        if (value.size() != 4 || !isPageId(sourceId)
                || sourceVersionNode == null || !sourceVersionNode.isIntegralNumber()
                || !sourceVersionNode.canConvertToInt() || sourceVersionNode.intValue() < 1
                || sourceTitle.isBlank() || !sourceHash.matches("[0-9a-f]{64}"))
            throw new UpdateNotReady("INVALID_UPDATE_METADATA", sourceId,
                    "Working-copy ai-document-update must contain exactly sourcePageId, sourcePageVersion, sourceTitle and sourceContentSha256");
        int sourceVersion = sourceVersionNode.intValue();
        String title = page.path("title").asText("");
        String body = page.path("body").path("storage").path("value").asText(null);
        if (title.isBlank() || title.length() > MAX_TITLE_LENGTH || body == null)
            throw new UpdateNotReady("INVALID_WORKING_PAGE", sourceId, "Working copy has an invalid title or missing body.storage");
        String targetTitle = title.equals(sourceTitle + WORKING_COPY_SUFFIX) ? sourceTitle : title;
        return new Working(id, sourceId, sourceVersion, sourceTitle, sourceHash, targetTitle, body,
                pageVersion(page), page.path("space").path("key").asText(""));
    }

    private Source loadSource(String id) throws IOException, InterruptedException {
        JsonNode page = readPage(id);
        if (!"page".equals(page.path("type").asText())) throw new UpdateNotReady("INVALID_SOURCE_PAGE", id,
                "Original source is not a Confluence page");
        String body = page.path("body").path("storage").path("value").asText(null);
        if (body == null) throw new UpdateNotReady("INVALID_SOURCE_PAGE", id, "Original page has no body.storage");
        return new Source(id, page.path("title").asText(""), page.path("space").path("key").asText(""),
                pageVersion(page), body);
    }

    private DocumentUpdateResult deleteWorkingCopy(Working working, int sourceVersion,
                                                    String confirmation, boolean applied)
            throws IOException, InterruptedException {
        try {
            client.deletePage(working.id);
            try {
                client.getPage(working.id);
                return result(false, "APPLIED_CLEANUP_FAILED", working.sourceId, working.id, sourceVersion,
                        null, confirmation, applied, false,
                        "The original was updated, but the working copy is still readable after DELETE",
                        false, Map.of("working_copy_retained", true));
            } catch (ConfluenceApiException e) {
                if (e.statusCode() != 404) throw e;
            }
            return result(true, "OK", working.sourceId, working.id, sourceVersion, null,
                    confirmation, applied, true, null, false,
                    Map.of("working_copy_deleted", true, "parent_preserved", true));
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return result(false, "APPLIED_CLEANUP_FAILED", working.sourceId, working.id, sourceVersion,
                    null, confirmation, applied, false,
                    "The original matches the working copy, but deletion of the working copy could not be verified",
                    false, Map.of("error_type", e.getClass().getSimpleName()));
        }
    }

    private JsonNode readPage(String id) throws IOException, InterruptedException {
        try { return mapper.readTree(client.getPage(id)); }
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

    private static String sha256(String value) throws IOException {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception e) { throw new IOException("Could not calculate content fingerprint", e); }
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

    private record Working(String id, String sourceId, int sourceVersion, String sourceTitle, String sourceHash,
                           String targetTitle, String body, int pageVersion, String spaceKey) { }
    private record Source(String id, String title, String spaceKey, int version, String body) { }
    private static final class UpdateNotReady extends IOException {
        private static final long serialVersionUID = 1L;
        final String code; final String sourceId;
        UpdateNotReady(String code, String sourceId, String message) { super(message); this.code = code; this.sourceId = sourceId; }
    }
}
