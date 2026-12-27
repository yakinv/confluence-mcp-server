package org.example.service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import org.example.ConfluenceApiException;
import org.example.ConfluenceGateway;
import org.example.model.CreateDocumentResult;

import java.io.IOException;

/** Creates ordinary Confluence pages from validated catalog templates. */
public final class DocumentCreationService {
    private final ConfluenceGateway client;
    private final ObjectMapper mapper;
    private final String draftsParentId;
    private final String templatesRootPageId;

    public DocumentCreationService(ConfluenceGateway client) {
        this(client, System.getenv("CONFLUENCE_DRAFTS_PARENT_ID"), System.getenv("CONFLUENCE_TEMPLATES_ROOT_ID"), JsonMapper.shared());
    }

    public DocumentCreationService(ConfluenceGateway client, String draftsParentId) {
        this(client, draftsParentId, System.getenv("CONFLUENCE_TEMPLATES_ROOT_ID"), JsonMapper.shared());
    }

    public DocumentCreationService(ConfluenceGateway client, String draftsParentId, String templatesRootPageId) {
        this(client, draftsParentId, templatesRootPageId, JsonMapper.shared());
    }

    DocumentCreationService(
            ConfluenceGateway client,
            String draftsParentId,
            String templatesRootPageId,
            ObjectMapper mapper) {
        this.client = client;
        this.mapper = mapper;
        this.draftsParentId = draftsParentId == null || draftsParentId.isBlank()
                ? null : draftsParentId.trim();
        this.templatesRootPageId = templatesRootPageId == null || templatesRootPageId.isBlank()
                ? null : templatesRootPageId.trim();
    }

    public CreateDocumentResult createDocument(
            String title,
            String templatePageId,
            int expectedTemplatePageVersion,
            String content,
            boolean dryRun) throws IOException, InterruptedException {
        validateArguments(title, templatePageId, expectedTemplatePageVersion, content);

        TemplateLoad template = loadTemplate(title, templatePageId, expectedTemplatePageVersion);
        if (template.error() != null) {
            return template.error();
        }

        ParentLoad parent = resolveDraftsParent(title, templatePageId, template.version());
        if (parent.error() != null) {
            return parent.error();
        }

        if (dryRun) {
            return new CreateDocumentResult(false, true, null, title.trim(), parent.spaceKey(),
                    null, null, null, "Validation successful. No page was created.", false,
                    details("drafts_parent_id", parent.parentId()));
        }

        CreateDocumentResult verification = verifyTemplateUnchanged(
                title, parent.spaceKey(), templatePageId, expectedTemplatePageVersion,
                template.version());
        if (verification != null) {
            return verification;
        }

        PageCreation created = createPage(title, parent.spaceKey(), parent.parentId(), content,
                templatePageId, template.version());
        if (created.error() != null) {
            return created.error();
        }

        // A newly created document is an ordinary Confluence page. MCP deliberately
        // does not attach lifecycle, template-provenance or status-history properties.
        return new CreateDocumentResult(true, true, created.pageId(), title.trim(), parent.spaceKey(),
                created.pageVersion(), created.pageUrl(), null,
                "Confluence page created successfully.", false, details("drafts_parent_id", parent.parentId()));
    }

    /** Результат фазы: либо готовый ответ-ошибка, либо версия шаблона и тип документа. */
    private record TemplateLoad(CreateDocumentResult error, int version) {
        static TemplateLoad ok(int version) { return new TemplateLoad(null, version); }
        static TemplateLoad fail(CreateDocumentResult error) { return new TemplateLoad(error, 0); }
    }

    /** Результат фазы: либо готовый ответ-ошибка, либо родительская страница черновиков и пространство. */
    private record ParentLoad(CreateDocumentResult error, String parentId, String spaceKey) {
        static ParentLoad ok(String parentId, String spaceKey) {
            return new ParentLoad(null, parentId, spaceKey);
        }

        static ParentLoad fail(CreateDocumentResult error) {
            return new ParentLoad(error, null, null);
        }
    }

    /** Результат фазы: либо готовый ответ (partial/error), либо идентификатор и версия созданной страницы. */
    private record PageCreation(CreateDocumentResult error, String pageId, Integer pageVersion, String pageUrl) {
        static PageCreation ok(String pageId, Integer pageVersion, String pageUrl) {
            return new PageCreation(null, pageId, pageVersion, pageUrl);
        }

