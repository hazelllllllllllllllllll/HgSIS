package org.hydrogen.documents;

/**
 * Unchecked exception raised when a PDF or XHTML document cannot be rendered or violates security policy.
 */
public final class DocumentRenderException extends RuntimeException {

    public DocumentRenderException(String message) {
        super(message);
    }

    public DocumentRenderException(String message, Throwable cause) {
        super(message, cause);
    }
}
