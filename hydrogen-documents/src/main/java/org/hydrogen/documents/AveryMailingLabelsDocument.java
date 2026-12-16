package org.hydrogen.documents;

import java.time.LocalDate;
import java.util.List;
import java.util.Objects;

/**
 * Immutable pure-JVM print model for Avery 5160 and Avery 5163 mailing and cumulative folder label sheets.
 *
 * <p><b>Privacy invariant:</b> Models strictly mailing address and folder identification lines
 * (guardian or student name, street address, city/state/ZIP, grade, local ID, and school/homeroom tag).
 * Never carries Tier-3 confidential health, clinical, special-education, housing-stability, discipline,
 * or meal-eligibility attributes.
 */
public record AveryMailingLabelsDocument(
        LabelFormat format,
        LabelMode mode,
        LocalDate generatedOn,
        List<LabelEntry> entries) {

    public AveryMailingLabelsDocument {
        Objects.requireNonNull(generatedOn, "generatedOn");
        format = format == null ? LabelFormat.AVERY_5160 : format;
        mode = mode == null ? LabelMode.HOUSEHOLD_MAILING : mode;
        entries = entries == null ? List.of() : List.copyOf(entries);
    }

    /** Supported Avery US Letter portrait label sheet geometries. */
    public enum LabelFormat {
        /** 3 columns x 10 rows = 30 labels per sheet (2.625in x 1.0in, 0.5in top/bottom, 0.1875in left/right). */
        AVERY_5160(3, 10),
        /** 2 columns x 5 rows = 10 labels per sheet (4.0in x 2.0in, 0.5in top/bottom, 0.156in left/right). */
        AVERY_5163(2, 5);

        private final int columns;
        private final int rows;

        LabelFormat(int columns, int rows) {
            this.columns = columns;
            this.rows = rows;
        }

        public int columns() {
            return columns;
        }

        public int rows() {
            return rows;
        }

        public int labelsPerSheet() {
            return columns * rows;
        }
    }

    /** Label content mode: household postal mailing labels or cumulative student folder spine/face labels. */
    public enum LabelMode {
        HOUSEHOLD_MAILING,
        STUDENT_FOLDER
    }

    /** Individual printable label entry with up to 4 text lines and a compact metadata tag. */
    public record LabelEntry(
            String line1,
            String line2,
            String line3,
            String line4,
            String tag) {

        public LabelEntry {
            line1 = clean(line1);
            line2 = clean(line2);
            line3 = clean(line3);
            line4 = clean(line4);
            tag = clean(tag);
        }
    }

    private static String clean(String value) {
        return value == null ? "" : value.strip();
    }
}