        static PageCreation fail(CreateDocumentResult error) {
            return new PageCreation(error, null, null, null);
        }
    }

    private TemplateLoad loadTemplate(String title, String templatePageId, int expectedTemplatePageVersion)
            throws IOException, InterruptedException {
        final JsonNode templatePage;
        try {
            templatePage = readPage(templatePageId, "template");
        } catch (IOException e) {
            return TemplateLoad.fail(error("TEMPLATE_UNAVAILABLE", "The selected template page is unavailable or could not be read.",
                    isRetryable(e), title, null, templatePageId, null, null));
        }
        if (!"page".equals(templatePage.path("type").asText())) {
            return TemplateLoad.fail(error("TEMPLATE_UNAVAILABLE", "The selected template is not a Confluence page.",
                    false, title, null, templatePageId, null, null));
        }
        int actualTemplateVersion = requiredPageVersion(templatePage, "template");
        if (actualTemplateVersion != expectedTemplatePageVersion) {
            return TemplateLoad.fail(error("TEMPLATE_VERSION_CHANGED",
                    "The template changed after its instructions were read. Read it again and prepare the document again.",
                    false, title, null, templatePageId, actualTemplateVersion,
                    details("expected_version", expectedTemplatePageVersion,
                            "actual_version", actualTemplateVersion)));
        }

        if (templatesRootPageId == null || !templatesRootPageId.matches("\\d+")) {
            return TemplateLoad.fail(error("TEMPLATES_ROOT_UNAVAILABLE",
                    "CONFLUENCE_TEMPLATES_ROOT_ID must be configured to validate the selected template.",
                    false, title, null, templatePageId, actualTemplateVersion, null));
        }
        JsonNode ancestors = templatePage.path("ancestors");
        boolean insideTemplateTree = false;
        if (ancestors.isArray()) {
            for (JsonNode ancestor : ancestors) {
                if (templatesRootPageId.equals(ancestor.path("id").asText())) insideTemplateTree = true;
            }
        }
        if (!insideTemplateTree) {
            return TemplateLoad.fail(error("INVALID_TEMPLATE", "The selected page is not inside the configured templates hierarchy.",
                    false, title, null, templatePageId, actualTemplateVersion, null));
        }
        return TemplateLoad.ok(actualTemplateVersion);
    }

    private ParentLoad resolveDraftsParent(String title, String templatePageId, int actualTemplateVersion)
            throws InterruptedException {
        final String parentId;
        final JsonNode parent;
        try {
            parentId = requireDraftsParentId();
            parent = readPage(parentId, "configured drafts parent");
        } catch (RuntimeException | IOException e) {
            return ParentLoad.fail(error("DRAFTS_PARENT_UNAVAILABLE", safeMessage(e), isRetryable(e),
                    title, null, templatePageId, actualTemplateVersion, null));
        }
        String actualParentId = parent.path("id").asText("");
        String spaceKey = parent.path("space").path("key").asText("");
        if (!"page".equals(parent.path("type").asText())
                || !parentId.equals(actualParentId) || spaceKey.isBlank()) {
            return ParentLoad.fail(error("DRAFTS_PARENT_UNAVAILABLE", "Could not verify the configured drafts parent page and its space.",
                    false, title, null, templatePageId, actualTemplateVersion, null));
        }
        return ParentLoad.ok(parentId, spaceKey);
    }

