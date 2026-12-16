package org.hydrogen.domain.ferpa;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Immutable domain models and statutory constants for Compliance Wave C4 Track C4-B ({@code V072}):
 * <ul>
 *   <li>FERPA 45-day inspection requests &amp; destruction holds ({@code 34 CFR § 99.10});</li>
 *   <li>FERPA amendment requests, hearing outcomes &amp; statements of disagreement ({@code 34 CFR §§ 99.20–99.22});</li>
 *   <li>PPRA protected survey categories &amp; parental opt-in/opt-out consent ({@code 20 U.S.C. § 1232h});</li>
 *   <li>DTMB GS02 60-year CA-60 data retention schedules &amp; legal holds ({@code MCL 399.811}, {@code GS02 2.1400A});</li>
 *   <li>Vendor Data Privacy Agreement (DPA) / school-official registry ({@code 34 CFR § 99.31(a)(1)(i)(B)}).</li>
 * </ul>
 */
public final class FerpaRightsAndRetentionModels {

    public static final String PERM_RIGHTS_MANAGE = "ferpa.rights_manage";
    public static final String PERM_RETENTION_MANAGE = "district.retention_manage";
    public static final String PERM_VENDOR_DPA_MANAGE = "district.vendor_dpa_manage";

    public static final int INSPECTION_SLA_DAYS = 45;
    public static final int GS02_CA60_RETENTION_YEARS = 60;

    public static final String RECORD_CLASS_CA60 = "ca60_cumulative_record";
    public static final String RECORD_CLASS_AI_MESSAGES = "ai_messages";
    public static final String RECORD_CLASS_WEBHOOK_DELIVERIES = "webhook_deliveries";
    public static final String RECORD_CLASS_VISITOR_ENTRIES = "visitor_entries";

    public static final String INSPECTION_OPEN = "open";
    public static final String INSPECTION_FULFILLED = "fulfilled";
    public static final String INSPECTION_WITHDRAWN = "withdrawn";

    public static final String AMENDMENT_PENDING = "pending";
    public static final String AMENDMENT_APPROVED = "approved";
    public static final String AMENDMENT_DENIED = "denied";
    public static final String AMENDMENT_HEARING_REQUESTED = "hearing_requested";
    public static final String AMENDMENT_HEARING_UPHELD = "hearing_upheld";
    public static final String AMENDMENT_HEARING_OVERTURNED = "hearing_overturned";
    public static final String AMENDMENT_WITHDRAWN = "withdrawn";

    public static final Set<String> HEARING_OUTCOMES = Set.of("upheld", "overturned", "settled");

    public static final String PPRA_MODE_OPT_IN_REQUIRED = "opt_in_required";
    public static final String PPRA_MODE_OPT_OUT_ALLOWED = "opt_out_allowed";

    public static final String PPRA_DECISION_OPTED_IN = "opted_in";
    public static final String PPRA_DECISION_OPTED_OUT = "opted_out";

    public static final Set<String> PPRA_CONSENT_MODES = Set.of(
            PPRA_MODE_OPT_IN_REQUIRED,
            PPRA_MODE_OPT_OUT_ALLOWED);

    public static final Set<String> PPRA_DECISIONS = Set.of(
            PPRA_DECISION_OPTED_IN,
            PPRA_DECISION_OPTED_OUT);

    public static final Set<String> PPRA_SOURCE_CHANNELS = Set.of(
            "staff",
            "parent_portal",
            "student_portal",
            "paper_form");

    public static final Map<String, String> PPRA_PROTECTED_CATEGORIES = ordered(
            "political_affiliations", "Political affiliations or beliefs of the student or parent",
            "mental_psychological_problems", "Mental or psychological problems of the student or family",
            "sex_behavior_attitudes", "Sex behavior or attitudes",
            "illegal_antisocial_behavior", "Illegal, anti-social, self-incriminating, or demeaning behavior",
            "critical_appraisals_family", "Critical appraisals of close family relationships",
            "privileged_relationships", "Legally recognized privileged or analogous relationships",
            "religious_practices_beliefs", "Religious practices, affiliations, or beliefs",
            "income_other_than_program_eligibility", "Income (other than required for program eligibility)",
            "commercial_marketing", "Personal information collected for commercial marketing or sale");

    public static final String FERPA_REDISCLOSURE_NOTICE =
            "FERPA Notice (34 CFR 99.33): These education records are disclosed on the condition that the "
                    + "receiving party will not disclose them to any other party without prior written consent "
                    + "of the parent or eligible student, except as authorized by law.";

    private FerpaRightsAndRetentionModels() {}

    // ---- 1. FERPA 45-Day Inspection Requests (34 CFR § 99.10) ------------------------------------------

    public record CreateInspectionRequest(
            long studentId,
            String requesterName,
            String requesterRelationship,
            LocalDate requestedOn,
            String recordScope) {}

