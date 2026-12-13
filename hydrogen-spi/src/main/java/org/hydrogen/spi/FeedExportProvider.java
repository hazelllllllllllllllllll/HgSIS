package org.hydrogen.spi;

import java.util.Map;
import java.util.Objects;

/** Produces an outbound data feed (meal system, library, visitor management, ...). */
public interface FeedExportProvider extends SpiComponent {

    /** Stable id of the feed, e.g. {@code meal-magic-roster}. */
    String feedId();

    ExportedFeed export(Map<String, String> parameters);

    record ExportedFeed(String fileName, String mediaType, byte[] content) {
        public ExportedFeed {
            Objects.requireNonNull(fileName, "fileName");
            Objects.requireNonNull(mediaType, "mediaType");
            content = content.clone();
        }

        @Override
        public byte[] content() {
            return content.clone();
        }
    }
}
