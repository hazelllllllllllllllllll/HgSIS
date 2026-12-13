package org.hydrogen.feeds.wayne;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Visitor-management pickup roster.
 *
 * <p><b>Safety invariant:</b> a guardian row is exported only when the student is actively enrolled AND the guardian is
 * explicitly {@code pickupAuthorized = true} AND explicitly {@code custodyRestricted = false}. Missing/unknown values
 * exclude the guardian. A student with a court-order restriction (or any restricted guardian, or an unknown
 * court-order status) carries {@code custodyAlert = CHECK_OFFICE}, a fixed token that discloses nothing about the
 * order. Guardians have no id in the snapshot, so a person is (student, case-insensitive name): one non-clean row
 * for that person suppresses all of their rows. Limitation: the same person restricted for one child but authorized for
 * a sibling is indistinguishable without a guardian id and is handled per student. No guardian phone, address, DOB, meal, IEP/504 or email data is exported.
 */
public final class VisitorAuthFeedProvider extends AbstractWayneFeedProvider {

    public static final String FEED_ID = "visitor-pickup-roster";
    public static final String CUSTODY_ALERT = "CHECK_OFFICE";

    static final List<String> HEADER = List.of(
            "studentSisId",
            "studentLastName",
            "studentFirstName",
            "schoolCode",
            "gradeLevel",
            "guardianName",
            "relationship",
            "pickupAuthorized",
            "custodyAlert");

    /** Public no-arg constructor required by {@link java.util.ServiceLoader}. */
    public VisitorAuthFeedProvider() {
        super(FEED_ID, "visitor-pickup");
    }

    @Override
    List<String> header() {
        return HEADER;
    }

    @Override
    List<List<String>> project(FeedPayload payload) {
        Map<String, FeedPayload.Student> activeStudents = payload.students().stream()
                .filter(FeedPayload.Student::active)
                .collect(Collectors.toMap(
                        s -> normalizedId(s.sisId()),
                        Function.identity(),
                        (a, b) -> {
                            throw new FeedExportException("Duplicate student identifier after normalization");
                        }));

        Set<String> studentsWithRestrictedGuardian = new HashSet<>();
        for (FeedPayload.Guardian g : payload.guardians()) {
            if (!Boolean.FALSE.equals(g.custodyRestricted())) {
                studentsWithRestrictedGuardian.add(normalizedId(g.studentSisId()));
            }
        }

        // The model has no guardian id, so identity is (normalized studentId, NFKC normalized name). If ANY row
        // for that person is not explicitly clean, every row for them is dropped: a restricted guardian must not
        // slip through on a clean duplicate (even with invisible chars, NBSP, NFD/NFC, or case variants).
        Set<String> blockedPeople = new HashSet<>();
        for (FeedPayload.Guardian g : payload.guardians()) {
            if (!g.mayPickUp()) {
                blockedPeople.add(personKey(g));
            }
        }

        Set<String> emittedPeople = new HashSet<>();
        List<List<String>> rows = new ArrayList<>();
        for (FeedPayload.Guardian g : payload.guardians()) {
            String studentKey = normalizedId(g.studentSisId());
            String pKey = personKey(g);
            FeedPayload.Student s = activeStudents.get(studentKey);
            if (s == null || !g.mayPickUp() || blockedPeople.contains(pKey) || !emittedPeople.add(pKey)) {
                continue;
            }
            boolean alert = s.courtOrderAssumed() || studentsWithRestrictedGuardian.contains(studentKey);
            rows.add(List.of(
                    nz(s.sisId()),
                    nz(s.lastName()),
                    nz(s.firstName()),
                    nz(s.schoolCode()),
                    nz(s.gradeLevel()),
                    nz(g.guardianName()),
                    nz(g.relationship()),
                    "Y",
                    alert ? CUSTODY_ALERT : ""));
        }
        rows.sort(Comparator.<List<String>, String>comparing(r -> r.get(0))
                .thenComparing(r -> r.get(5))
                .thenComparing(r -> r.get(6)));
        return rows;
    }

    private static String normalizedId(String raw) {
        String clean = Normalizer.normalize(SafeCsvWriter.stripControls(nz(raw)), Normalizer.Form.NFKC);
        return clean.replaceAll("[\\p{Z}\\s]+", "").toLowerCase(Locale.ROOT);
    }

    private static String personKey(FeedPayload.Guardian g) {
        String cleanName = Normalizer.normalize(SafeCsvWriter.stripControls(nz(g.guardianName())), Normalizer.Form.NFKC)
                .replaceAll("[\\p{Z}\\s]+", " ")
                .strip()
                .toLowerCase(Locale.ROOT);
        return normalizedId(g.studentSisId()) + "\u0000" + cleanName;
    }
}
