package org.example;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import org.example.config.ConfluenceConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.function.Supplier;

/** Small HTTP client for the Confluence Data Center REST API. */
public class ConfluenceClient implements ConfluenceGateway {

    private static final Logger log = LoggerFactory.getLogger(ConfluenceClient.class);
    private static final ObjectMapper MAPPER = JsonMapper.shared();

    private final Supplier<ConfluenceConfig> configSupplier;
    private volatile HttpClient httpClient;
    private volatile ConfluenceConfig config;
    private String authorization;

    public ConfluenceClient() {
        this(ConfluenceConfig::fromEnvironment);
    }

    ConfluenceClient(ConfluenceConfig config) {
        this(() -> config);
    }

    ConfluenceClient(Supplier<ConfluenceConfig> configSupplier) {
        this.configSupplier = configSupplier;
        // The client is built lazily together with the rest of the configuration.
        // This is required because the server must be able to start without env vars.
    }

    /**
     * Resolves the configuration on first use so the server can start and
     * register tools without a complete environment; a missing variable
     * surfaces as a clear error on the first request instead of at startup.
     */
    private synchronized ConfluenceConfig resolve() {
        if (config == null) {
            ConfluenceConfig resolved = configSupplier.get();
            this.config = resolved;
            this.authorization = "Bearer " + resolved.token();
            this.httpClient = HttpClient.newBuilder()
                    .connectTimeout(resolved.connectTimeout())
                    .build();
        }
        return config;
    }

    public String getPage(String pageId) throws IOException, InterruptedException {
        resolve();
        validatePageId(pageId);
        URI uri = URI.create(config.baseUrl()
                + "/rest/api/content/" + pageId
                + "?expand=body.storage,version,space,ancestors,_links");
        return sendRequest("GET", uri, null);
    }

