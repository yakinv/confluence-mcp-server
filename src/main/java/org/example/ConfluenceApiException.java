package org.example;

import java.io.IOException;

/** A status-only error. Never retain upstream response content. */
public final class ConfluenceApiException extends IOException {
    private final int statusCode;

    public ConfluenceApiException(int statusCode) {
        super(buildMessage(statusCode));
        this.statusCode = statusCode;
    }

    public int statusCode() {
        return statusCode;
    }

    /** Kept for callers compiled against the old constructor. */
    public ConfluenceApiException(int statusCode, String ignoredBody) {
        this(statusCode);
    }

    private static String buildMessage(int statusCode) {
        String category = switch (statusCode) {
            case 400 -> "Invalid request";
            case 401 -> "Authentication failed; check the configured Confluence token";
            case 403 -> "Permission denied; the Confluence user may not have access to this resource";
            case 404 -> "Confluence resource not found";
            case 409 -> "Version conflict; re-read the page before trying again";
            case 429 -> "Rate limit exceeded; retry later";
            default -> statusCode >= 500
                    ? "Confluence server error"
                    : "Unexpected Confluence API response";
        };
        return category + " (HTTP " + statusCode + ")";
    }
}
