package org.hydrogen.domain.ferpa;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Immutable data contracts and constants for FERPA Record of Disclosures ({@code 34 CFR § 99.32}),
 * Directory Information Opt-Outs ({@code 34 CFR § 99.37} / {@code MCL 380.1136(6)}), and Age-18 /
 * postsecondary student eligibility enforcement ({@code 34 CFR §§ 99.3, 99.5(a)(1)}).
 */
public final class FerpaComplianceModels {

    public static final String PERM_DISCLOSURES_MANAGE = "ferpa.disclosures_manage";
    public static final String PERM_DIRECTORY_OPTOUT_MANAGE = "ferpa.directory_optout_manage";
    public static final String PERM_CUSTODY_FLAGS_MANAGE = "students.custody_flags_manage";

    public static final String USE_KEY_ALL_DIRECTORY = "all_directory";
    public static final String USE_KEY_STUDENT_PHOTOS = "student_photos";

    public static final Set<String> RECORD_SOURCES = Set.of(
            "staff",
            "parent_portal",
            "student_portal",
            "pre_enrollment",
            "import");

    public static final Map<String, String> EXCEPTION_CODES = ordered(
            "parent_consent", "Written parent or eligible student consent (§ 99.30)",
            "school_official", "School official with legitimate educational interest (§ 99.31(a)(1))",
            "transfer_enrollment", "Transfer to another school or institution (§ 99.31(a)(2))",
            "audit_evaluation", "Authorized federal or state audit/evaluation (§ 99.31(a)(3))",
            "financial_aid", "Financial aid determination (§ 99.31(a)(4))",
            "studies_org", "Organization conducting educational studies (§ 99.31(a)(6))",
            "accreditation", "Accrediting organization (§ 99.31(a)(7))",
            "judicial_subpoena", "Judicial order or lawfully issued subpoena (§ 99.31(a)(9))",
            "health_safety_emergency", "Health or safety emergency (§ 99.31(a)(10) / § 99.36)",
            "directory_info", "Directory information release (§ 99.31(a)(11) / § 99.37)",
            "state_reporting", "State or local educational authority reporting (§ 99.31(a)(3)/(5))");

    private FerpaComplianceModels() {}

    public record RecordDisclosureRequest(
            long studentId,
            String recipientParty,
            String recipientOrganization,
            String ferpaExceptionCode,
            String legitimateInterestBasis,
            List<String> recordCategories,
            boolean redisclosureNoticeIncluded,
            String articulableThreatNotes,
            String sourceAction) {

        public RecordDisclosureRequest {
            recordCategories = recordCategories == null ? List.of() : List.copyOf(recordCategories);
        }
    }

    public record FerpaDisclosureLogRow(
            long id,
            long studentId,
            Instant disclosedAt,
            Long disclosedByUserId,
            String disclosedByName,
            String recipientParty,
            String recipientOrganization,
            String ferpaExceptionCode,
            String legitimateInterestBasis,
            List<String> recordCategories,
            boolean redisclosureNoticeIncluded,
            String articulableThreatNotes,
            String sourceAction) {

        public FerpaDisclosureLogRow {
            recordCategories = recordCategories == null ? List.of() : List.copyOf(recordCategories);
        }

        public String exceptionLabel() {
            return EXCEPTION_CODES.getOrDefault(ferpaExceptionCode, ferpaExceptionCode);
        }
    }

    public record DirectoryInfoUse(
            String useKey,
            String label,
            String description,
            boolean active,
            int sortOrder) {}

    public record StudentDirectoryOptOutRow(
            long id,
            long studentId,
            Long schoolYearId,
            String useKey,
            boolean optedOut,
            Long recordedByUserId,
            String recordedBySource,
            Instant recordedAt,
            String notes) {}

    public record StudentDirectoryOptOutState(
            long studentId,
            boolean allDirectoryOptedOut,
            Set<String> optedOutKeys,
            List<StudentDirectoryOptOutRow> rows) {

        public StudentDirectoryOptOutState {
            optedOutKeys = optedOutKeys == null ? Set.of() : Set.copyOf(optedOutKeys);
            rows = rows == null ? List.of() : List.copyOf(rows);
        }

        public boolean isOptedOut(String useKey) {
            if (allDirectoryOptedOut) {
                return true;
            }
            if (useKey == null || useKey.isBlank()) {
                return false;
            }
            return optedOutKeys.contains(useKey.trim().toLowerCase(java.util.Locale.ROOT));
        }

        public static StudentDirectoryOptOutState empty(long studentId) {
            return new StudentDirectoryOptOutState(studentId, false, Set.of(), List.of());
        }
    }

    public record StudentEligibility(
            long studentId,
            LocalDate birthDate,
            boolean postsecondaryEligible) {}

    private static Map<String, String> ordered(String... pairs) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put(pairs[i], pairs[i + 1]);
        }
        return Collections.unmodifiableMap(map);
    }
}
