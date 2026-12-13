package org.hydrogen.lms.canvas;

/**
 * Transport SPI for posting grouped Canvas LMS {@code update_grades} requests.
 */
@FunctionalInterface
public interface CanvasTransport {

    CanvasGradeBatchResponse submitGrades(CanvasGradeBatchRequest request);
}