    public record InspectionRequestRow(
            long id,
            long studentId,
            String requesterName,
            String requesterRelationship,
            LocalDate requestedOn,
            LocalDate dueOn,
            String recordScope,
            String status,
            boolean destructionHoldActive,
            LocalDate fulfilledOn,
            String fulfillmentNotes,
            Long handledByUserId,
            Instant createdAt) {}

    // ---- 2. FERPA Amendments & Statements of Disagreement (34 CFR §§ 99.20–99.22) ----------------------

    public record CreateAmendmentRequest(
            long studentId,
            String requesterName,
            String requesterRelationship,
            String contestedRecordCategory,
            String contestedDetail,
            String requestedChange,
            LocalDate requestedOn) {}

    public record AmendmentRequestRow(
            long id,
            long studentId,
            String requesterName,
            String requesterRelationship,
            String contestedRecordCategory,
            String contestedDetail,
            String requestedChange,
            LocalDate requestedOn,
            String status,
            LocalDate decisionOn,
            String decisionRationale,
            LocalDate hearingRequestedOn,
            String hearingOutcome,
            LocalDate hearingDecidedOn,
            String hearingSummary,
            Long decidedByUserId,
            Instant createdAt) {}

    public record RecordStatementRequest(
            long studentId,
            Long amendmentRequestId,
            String recordCategory,
            String statementText,
            String authoredByName,
            LocalDate submittedOn) {}

    public record StatementOfDisagreementRow(
            long id,
            long studentId,
            Long amendmentRequestId,
            String recordCategory,
            String statementText,
            String authoredByName,
            LocalDate submittedOn,
            boolean active,
            Long recordedByUserId,
            Instant createdAt) {}

    // ---- 3. PPRA Protected Surveys & Consents (20 U.S.C. § 1232h) --------------------------------------

    public record CreatePpraActivityRequest(
            long schoolYearId,
            Long schoolId,
            String activityCode,
            String title,
            String description,
            String protectedCategory,
            boolean federallyFunded,
            String consentMode,
            LocalDate scheduledOn) {}

    public record PpraActivityRow(
            long id,
            long schoolYearId,
            Long schoolId,
            String activityCode,
            String title,
            String description,
            String protectedCategory,
            boolean federallyFunded,
            String consentMode,
            LocalDate scheduledOn,
            boolean active,
            Instant createdAt) {}

    public record RecordPpraConsentRequest(
            long activityId,
            long studentId,
            String decision,
            String signedByName,
            LocalDate signedOn,
            String sourceChannel) {}

    public record StudentPpraConsentRow(
            long id,
            long activityId,
            long studentId,
            String decision,
            String signedByName,
            LocalDate signedOn,
            String sourceChannel,
            Long recordedByUserId,
            Instant createdAt) {}

    // ---- 4. DTMB GS02 Data Retention & Legal Holds -----------------------------------------------------

    public record DataRetentionPolicyRow(
            long id,
            String recordClassKey,
            String displayName,
            String scheduleCitation,
            Integer retentionYears,
            Integer retentionDays,
            boolean purgeEligible,
            boolean active) {}

    public record StudentRecordRetentionRow(
            long id,
            long studentId,
            String recordClassKey,
            LocalDate lastAttendanceOn,
            LocalDate retainUntilOn,
            String scheduleCitation,
            Instant updatedAt) {}

    public record StudentLegalHoldRow(
            long id,
            long studentId,
            String holdReason,
            String matterReference,
            boolean holdActive,
            LocalDate placedOn,
            Long placedByUserId,
            LocalDate releasedOn,
            Long releasedByUserId,
            String releaseNotes,
            Instant createdAt) {}

    // ---- 5. Vendor DPA / School Official Registry (34 CFR § 99.31(a)(1)(i)(B)) -------------------------

    public record RegisterVendorDpaRequest(
            String vendorKey,
            String vendorName,
            LocalDate dpaSignedOn,
            LocalDate expiresOn,
            boolean schoolOfficialException,
            List<String> dataCategories,
            String contractReference) {

        public RegisterVendorDpaRequest {
            dataCategories = dataCategories == null ? List.of() : List.copyOf(dataCategories);
        }
    }

    public record VendorDpaRow(
            long id,
            String vendorKey,
            String vendorName,
            LocalDate dpaSignedOn,
            LocalDate expiresOn,
            boolean schoolOfficialException,
            List<String> dataCategories,
            String contractReference,
            boolean active,
            Long recordedByUserId,
            Instant createdAt) {

        public VendorDpaRow {
            dataCategories = dataCategories == null ? List.of() : List.copyOf(dataCategories);
        }
    }

    private static Map<String, String> ordered(String... pairs) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put(pairs[i], pairs[i + 1]);
        }
        return Collections.unmodifiableMap(map);
    }
}
