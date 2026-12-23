package org.hydrogen.domain.grading.transcript.pesc;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;
import java.util.Set;
import org.hydrogen.domain.grading.transcript.TranscriptSummary;

/**
 * Immutable data contracts and constants for PESC High School Transcript XML v1.6.0 exports
 * and Parchment-compatible ZIP bundles ({@code V084}).
 */
public final class PescTranscriptModels {

    /** Permission required to export PESC eTranscripts or Parchment bundles for in-scope home-school students. */
    public static final String PERM_PESC_EXPORT = "registrar.pesc_export";

    /** Export format for a standalone PESC High School Transcript XML v1.6.0 document. */
    public static final String FORMAT_PESC_XML_1_6_0 = "pesc_xml_1_6_0";

    /** Export format for a Parchment-compatible ZIP bundle (PESC XML + optional Official PDF + manifest.json). */
    public static final String FORMAT_PARCHMENT_BUNDLE_ZIP = "parchment_bundle_zip";

    public static final Set<String> SUPPORTED_FORMATS = Set.of(
            FORMAT_PESC_XML_1_6_0,
            FORMAT_PARCHMENT_BUNDLE_ZIP);

    public static final String STATUS_GENERATED = "generated";
    public static final String STATUS_DOWNLOADED = "downloaded";
    public static final String STATUS_DISPATCHED = "dispatched";
    public static final String STATUS_FAILED = "failed";

    public static final String SOURCE_ACTION_PESC_EXPORT = "pesc_etranscript_export";
    public static final String DEFAULT_FERPA_EXCEPTION_CODE = "transfer_enrollment";

    public static final String CONTENT_TYPE_PESC_XML = "application/xml; charset=UTF-8";
    public static final String CONTENT_TYPE_PARCHMENT_ZIP = "application/zip";

    private PescTranscriptModels() {}

    /**
     * Request to generate a PESC High School Transcript XML v1.6.0 document or Parchment-compatible ZIP bundle.
     *
     * @param studentId student primary key ({@code dbo.students.id})
     * @param exportFormat {@code "pesc_xml_1_6_0"} or {@code "parchment_bundle_zip"}
     * @param recipientName receiving official or admissions contact name (required)
     * @param recipientCeebCode optional 6-character CEEB / ACT destination institution code
     * @param recipientOrganization optional receiving college, district, or clearinghouse name
     * @param ferpaExceptionCode 34 CFR &sect; 99.31 / &sect; 99.30 disclosure basis (defaults to {@code transfer_enrollment})
     * @param recordsTransferRequestId optional linked {@code dbo.records_transfer_requests.id}
     * @param includeOfficialPdf when {@code exportFormat} is {@code parchment_bundle_zip}, whether to embed the Official PDF
     */
    public record PescExportRequest(
            long studentId,
            String exportFormat,
            String recipientName,
            String recipientCeebCode,
            String recipientOrganization,
            String ferpaExceptionCode,
            Long recordsTransferRequestId,
            boolean includeOfficialPdf) {}

    /** Persisted export ledger row from {@code dbo.pesc_transcript_exports}. */
    public record PescExportHistoryRow(
            long id,
            long studentId,
            String studentSisId,
            String studentName,
            long schoolId,
            String exportFormat,
            String recipientName,
            String recipientCeebCode,
            String recipientOrganization,
            String ferpaExceptionCode,
            Long ferpaDisclosureLogId,
            Long recordsTransferRequestId,
            String documentId,
            String pescXmlSha256,
            long bundleSizeBytes,
            boolean includeOfficialPdf,
            String status,
            Instant exportedAt) {}

    /** Generated export artifact together with its persisted ledger record and download metadata. */
    public record PescExportBundle(
            PescExportHistoryRow record,
            String filename,
            String contentType,
            byte[] payloadBytes) {

        public PescExportBundle {
            Objects.requireNonNull(record, "record");
            Objects.requireNonNull(filename, "filename");
            Objects.requireNonNull(contentType, "contentType");
            payloadBytes = payloadBytes == null ? new byte[0] : payloadBytes.clone();
        }
    }

    /** Sending school identifiers resolved from {@code dbo.schools} and {@code dbo.districts}. */
    public record SendingSchoolInfo(
            long schoolId,
            String schoolName,
            String districtName,
            String stateSchoolCode,
            String ceebCode,
            String ncesSchoolId) {

        public SendingSchoolInfo {
            Objects.requireNonNull(schoolName, "schoolName");
        }
    }

    /** Destination institution and contact metadata for {@code <TransmissionData><Destination>}. */
    public record RecipientInfo(
            String name,
            String ceebCode,
            String organization) {

        public RecipientInfo {
            Objects.requireNonNull(name, "name");
        }
    }

    /** Student identity and graduation metadata for {@code <Student><Person>} and {@code <AcademicAward>}. */
    public record StudentIdentity(
            long studentId,
            String sisId,
            String stateStudentId,
            String firstName,
            String middleName,
            String lastName,
            String generationCode,
            LocalDate birthDate,
            String gradeLevel,
            Integer graduationCohortYear,
            LocalDate graduationDate) {

        public StudentIdentity {
            Objects.requireNonNull(sisId, "sisId");
            Objects.requireNonNull(firstName, "firstName");
            Objects.requireNonNull(lastName, "lastName");
        }

        public String fullName() {
            StringBuilder sb = new StringBuilder();
            sb.append(firstName.trim());
            if (middleName != null && !middleName.isBlank()) {
                sb.append(' ').append(middleName.trim());
            }
            sb.append(' ').append(lastName.trim());
            if (generationCode != null && !generationCode.isBlank()) {
                sb.append(' ').append(generationCode.trim());
            }
            return sb.toString();
        }
    }

    /** Resolved class rank and class size (from published snapshot or live cohort GPA rank). */
    public record ClassRankInfo(
            int classRank,
            int classSize,
            String source) {

        public ClassRankInfo {
            if (classRank <= 0 || classSize <= 0 || classRank > classSize) {
                throw new IllegalArgumentException(
                        "Invalid class rank " + classRank + " of " + classSize);
            }
            source = source == null ? "cohort_gpa" : source;
        }
    }

    /** Complete input model consumed by {@link PescHighSchoolTranscriptXmlWriter}. */
    public record PescTranscriptDocumentData(
            String documentId,
            Instant createdAtUtc,
            SendingSchoolInfo sendingSchool,
            RecipientInfo recipient,
            StudentIdentity student,
            TranscriptSummary summary,
            ClassRankInfo classRank) {

        public PescTranscriptDocumentData {
            Objects.requireNonNull(documentId, "documentId");
            Objects.requireNonNull(createdAtUtc, "createdAtUtc");
            Objects.requireNonNull(sendingSchool, "sendingSchool");
            Objects.requireNonNull(recipient, "recipient");
            Objects.requireNonNull(student, "student");
            Objects.requireNonNull(summary, "summary");
        }
    }
}
