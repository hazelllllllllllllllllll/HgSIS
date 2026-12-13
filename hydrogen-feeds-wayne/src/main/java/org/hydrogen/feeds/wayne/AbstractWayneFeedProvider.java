package org.hydrogen.feeds.wayne;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.hydrogen.spi.FeedExportProvider;

/**
 * Shared skeleton of the Wayne vendor feeds: parse the snapshot fail-closed, project a strict column allowlist, and
 * serialize through {@link SafeCsvWriter}. Subclasses supply only the header and the row projection, which keeps each
 * vendor's disclosed columns reviewable in one place.
 */
abstract class AbstractWayneFeedProvider implements FeedExportProvider {

    static final String CSV_MEDIA_TYPE = "text/csv; charset=UTF-8";

    private final String feedId;
    private final String fileStem;

    AbstractWayneFeedProvider(String feedId, String fileStem) {
        this.feedId = Objects.requireNonNull(feedId, "feedId");
        this.fileStem = Objects.requireNonNull(fileStem, "fileStem");
    }

    @Override
    public final String feedId() {
        return feedId;
    }

    @Override
    public final ExportedFeed export(Map<String, String> parameters) {
        if (parameters == null) {
            throw new FeedExportException("Feed parameters are missing");
        }
        FeedPayload payload = FeedPayload.parse(parameters.get(FeedPayload.PARAM_PAYLOAD));
        SafeCsvWriter writer = SafeCsvWriter.csv(header());
        for (List<String> row : project(payload)) {
            writer.row(row);
        }
        String fileName = fileStem + "-" + payload.districtSlug() + "-" + payload.asOfDate() + ".csv";
        return new ExportedFeed(fileName, CSV_MEDIA_TYPE, writer.toBytes());
    }

    /** The complete, ordered list of columns this vendor receives. Nothing outside it is ever written. */
    abstract List<String> header();

    /** Rows in deterministic order, each exactly {@link #header()} wide. */
    abstract List<List<String>> project(FeedPayload payload);

    static String nz(String value) {
        return value == null ? "" : value.strip();
    }
}