    // Re-read the page immediately before creation to ensure the template version and hierarchy are unchanged.
    private CreateDocumentResult verifyTemplateUnchanged(
            String title, String spaceKey, String templatePageId, int expectedTemplatePageVersion,
            int actualTemplateVersion) throws IOException, InterruptedException {
        final JsonNode latestTemplatePage;
        try {
            latestTemplatePage = readPage(templatePageId, "template");
        } catch (IOException e) {
            return error("TEMPLATE_UNAVAILABLE", "The selected template became unavailable immediately before creation.",
                    isRetryable(e), title, spaceKey, templatePageId, actualTemplateVersion, null);
        }
        int latestTemplateVersion = requiredPageVersion(latestTemplatePage, "template");
        if (latestTemplateVersion != expectedTemplatePageVersion) {
            return error("TEMPLATE_VERSION_CHANGED",
                    "The template changed immediately before creation. Read it again and prepare the document again.",
                    false, title, spaceKey, templatePageId, latestTemplateVersion,
                    details("expected_version", expectedTemplatePageVersion,
                            "actual_version", latestTemplateVersion));
        }
        JsonNode ancestors = latestTemplatePage.path("ancestors");
        boolean insideTemplateTree = false;
        if (ancestors.isArray()) for (JsonNode ancestor : ancestors) {
            if (templatesRootPageId.equals(ancestor.path("id").asText())) insideTemplateTree = true;
        }
        if (!insideTemplateTree) {
            return error("INVALID_TEMPLATE", "The selected page is no longer inside the configured templates hierarchy.",
                    false, title, spaceKey, templatePageId, latestTemplateVersion, null);
        }
        return null;
    }

    private PageCreation createPage(
            String title, String spaceKey, String parentId, String content,
            String templatePageId, int actualTemplateVersion) {
        String pageId = null;
        String pageUrl = null;
        Integer pageVersion = null;
        try {
            ObjectNode pagePayload = mapper.createObjectNode();
            pagePayload.put("type", "page");
            pagePayload.put("title", title.trim());
            pagePayload.putObject("space").put("key", spaceKey);
            ObjectNode storage = pagePayload.putObject("body").putObject("storage");
            storage.put("value", content);
            storage.put("representation", "storage");
            pagePayload.putArray("ancestors").addObject().put("id", parentId);

            JsonNode created = mapper.readTree(client.createPage(mapper.writeValueAsString(pagePayload)));
            pageId = created.path("id").asText("");
            if (!pageId.matches("\\d+")) {
                throw new IOException("Confluence created a page but returned no valid page ID");
            }
            pageVersion = created.path("version").path("number").isInt()
                    ? created.path("version").path("number").intValue() : null;
            if (pageVersion == null || pageVersion < 1) {
                return PageCreation.fail(partial(pageId, title, spaceKey, null, null, "PAGE_VERSION_UNAVAILABLE", new IOException(
                                "The page was created, but Confluence did not return its version"),
                        "extract_page_version"));
            }
            String webui = created.path("_links").path("webui").asText("");
            pageUrl = webui.isBlank() ? null : client.absoluteConfluenceUrl(webui);
        } catch (Exception e) {
            if (pageId != null && pageId.matches("\\d+")) {
                return PageCreation.fail(partial(pageId, title, spaceKey, pageVersion, pageUrl, "PAGE_RESPONSE_PROCESSING_FAILED", e,
                        "process_creation_response"));
            }
            if (e instanceof ConfluenceApiException api && api.statusCode() < 500) {
                // Детерминированный HTTP-отказ: страница не была создана.
                return PageCreation.fail(error("PAGE_CREATION_FAILED", safeMessage(e), false,
                        title, spaceKey, templatePageId, actualTemplateVersion,
                        details("creation_outcome_may_be_uncertain", false)));
            }
            // Таймаут или сетевая ошибка: страница могла быть создана.
            return PageCreation.fail(error("PAGE_CREATION_OUTCOME_UNKNOWN",
                    safeMessage(e) + " The page may or may not exist; absence from Confluence search is not proof it was not created (search indexing is asynchronous).",
                    false,
                    title, spaceKey, templatePageId, actualTemplateVersion,
                    details("creation_outcome_may_be_uncertain", true,
                            "failed_step", "create_page",
                            "drafts_parent_page_id", parentId,
                            "manual_check", "Wait at least the configured CONFLUENCE_REQUEST_TIMEOUT_SECONDS plus a margin, then list the child pages of drafts parent '"
                                    + parentId + "' with get_page and check candidates for an exact title match '" + title.trim()
                                    + "'. A retry is allowed only if no candidate exists; never retry when a candidate or ambiguity remains.")));
        }
        return PageCreation.ok(pageId, pageVersion, pageUrl);
    }

