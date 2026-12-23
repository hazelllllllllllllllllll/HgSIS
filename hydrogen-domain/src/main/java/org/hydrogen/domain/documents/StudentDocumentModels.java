package org.hydrogen.domain.documents;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Locale;
import java.util.Set;

/**
 * Shared domain enums, permission keys, lifecycle constants, and immutable DTOs for the
 * encrypted student document imaging &amp; cumulative folder repository ({@code V082}).
 */
public final class StudentDocumentModels {

    private StudentDocumentModels() {}

    // ---- Permissions -----------------------------------------------------------------------------------

    public static final String PERM_DOCUMENTS_VIEW = "students.documents_view";
    public static final String PERM_DOCUMENTS_MANAGE = "students.documents_manage";
    public static final String PERM_DOCUMENTS_CONFIDENTIAL = "students.documents_confidential";
    public static final String PERM_CUSTODY_FLAGS_MANAGE = "students.custody_flags_manage";
    public static final String PERM_HEALTH_IMMUNIZATIONS = "health.immunizations";
    public static final String PERM_HEALTH_DESK = "health.desk";
    public static final String PERM_ENROLLMENT_CODES_RECORD = "enrollment_codes.record";

    // ---- Size, MIME, Status, Event & Link Constants ----------------------------------------------------

    public static final int MIN_DOCUMENT_BYTES = 1;
    public static final int MAX_DOCUMENT_BYTES = 10 * 1024 * 1024; // 10 MiB (10,485,760 bytes)

    public static final String MIME_PDF = "application/pdf";
    public static final String MIME_JPEG = "image/jpeg";
    public static final String MIME_PNG = "image/png";
    public static final String MIME_WEBP = "image/webp";

    public static final String STATUS_ACTIVE = "active";
    public static final String STATUS_SUPERSEDED = "superseded";
    public static final String STATUS_ARCHIVED = "archived";

    public static final String EVENT_UPLOAD = "upload";
    public static final String EVENT_PREVIEW = "preview";
    public static final String EVENT_DOWNLOAD = "download";
    public static final String EVENT_LINK = "link";
    public static final String EVENT_PROMOTE = "promote";
    public static final String EVENT_SUPERSEDE = "supersede";
    public static final String EVENT_ARCHIVE = "archive";
    public static final String EVENT_LEGAL_HOLD_BLOCKED = "legal_hold_blocked";

    public static final String LINK_PRE_ENROLLMENT_CHECKLIST = "pre_enrollment_checklist";
    public static final String LINK_HEALTH_IMMUNIZATION = "health_immunization";
    public static final String LINK_HEALTH_WAIVER = "health_waiver";
    public static final String LINK_HEALTH_PHYSICAL = "health_physical";
    public static final String LINK_SUPPORT_PLAN = "support_plan";
    public static final String LINK_STUDENT_GUARDIAN = "student_guardian";

    public static final Set<String> VALID_LINKED_ENTITY_KINDS = Set.of(
            LINK_PRE_ENROLLMENT_CHECKLIST,
            LINK_HEALTH_IMMUNIZATION,
            LINK_HEALTH_WAIVER,
            LINK_HEALTH_PHYSICAL,
            LINK_SUPPORT_PLAN,
            LINK_STUDENT_GUARDIAN);

    // ---- Exceptions ------------------------------------------------------------------------------------

    public static final class DocumentAccessDeniedException extends SecurityException {
        public DocumentAccessDeniedException(String message) {
            super(message);
        }
    }

    // ---- Confidentiality Tier --------------------------------------------------------------------------

    public enum ConfidentialityTier {
        TIER1_STANDARD("tier1_standard", 1),
        TIER2_RESTRICTED("tier2_restricted", 2),
        TIER3_CONFIDENTIAL("tier3_confidential", 3);

        private final String key;
        private final int rank;

        ConfidentialityTier(String key, int rank) {
            this.key = key;
            this.rank = rank;
        }

        public String key() {
            return key;
        }

        public int rank() {
            return rank;
        }

        public boolean atLeast(ConfidentialityTier other) {
            return this.rank >= other.rank;
        }

        public static ConfidentialityTier max(ConfidentialityTier a, ConfidentialityTier b) {
            if (a == null) {
                return b;
            }
            if (b == null) {
                return a;
            }
            return a.rank >= b.rank ? a : b;
        }