    /** Lists historical versions of a page using Confluence's version endpoint. */
    @Override
    public String listPageVersions(String pageId, int start, int limit) throws IOException, InterruptedException {
        resolve();
        validatePageId(pageId);
        if (start < 0) {
            throw new IllegalArgumentException("start must be zero or greater");
        }
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("limit must be between 1 and 100");
        }
        URI uri = URI.create(config.baseUrl() + "/rest/api/content/" + pageId
                + "/version?start=" + start + "&limit=" + limit);
        return sendRequest("GET", uri, null);
    }

    /** Reads a specific historical page version without relying on the current page representation. */
    @Override
    public String getPageVersion(String pageId, int version) throws IOException, InterruptedException {
        resolve();
        validatePageId(pageId);
        if (version < 1) {
            throw new IllegalArgumentException("version must be positive");
        }
        URI uri = URI.create(config.baseUrl() + "/rest/api/content/" + pageId
                + "?status=historical&version=" + version
                + "&expand=body.storage,version,space");
        return sendRequest("GET", uri, null);
    }

    /** Moves a current page to the Confluence trash (does not purge it permanently). */
    @Override
    public String deletePage(String pageId) throws IOException, InterruptedException {
        resolve();
        validatePageId(pageId);
        URI uri = URI.create(config.baseUrl() + "/rest/api/content/" + pageId);
        return sendRequest("DELETE", uri, null);
    }

    /** Creates a Confluence page from a JSON payload in Storage Format. */
    public String createPage(String jsonPayload) throws IOException, InterruptedException {
        resolve();
        if (jsonPayload == null || jsonPayload.isBlank()) {
            throw new IllegalArgumentException("Page payload must not be empty");
        }
        URI uri = URI.create(config.baseUrl() + "/rest/api/content");
        return sendRequest("POST", uri, jsonPayload);
    }

    /** Updates an existing Confluence page from a JSON payload. */
    public String updatePage(String pageId, String jsonPayload) throws IOException, InterruptedException {
        resolve();
        validatePageId(pageId);
        if (jsonPayload == null || jsonPayload.isBlank()) {
            throw new IllegalArgumentException("Page payload must not be empty");
        }
        URI uri = URI.create(config.baseUrl() + "/rest/api/content/" + pageId);
        return sendRequest("PUT", uri, jsonPayload);
    }

    /** Converts a Confluence webui link into an absolute URL, preserving configured context paths. */
    public String absoluteConfluenceUrl(String webui) {
        if (webui == null || webui.isBlank()) {
            return null;
        }
        resolve();
        
        URI link = URI.create(webui);
        
        // Check for malformed URLs with duplicate pageId parameters in query only
        String queryPart = link.getQuery();
        if (queryPart != null && !queryPart.isEmpty()) {
            if (hasDuplicatePageIds(queryPart)) {
                throw new IllegalArgumentException("Invalid Confluence page link: malformed URL with duplicate 'pageId' parameters");
            }
        }
        
        if (link.isAbsolute()) {
            URI base = URI.create(config.baseUrl());
            if (!sameOrigin(base, link)) {
                throw new IllegalArgumentException(
                        "Invalid Confluence page link: URL origin differs from CONFLUENCE_BASE_URL");
            }
            return link.toString();
        }
        URI base = URI.create(config.baseUrl());
        String basePath = base.getPath() == null ? "" : base.getPath().replaceAll("/+$", "");
        // Extract just the path part without query parameters and fragment
        String rawPath;
        int queryIndex = webui.indexOf('?');
        int fragmentIndex = webui.indexOf('#');
        
        // Find the earliest index of either query or fragment (or -1 if not found)
        int endIndex = Math.min(
            queryIndex >= 0 ? queryIndex : Integer.MAX_VALUE,
            fragmentIndex >= 0 ? fragmentIndex : Integer.MAX_VALUE
        );
        
        if (endIndex != Integer.MAX_VALUE) {
            rawPath = webui.substring(0, endIndex);
        } else {
            rawPath = webui;
        }
        
        String path = rawPath.startsWith("/") ? rawPath : "/" + rawPath;
        if (!basePath.isEmpty() && !path.equals(basePath) && !path.startsWith(basePath + "/")) {
            path = basePath + path;
        }
        // If there's a query part, pass it through but ensure proper handling of malformed URLs
        try {
            String fragment = link.getFragment();
            return new URI(base.getScheme(), null, base.getHost(), base.getPort(),
                    path, queryPart, fragment).toString();
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("Invalid Confluence page link", e);
        }
    }

    /**
     * Checks if the query parameters contain duplicate 'pageId' parameters.
     * This method avoids false positives by properly parsing parameters rather than 
     * just checking for multiple '?' characters in a string.
     * 
     * The key distinction is:
     * - /pages/viewpage.action?param=hello?world  # Should be accepted (question mark in value)
     * - /pages/viewpage.action?pageId=2326575&pageId=2326575  # Should be rejected (duplicate pageId keys)
     */
    private boolean hasDuplicatePageIds(String query) {
        if (query == null || query.isEmpty()) {
            return false;
        }
        
        // Split the query into individual parameters
        String[] params = query.split("&");
        int pageIdCount = 0;
        
        for (String param : params) {
            // Handle parameter with '=' sign in value (e.g., "param=value?with?question") 
            // or without "=" sign like just "pageId"
            
            // If there is no '=', check if it's a standalone pageId parameter
            if (!param.contains("=")) {
                if ("pageId".equalsIgnoreCase(param.trim())) {
                    pageIdCount++;
                }
            } else {
                // Split by first '=' to separate key from value 
                int equalsIndex = param.indexOf('=');
                String key = param.substring(0, equalsIndex).trim();
                if ("pageId".equalsIgnoreCase(key)) {
                    pageIdCount++;
                }
            }
        }
        
        return pageIdCount > 1;
    }

    private static boolean sameOrigin(URI left, URI right) {
        return left.getScheme() != null
                && right.getScheme() != null
                && left.getHost() != null
                && right.getHost() != null
                && left.getScheme().equalsIgnoreCase(right.getScheme())
                && left.getHost().equalsIgnoreCase(right.getHost())
                && effectivePort(left) == effectivePort(right);
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() >= 0) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    /** Lists pages in the space containing the configured drafts parent page. */
    public String listPagesInSpaceOfParent(String parentPageId, int start, int limit)
            throws IOException, InterruptedException {
        resolve();
        validatePageId(parentPageId);
        if (start < 0) {
            throw new IllegalArgumentException("start must be zero or greater");
        }
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("limit must be between 1 and 100");
        }
        String parentJson = getPage(parentPageId);
        final JsonNode parent;
        try {
            parent = MAPPER.readTree(parentJson);
        } catch (JacksonException e) {
            throw new IOException("Could not parse the configured drafts parent page returned by Confluence", e);
        }
        String returnedId = parent.path("id").asText("");
        if (!parentPageId.equals(returnedId)) {
            throw new IOException("Confluence returned an unexpected page ID for the configured drafts parent");
        }
        if (!"page".equals(parent.path("type").asText())) {
            throw new IOException("The configured drafts parent " + parentPageId
                    + " is not a Confluence page; list_pages cannot determine its space");
        }
        String spaceKey = parent.path("space").path("key").asText("");
        if (spaceKey.isBlank()) {
            throw new IOException("Could not determine the space of the configured drafts parent page "
                    + parentPageId + "; list_pages cannot continue");
        }
        return listPages(spaceKey, start, limit);
    }

    /** Lists pages in a space, with explicit pagination. */
    public String listPages(String spaceKey, int start, int limit) throws IOException, InterruptedException {
        resolve();
        if (spaceKey == null || !spaceKey.matches("[A-Za-z0-9_-]{1,255}")) {
            throw new IllegalArgumentException("space_key must contain 1-255 letters, digits, underscores or hyphens");
        }
        if (start < 0) {
            throw new IllegalArgumentException("start must be zero or greater");
        }
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("limit must be between 1 and 100");
        }

        String encodedSpaceKey = URLEncoder.encode(spaceKey, StandardCharsets.UTF_8);
        URI uri = URI.create(config.baseUrl()
                + "/rest/api/content?spaceKey=" + encodedSpaceKey
                + "&type=page&start=" + start
                + "&limit=" + limit
                + "&expand=space,version,_links");
        return sendRequest("GET", uri, null);
    }

    /** Lists direct child pages of the configured template catalog root. */
    public String listTemplates(String catalogRootPageId, int start, int limit)
            throws IOException, InterruptedException {
        return listChildPages(catalogRootPageId, start, limit);
    }

    /**
     * Lists one page of direct child pages of the given parent page.
     *
     * <p>Returns a single page of results; automatic traversal of all pages
     * is the responsibility of the caller. The {@code ancestors} field is not
     * used as a source of truth for parent verification.
     */
    public String listChildPages(String parentPageId, int start, int limit)
            throws IOException, InterruptedException {
        resolve();
        validatePageId(parentPageId);

        if (start < 0) {
            throw new IllegalArgumentException("start must be zero or greater");
        }
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("limit must be between 1 and 100");
        }

        URI uri = URI.create(config.baseUrl()
                + "/rest/api/content/" + parentPageId
                + "/child/page?start=" + start
                + "&limit=" + limit
                + "&expand=space,version,_links");

        return sendRequest("GET", uri, null);
    }

    /**
     * Lists one page of attachments of the given page.
     *
     * <p>Returns a single page of results; automatic traversal of all pages
     * is the responsibility of the caller.
     */
    public String listAttachments(String pageId, int start, int limit)
            throws IOException, InterruptedException {
        resolve();
        validatePageId(pageId);

        if (start < 0) {
            throw new IllegalArgumentException("start must be zero or greater");
        }
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("limit must be between 1 and 100");
        }

        URI uri = URI.create(config.baseUrl()
                + "/rest/api/content/" + pageId
                + "/child/attachment?start=" + start
                + "&limit=" + limit
                + "&expand=version,container");

        return sendRequest("GET", uri, null);
    }

    /**
     * Reads a Content Property from a Confluence page.
     */
    public String getContentProperty(String pageId, String propertyKey)
            throws IOException, InterruptedException {

        resolve();
        validatePageId(pageId);

        validateContentPropertyKey(propertyKey);

        String encodedKey = URLEncoder.encode(
                propertyKey,
                StandardCharsets.UTF_8);

        URI uri = URI.create(config.baseUrl()
                + "/rest/api/content/" + pageId
                + "/property/" + encodedKey);

        return sendRequest("GET", uri, null);
    }

    /** Creates a Content Property on a Confluence page. The payload must contain key and value. */
    public String createContentProperty(String pageId, String jsonPayload)
            throws IOException, InterruptedException {
        resolve();
        validatePageId(pageId);
        if (jsonPayload == null || jsonPayload.isBlank()) {
            throw new IllegalArgumentException("Content Property payload must not be empty");
        }
        URI uri = URI.create(config.baseUrl() + "/rest/api/content/" + pageId + "/property");
        return sendRequest("POST", uri, jsonPayload);
    }

    /** Updates a Content Property using its key and the next property version. */
    public String updateContentProperty(String pageId, String propertyKey, String jsonPayload)
            throws IOException, InterruptedException {
        resolve();
        validatePageId(pageId);
        validateContentPropertyKey(propertyKey);
        if (jsonPayload == null || jsonPayload.isBlank()) {
            throw new IllegalArgumentException("Content Property payload must not be empty");
        }
        String encodedKey = URLEncoder.encode(propertyKey, StandardCharsets.UTF_8);
        URI uri = URI.create(config.baseUrl()
                + "/rest/api/content/" + pageId + "/property/" + encodedKey);
        return sendRequest("PUT", uri, jsonPayload);
    }

    private static void validateContentPropertyKey(String propertyKey) {
        if (propertyKey == null || !propertyKey.matches("[A-Za-z0-9._-]{1,255}")) {
            throw new IllegalArgumentException("Invalid Content Property key");
        }
    }

    public String searchPages(String query) throws IOException, InterruptedException {
        resolve();
        if (query == null || query.isBlank()) {
            throw new IllegalArgumentException("Search query must not be empty");
        }

        String escapedQuery = query
                .replace("\\", "\\\\")
                .replace("\"", "\\\"");
        String cql = "text ~ \"" + escapedQuery + "\"";
        String encodedCql = URLEncoder.encode(cql, StandardCharsets.UTF_8);
        URI uri = URI.create(config.baseUrl()
                + "/rest/api/content/search?cql=" + encodedCql
                + "&limit=" + config.searchLimit());
        return sendRequest("GET", uri, null);
    }

    private static String safeRoute(URI uri) {
        String path = uri.getRawPath();
        String base = "/rest/api/content";
        if (path.endsWith(base + "/search")) return base + "/search";
        if (path.endsWith(base)) return base;
        if (path.contains("/property/")) return base + "/{id}/property/{key}";
        for (String suffix : new String[]{"/version", "/child/page", "/child/attachment", "/property"}) {
            if (path.endsWith(suffix)) return base + "/{id}" + suffix;
        }
        return base + "/{id}";
    }

    /** Sends an HTTP request and applies shared timeout, headers, and error handling. */
    String sendRequest(String method, URI uri, String body)
            throws IOException, InterruptedException {
        String route = safeRoute(uri);
        long startNanos = System.nanoTime();
        final HttpResponse<String> response;
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(uri)
                    .timeout(config.requestTimeout())
                    .header("Authorization", authorization)
                    .header("Accept", "application/json");

            HttpRequest.BodyPublisher publisher;
            if (body == null) {
                publisher = HttpRequest.BodyPublishers.noBody();
            } else {
                builder.header("Content-Type", "application/json; charset=utf-8");
                publisher = HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8);
            }

            HttpRequest request = builder.method(method, publisher).build();
            response = httpClient.send(
                    request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Confluence API request interrupted: {} {}", method, route);
            throw new InterruptedException("Confluence request interrupted");
        } catch (IOException | RuntimeException e) {
            log.warn("Confluence API transport failure: {} {} ({})", method, route, e.getClass().getSimpleName());
            throw new IOException("Confluence transport failure");
        }

        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;
        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            log.warn("Confluence API request failed: {} {} -> {} ({} ms)",
                    method, route, status, elapsedMs);
            // Do not return the raw response body to the model: it may contain
            // internal diagnostics or sensitive content.
            throw new ConfluenceApiException(status);
        }
        log.info("Confluence API request ok: {} {} -> {} ({} ms)",
                method, route, status, elapsedMs);
        return response.body();
    }

    private static void validatePageId(String pageId) {
        if (pageId == null || !pageId.matches("\\d+")) {
            throw new IllegalArgumentException("pageId must contain digits only");
        }
    }
}