    private CreateDocumentResult partial(String pageId, String title, String spaceKey,
                                         Integer pageVersion, String url, String code,
                                         Exception cause, String failedStep) {
        ObjectNode details = this.details("recovery_required", true, "failed_step", failedStep);
        return new CreateDocumentResult(false, true, pageId, title.trim(), spaceKey,
                pageVersion, url, code, safeMessage(cause), false, details);
    }

    private JsonNode readPage(String pageId, String description) throws IOException, InterruptedException {
        try {
            JsonNode page = mapper.readTree(client.getPage(pageId));
            if (page == null || !page.isObject() || !page.path("id").asText("").equals(pageId)) {
                throw new IOException("Confluence returned an invalid " + description + " page response");
            }
            return page;
        } catch (ConfluenceApiException e) {
            if (e.statusCode() == 404 || e.statusCode() == 403) {
                throw new IOException("The " + description + " page is unavailable", e);
            }
            throw e;
        }
    }

    private static int requiredPageVersion(JsonNode page, String description) throws IOException {
        JsonNode version = page.path("version").path("number");
        if (version == null || version.isMissingNode() || version.isNull()) {
            throw new IOException("Confluence response is missing the " + description + " page version");
        }
        // Только JSON-целое: строки, дробные и плавающие числа (включая 1.0) отклоняются,
        // иначе asInt() усек бы их до целого и пропустил некорректную версию
        if (!version.isIntegralNumber() || version.isFloatingPointNumber()) {
            throw new IOException("Confluence response contains an invalid " + description
                    + " page version: expected a JSON integer, got " + version.asText());
        }
        // Защита от переполнения: значение вне диапазона int не должно усекаться intValue()/asInt()
        if (!version.canConvertToInt()) {
            throw new IOException("Confluence response contains an out-of-range " + description
                    + " page version: " + version.asText());
        }
        int number = version.intValue();
        if (number < 1) {
            throw new IOException("The " + description + " page version must be positive, got " + number);
        }
        return number;
    }

    private String requireDraftsParentId() {
        if (draftsParentId == null) {
            throw new IllegalStateException("Environment variable CONFLUENCE_DRAFTS_PARENT_ID must be set");
        }
        if (!draftsParentId.matches("\\d+")) {
            throw new IllegalStateException("CONFLUENCE_DRAFTS_PARENT_ID must contain digits only");
        }
        return draftsParentId;
    }

    private static void validateArguments(String title, String templatePageId, int templateVersion, String content) {
        if (title == null || title.isBlank() || title.length() > 255) {
            throw new IllegalArgumentException("title must be non-empty and not exceed 255 characters");
        }
        if (templatePageId == null || !templatePageId.matches("\\d+")) {
            throw new IllegalArgumentException("template_page_id must contain digits only");
        }
        if (templateVersion < 1) throw new IllegalArgumentException("template_page_version must be positive");
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("content must be a non-empty string in Confluence Storage Format");
        }
    }

    private static boolean isRetryable(Exception e) {
        Throwable current = e;
        while (current != null) {
            if (current instanceof ConfluenceApiException api) {
                return api.statusCode() == 429 || api.statusCode() >= 500;
            }
            current = current.getCause();
        }
        return e instanceof IOException;
    }

    private static void preserveInterrupt(Exception e) {
        if (e instanceof InterruptedException) {
            Thread.currentThread().interrupt();
        }
    }

    private static String safeMessage(Exception e) {
        return e.getMessage() == null || e.getMessage().isBlank() ? e.getClass().getSimpleName() : e.getMessage();
    }

    private static ObjectNode details(Object... pairs) {
        ObjectMapper mapper = JsonMapper.shared();
        ObjectNode node = mapper.createObjectNode();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            String key = (String) pairs[i];
            Object value = pairs[i + 1];
            if (value == null) node.putNull(key);
            else if (value instanceof Integer number) node.put(key, number);
            else if (value instanceof Boolean flag) node.put(key, flag);
            else node.put(key, value.toString());
        }
        return node;
    }

    private static CreateDocumentResult error(String code, String message, boolean retryable,
                                              String title, String spaceKey,
                                              String templateId, Integer templateVersion, Object details) {
        return new CreateDocumentResult(false, false, null, title == null ? null : title.trim(),
                spaceKey, null, null, code, message, retryable, details);
    }
    
    public ConfluenceGateway getClient() {
        return client;
    }

}
