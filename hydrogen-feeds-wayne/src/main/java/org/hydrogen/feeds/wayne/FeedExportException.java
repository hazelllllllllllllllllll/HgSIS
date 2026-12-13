package org.hydrogen.feeds.wayne;

/**
 * Raised when a feed cannot be produced safely. Messages are fixed, operator-safe strings: they never echo payload
 * content (student names, ids, Jackson source snippets) so a failure log cannot become a FERPA disclosure.
 */
public final class FeedExportException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public FeedExportException(String message) {
        super(message);
    }
}
