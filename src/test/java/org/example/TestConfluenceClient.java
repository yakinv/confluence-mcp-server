package org.example;

import org.example.config.ConfluenceConfig;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Test double for the MCP tool layer. Records every gateway call and returns
 * canned JSON responses, so tool factories can be exercised without a live
 * Confluence or network access.
 */
public final class TestConfluenceClient extends ConfluenceClient {

    /** Call log: key is the gateway method, value is the arguments it received. */
    public final Map<String, Object> calls = new ConcurrentHashMap<>();

    private final Map<String, String> canned = new ConcurrentHashMap<>();

    /** Page-specific responses, keyed by page id, taking precedence over the generic stub. */
    private final Map<String, String> pages = new ConcurrentHashMap<>();

    /** Methods that should fail with the given HTTP status (e.g. a 404 for a missing property). */
    private final Map<String, Integer> errors = new ConcurrentHashMap<>();

    public TestConfluenceClient() {
        super(new ConfluenceConfig("http://localhost", "test-token",
                Duration.ofSeconds(1), Duration.ofSeconds(1), 10));
    }

    /** Registers the JSON returned by the next call to the named gateway method. */
    public void stub(String method, String json) {
        canned.put(method, json);
    }

    /** Registers the JSON returned when {@code getPage(pageId)} is called. */
    public void stubPage(String pageId, String json) {
        pages.put(pageId, json);
    }

    /** Makes the named gateway method throw a {@link ConfluenceApiException} with the given status. */
    public void stubError(String method, int statusCode) {
        errors.put(method, statusCode);
    }

    private void maybeThrow(String method) throws ConfluenceApiException {
        Integer status = errors.get(method);
        if (status != null) {
            throw new ConfluenceApiException(status);
        }
    }

    private String canned(String method) {
        String value = canned.get(method);
        if (value == null) {
            throw new IllegalStateException("No canned response registered for " + method);
        }
        return value;
    }

    @Override
    public String searchPages(String query) {
        calls.put("searchPages", query);
        return canned("searchPages");
    }

    @Override
    public String listPagesInSpaceOfParent(String parentPageId, int start, int limit) {
        calls.put("listPagesInSpaceOfParent", List.of(parentPageId, start, limit));
        return canned("listPagesInSpaceOfParent");
    }

    @Override
    public String getPage(String pageId) {
        calls.put("getPage", pageId);
        String page = pages.get(pageId);
        if (page != null) {
            return page;
        }
        return canned("getPage");
    }

    @Override
    public String listPageVersions(String pageId, int start, int limit) {
        calls.put("listPageVersions", List.of(pageId, start, limit));
        return canned("listPageVersions");
    }

    @Override
    public String getPageVersion(String pageId, int version) {
        calls.put("getPageVersion", List.of(pageId, version));
        return canned("getPageVersion");
    }

    @Override
    public String listChildPages(String parentPageId, int start, int limit) {
        calls.put("listChildPages", List.of(parentPageId, start, limit));
        return canned("listChildPages");
    }

    @Override
    public String createPage(String jsonPayload) {
        calls.put("createPage", jsonPayload);
        return canned("createPage");
    }

    @Override
    public String updatePage(String pageId, String jsonPayload) {
        calls.put("updatePage", List.of(pageId, jsonPayload));
        return canned("updatePage");
    }

    @Override
    public String deletePage(String pageId) {
        calls.put("deletePage", pageId);
        return canned("deletePage");
    }

    @Override
    public String getContentProperty(String pageId, String key) throws java.io.IOException {
        calls.put("getContentProperty", List.of(pageId, key));
        maybeThrow("getContentProperty");
        return canned("getContentProperty");
    }

    @Override
    public String createContentProperty(String pageId, String payload) {
        calls.put("createContentProperty", List.of(pageId, payload));
        return canned("createContentProperty");
    }

    @Override
    public String updateContentProperty(String pageId, String key, String payload) {
        calls.put("updateContentProperty", List.of(pageId, key, payload));
        return canned("updateContentProperty");
    }

    @Override
    public String listAttachments(String pageId, int start, int limit) {
        calls.put("listAttachments", List.of(pageId, start, limit));
        return canned("listAttachments");
    }

    @Override
    public String absoluteConfluenceUrl(String url) {
        return "http://localhost" + url;
    }
}