        public static ConfidentialityTier fromKey(String key) {
            if (key == null || key.isBlank()) {
                throw new IllegalArgumentException("Confidentiality tier key is required.");
            }
            String normalized = key.trim().toLowerCase(Locale.ROOT);
            for (ConfidentialityTier tier : values()) {
                if (tier.key.equals(normalized)) {
                    return tier;
                }
            }
            throw new IllegalArgumentException("Unknown confidentiality tier: " + key);
        }
    }

    // ---- Document Category -----------------------------------------------------------------------------

    public enum DocumentCategory {
        BIRTH_CERTIFICATE("birth_certificate", "Birth certificate", ConfidentialityTier.TIER3_CONFIDENTIAL),
        RESIDENCY_PROOF("residency_proof", "Residency proof", ConfidentialityTier.TIER2_RESTRICTED),
        CUSTODY_COURT_ORDER("custody_court_order", "Custody / court order", ConfidentialityTier.TIER3_CONFIDENTIAL),
        IMMUNIZATION_RECORD("immunization_record", "Immunization record", ConfidentialityTier.TIER2_RESTRICTED),
        SPORTS_PHYSICAL("sports_physical", "Sports physical", ConfidentialityTier.TIER2_RESTRICTED),
        IEP_CONSENT("iep_consent", "IEP signed consent", ConfidentialityTier.TIER3_CONFIDENTIAL),
        SECTION_504_DOC("section_504_doc", "Section 504 record", ConfidentialityTier.TIER3_CONFIDENTIAL),
        PRIOR_SCHOOL_RECORDS("prior_school_records", "Prior school records", ConfidentialityTier.TIER1_STANDARD),
        HOME_LANGUAGE_SURVEY("home_language_survey", "Home language survey", ConfidentialityTier.TIER1_STANDARD),
        CUMULATIVE_OTHER("cumulative_other", "Cumulative folder document", ConfidentialityTier.TIER1_STANDARD);

        private final String key;
        private final String label;
        private final ConfidentialityTier minimumTier;

        DocumentCategory(String key, String label, ConfidentialityTier minimumTier) {
            this.key = key;
            this.label = label;
            this.minimumTier = minimumTier;
        }

        public String key() {
            return key;
        }

        public String label() {
            return label;
        }

        public ConfidentialityTier minimumTier() {
            return minimumTier;
        }

        public static DocumentCategory fromKey(String key) {
            if (key == null || key.isBlank()) {
                throw new IllegalArgumentException("Document category key is required.");
            }
            String normalized = key.trim().toLowerCase(Locale.ROOT);
            for (DocumentCategory cat : values()) {
                if (cat.key.equals(normalized)) {
                    return cat;
                }
            }
            throw new IllegalArgumentException("Unknown document category: " + key);
        }
    }

    // ---- DTO Records -----------------------------------------------------------------------------------

    public record DocumentSummary(
            long id,
            Long studentId,
            Long preEnrollmentPacketId,
            long schoolId,
            String categoryKey,
            String categoryLabel,
            String confidentialityTier,
            String title,
            String originalFilename,
            String contentType,
            int plaintextByteSize,
            String plaintextSha256Hex,
            LocalDate documentDate,
            LocalDate expiresOn,
            String status,
            Long supersededByDocumentId,
            String linkedEntityKind,
            Long linkedEntityId,
            Long uploadedByUserId,
            Instant createdAt) {}

    public record DecryptedDocumentPayload(
            DocumentSummary summary,
            byte[] plaintextBytes) {

        public DecryptedDocumentPayload {
            plaintextBytes = plaintextBytes == null ? new byte[0] : plaintextBytes.clone();
        }
    }

    public record UploadDocumentRequest(
            Long studentId,
            Long preEnrollmentPacketId,
            long schoolId,
            String categoryKey,
            String requestedTier,
            String title,
            String originalFilename,
            String declaredContentType,
            byte[] rawBytes,
            LocalDate documentDate,
            LocalDate expiresOn,
            String linkedEntityKind,
            Long linkedEntityId) {}

    public record DocumentAccessDecision(
            boolean canView,
            boolean canManage,
            boolean canViewConfidential,
            boolean legalHoldActive) {}
}
