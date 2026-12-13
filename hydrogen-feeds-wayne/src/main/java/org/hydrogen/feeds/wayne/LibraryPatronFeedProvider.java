package org.hydrogen.feeds.wayne;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Library circulation patron roster. FERPA data minimization: active students and active staff, nine columns. No meal
 * status, date of birth, address, guardian data, state id or IEP/504 flags. Staff rows leave the student-only columns
 * (gradeLevel, homeroom, graduationYear) empty.
 */
public final class LibraryPatronFeedProvider extends AbstractWayneFeedProvider {

    public static final String FEED_ID = "library-patron-roster";

    static final List<String> HEADER = List.of(
            "patronBarcode",
            "patronType",
            "lastName",
            "firstName",
            "schoolCode",
            "gradeLevel",
            "homeroom",
            "graduationYear",
            "email");

    /** Public no-arg constructor required by {@link java.util.ServiceLoader}. */
    public LibraryPatronFeedProvider() {
        super(FEED_ID, "library-patrons");
    }

    @Override
    List<String> header() {
        return HEADER;
    }

    @Override
    List<List<String>> project(FeedPayload payload) {
        List<List<String>> rows = new ArrayList<>();
        Set<String> barcodes = new HashSet<>();
        for (FeedPayload.Student s : payload.students()) {
            if (!s.active()) {
                continue;
            }
            addUnique(barcodes, nz(s.sisId()));
            rows.add(List.of(
                    nz(s.sisId()),
                    "STUDENT",
                    nz(s.lastName()),
                    nz(s.firstName()),
                    nz(s.schoolCode()),
                    nz(s.gradeLevel()),
                    nz(s.homeroom()),
                    s.graduationYear() == null ? "" : String.valueOf(s.graduationYear()),
                    nz(s.email())));
        }
        for (FeedPayload.Staff st : payload.staff()) {
            if (!st.active()) {
                continue;
            }
            addUnique(barcodes, nz(st.staffId()));
            rows.add(List.of(
                    nz(st.staffId()),
                    "STAFF",
                    nz(st.lastName()),
                    nz(st.firstName()),
                    nz(st.schoolCode()),
                    "",
                    "",
                    "",
                    nz(st.email())));
        }
        rows.sort(Comparator.<List<String>, String>comparing(r -> r.get(4))
                .thenComparing(r -> r.get(1))
                .thenComparing(r -> r.get(2))
                .thenComparing(r -> r.get(3))
                .thenComparing(r -> r.get(0)));
        return rows;
    }

    /** A barcode shared by two patrons would let one person check out on another's account: refuse the feed. */
    private static void addUnique(Set<String> barcodes, String barcode) {
        if (!barcodes.add(barcode)) {
            throw new FeedExportException("Feed payload is invalid: patron barcode collision between active patrons");
        }
    }
}
