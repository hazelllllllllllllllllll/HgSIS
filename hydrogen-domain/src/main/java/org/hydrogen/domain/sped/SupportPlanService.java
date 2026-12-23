package org.hydrogen.domain.sped;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.sped.SpecialProgramsModels.AddExtendedAccommodationCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.AddExtendedGoalCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.AddPlanGoalBenchmarkCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.PlanGoalBenchmark;
import org.hydrogen.domain.sped.SpecialProgramsModels.PlanTransitionPlan;
import org.hydrogen.domain.sped.SpecialProgramsModels.SupportPlanSections;
import org.hydrogen.domain.sped.SpecialProgramsModels.UpdatePlanSectionsCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.UpsertTransitionPlanCommand;
import org.hydrogen.state.mi.sped.MichiganSpecialProgramsPack;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Domain service for Special Education IEP and Section 504 support plans, goals, accommodations (with
 * {@code applies_to_host_schools} host-school visibility toggle), related service minutes
 * ({@code dbo.plan_service_minutes}), team members, and explicit per-plan access grants
 * ({@code dbo.plan_access_grants}).
 *
 * <p>Every database write runs inside {@link ActorContextConnection} so SQL Server audit triggers record the
 * authenticated actor in {@code dbo.record_changes}. Every read enforces {@link SpedAccessService} three-tier
 * IDEA/FERPA boundaries so Tier 1 classroom/host viewers never receive Tier 2 or Tier 3 data.
 */
public class SupportPlanService {

    public static final Set<String> VALID_PLAN_TYPES = Set.of("iep", "plan_504");
    public static final Set<String> VALID_PLAN_STATUSES =
            Set.of("draft", "active", "expired", "exited", "transferred_in");
    public static final Set<String> VALID_ACCOMMODATION_CATEGORIES =
            Set.of("instructional", "testing", "behavioral", "assistive_tech", "environmental");
    public static final Set<String> VALID_FREQUENCY_UNITS = Set.of("week", "month", "grading_period");
    public static final Set<String> VALID_GRANT_LEVELS =
            Set.of("accommodations_only", "full_plan", "clinical_notes");
    public static final Set<String> VALID_STATE_ASSESSMENT_PATHWAYS = Set.of(
            "standard_without_accomm",
            "standard_with_accomm",
            "mi_access_functional",
            "mi_access_supported",
            "mi_access_participation",
            "exempt_not_tested_grade");
    public static final Set<String> VALID_PARENT_CONSENT_STATUSES = Set.of(
            "not_requested", "pending", "consented", "partial_consent", "declined", "waived_annual");
    public static final Set<String> VALID_ACCOMMODATION_SCOPES = Set.of(
            "classroom", "district_assessment", "state_assessment", "all");
    public static final Set<String> VALID_STATE_ASSESSMENT_PROGRAMS = Set.of(
            "m_step", "sat", "psat", "mi_access", "wida_access", "act_workkeys", "nwea", "other");
    public static final Set<String> VALID_PROGRESS_SCHEDULES = Set.of(
            "each_grading_period", "quarterly", "trimester", "semester", "monthly");
    public static final Set<String> VALID_BENCHMARK_STATUSES = Set.of(
            "not_started", "in_progress", "met", "discontinued");
    public static final Set<String> VALID_ATTENDANCE_STATUSES = Set.of(
            "invited", "attended", "excused_written", "absent");
    public static final Set<String> VALID_IDEA_REQUIRED_ROLES = Set.of(
            "parent_guardian", "adult_student", "general_ed_teacher", "special_ed_teacher",
            "lea_representative", "evaluation_interpreter", "related_service_provider",
            "transition_agency", "counselor", "school_nurse", "other");

    private static final int PLAN_LOCK_SECONDS = 10;

    /** Max bound IDs per {@code IN (...)}; SQL Server rejects statements over 2,100 parameters. */
    static final int IN_CHUNK_SIZE = 500;

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};
    private static final TypeReference<LinkedHashMap<String, Object>> OBJECT_MAP = new TypeReference<>() {};

    public record CreateSupportPlanCommand(
            long studentId,
            Long schoolId,
            String planType,
            String status,
            LocalDate effectiveOn,
            LocalDate annualReviewDueOn,
            LocalDate reevalDueOn,
            Long caseManagerUserId,
            String primaryDisabilityCode,
            String lreCode,
            String summaryJson) {}

    public record UpdatePlanMetadataCommand(
            LocalDate effectiveOn,
            LocalDate annualReviewDueOn,
            LocalDate reevalDueOn,
            Long caseManagerUserId,
            LocalDate meetingHeldOn,
            LocalDate initialIepOn) {}

    public record AddPlanGoalCommand(
            long supportPlanId,
            String domain,
            String goalText,
            String baseline,
            String targetCriteria,
            String progressStatus,
            LocalDate targetDate) {}

    public record UpdatePlanGoalCommand(
            Short goalNumber,
            String domain,
            String goalText,
            String baseline,
            String targetCriteria,
            String progressStatus,
            LocalDate targetDate,
            String standardCode,
            String evaluationMethod,
            String progressReportingSchedule,
            String responsibleRole,
            Integer sortOrder) {

        /** Convenience constructor for updating core goal fields without extended metadata. */
        public UpdatePlanGoalCommand(
                String domain,
                String goalText,
                String baseline,
                String targetCriteria,
                String progressStatus,
                LocalDate targetDate) {
            this(null, domain, goalText, baseline, targetCriteria, progressStatus, targetDate,
                    null, null, null, null, null);
        }
    }

    /** Full annual goal row including Phase 1 metadata ({@code dbo.plan_goals}, Tier 2+). */
    public record DetailedPlanGoal(
            long id,
            long supportPlanId,
            Integer goalNumber,
            String domain,
            String goalText,
            String baseline,
            String targetCriteria,
            String progressStatus,
            LocalDate targetDate,
            String standardCode,
            String evaluationMethod,
            String progressReportingSchedule,
            String responsibleRole,
            int sortOrder,
            boolean active) {}

    public record UpdatePlanGoalBenchmarkCommand(
            int sequenceNumber,
            String benchmarkText,
            String targetCriteria,
            LocalDate targetDate,
            String status) {}

    public record AddPlanAccommodationCommand(
            long supportPlanId,
            String category,
            String description,
            boolean appliesToHostSchools,
            int sortOrder) {}

    public record UpdatePlanAccommodationCommand(
            String category,
            String description,
            boolean appliesToHostSchools,
            Integer sortOrder,
            String accommodationScope,
            String stateAssessmentProgram,
            String stateAccommodationCode,
            boolean modification,
            String frequencyOrCondition) {

        /** Convenience constructor for core accommodation fields. */
        public UpdatePlanAccommodationCommand(
                String category,
                String description,
                boolean appliesToHostSchools,
                int sortOrder,
                String accommodationScope) {
            this(category, description, appliesToHostSchools, sortOrder, accommodationScope, null, null, false, null);
        }
    }

    /** Full accommodation row including state-assessment scope and modification metadata (Tier 2+). */
    public record DetailedPlanAccommodation(
            long id,
            long supportPlanId,
            String planType,
            String category,
            String description,
            boolean appliesToHostSchools,
            boolean active,
            int sortOrder,
            String accommodationScope,
            String stateAssessmentProgram,
            String stateAccommodationCode,
            boolean modification,
            String frequencyOrCondition) {}

    public record AddPlanServiceLogCommand(
            long supportPlanId,
            String serviceType,
            String providerRole,
            BigDecimal minutesPerPeriod,
            String frequencyUnit,
            String setting) {}

    public record UpdatePlanServiceLogCommand(
            String serviceType,
            String providerRole,
            BigDecimal minutesPerPeriod,
            String frequencyUnit,
            String setting) {}

    public record AddPlanTeamMemberCommand(
            Long userId,
            String externalName,
            String roleLabel,
            LocalDate attendedOn,
            String ideaRequiredRole,
            String attendanceStatus) {

        public AddPlanTeamMemberCommand(Long userId, String externalName, String roleLabel, LocalDate attendedOn) {
            this(userId, externalName, roleLabel, attendedOn, null, null);
        }
    }

    public record UpdatePlanTeamMemberCommand(
            Long userId,
            String externalName,
            String roleLabel,
            LocalDate attendedOn,
            String ideaRequiredRole,
            String attendanceStatus) {

        public UpdatePlanTeamMemberCommand(Long userId, String externalName, String roleLabel, LocalDate attendedOn) {
            this(userId, externalName, roleLabel, attendedOn, null, null);
        }
    }

    /**
     * Structured representation of IDEA 34 CFR 300.324(a)(2) Special Factors serialized into
     * {@code dbo.support_plans.special_factors_json}, while preserving any unrecognized legacy JSON keys or
     * raw text without data loss.
     */
    public record SpecialFactorsPayload(
            boolean behavior,
            String behaviorNotes,
            boolean limitedEnglish,
            String limitedEnglishNotes,
            boolean blindVisual,
            String blindVisualNotes,
            boolean communication,
            String communicationNotes,
            boolean deafHardOfHearing,
            String deafHardOfHearingNotes,
            boolean assistiveTech,
            String assistiveTechNotes,
            Map<String, Object> extraFields,
            String legacyRawText) {

        private static final Set<String> KNOWN_KEYS = Set.of(
                "behavior", "behaviorImpedesLearning", "behaviorNotes", "behaviorRationale",
                "limitedEnglish", "limitedEnglishProficiency", "limited_english", "lep",
                "limitedEnglishNotes", "limitedEnglishRationale", "lepNotes",
                "blindVisual", "blind", "visualImpairment", "blindOrVisualImpairment", "blind_visual",
                "blindVisualNotes", "blindVisualRationale",
                "communication", "communicationNeeds", "communicationNotes", "communicationRationale",
                "deafHardOfHearing", "deaf", "dhh", "deafOrHardOfHearing", "deaf_hard_of_hearing",
                "deafHardOfHearingNotes", "deafHardOfHearingRationale",
                "assistiveTech", "assistiveTechnology", "assistive_tech", "at",
                "assistiveTechNotes", "assistiveTechRationale",
                "legacyNotes");

        public SpecialFactorsPayload {
            behaviorNotes = normalizeNotes(behaviorNotes);
            limitedEnglishNotes = normalizeNotes(limitedEnglishNotes);
            blindVisualNotes = normalizeNotes(blindVisualNotes);
            communicationNotes = normalizeNotes(communicationNotes);
            deafHardOfHearingNotes = normalizeNotes(deafHardOfHearingNotes);
            assistiveTechNotes = normalizeNotes(assistiveTechNotes);
            extraFields = extraFields == null || extraFields.isEmpty()
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(extraFields));
            legacyRawText = normalizeNotes(legacyRawText);
        }

        public SpecialFactorsPayload(
                boolean behavior,
                String behaviorNotes,
                boolean limitedEnglish,
                String limitedEnglishNotes,
                boolean blindVisual,
                String blindVisualNotes,
                boolean communication,
                String communicationNotes,
                boolean deafHardOfHearing,
                String deafHardOfHearingNotes,
                boolean assistiveTech,
                String assistiveTechNotes) {
            this(
                    behavior, behaviorNotes,
                    limitedEnglish, limitedEnglishNotes,
                    blindVisual, blindVisualNotes,
                    communication, communicationNotes,
                    deafHardOfHearing, deafHardOfHearingNotes,
                    assistiveTech, assistiveTechNotes,
                    Map.of(), "");
        }

        public static SpecialFactorsPayload empty() {
            return new SpecialFactorsPayload(
                    false, "", false, "", false, "", false, "", false, "", false, "", Map.of(), "");
        }

        /** Returns {@code true} if {@code rawJson} contains explicit JSON entries rather than empty {@code {}}. */
        public static boolean hasExplicitJsonEntries(String rawJson) {
            if (rawJson == null || rawJson.isBlank()) {
                return false;
            }
            String trimmed = rawJson.trim();
            if ("{}".equals(trimmed) || "[]".equals(trimmed) || "null".equals(trimmed)) {
                return false;
            }
            try {
                JsonNode root = JSON.readTree(trimmed);
                if (root == null || root.isNull()) {
                    return false;
                }
                if (root.isObject() || root.isArray()) {
                    return !root.isEmpty();
                }
                return !root.asString().isBlank();
            } catch (RuntimeException e) {
                return true;
            }
        }

        /** Parses structured flags + notes and preserves any legacy JSON keys or raw text without throwing. */
        public static SpecialFactorsPayload fromJson(String rawJson) {
            if (rawJson == null || rawJson.isBlank()) {
                return empty();
            }
            String trimmed = rawJson.trim();
            if ("{}".equals(trimmed) || "null".equals(trimmed)) {
                return empty();
            }
            try {
                JsonNode root = JSON.readTree(trimmed);
                if (root == null || root.isNull()) {
                    return empty();
                }
                if (!root.isObject()) {
                    String rawText = root.isString() ? root.asString().trim() : trimmed;
                    return new SpecialFactorsPayload(
                            false, "", false, "", false, "", false, "", false, "", false, "", Map.of(), rawText);
                }
                LinkedHashMap<String, Object> map = JSON.readValue(trimmed, OBJECT_MAP);
                if (map == null || map.isEmpty()) {
                    return empty();
                }

                FactorParsed behavior = extractFactor(map,
                        List.of("behavior", "behaviorImpedesLearning"),
                        List.of("behaviorNotes", "behaviorRationale"));
                FactorParsed lep = extractFactor(map,
                        List.of("limitedEnglish", "limitedEnglishProficiency", "limited_english", "lep"),
                        List.of("limitedEnglishNotes", "limitedEnglishRationale", "lepNotes"));
                FactorParsed blind = extractFactor(map,
                        List.of("blindVisual", "blindOrVisualImpairment", "blind_visual", "visualImpairment", "blind"),
                        List.of("blindVisualNotes", "blindVisualRationale"));
                FactorParsed comm = extractFactor(map,
                        List.of("communication", "communicationNeeds"),
                        List.of("communicationNotes", "communicationRationale"));
                FactorParsed dhh = extractFactor(map,
                        List.of("deafHardOfHearing", "deafOrHardOfHearing", "deaf_hard_of_hearing", "dhh", "deaf"),
                        List.of("deafHardOfHearingNotes", "deafHardOfHearingRationale"));
                FactorParsed at = extractFactor(map,
                        List.of("assistiveTech", "assistiveTechnology", "assistive_tech", "at"),
                        List.of("assistiveTechNotes", "assistiveTechRationale"));

                String legacyNotes = asCleanString(map.get("legacyNotes"));
                LinkedHashMap<String, Object> extras = new LinkedHashMap<>();
                for (Map.Entry<String, Object> entry : map.entrySet()) {
                    if (!KNOWN_KEYS.contains(entry.getKey())) {
                        extras.put(entry.getKey(), entry.getValue());
                    }
                }
                return new SpecialFactorsPayload(
                        behavior.applicable(), behavior.notes(),
                        lep.applicable(), lep.notes(),
                        blind.applicable(), blind.notes(),
                        comm.applicable(), comm.notes(),
                        dhh.applicable(), dhh.notes(),
                        at.applicable(), at.notes(),
                        extras,
                        legacyNotes);
            } catch (RuntimeException e) {
                return new SpecialFactorsPayload(
                        false, "", false, "", false, "", false, "", false, "", false, "", Map.of(), trimmed);
            }
        }

        /** Merges any unrecognized legacy JSON keys or raw text from {@code existingJson} into this payload. */
        public SpecialFactorsPayload mergePreservingLegacyFrom(String existingJson) {
            SpecialFactorsPayload existing = fromJson(existingJson);
            LinkedHashMap<String, Object> mergedExtras = new LinkedHashMap<>(existing.extraFields());
            mergedExtras.putAll(this.extraFields);
            String mergedLegacy = !this.legacyRawText.isBlank() ? this.legacyRawText : existing.legacyRawText();
            return new SpecialFactorsPayload(
                    behavior, behaviorNotes,
                    limitedEnglish, limitedEnglishNotes,
                    blindVisual, blindVisualNotes,
                    communication, communicationNotes,
                    deafHardOfHearing, deafHardOfHearingNotes,
                    assistiveTech, assistiveTechNotes,
                    mergedExtras, mergedLegacy);
        }

        /** Serializes structured flags, non-blank notes, and preserved legacy keys to valid JSON. */
        public String toJson() {
            LinkedHashMap<String, Object> out = new LinkedHashMap<>();
            out.put("behavior", behavior);
            if (!behaviorNotes.isBlank()) {
                out.put("behaviorNotes", behaviorNotes);
            }
            out.put("limitedEnglish", limitedEnglish);
            if (!limitedEnglishNotes.isBlank()) {
                out.put("limitedEnglishNotes", limitedEnglishNotes);
            }
            out.put("blindVisual", blindVisual);
            if (!blindVisualNotes.isBlank()) {
                out.put("blindVisualNotes", blindVisualNotes);
            }
            out.put("communication", communication);
            if (!communicationNotes.isBlank()) {
                out.put("communicationNotes", communicationNotes);
            }
            out.put("deafHardOfHearing", deafHardOfHearing);
            if (!deafHardOfHearingNotes.isBlank()) {
                out.put("deafHardOfHearingNotes", deafHardOfHearingNotes);
            }
            out.put("assistiveTech", assistiveTech);
            if (!assistiveTechNotes.isBlank()) {
                out.put("assistiveTechNotes", assistiveTechNotes);
            }
            if (!legacyRawText.isBlank()) {
                out.put("legacyNotes", legacyRawText);
            }
            for (Map.Entry<String, Object> entry : extraFields.entrySet()) {
                out.putIfAbsent(entry.getKey(), entry.getValue());
            }
            return JSON.writeValueAsString(out);
        }

        public boolean hasAnyContent() {
            return behavior || limitedEnglish || blindVisual || communication || deafHardOfHearing || assistiveTech
                    || !behaviorNotes.isBlank() || !limitedEnglishNotes.isBlank() || !blindVisualNotes.isBlank()
                    || !communicationNotes.isBlank() || !deafHardOfHearingNotes.isBlank()
                    || !assistiveTechNotes.isBlank() || !extraFields.isEmpty() || !legacyRawText.isBlank();
        }

        private record FactorParsed(boolean applicable, String notes) {}

        private static FactorParsed extractFactor(
                Map<String, Object> map, List<String> flagKeys, List<String> noteKeys) {
            boolean applicable = false;
            String notes = "";
            for (String nk : noteKeys) {
                if (map.containsKey(nk)) {
                    String candidate = asCleanString(map.get(nk));
                    if (!candidate.isBlank()) {
                        notes = candidate;
                        break;
                    }
                }
            }
            for (String fk : flagKeys) {
                if (!map.containsKey(fk)) {
                    continue;
                }
                Object val = map.get(fk);
                if (val instanceof Boolean b) {
                    applicable = b;
                } else if (val instanceof Map<?, ?> nested) {
                    Object nestedFlag = firstPresent(nested, "applies", "applicable", "enabled", "value", "checked");
                    if (nestedFlag instanceof Boolean b) {
                        applicable = b;
                    } else if (nestedFlag instanceof String s) {
                        applicable = parseTruthy(s);
                    }
                    if (notes.isBlank()) {
                        Object nestedNote = firstPresent(nested, "notes", "rationale", "description", "details");
                        notes = asCleanString(nestedNote);
                    }
                } else if (val instanceof String s) {
                    String t = s.trim();
                    if ("true".equalsIgnoreCase(t) || "yes".equalsIgnoreCase(t) || "1".equals(t)) {
                        applicable = true;
                    } else if ("false".equalsIgnoreCase(t) || "no".equalsIgnoreCase(t) || "0".equals(t) || t.isEmpty()) {
                        applicable = false;
                    } else {
                        applicable = true;
                        if (notes.isBlank()) {
                            notes = t;
                        }
                    }
                } else if (val instanceof Number n) {
                    applicable = n.intValue() != 0;
                }
                break;
            }
            return new FactorParsed(applicable, notes);
        }

        private static Object firstPresent(Map<?, ?> nested, String... keys) {
            for (String key : keys) {
                if (nested.containsKey(key)) {
                    return nested.get(key);
                }
            }
            return null;
        }

        private static boolean parseTruthy(String raw) {
            if (raw == null) {
                return false;
            }
            String t = raw.trim();
            return "true".equalsIgnoreCase(t) || "yes".equalsIgnoreCase(t) || "1".equals(t);
        }

        private static String asCleanString(Object val) {
            if (val == null) {
                return "";
            }
            String s = String.valueOf(val).trim();
            return s.length() > 1000 ? s.substring(0, 1000) : s;
        }

        private static String normalizeNotes(String raw) {
            if (raw == null) {
                return "";
            }
            String trimmed = raw.trim();
            return trimmed.length() > 1000 ? trimmed.substring(0, 1000) : trimmed;
        }
    }

    /** Michigan MARSE R 340.1721b 7/10/15-school-day FAPE clocks and Section 504 major life activities. */
    public record MarseFapeClocks(
            LocalDate fapeNoticeDueOn,
            LocalDate fapeNoticeDeliveredOn,
            String fapeNoticeDeliveryMethod,
            LocalDate parentConsentDueOn,
            LocalDate implementationDueOn,
            LocalDate implementationStartedOn,
            List<String> majorLifeActivities) {

        public MarseFapeClocks {
            majorLifeActivities = majorLifeActivities == null ? List.of() : List.copyOf(majorLifeActivities);
        }
    }

    private final SpedAccessService accessService;
    private final AppLockService appLockService;

    public SupportPlanService(SpedAccessService accessService) {
        this(accessService, null);
    }

    public SupportPlanService(SpedAccessService accessService, AppLockService appLockService) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.appLockService = appLockService;
    }

    /**
     * Lists Special Education support plans visible to {@code actorUserId} at Tier 2 ({@code FULL_PLAN}) or higher,
     * optionally filtered by {@code statusFilter} and {@code planTypeFilter}.
     */
    public List<SupportPlanSummary> listVisiblePlans(
            DataSource ds, long actorUserId, String statusFilter, String planTypeFilter) {
        Objects.requireNonNull(ds, "ds");
        if (!accessService.canViewSpedDesk(ds, actorUserId)) {
            throw new SpedAccessDeniedException("User " + actorUserId + " may not access the Special Ed desk");
        }
        Set<Long> visibleIds = accessService.visibleFullPlanIdsDistrictWide(ds, actorUserId);
        if (visibleIds.isEmpty()) {
            return List.of();
        }

        String cleanStatus = null;
        if (statusFilter != null && !statusFilter.isBlank() && !"all".equalsIgnoreCase(statusFilter.trim())) {
            String candidate = statusFilter.trim().toLowerCase(Locale.ROOT);
            if (VALID_PLAN_STATUSES.contains(candidate)) {
                cleanStatus = candidate;
            }
        }
        String cleanType = null;
        if (planTypeFilter != null && !planTypeFilter.isBlank() && !"all".equalsIgnoreCase(planTypeFilter.trim())) {
            String candidate = planTypeFilter.trim().toLowerCase(Locale.ROOT);
            if (VALID_PLAN_TYPES.contains(candidate)) {
                cleanType = candidate;
            }
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        List<SupportPlanSummary> merged = new ArrayList<>();
        // Chunked IN lists keep every statement under SQL Server's 2,100-parameter limit; the merged result is
        // re-sorted in Java because ORDER BY only applies within one chunk.
        for (List<Long> chunk : chunks(visibleIds, IN_CHUNK_SIZE)) {
            String placeholders = String.join(", ", chunk.stream().map(id -> "?").toList());
            StringBuilder sql = new StringBuilder("""
                    SELECT sp.id,
                           sp.student_id,
                           st.sis_id,
                           st.first_name,
                           st.last_name,
                           sp.school_id,
                           sc.name AS school_name,
                           sp.plan_type,
                           sp.status,
                           sp.effective_on,
                           sp.annual_review_due_on,
                           sp.reeval_due_on,
                           sp.case_manager_user_id,
                           cm.display_name AS case_manager_name,
                           (SELECT COUNT(*) FROM dbo.plan_accommodations pa
                             WHERE pa.support_plan_id = sp.id AND pa.active = 1) AS active_accommodation_count,
                           (SELECT COUNT(*) FROM dbo.plan_goals pg
                             WHERE pg.support_plan_id = sp.id AND pg.active = 1) AS active_goal_count,
                           (SELECT COUNT(*) FROM dbo.plan_service_minutes psm
                             WHERE psm.support_plan_id = sp.id AND psm.active = 1) AS active_service_count
                    FROM dbo.support_plans sp
                    JOIN dbo.students st ON st.id = sp.student_id
                    JOIN dbo.schools sc ON sc.id = sp.school_id
                    LEFT JOIN dbo.users cm ON cm.id = sp.case_manager_user_id
                    WHERE sp.id IN (""" + placeholders + ")");
            List<Object> params = new ArrayList<>(chunk);
            if (cleanStatus != null) {
                sql.append(" AND sp.status = ?");
                params.add(cleanStatus);
            }
            if (cleanType != null) {
                sql.append(" AND sp.plan_type = ?");
                params.add(cleanType);
            }
            merged.addAll(jdbc.sql(sql.toString())
                    .params(params)
                    .query((rs, n) -> {
                        long cmId = rs.getLong("case_manager_user_id");
                        Long caseManagerId = rs.wasNull() ? null : cmId;
                        return new SupportPlanSummary(
                                rs.getLong("id"),
                                rs.getLong("student_id"),
                                rs.getString("sis_id"),
                                rs.getString("first_name"),
                                rs.getString("last_name"),
                                rs.getLong("school_id"),
                                rs.getString("school_name"),
                                rs.getString("plan_type"),
                                rs.getString("status"),
                                localDate(rs.getDate("effective_on")),
                                localDate(rs.getDate("annual_review_due_on")),
                                localDate(rs.getDate("reeval_due_on")),
                                caseManagerId,
                                rs.getString("case_manager_name"),
                                rs.getInt("active_accommodation_count"),
                                rs.getInt("active_goal_count"),
                                rs.getInt("active_service_count"));
                    })
                    .list());
        }
        merged.sort(Comparator
                .comparingInt((SupportPlanSummary p) -> statusRank(p.status()))
                .thenComparing(p -> p.annualReviewDueOn() == null ? 1 : 0)
                .thenComparing(SupportPlanSummary::annualReviewDueOn, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(SupportPlanSummary::studentLastName, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER))
                .thenComparing(SupportPlanSummary::studentFirstName, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER))
                .thenComparingLong(SupportPlanSummary::id));
        return List.copyOf(merged);
    }

    private static int statusRank(String status) {
        if ("active".equalsIgnoreCase(status)) {
            return 0;
        }
        return "draft".equalsIgnoreCase(status) ? 1 : 2;
    }

    /** Splits {@code ids} into lists of at most {@code size} entries, preserving iteration order. */
    static List<List<Long>> chunks(Collection<Long> ids, int size) {
        List<Long> all = new ArrayList<>(ids);
        List<List<Long>> out = new ArrayList<>();
        for (int i = 0; i < all.size(); i += size) {
            out.add(all.subList(i, Math.min(all.size(), i + size)));
        }
        return out;
    }

    /**
     * Loads the tiered Special Education workspace for one student.
     *
     * <p>If the actor holds only Tier 1 ({@link SpedAccessTier#ACCOMMODATIONS_ONLY}), ONLY active accommodations
     * of active plans are loaded — and when {@code hostOnlyAccommodations} is {@code true}, strictly rows where
     * {@code applies_to_host_schools = 1}. Disability codes, LRE codes, goals, service minutes, grants, and
     * clinical notes are NEVER queried or returned for Tier 1 viewers.
     */
    public StudentSpedWorkspace loadStudentWorkspace(
            DataSource ds, long actorUserId, long studentId, Long requestedPlanId) {
        Objects.requireNonNull(ds, "ds");
        SpedAccessDecision studentAccess = accessService.evaluateStudentAccess(ds, actorUserId, studentId);
        if (!studentAccess.allowed()) {
            throw new SpedAccessDeniedException(
                    "User " + actorUserId + " does not have Special Ed access for student " + studentId);
        }

        JdbcClient jdbc = JdbcClient.create(ds);

        // Tier 1: strictly accommodations-only path (never queries disability, LRE, goals, services, grants, notes).
        // Accommodations are loaded strictly PER PLAN: each active plan is evaluated on its own and only the plans the
        // actor reaches on THAT plan contribute rows, filtered by THAT plan's host-only decision. A Tier 1 grant or
        // section on one plan (including an exited one) can never unlock another plan's accommodations.
        if (studentAccess.tier() == SpedAccessTier.ACCOMMODATIONS_ONLY) {
            List<PlanAccommodation> accommodations = new ArrayList<>();
            boolean anyHome = false;
            boolean anyHost = false;
            for (SpedAccessService.PlanDecision pd : accessService.evaluateEachPlanForStudent(ds, actorUserId, studentId)) {
                if (!pd.isActive() || pd.decision().tier() != SpedAccessTier.ACCOMMODATIONS_ONLY) {
                    continue;
                }
                boolean hostOnly = pd.decision().hostOnlyAccommodations();
                accommodations.addAll(loadAccommodationsForPlanFiltered(jdbc, pd.planId(), hostOnly));
                if (hostOnly) {
                    anyHost = true;
                } else {
                    anyHome = true;
                }
            }
            accommodations.sort(Comparator
                    .comparingInt((PlanAccommodation a) -> "iep".equalsIgnoreCase(a.planType()) ? 0 : 1)
                    .thenComparingInt(PlanAccommodation::sortOrder)
                    .thenComparingLong(PlanAccommodation::id));
            SpedAccessDecision tier1 = new SpedAccessDecision(
                    SpedAccessTier.ACCOMMODATIONS_ONLY,
                    !anyHome && (anyHost || studentAccess.hostOnlyAccommodations()),
                    false, false, false, false);
            return new StudentSpedWorkspace(
                    tier1,
                    List.of(),
                    null,
                    accommodations,
                    List.of(),
                    List.of(),
                    List.of(),
                    List.of(),
                    0,
                    List.of());
        }

        // Tier 2 / Tier 3: load ONLY plans this actor is explicitly permitted to view at FULL_PLAN or higher.
        Set<Long> visiblePlanIds = accessService.visibleFullPlanIdsForStudent(ds, actorUserId, studentId);
        List<SupportPlan> visiblePlans = visiblePlanIds.isEmpty()
                ? List.of()
                : loadPlansByIds(jdbc, studentId, visiblePlanIds);

        SupportPlan selectedPlan = null;
        if (requestedPlanId != null) {
            selectedPlan = visiblePlans.stream()
                    .filter(p -> p.id() == requestedPlanId.longValue())
                    .findFirst()
                    .orElseThrow(() -> new SpedAccessDeniedException(
                            "User " + actorUserId + " cannot view support plan " + requestedPlanId));
        } else if (!visiblePlans.isEmpty()) {
            selectedPlan = visiblePlans.getFirst();
        }

        SpedAccessDecision effectiveAccess = selectedPlan != null
                ? accessService.evaluatePlanAccess(ds, actorUserId, studentId, selectedPlan.id())
                : studentAccess;

        // Keep create-plan capability from studentAccess even if viewing a read-only plan.
        SpedAccessDecision mergedAccess = new SpedAccessDecision(
                effectiveAccess.tier(),
                false,
                effectiveAccess.canManageIep() || studentAccess.canManageIep(),
                effectiveAccess.canManage504() || studentAccess.canManage504(),
                effectiveAccess.canManageGrants(),
                effectiveAccess.canCreateClinicalNotes());

        List<PlanAccommodation> accommodations = selectedPlan == null
                ? List.of()
                : loadAccommodationsForPlan(jdbc, selectedPlan.id(), selectedPlan.planType());
        List<PlanGoal> goals = selectedPlan == null ? List.of() : loadGoalsForPlan(jdbc, selectedPlan.id());
        List<PlanServiceLog> serviceLogs =
                selectedPlan == null ? List.of() : loadServiceLogsForPlan(jdbc, selectedPlan.id());
        List<PlanTeamMember> teamMembers =
                selectedPlan == null ? List.of() : loadTeamMembersForPlan(jdbc, selectedPlan.id());
        List<PlanAccessGrant> grants =
                selectedPlan == null ? List.of() : loadAccessGrantsForPlan(jdbc, selectedPlan.id());
        int clinicalNoteCount = (selectedPlan != null && mergedAccess.tier().canViewClinicalNotes())
                ? countClinicalNotes(jdbc, selectedPlan.id(), studentId)
                : 0;
        List<StaffOption> staffOptions = (mergedAccess.canManageIep() || mergedAccess.canManage504() || mergedAccess.canManageGrants())
                ? loadActiveStaff(jdbc)
                : List.of();

        return new StudentSpedWorkspace(
                mergedAccess,
                visiblePlans,
                selectedPlan,
                accommodations,
                goals,
                serviceLogs,
                teamMembers,
                grants,
                clinicalNoteCount,
                staffOptions);
    }

    /** Loads one support plan if the actor holds at least Tier 2 ({@code FULL_PLAN}) access. */
    public SupportPlan getPlan(DataSource ds, long actorUserId, long studentId, long planId) {
        Objects.requireNonNull(ds, "ds");
        accessService.requirePlanTier(ds, actorUserId, studentId, planId, SpedAccessTier.FULL_PLAN);
        List<SupportPlan> found = loadPlansByIds(JdbcClient.create(ds), studentId, Set.of(planId));
        if (found.isEmpty()) {
            throw new SpedNotFoundException("Support plan " + planId + " not found for student " + studentId);
        }
        return found.getFirst();
    }

    public List<PlanAccommodation> listAccommodationsForPlan(
            DataSource ds, long actorUserId, long studentId, long planId) {
        Objects.requireNonNull(ds, "ds");
        SpedAccessDecision decision =
                accessService.requirePlanTier(ds, actorUserId, studentId, planId, SpedAccessTier.ACCOMMODATIONS_ONLY);
        JdbcClient jdbc = JdbcClient.create(ds);
        if (decision.tier() == SpedAccessTier.ACCOMMODATIONS_ONLY) {
            return loadAccommodationsForPlanFiltered(jdbc, planId, decision.hostOnlyAccommodations());
        }
        String planType = jdbc.sql("SELECT plan_type FROM dbo.support_plans WHERE id = ? AND student_id = ?")
                .params(planId, studentId)
                .query(String.class)
                .optional()
                .orElseThrow(() -> new SpedNotFoundException("Support plan not found"));
        return loadAccommodationsForPlan(jdbc, planId, planType);
    }

    public List<PlanGoal> listGoalsForPlan(DataSource ds, long actorUserId, long studentId, long planId) {
        Objects.requireNonNull(ds, "ds");
        accessService.requirePlanTier(ds, actorUserId, studentId, planId, SpedAccessTier.FULL_PLAN);
        return loadGoalsForPlan(JdbcClient.create(ds), planId);
    }

    public List<PlanServiceLog> listServiceLogsForPlan(
            DataSource ds, long actorUserId, long studentId, long planId) {
        Objects.requireNonNull(ds, "ds");
        accessService.requirePlanTier(ds, actorUserId, studentId, planId, SpedAccessTier.FULL_PLAN);
        return loadServiceLogsForPlan(JdbcClient.create(ds), planId);
    }

    /** Lists annual goals with full Phase 1 metadata for a plan (Tier 2+). */
    public List<DetailedPlanGoal> listDetailedGoalsForPlan(
            DataSource ds, long actorUserId, long studentId, long planId) {
        Objects.requireNonNull(ds, "ds");
        accessService.requirePlanTier(ds, actorUserId, studentId, planId, SpedAccessTier.FULL_PLAN);
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, support_plan_id, goal_number, domain, goal_text, baseline,
                               target_criteria, progress_status, target_date, standard_code,
                               evaluation_method, progress_reporting_schedule, responsible_role,
                               sort_order, active
                        FROM dbo.plan_goals
                        WHERE support_plan_id = ?
                        ORDER BY active DESC, sort_order ASC,
                                 CASE WHEN goal_number IS NULL THEN 1 ELSE 0 END, goal_number ASC, id ASC
                        """)
                .param(planId)
                .query((rs, n) -> {
                    int gn = rs.getInt("goal_number");
                    Integer goalNumber = rs.wasNull() ? null : gn;
                    return new DetailedPlanGoal(
                            rs.getLong("id"),
                            rs.getLong("support_plan_id"),
                            goalNumber,
                            rs.getString("domain"),
                            rs.getString("goal_text"),
                            rs.getString("baseline"),
                            rs.getString("target_criteria"),
                            rs.getString("progress_status"),
                            localDate(rs.getDate("target_date")),
                            rs.getString("standard_code"),
                            rs.getString("evaluation_method"),
                            rs.getString("progress_reporting_schedule"),
                            rs.getString("responsible_role"),
                            rs.getInt("sort_order"),
                            rs.getBoolean("active"));
                })
                .list();
    }

    /** Lists accommodations with full state-assessment scope and modification metadata (Tier 2+). */
    public List<DetailedPlanAccommodation> listDetailedAccommodationsForPlan(
            DataSource ds, long actorUserId, long studentId, long planId) {
        Objects.requireNonNull(ds, "ds");
        accessService.requirePlanTier(ds, actorUserId, studentId, planId, SpedAccessTier.FULL_PLAN);
        JdbcClient jdbc = JdbcClient.create(ds);
        String planType = jdbc.sql("SELECT plan_type FROM dbo.support_plans WHERE id = ? AND student_id = ?")
                .params(planId, studentId)
                .query(String.class)
                .optional()
                .orElseThrow(() -> new SpedNotFoundException("Support plan " + planId + " not found"));
        return jdbc.sql("""
                        SELECT id, support_plan_id, category, description, applies_to_host_schools,
                               active, sort_order, accommodation_scope, state_assessment_program,
                               state_accommodation_code, is_modification, frequency_or_condition
                        FROM dbo.plan_accommodations
                        WHERE support_plan_id = ?
                        ORDER BY active DESC, sort_order ASC, id ASC
                        """)
                .param(planId)
                .query((rs, n) -> new DetailedPlanAccommodation(
                        rs.getLong("id"),
                        rs.getLong("support_plan_id"),
                        planType,
                        rs.getString("category"),
                        rs.getString("description"),
                        rs.getBoolean("applies_to_host_schools"),
                        rs.getBoolean("active"),
                        rs.getInt("sort_order"),
                        rs.getString("accommodation_scope"),
                        rs.getString("state_assessment_program"),
                        rs.getString("state_accommodation_code"),
                        rs.getBoolean("is_modification"),
                        rs.getString("frequency_or_condition")))
                .list();
    }

    /** Lists active short-term objectives / benchmarks for all active goals on a plan, grouped by goal ID (Tier 2+). */
    public Map<Long, List<PlanGoalBenchmark>> listBenchmarksForPlan(
            DataSource ds, long actorUserId, long studentId, long supportPlanId) {
        Objects.requireNonNull(ds, "ds");
        accessService.requirePlanTier(ds, actorUserId, studentId, supportPlanId, SpedAccessTier.FULL_PLAN);
        List<PlanGoalBenchmark> rows = JdbcClient.create(ds)
                .sql("""
                        SELECT b.id, b.plan_goal_id, b.sequence_number, b.benchmark_text,
                               b.target_criteria, b.target_date, b.status, b.active, b.created_at, b.updated_at
                        FROM dbo.plan_goal_benchmarks b
                        JOIN dbo.plan_goals g ON g.id = b.plan_goal_id
                        WHERE g.support_plan_id = ?
                          AND g.active = 1
                          AND b.active = 1
                        ORDER BY b.plan_goal_id ASC, b.sequence_number ASC, b.id ASC
                        """)
                .param(supportPlanId)
                .query((rs, n) -> mapBenchmark(rs))
                .list();
        Map<Long, List<PlanGoalBenchmark>> grouped = new LinkedHashMap<>();
        for (PlanGoalBenchmark row : rows) {
            grouped.computeIfAbsent(row.planGoalId(), k -> new ArrayList<>()).add(row);
        }
        Map<Long, List<PlanGoalBenchmark>> immutable = new LinkedHashMap<>();
        for (Map.Entry<Long, List<PlanGoalBenchmark>> entry : grouped.entrySet()) {
            immutable.put(entry.getKey(), List.copyOf(entry.getValue()));
        }
        return Collections.unmodifiableMap(immutable);
    }

    public List<PlanTeamMember> listTeamMembersForPlan(
            DataSource ds, long actorUserId, long studentId, long planId) {
        Objects.requireNonNull(ds, "ds");
        accessService.requirePlanTier(ds, actorUserId, studentId, planId, SpedAccessTier.FULL_PLAN);
        return loadTeamMembersForPlan(JdbcClient.create(ds), planId);
    }

    public List<PlanAccessGrant> listAccessGrantsForPlan(
            DataSource ds, long actorUserId, long studentId, long planId) {
        Objects.requireNonNull(ds, "ds");
        accessService.requirePlanTier(ds, actorUserId, studentId, planId, SpedAccessTier.FULL_PLAN);
        return loadAccessGrantsForPlan(JdbcClient.create(ds), planId);
    }

    // ---- Audited writes (ActorContextConnection) -----------------------------------------------------

    public long createPlan(DataSource ds, long actorUserId, CreateSupportPlanCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        String planType = normalizeEnum(cmd.planType(), VALID_PLAN_TYPES, "plan_type");
        String status = cmd.status() == null || cmd.status().isBlank()
                ? "draft"
                : normalizeEnum(cmd.status(), VALID_PLAN_STATUSES, "status");

        JdbcClient jdbc = JdbcClient.create(ds);
        long schoolId = cmd.schoolId() != null && cmd.schoolId() > 0
                ? cmd.schoolId()
                : resolveStudentHomeSchool(jdbc, cmd.studentId());

        if (!accessService.canCreatePlan(ds, actorUserId, cmd.studentId(), schoolId, planType)) {
            throw new SpedAccessDeniedException(
                    "User " + actorUserId + " may not create a " + planType + " plan for student " + cmd.studentId());
        }

        String summaryJson = validateOptionalJson(cmd.summaryJson());
        String disabilityCode = cleanMax(cmd.primaryDisabilityCode(), 20);
        String lreCode = cleanMax(cmd.lreCode(), 20);
        boolean explicitCaseManager = cmd.caseManagerUserId() != null && cmd.caseManagerUserId() > 0;
        Long caseManagerId = explicitCaseManager ? cmd.caseManagerUserId() : actorUserId;
        if (explicitCaseManager) {
            requireActiveStaffAtSchool(jdbc, caseManagerId, schoolId);
        }
        validateReviewAndReevalBounds(cmd.effectiveOn(), cmd.annualReviewDueOn(), cmd.reevalDueOn());

        String lockKey = "sped:plan:student:" + cmd.studentId() + ":" + planType;
        return inAuditedLockedTransaction(ds, actorUserId, lockKey, PLAN_LOCK_SECONDS, conn -> {
            if ("active".equals(status)) {
                requireNoOtherActivePlan(conn, cmd.studentId(), planType, null);
            }
            LocalDate fapeNoticeDueOn = null;
            LocalDate parentConsentDueOn = null;
            LocalDate implementationDueOn = null;
            if ("iep".equals(planType) && cmd.effectiveOn() != null) {
                CalendarDates cal = loadCalendarDatesOnConn(conn, schoolId, null);
                fapeNoticeDueOn = MichiganSpecialProgramsPack.INSTANCE.fapeOfferNoticeDueDate(
                        cmd.effectiveOn(), cal.instructional(), cal.nonSchool());
                parentConsentDueOn = MichiganSpecialProgramsPack.INSTANCE.parentInitialConsentDueDate(
                        fapeNoticeDueOn, cal.instructional(), cal.nonSchool());
                implementationDueOn = MichiganSpecialProgramsPack.INSTANCE.iepImplementationDueDate(
                        parentConsentDueOn, cal.instructional(), cal.nonSchool());
            }
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.support_plans (
                        student_id, school_id, plan_type, status, effective_on,
                        annual_review_due_on, reeval_due_on, case_manager_user_id,
                        primary_disability_code, lre_code, summary_json, created_by_user_id,
                        fape_notice_due_on, parent_consent_due_on, implementation_due_on
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, cmd.studentId());
                ps.setLong(2, schoolId);
                ps.setString(3, planType);
                ps.setString(4, status);
                setNullableDate(ps, 5, cmd.effectiveOn());
                setNullableDate(ps, 6, cmd.annualReviewDueOn());
                setNullableDate(ps, 7, cmd.reevalDueOn());
                setNullableLong(ps, 8, caseManagerId);
                setNullableString(ps, 9, disabilityCode);
                setNullableString(ps, 10, lreCode);
                setNullableString(ps, 11, summaryJson);
                ps.setLong(12, actorUserId);
                setNullableDate(ps, 13, fapeNoticeDueOn);
                setNullableDate(ps, 14, parentConsentDueOn);
                setNullableDate(ps, 15, implementationDueOn);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new IllegalStateException("Insert into support_plans returned no key");
                    }
                    return keys.getLong(1);
                }
            }
        });
    }

    /**
     * A student holds at most one ACTIVE plan of each type. Checked under {@code UPDLOCK, HOLDLOCK} inside the
     * caller's transaction so two concurrent creates cannot both pass.
     */
    private static void requireNoOtherActivePlan(
            java.sql.Connection conn, long studentId, String planType, Long exceptPlanId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COUNT(*)
                FROM dbo.support_plans WITH (UPDLOCK, HOLDLOCK)
                WHERE student_id = ? AND plan_type = ? AND status = N'active' AND id <> ?
                """)) {
            ps.setLong(1, studentId);
            ps.setString(2, planType);
            ps.setLong(3, exceptPlanId == null ? 0L : exceptPlanId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next() && rs.getInt(1) > 0) {
                    throw new SpedValidationException(
                            "Student already has an active " + planType + " plan; exit or expire it first");
                }
            }
        }
    }

    /** The case manager must be an active user holding an active role assignment covering {@code schoolId}. */
    private static void requireActiveStaffAtSchool(JdbcClient jdbc, long userId, long schoolId) {
        Integer count = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.users u
                        WHERE u.id = ?
                          AND u.status = N'active'
                          AND EXISTS (
                              SELECT 1
                              FROM dbo.user_role_assignments ura
                              WHERE ura.user_id = u.id
                                AND ura.active = 1
                                AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                                AND (ura.school_id IS NULL OR ura.school_id = ?)
                          )
                        """)
                .params(userId, schoolId)
                .query(Integer.class)
                .single();
        if (count == null || count == 0) {
            throw new SpedValidationException("Case manager must be an active staff member with a role at this school");
        }
    }

    public void updatePlanStatus(
            DataSource ds, long actorUserId, long studentId, long planId, String newStatus) {
        Objects.requireNonNull(ds, "ds");
        String status = normalizeEnum(newStatus, VALID_PLAN_STATUSES, "status");
        SupportPlan plan = requireManageablePlan(ds, actorUserId, studentId, planId);
        String lockKey = "sped:plan:student:" + studentId + ":" + plan.planType();
        inAuditedLockedTransaction(ds, actorUserId, lockKey, PLAN_LOCK_SECONDS, conn -> {
            LocalDate computedFapeDue = null;
            LocalDate computedConsentDue = null;
            LocalDate computedImplDue = null;
            if ("active".equals(status)) {
                requireNoOtherActivePlan(conn, studentId, plan.planType(), plan.id());

                LocalDate effectiveOn = null;
                LocalDate annualReviewDueOn = null;
                LocalDate reevalDueOn = null;
                Long supersedesPlanId = null;
                Long schoolYearId = null;
                String parentConsentStatus = "not_requested";
                LocalDate meetingHeldOn = null;
                LocalDate initialIepDate = null;
                LocalDate existingFapeDue = null;
                LocalDate existingFapeDelivered = null;
                LocalDate existingConsentDue = null;
                LocalDate existingImplDue = null;
                try (PreparedStatement meta = conn.prepareStatement("""
                        SELECT effective_on, annual_review_due_on, reeval_due_on,
                               supersedes_plan_id, school_year_id, parent_consent_status,
                               meeting_held_on, initial_iep_date,
                               fape_notice_due_on, fape_notice_delivered_on,
                               parent_consent_due_on, implementation_due_on
                        FROM dbo.support_plans WITH (UPDLOCK, HOLDLOCK)
                        WHERE id = ? AND student_id = ?
                        """)) {
                    meta.setLong(1, plan.id());
                    meta.setLong(2, studentId);
                    try (ResultSet rs = meta.executeQuery()) {
                        if (!rs.next()) {
                            throw new SpedNotFoundException("Support plan " + plan.id() + " not found");
                        }
                        effectiveOn = localDate(rs.getDate("effective_on"));
                        annualReviewDueOn = localDate(rs.getDate("annual_review_due_on"));
                        reevalDueOn = localDate(rs.getDate("reeval_due_on"));
                        supersedesPlanId = nullableLong(rs, "supersedes_plan_id");
                        schoolYearId = nullableLong(rs, "school_year_id");
                        parentConsentStatus = rs.getString("parent_consent_status");
                        meetingHeldOn = localDate(rs.getDate("meeting_held_on"));
                        initialIepDate = localDate(rs.getDate("initial_iep_date"));
                        existingFapeDue = localDate(rs.getDate("fape_notice_due_on"));
                        existingFapeDelivered = localDate(rs.getDate("fape_notice_delivered_on"));
                        existingConsentDue = localDate(rs.getDate("parent_consent_due_on"));
                        existingImplDue = localDate(rs.getDate("implementation_due_on"));
                    }
                }

                validateReviewAndReevalBounds(effectiveOn, annualReviewDueOn, reevalDueOn);

                if ("iep".equals(plan.planType())) {
                    boolean isInitialIep = supersedesPlanId == null && !hasPriorNonDraftIep(conn, studentId, plan.id());
                    if (isInitialIep) {
                        requireInitialIepParentalConsent(conn, studentId, plan.id(), parentConsentStatus);
                    }
                    LocalDate anchorDate = meetingHeldOn != null
                            ? meetingHeldOn
                            : (initialIepDate != null ? initialIepDate : (effectiveOn != null ? effectiveOn : LocalDate.now()));
                    CalendarDates cal = loadCalendarDatesOnConn(conn, plan.schoolId(), schoolYearId);
                    computedFapeDue = existingFapeDue != null
                            ? existingFapeDue
                            : MichiganSpecialProgramsPack.INSTANCE.fapeOfferNoticeDueDate(
                                    anchorDate, cal.instructional(), cal.nonSchool());
                    LocalDate consentAnchor = existingFapeDelivered != null ? existingFapeDelivered : computedFapeDue;
                    computedConsentDue = existingConsentDue != null
                            ? existingConsentDue
                            : MichiganSpecialProgramsPack.INSTANCE.parentInitialConsentDueDate(
                                    consentAnchor, cal.instructional(), cal.nonSchool());
                    computedImplDue = existingImplDue != null
                            ? existingImplDue
                            : MichiganSpecialProgramsPack.INSTANCE.iepImplementationDueDate(
                                    computedConsentDue, cal.instructional(), cal.nonSchool());
                }
            }

            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.support_plans
                    SET status = ?,
                        fape_notice_due_on = COALESCE(?, fape_notice_due_on),
                        parent_consent_due_on = COALESCE(?, parent_consent_due_on),
                        implementation_due_on = COALESCE(?, implementation_due_on),
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ? AND student_id = ?
                    """)) {
                ps.setString(1, status);
                setNullableDate(ps, 2, computedFapeDue);
                setNullableDate(ps, 3, computedConsentDue);
                setNullableDate(ps, 4, computedImplDue);
                ps.setLong(5, plan.id());
                ps.setLong(6, studentId);
                ps.executeUpdate();
            }
            return null;
        });
    }

    /** Loads Michigan MARSE 7/10/15-school-day FAPE clocks and Section 504 major life activities (Tier 2+). */
    public MarseFapeClocks getMarseFapeClocks(DataSource ds, long actorUserId, long studentId, long planId) {
        Objects.requireNonNull(ds, "ds");
        accessService.requirePlanTier(ds, actorUserId, studentId, planId, SpedAccessTier.FULL_PLAN);
        return JdbcClient.create(ds)
                .sql("""
                        SELECT fape_notice_due_on, fape_notice_delivered_on, fape_notice_delivery_method,
                               parent_consent_due_on, implementation_due_on, implementation_started_on,
                               major_life_activities_json
                        FROM dbo.support_plans
                        WHERE id = ? AND student_id = ?
                        """)
                .params(planId, studentId)
                .query((rs, n) -> new MarseFapeClocks(
                        localDate(rs.getDate("fape_notice_due_on")),
                        localDate(rs.getDate("fape_notice_delivered_on")),
                        rs.getString("fape_notice_delivery_method"),
                        localDate(rs.getDate("parent_consent_due_on")),
                        localDate(rs.getDate("implementation_due_on")),
                        localDate(rs.getDate("implementation_started_on")),
                        parseStringList(rs.getString("major_life_activities_json"))))
                .optional()
                .orElseThrow(() -> new SpedNotFoundException("Support plan " + planId + " not found for student " + studentId));
    }

    /**
     * Records MARSE R 340.1721b FAPE offer notice delivery and recomputes the 10-school-day parent consent
     * deadline and 15-school-day implementation deadline.
     */
    public MarseFapeClocks recordFapeNoticeDelivery(
            DataSource ds,
            long actorUserId,
            long studentId,
            long planId,
            LocalDate deliveredOn,
            String deliveryMethod) {
        Objects.requireNonNull(ds, "ds");
        if (deliveredOn == null) {
            throw new SpedValidationException("fape_notice_delivered_on is required");
        }
        String method = requireTrimmed(deliveryMethod, "fape_notice_delivery_method", 40);
        SupportPlan plan = requireManageablePlan(ds, actorUserId, studentId, planId);
        String lockKey = "sped:plan:student:" + studentId + ":" + plan.planType();
        inAuditedLockedTransaction(ds, actorUserId, lockKey, PLAN_LOCK_SECONDS, conn -> {
            CalendarDates cal = loadCalendarDatesOnConn(conn, plan.schoolId(), null);
            LocalDate consentDueOn = MichiganSpecialProgramsPack.INSTANCE.parentInitialConsentDueDate(
                    deliveredOn, cal.instructional(), cal.nonSchool());
            LocalDate implDueOn = MichiganSpecialProgramsPack.INSTANCE.iepImplementationDueDate(
                    consentDueOn, cal.instructional(), cal.nonSchool());
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.support_plans
                    SET fape_notice_delivered_on = ?,
                        fape_notice_delivery_method = ?,
                        parent_consent_due_on = ?,
                        implementation_due_on = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ? AND student_id = ?
                    """)) {
                ps.setDate(1, Date.valueOf(deliveredOn));
                ps.setString(2, method);
                ps.setDate(3, Date.valueOf(consentDueOn));
                ps.setDate(4, Date.valueOf(implDueOn));
                ps.setLong(5, planId);
                ps.setLong(6, studentId);
                ps.executeUpdate();
            }
            return null;
        });
        return getMarseFapeClocks(ds, actorUserId, studentId, planId);
    }

    /** Records when IEP implementation officially started (MARSE R 340.1721b 15-school-day clock). */
    public MarseFapeClocks recordImplementationStarted(
            DataSource ds, long actorUserId, long studentId, long planId, LocalDate startedOn) {
        Objects.requireNonNull(ds, "ds");
        if (startedOn == null) {
            throw new SpedValidationException("implementation_started_on is required");
        }
        SupportPlan plan = requireManageablePlan(ds, actorUserId, studentId, planId);
        String lockKey = "sped:plan:student:" + studentId + ":" + plan.planType();
        inAuditedLockedTransaction(ds, actorUserId, lockKey, PLAN_LOCK_SECONDS, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.support_plans
                    SET implementation_started_on = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ? AND student_id = ?
                    """)) {
                ps.setDate(1, Date.valueOf(startedOn));
                ps.setLong(2, planId);
                ps.setLong(3, studentId);
                ps.executeUpdate();
            }
            return null;
        });
        return getMarseFapeClocks(ds, actorUserId, studentId, planId);
    }

    /** Updates Section 504 substantially limited major life activities (34 CFR 104.3(j)). */
    public List<String> updateMajorLifeActivities(
            DataSource ds, long actorUserId, long studentId, long planId, List<String> majorLifeActivities) {
        Objects.requireNonNull(ds, "ds");
        SupportPlan plan = requireManageablePlan(ds, actorUserId, studentId, planId);
        List<String> clean = new ArrayList<>();
        if (majorLifeActivities != null) {
            for (String item : majorLifeActivities) {
                if (item != null && !item.isBlank()) {
                    clean.add(item.trim());
                }
            }
        }
        String json = JSON.writeValueAsString(clean);
        String lockKey = "sped:plan:student:" + studentId + ":" + plan.planType();
        inAuditedLockedTransaction(ds, actorUserId, lockKey, PLAN_LOCK_SECONDS, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.support_plans
                    SET major_life_activities_json = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ? AND student_id = ?
                    """)) {
                ps.setString(1, json);
                ps.setLong(2, planId);
                ps.setLong(3, studentId);
                ps.executeUpdate();
            }
            return null;
        });
        return List.copyOf(clean);
    }

    private static void validateReviewAndReevalBounds(
            LocalDate effectiveOn, LocalDate annualReviewDueOn, LocalDate reevalDueOn) {
        LocalDate anchor = effectiveOn != null ? effectiveOn : LocalDate.now();
        if (annualReviewDueOn != null && annualReviewDueOn.isAfter(anchor.plusYears(1))) {
            throw new SpedValidationException(
                    "annual_review_due_on (" + annualReviewDueOn
                            + ") cannot exceed 1 year from effective_on (" + anchor + ") under 34 CFR 300.324(b)");
        }
        if (reevalDueOn != null && reevalDueOn.isAfter(anchor.plusYears(3))) {
            throw new SpedValidationException(
                    "reeval_due_on (" + reevalDueOn
                            + ") cannot exceed 3 years from effective_on (" + anchor + ") under 34 CFR 300.303");
        }
    }

    private static boolean hasPriorNonDraftIep(java.sql.Connection conn, long studentId, long planId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COUNT(*)
                FROM dbo.support_plans
                WHERE student_id = ?
                  AND plan_type = N'iep'
                  AND id <> ?
                  AND status IN (N'active', N'expired', N'exited', N'transferred_in')
                """)) {
            ps.setLong(1, studentId);
            ps.setLong(2, planId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) > 0;
            }
        }
    }

    private static void requireInitialIepParentalConsent(
            java.sql.Connection conn, long studentId, long planId, String parentConsentStatus) throws SQLException {
        String latestSignatureDecision = null;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) decision
                FROM dbo.sped_consent_signatures
                WHERE student_id = ?
                  AND consent_purpose = N'initial_iep_services'
                  AND (support_plan_id = ? OR support_plan_id IS NULL)
                ORDER BY signed_at DESC, id DESC
                """)) {
            ps.setLong(1, studentId);
            ps.setLong(2, planId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    latestSignatureDecision = rs.getString("decision");
                }
            }
        }
        if (latestSignatureDecision != null) {
            if (!"consented".equalsIgnoreCase(latestSignatureDecision)) {
                throw new SpedValidationException(
                        "Initial IEP activation blocked (34 CFR 300.300(b)(1); MARSE R 340.1721b): "
                                + "latest initial_iep_services consent signature is '" + latestSignatureDecision + "'");
            }
            return;
        }
        if (!"consented".equalsIgnoreCase(parentConsentStatus)) {
            throw new SpedValidationException(
                    "Initial IEP activation blocked (34 CFR 300.300(b)(1); MARSE R 340.1721b): "
                            + "unrevoked initial_iep_services consent signature or parent_consent_status = 'consented' is required "
                            + "(current parent_consent_status='" + parentConsentStatus + "')");
        }
    }

    private record CalendarDates(Set<LocalDate> instructional, Set<LocalDate> nonSchool) {}

    private static CalendarDates loadCalendarDatesOnConn(java.sql.Connection conn, long schoolId, Long schoolYearId)
            throws SQLException {
        long effectiveYearId = schoolYearId != null && schoolYearId > 0
                ? schoolYearId
                : resolveSchoolYearIdOnConnection(conn);
        if (effectiveYearId <= 0) {
            return new CalendarDates(Set.of(), Set.of());
        }
        Set<LocalDate> instructional = new LinkedHashSet<>();
        Set<LocalDate> nonSchool = new LinkedHashSet<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT calendar_date, day_type
                FROM dbo.calendar_days
                WHERE school_year_id = ?
                  AND (school_id = ? OR school_id IS NULL)
                ORDER BY CASE WHEN school_id = ? THEN 0 ELSE 1 END, calendar_date ASC
                """)) {
            ps.setLong(1, effectiveYearId);
            ps.setLong(2, schoolId);
            ps.setLong(3, schoolId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    LocalDate day = localDate(rs.getDate("calendar_date"));
                    if (day == null || instructional.contains(day) || nonSchool.contains(day)) {
                        continue;
                    }
                    String dayType = rs.getString("day_type");
                    if ("instructional".equalsIgnoreCase(dayType)
                            || "half_day".equalsIgnoreCase(dayType)
                            || "count_day".equalsIgnoreCase(dayType)
                            || "delayed_start".equalsIgnoreCase(dayType)
                            || "early_release_weather".equalsIgnoreCase(dayType)) {
                        instructional.add(day);
                    } else {
                        nonSchool.add(day);
                    }
                }
            }
        }
        return new CalendarDates(Set.copyOf(instructional), Set.copyOf(nonSchool));
    }

    // ---- Phase 1 Structured IEP / 504 Sections, Benchmarks, Transition & Transportation Bridge -------

    /** Loads Phase 1 structured IEP/504 section fields for one plan (Tier 2+). */
    public SupportPlanSections getPlanSections(DataSource ds, long actorUserId, long studentId, long planId) {
        Objects.requireNonNull(ds, "ds");
        accessService.requirePlanTier(ds, actorUserId, studentId, planId, SpedAccessTier.FULL_PLAN);
        return loadPlanSections(JdbcClient.create(ds), studentId, planId)
                .orElseThrow(() -> new SpedNotFoundException("Support plan " + planId + " not found for student " + studentId));
    }

    /**
     * Updates structured Phase 1 IEP/504 sections (PLAAFP, Special Factors JSON, Supplementary Aids JSON,
     * LRE %, ESY, state assessment pathway, secondary disability codes, and specialized transportation) under
     * {@link AppLockService}.
     *
     * <p>When {@code specialized_transportation_required} toggles, atomically enqueues a
     * {@code dbo.transport_change_requests} row with {@code request_type = N'iep_transport_changed'} and
     * {@code source = N'sis_event'} so Transportation &amp; SE-4094 reconciliation stays synchronized.
     */
    public SupportPlanSections updatePlanSections(
            DataSource ds, long actorUserId, long studentId, long planId, UpdatePlanSectionsCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        SupportPlan plan = requireManageablePlan(ds, actorUserId, studentId, planId);

        if (cmd.lreGenEdPct() != null
                && (cmd.lreGenEdPct().compareTo(BigDecimal.ZERO) < 0
                        || cmd.lreGenEdPct().compareTo(new BigDecimal("100.00")) > 0)) {
            throw new SpedValidationException("lre_gen_ed_pct must be between 0.00 and 100.00");
        }
        String assessmentPathway = cmd.stateAssessmentPathway() == null || cmd.stateAssessmentPathway().isBlank()
                ? null
                : normalizeEnum(cmd.stateAssessmentPathway(), VALID_STATE_ASSESSMENT_PATHWAYS, "state_assessment_pathway");
        String consentStatus = cmd.parentConsentStatus() == null || cmd.parentConsentStatus().isBlank()
                ? null
                : normalizeEnum(cmd.parentConsentStatus(), VALID_PARENT_CONSENT_STATUSES, "parent_consent_status");
        String specialFactorsJson = cmd.specialFactorsJson() == null || cmd.specialFactorsJson().isBlank()
                ? null
                : validateRequiredJson(cmd.specialFactorsJson(), "special_factors_json");
        String suppAidsJson = cmd.supplementaryAidsJson() == null || cmd.supplementaryAidsJson().isBlank()
                ? null
                : validateRequiredJson(cmd.supplementaryAidsJson(), "supplementary_aids_json");
        String secDisJson = cmd.secondaryDisabilityCodes() == null
                ? null
                : serializeStringList(cmd.secondaryDisabilityCodes());
        String primaryDis = cleanMax(cmd.primaryDisabilityCode(), 20);
        String lreCode = cleanMax(cmd.lreCode(), 20);
        String esyRationale = cleanMax(cmd.esyRationale(), 1000);
        String plaafpParentInput = cleanMax(cmd.plaafpParentInput(), 2000);
        String plaafpStrengths = cleanMax(cmd.plaafpStudentStrengths(), 2000);
        String programServiceCode = cleanMax(cmd.primaryProgramServiceCode(), 20);
        String exitReasonCode = cleanMax(cmd.exitReasonCode(), 20);

        String lockKey = "sped:plan:student:" + studentId + ":" + plan.planType();
        inAuditedLockedTransaction(ds, actorUserId, lockKey, PLAN_LOCK_SECONDS, conn -> {
            boolean previousTransport = false;
            Long existingSchoolYearId = null;
            String existingSecDis = "[]";
            String existingSpecialFactors = "{}";
            String existingSuppAids = "[]";
            boolean existingEsy = false;
            boolean existingTransition = false;
            String existingConsentStatus = "not_requested";
            try (PreparedStatement read = conn.prepareStatement("""
                    SELECT school_year_id,
                           specialized_transportation_required,
                           secondary_disability_codes_json,
                           special_factors_json,
                           supplementary_aids_json,
                           esy_required,
                           transition_required,
                           parent_consent_status
                    FROM dbo.support_plans WITH (UPDLOCK, HOLDLOCK)
                    WHERE id = ? AND student_id = ?
                    """)) {
                read.setLong(1, planId);
                read.setLong(2, studentId);
                try (ResultSet rs = read.executeQuery()) {
                    if (!rs.next()) {
                        throw new SpedNotFoundException("Support plan " + planId + " not found");
                    }
                    long syRaw = rs.getLong("school_year_id");
                    existingSchoolYearId = rs.wasNull() ? null : syRaw;
                    previousTransport = rs.getBoolean("specialized_transportation_required");
                    existingSecDis = rs.getString("secondary_disability_codes_json");
                    existingSpecialFactors = rs.getString("special_factors_json");
                    existingSuppAids = rs.getString("supplementary_aids_json");
                    existingEsy = rs.getBoolean("esy_required");
                    existingTransition = rs.getBoolean("transition_required");
                    existingConsentStatus = rs.getString("parent_consent_status");
                }
            }

            Long effectiveSchoolYearId = cmd.schoolYearId() != null ? cmd.schoolYearId() : existingSchoolYearId;
            boolean nextTransport = cmd.specializedTransportationRequired() != null
                    ? cmd.specializedTransportationRequired()
                    : previousTransport;
            boolean nextEsy = cmd.esyRequired() != null ? cmd.esyRequired() : existingEsy;
            boolean nextTransition = cmd.transitionRequired() != null ? cmd.transitionRequired() : existingTransition;
            String nextSecDis = secDisJson != null ? secDisJson : existingSecDis;
            String nextSpecialFactors = specialFactorsJson != null ? specialFactorsJson : existingSpecialFactors;
            String nextSuppAids = suppAidsJson != null ? suppAidsJson : existingSuppAids;
            String nextConsentStatus = consentStatus != null ? consentStatus : existingConsentStatus;

            LocalDate computedFapeDue = null;
            LocalDate computedConsentDue = null;
            LocalDate computedImplDue = null;
            if ("iep".equals(plan.planType())) {
                LocalDate clockAnchor = cmd.meetingHeldOn() != null
                        ? cmd.meetingHeldOn()
                        : (cmd.initialIepDate() != null ? cmd.initialIepDate() : plan.effectiveOn());
                if (clockAnchor != null) {
                    CalendarDates cal = loadCalendarDatesOnConn(conn, plan.schoolId(), effectiveSchoolYearId);
                    computedFapeDue = MichiganSpecialProgramsPack.INSTANCE.fapeOfferNoticeDueDate(
                            clockAnchor, cal.instructional(), cal.nonSchool());
                    computedConsentDue = MichiganSpecialProgramsPack.INSTANCE.parentInitialConsentDueDate(
                            computedFapeDue, cal.instructional(), cal.nonSchool());
                    LocalDate implAnchor = "consented".equalsIgnoreCase(nextConsentStatus)
                            ? LocalDate.now()
                            : computedConsentDue;
                    computedImplDue = MichiganSpecialProgramsPack.INSTANCE.iepImplementationDueDate(
                            implAnchor, cal.instructional(), cal.nonSchool());
                }
            }

            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.support_plans
                    SET school_year_id = ?,
                        program_referral_id = COALESCE(?, program_referral_id),
                        eligibility_evaluation_id = COALESCE(?, eligibility_evaluation_id),
                        supersedes_plan_id = COALESCE(?, supersedes_plan_id),
                        primary_disability_code = COALESCE(?, primary_disability_code),
                        secondary_disability_codes_json = ?,
                        lre_code = COALESCE(?, lre_code),
                        lre_gen_ed_pct = ?,
                        esy_required = ?,
                        esy_rationale = ?,
                        specialized_transportation_required = ?,
                        plaafp_academic = ?,
                        plaafp_functional = ?,
                        plaafp_parent_input = ?,
                        plaafp_student_strengths = ?,
                        special_factors_json = ?,
                        supplementary_aids_json = ?,
                        state_assessment_pathway = ?,
                        transition_required = ?,
                        transfer_of_rights_notified_on = ?,
                        meeting_held_on = ?,
                        initial_iep_date = ?,
                        primary_program_service_code = ?,
                        exit_reason_code = ?,
                        exited_on = ?,
                        parent_consent_status = ?,
                        fape_notice_due_on = COALESCE(?, fape_notice_due_on),
                        parent_consent_due_on = COALESCE(?, parent_consent_due_on),
                        implementation_due_on = COALESCE(?, implementation_due_on),
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ? AND student_id = ?
                    """)) {
                setNullableLong(ps, 1, effectiveSchoolYearId);
                setNullableLong(ps, 2, cmd.programReferralId());
                setNullableLong(ps, 3, cmd.eligibilityEvaluationId());
                setNullableLong(ps, 4, cmd.supersedesPlanId());
                setNullableString(ps, 5, primaryDis);
                ps.setString(6, nextSecDis);
                setNullableString(ps, 7, lreCode);
                if (cmd.lreGenEdPct() == null) {
                    ps.setNull(8, Types.DECIMAL);
                } else {
                    ps.setBigDecimal(8, cmd.lreGenEdPct());
                }
                ps.setBoolean(9, nextEsy);
                setNullableString(ps, 10, esyRationale);
                ps.setBoolean(11, nextTransport);
                setNullableString(ps, 12, cleanOptionalUnbounded(cmd.plaafpAcademic()));
                setNullableString(ps, 13, cleanOptionalUnbounded(cmd.plaafpFunctional()));
                setNullableString(ps, 14, plaafpParentInput);
                setNullableString(ps, 15, plaafpStrengths);
                ps.setString(16, nextSpecialFactors);
                ps.setString(17, nextSuppAids);
                setNullableString(ps, 18, assessmentPathway);
                ps.setBoolean(19, nextTransition);
                setNullableDate(ps, 20, cmd.transferOfRightsNotifiedOn());
                setNullableDate(ps, 21, cmd.meetingHeldOn());
                setNullableDate(ps, 22, cmd.initialIepDate());
                setNullableString(ps, 23, programServiceCode);
                setNullableString(ps, 24, exitReasonCode);
                setNullableDate(ps, 25, cmd.exitedOn());
                ps.setString(26, nextConsentStatus);
                setNullableDate(ps, 27, computedFapeDue);
                setNullableDate(ps, 28, computedConsentDue);
                setNullableDate(ps, 29, computedImplDue);
                ps.setLong(30, planId);
                ps.setLong(31, studentId);
                ps.executeUpdate();
            }

            // V022 Transportation cross-module bridge: emit iep_transport_changed whenever the bit toggles.
            if (cmd.specializedTransportationRequired() != null && nextTransport != previousTransport) {
                long transportYearId = effectiveSchoolYearId != null
                        ? effectiveSchoolYearId
                        : resolveSchoolYearIdOnConnection(conn);
                if (transportYearId > 0) {
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("supportPlanId", planId);
                    payload.put("planType", plan.planType());
                    payload.put("previousRequired", previousTransport);
                    payload.put("specializedTransportationRequired", nextTransport);
                    String payloadJson = JSON.writeValueAsString(payload);
                    try (PreparedStatement tcr = conn.prepareStatement("""
                            INSERT INTO dbo.transport_change_requests (
                                student_id, school_id, school_year_id, request_type, source,
                                status, payload_json, submitted_by_user_id
                            )
                            VALUES (?, ?, ?, N'iep_transport_changed', N'sis_event', N'pending', ?, ?)
                            """)) {
                        tcr.setLong(1, studentId);
                        tcr.setLong(2, plan.schoolId());
                        tcr.setLong(3, transportYearId);
                        tcr.setString(4, payloadJson);
                        tcr.setLong(5, actorUserId);
                        tcr.executeUpdate();
                    }
                }
            }
            return null;
        });

        return getPlanSections(ds, actorUserId, studentId, planId);
    }

    /** Adds an annual goal with full Phase 1 metadata (goal number, standard code, evaluation method, schedule, role). */
    public long addGoalWithDetails(DataSource ds, long actorUserId, long studentId, AddExtendedGoalCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        SupportPlan plan = requireManageablePlan(ds, actorUserId, studentId, cmd.supportPlanId());
        String domain = requireTrimmed(cmd.domain(), "Goal domain", 80);
        String goalText = requireTrimmed(cmd.goalText(), "Goal text", 2000);
        String baseline = cleanMax(cmd.baseline(), 1000);
        String targetCriteria = cleanMax(cmd.targetCriteria(), 1000);
        String progressStatus = cleanMax(cmd.progressStatus(), 40);
        String standardCode = cleanMax(cmd.standardCode(), 64);
        String evaluationMethod = cleanMax(cmd.evaluationMethod(), 300);
        String schedule = cmd.progressReportingSchedule() == null || cmd.progressReportingSchedule().isBlank()
                ? "each_grading_period"
                : normalizeEnum(cmd.progressReportingSchedule(), VALID_PROGRESS_SCHEDULES, "progress_reporting_schedule");
        String responsibleRole = cleanMax(cmd.responsibleRole(), 100);

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.plan_goals (
                            support_plan_id, goal_number, domain, goal_text, baseline, target_criteria,
                            progress_status, target_date, reporting_standard_id, standard_code,
                            evaluation_method, progress_reporting_schedule, responsible_role, sort_order, active
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1)
                        """, Statement.RETURN_GENERATED_KEYS)) {
                    ps.setLong(1, plan.id());
                    if (cmd.goalNumber() == null) {
                        ps.setNull(2, Types.SMALLINT);
                    } else {
                        ps.setShort(2, cmd.goalNumber());
                    }
                    ps.setString(3, domain);
                    ps.setString(4, goalText);
                    setNullableString(ps, 5, baseline);
                    setNullableString(ps, 6, targetCriteria);
                    setNullableString(ps, 7, progressStatus);
                    setNullableDate(ps, 8, cmd.targetDate());
                    setNullableLong(ps, 9, cmd.reportingStandardId());
                    setNullableString(ps, 10, standardCode);
                    setNullableString(ps, 11, evaluationMethod);
                    ps.setString(12, schedule);
                    setNullableString(ps, 13, responsibleRole);
                    ps.setInt(14, cmd.sortOrder());
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        if (!keys.next()) {
                            throw new IllegalStateException("Insert into plan_goals returned no key");
                        }
                        return keys.getLong(1);
                    }
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to add detailed plan goal", e);
        }
    }

    /** Adds an accommodation with Phase 1 state-assessment scope, program, code, and modification flag. */
    public long addAccommodationWithDetails(
            DataSource ds, long actorUserId, long studentId, AddExtendedAccommodationCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        SupportPlan plan = requireManageablePlan(ds, actorUserId, studentId, cmd.supportPlanId());
        String category = normalizeEnum(cmd.category(), VALID_ACCOMMODATION_CATEGORIES, "category");
        String description = requireTrimmed(cmd.description(), "Accommodation description", 1000);
        String scope = cmd.accommodationScope() == null || cmd.accommodationScope().isBlank()
                ? "classroom"
                : normalizeEnum(cmd.accommodationScope(), VALID_ACCOMMODATION_SCOPES, "accommodation_scope");
        String program = cmd.stateAssessmentProgram() == null || cmd.stateAssessmentProgram().isBlank()
                ? null
                : normalizeEnum(cmd.stateAssessmentProgram(), VALID_STATE_ASSESSMENT_PROGRAMS, "state_assessment_program");
        String stateCode = cleanMax(cmd.stateAccommodationCode(), 40);
        String freq = cleanMax(cmd.frequencyOrCondition(), 300);

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.plan_accommodations (
                            support_plan_id, category, description, applies_to_host_schools, active, sort_order,
                            accommodation_scope, state_assessment_program, state_accommodation_code,
                            is_modification, frequency_or_condition
                        )
                        VALUES (?, ?, ?, ?, 1, ?, ?, ?, ?, ?, ?)
                        """, Statement.RETURN_GENERATED_KEYS)) {
                    ps.setLong(1, plan.id());
                    ps.setString(2, category);
                    ps.setString(3, description);
                    ps.setBoolean(4, cmd.appliesToHostSchools());
                    ps.setInt(5, cmd.sortOrder());
                    ps.setString(6, scope);
                    setNullableString(ps, 7, program);
                    setNullableString(ps, 8, stateCode);
                    ps.setBoolean(9, cmd.modification());
                    setNullableString(ps, 10, freq);
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        if (!keys.next()) {
                            throw new IllegalStateException("Insert into plan_accommodations returned no key");
                        }
                        return keys.getLong(1);
                    }
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to add detailed plan accommodation", e);
        }
    }

    /** Adds a short-term objective / benchmark under an annual goal. */
    public PlanGoalBenchmark addGoalBenchmark(
            DataSource ds,
            long actorUserId,
            long studentId,
            long supportPlanId,
            long planGoalId,
            AddPlanGoalBenchmarkCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        requireManageablePlan(ds, actorUserId, studentId, supportPlanId);
        if (cmd.sequenceNumber() < 1) {
            throw new SpedValidationException("sequence_number must be at least 1");
        }
        String text = requireTrimmed(cmd.benchmarkText(), "Benchmark text", 1000);
        String criteria = cleanMax(cmd.targetCriteria(), 500);
        String status = cmd.status() == null || cmd.status().isBlank()
                ? "in_progress"
                : normalizeEnum(cmd.status(), VALID_BENCHMARK_STATUSES, "status");

        Integer goalMatches = JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.plan_goals WHERE id = ? AND support_plan_id = ?")
                .params(planGoalId, supportPlanId)
                .query(Integer.class)
                .single();
        if (goalMatches == null || goalMatches == 0) {
            throw new SpedNotFoundException("Goal " + planGoalId + " not found on plan " + supportPlanId);
        }

        long id;
        try {
            id = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.plan_goal_benchmarks (
                            plan_goal_id, sequence_number, benchmark_text, target_criteria, target_date, status, active
                        )
                        VALUES (?, ?, ?, ?, ?, ?, 1)
                        """, Statement.RETURN_GENERATED_KEYS)) {
                    ps.setLong(1, planGoalId);
                    ps.setShort(2, (short) cmd.sequenceNumber());
                    ps.setString(3, text);
                    setNullableString(ps, 4, criteria);
                    setNullableDate(ps, 5, cmd.targetDate());
                    ps.setString(6, status);
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        if (!keys.next()) {
                            throw new IllegalStateException("Insert into plan_goal_benchmarks returned no key");
                        }
                        return keys.getLong(1);
                    }
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to add goal benchmark", e);
        }
        return loadBenchmarkById(JdbcClient.create(ds), id)
                .orElseThrow(() -> new SpedNotFoundException("Benchmark " + id + " not found"));
    }

    /** Lists short-term objectives / benchmarks for an annual goal (Tier 2+). */
    public List<PlanGoalBenchmark> listGoalBenchmarks(
            DataSource ds, long actorUserId, long studentId, long supportPlanId, long planGoalId) {
        Objects.requireNonNull(ds, "ds");
        accessService.requirePlanTier(ds, actorUserId, studentId, supportPlanId, SpedAccessTier.FULL_PLAN);
        return JdbcClient.create(ds)
                .sql("""
                        SELECT b.id, b.plan_goal_id, b.sequence_number, b.benchmark_text,
                               b.target_criteria, b.target_date, b.status, b.active, b.created_at, b.updated_at
                        FROM dbo.plan_goal_benchmarks b
                        JOIN dbo.plan_goals g ON g.id = b.plan_goal_id
                        WHERE b.plan_goal_id = ?
                          AND g.support_plan_id = ?
                          AND b.active = 1
                        ORDER BY b.sequence_number ASC, b.id ASC
                        """)
                .params(planGoalId, supportPlanId)
                .query((rs, n) -> mapBenchmark(rs))
                .list();
    }

    /** Loads the Secondary Transition Plan for a support plan (Tier 2+). */
    public Optional<PlanTransitionPlan> getTransitionPlan(
            DataSource ds, long actorUserId, long studentId, long supportPlanId) {
        Objects.requireNonNull(ds, "ds");
        accessService.requirePlanTier(ds, actorUserId, studentId, supportPlanId, SpedAccessTier.FULL_PLAN);
        return loadTransitionPlan(JdbcClient.create(ds), supportPlanId, studentId);
    }

    /** Upserts the Secondary Transition Plan (Age 14/16+ and Age 17/18 Transfer of Rights) for a support plan. */
    public PlanTransitionPlan upsertTransitionPlan(
            DataSource ds, long actorUserId, long studentId, long supportPlanId, UpsertTransitionPlanCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        SupportPlan plan = requireManageablePlan(ds, actorUserId, studentId, supportPlanId);

        String eduGoal = cleanMax(cmd.postsecondaryEducationGoal(), 1000);
        String empGoal = cleanMax(cmd.postsecondaryEmploymentGoal(), 1000);
        String livGoal = cleanMax(cmd.independentLivingGoal(), 1000);
        String assessmentsJson = cmd.transitionAssessmentsJson() == null || cmd.transitionAssessmentsJson().isBlank()
                ? "[]"
                : validateRequiredJson(cmd.transitionAssessmentsJson(), "transition_assessments_json");
        String courseOfStudy = cleanMax(cmd.courseOfStudySummary(), 2000);
        String agenciesJson = cmd.agencyLinkagesJson() == null || cmd.agencyLinkagesJson().isBlank()
                ? "[]"
                : validateRequiredJson(cmd.agencyLinkagesJson(), "agency_linkages_json");

        String lockKey = "sped:plan:student:" + studentId + ":" + plan.planType();
        inAuditedLockedTransaction(ds, actorUserId, lockKey, PLAN_LOCK_SECONDS, conn -> {
            Long existingId = null;
            try (PreparedStatement find = conn.prepareStatement(
                    "SELECT id FROM dbo.plan_transition_plans WHERE support_plan_id = ?")) {
                find.setLong(1, supportPlanId);
                try (ResultSet rs = find.executeQuery()) {
                    if (rs.next()) {
                        existingId = rs.getLong(1);
                    }
                }
            }

            if (existingId == null) {
                try (PreparedStatement ins = conn.prepareStatement("""
                        INSERT INTO dbo.plan_transition_plans (
                            support_plan_id, student_id, postsecondary_education_goal,
                            postsecondary_employment_goal, independent_living_goal,
                            transition_assessments_json, course_of_study_summary, linked_edp_id,
                            agency_linkages_json, agency_invite_consent_obtained,
                            transfer_of_rights_age17_notified, transfer_of_rights_notified_on,
                            rights_transferred_at_18_on, court_guardianship_on_file
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """)) {
                    ins.setLong(1, supportPlanId);
                    ins.setLong(2, studentId);
                    setNullableString(ins, 3, eduGoal);
                    setNullableString(ins, 4, empGoal);
                    setNullableString(ins, 5, livGoal);
                    ins.setString(6, assessmentsJson);
                    setNullableString(ins, 7, courseOfStudy);
                    setNullableLong(ins, 8, cmd.linkedEdpId());
                    ins.setString(9, agenciesJson);
                    ins.setBoolean(10, cmd.agencyInviteConsentObtained());
                    ins.setBoolean(11, cmd.transferOfRightsAge17Notified());
                    setNullableDate(ins, 12, cmd.transferOfRightsNotifiedOn());
                    setNullableDate(ins, 13, cmd.rightsTransferredAt18On());
                    ins.setBoolean(14, cmd.courtGuardianshipOnFile());
                    ins.executeUpdate();
                }
            } else {
                try (PreparedStatement upd = conn.prepareStatement("""
                        UPDATE dbo.plan_transition_plans
                        SET postsecondary_education_goal = ?,
                            postsecondary_employment_goal = ?,
                            independent_living_goal = ?,
                            transition_assessments_json = ?,
                            course_of_study_summary = ?,
                            linked_edp_id = ?,
                            agency_linkages_json = ?,
                            agency_invite_consent_obtained = ?,
                            transfer_of_rights_age17_notified = ?,
                            transfer_of_rights_notified_on = ?,
                            rights_transferred_at_18_on = ?,
                            court_guardianship_on_file = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    setNullableString(upd, 1, eduGoal);
                    setNullableString(upd, 2, empGoal);
                    setNullableString(upd, 3, livGoal);
                    upd.setString(4, assessmentsJson);
                    setNullableString(upd, 5, courseOfStudy);
                    setNullableLong(upd, 6, cmd.linkedEdpId());
                    upd.setString(7, agenciesJson);
                    upd.setBoolean(8, cmd.agencyInviteConsentObtained());
                    upd.setBoolean(9, cmd.transferOfRightsAge17Notified());
                    setNullableDate(upd, 10, cmd.transferOfRightsNotifiedOn());
                    setNullableDate(upd, 11, cmd.rightsTransferredAt18On());
                    upd.setBoolean(12, cmd.courtGuardianshipOnFile());
                    upd.setLong(13, existingId);
                    upd.executeUpdate();
                }
            }

            try (PreparedStatement syncPlan = conn.prepareStatement("""
                    UPDATE dbo.support_plans
                    SET transition_required = 1,
                        transfer_of_rights_notified_on = COALESCE(?, transfer_of_rights_notified_on),
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ? AND student_id = ?
                    """)) {
                setNullableDate(syncPlan, 1, cmd.transferOfRightsNotifiedOn());
                syncPlan.setLong(2, supportPlanId);
                syncPlan.setLong(3, studentId);
                syncPlan.executeUpdate();
            }
            return null;
        });

        return loadTransitionPlan(JdbcClient.create(ds), supportPlanId, studentId)
                .orElseThrow(() -> new SpedNotFoundException("Transition plan not found for plan " + supportPlanId));
    }

    public long addGoal(DataSource ds, long actorUserId, long studentId, AddPlanGoalCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        SupportPlan plan = requireManageablePlan(ds, actorUserId, studentId, cmd.supportPlanId());
        String domain = requireTrimmed(cmd.domain(), "Goal domain", 80);
        String goalText = requireTrimmed(cmd.goalText(), "Goal text", 2000);
        String baseline = cleanMax(cmd.baseline(), 1000);
        String targetCriteria = cleanMax(cmd.targetCriteria(), 1000);
        String progressStatus = cleanMax(cmd.progressStatus(), 40);

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.plan_goals (
                            support_plan_id, domain, goal_text, baseline, target_criteria,
                            progress_status, target_date, active
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, 1)
                        """, Statement.RETURN_GENERATED_KEYS)) {
                    ps.setLong(1, plan.id());
                    ps.setString(2, domain);
                    ps.setString(3, goalText);
                    setNullableString(ps, 4, baseline);
                    setNullableString(ps, 5, targetCriteria);
                    setNullableString(ps, 6, progressStatus);
                    setNullableDate(ps, 7, cmd.targetDate());
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        if (!keys.next()) {
                            throw new IllegalStateException("Insert into plan_goals returned no key");
                        }
                        return keys.getLong(1);
                    }
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to add plan goal", e);
        }
    }

    public long addAccommodation(
            DataSource ds, long actorUserId, long studentId, AddPlanAccommodationCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        SupportPlan plan = requireManageablePlan(ds, actorUserId, studentId, cmd.supportPlanId());
        String category = normalizeEnum(cmd.category(), VALID_ACCOMMODATION_CATEGORIES, "category");
        String description = requireTrimmed(cmd.description(), "Accommodation description", 1000);

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.plan_accommodations (
                            support_plan_id, category, description, applies_to_host_schools, active, sort_order
                        )
                        VALUES (?, ?, ?, ?, 1, ?)
                        """, Statement.RETURN_GENERATED_KEYS)) {
                    ps.setLong(1, plan.id());
                    ps.setString(2, category);
                    ps.setString(3, description);
                    ps.setBoolean(4, cmd.appliesToHostSchools());
                    ps.setInt(5, cmd.sortOrder());
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        if (!keys.next()) {
                            throw new IllegalStateException("Insert into plan_accommodations returned no key");
                        }
                        return keys.getLong(1);
                    }
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to add plan accommodation", e);
        }
    }

    public void setAccommodationHostVisibility(
            DataSource ds,
            long actorUserId,
            long studentId,
            long supportPlanId,
            long accommodationId,
            boolean appliesToHostSchools) {
        Objects.requireNonNull(ds, "ds");
        SupportPlan plan = requireManageablePlan(ds, actorUserId, studentId, supportPlanId);
        try {
            int updated = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.plan_accommodations
                        SET applies_to_host_schools = ?, updated_at = SYSUTCDATETIME()
                        WHERE id = ? AND support_plan_id = ?
                        """)) {
                    ps.setBoolean(1, appliesToHostSchools);
                    ps.setLong(2, accommodationId);
                    ps.setLong(3, plan.id());
                    return ps.executeUpdate();
                }
            });
            if (updated == 0) {
                throw new SpedNotFoundException("Accommodation " + accommodationId + " not found on plan " + plan.id());
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update accommodation host visibility", e);
        }
    }

    public long addServiceLog(
            DataSource ds, long actorUserId, long studentId, AddPlanServiceLogCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        SupportPlan plan = requireManageablePlan(ds, actorUserId, studentId, cmd.supportPlanId());
        String serviceType = requireTrimmed(cmd.serviceType(), "Service type", 100);
        String providerRole = cleanMax(cmd.providerRole(), 100);
        if (cmd.minutesPerPeriod() == null || cmd.minutesPerPeriod().compareTo(BigDecimal.ZERO) < 0) {
            throw new SpedValidationException("Service minutes must be zero or positive");
        }
        String frequencyUnit = normalizeEnum(cmd.frequencyUnit(), VALID_FREQUENCY_UNITS, "frequency_unit");
        String setting = cleanMax(cmd.setting(), 100);

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.plan_service_minutes (
                            support_plan_id, service_type, provider_role, minutes_per_period,
                            frequency_unit, setting, active
                        )
                        VALUES (?, ?, ?, ?, ?, ?, 1)
                        """, Statement.RETURN_GENERATED_KEYS)) {
                    ps.setLong(1, plan.id());
                    ps.setString(2, serviceType);
                    setNullableString(ps, 3, providerRole);
                    ps.setBigDecimal(4, cmd.minutesPerPeriod());
                    ps.setString(5, frequencyUnit);
                    setNullableString(ps, 6, setting);
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        if (!keys.next()) {
                            throw new IllegalStateException("Insert into plan_service_minutes returned no key");
                        }
                        return keys.getLong(1);
                    }
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to add plan service minutes", e);
        }
    }

    // ---- In-Meeting Studio Full CRUD (Plan Metadata, Goals, Benchmarks, Accommodations, Services, Team) ----

    /**
     * Updates support plan core dates and case manager assignment inside {@link ActorContextConnection} and
     * {@link AppLockService}, enforcing statutory annual (1-year) and triennial (3-year) date bounds.
     */
    public SupportPlan updatePlanMetadata(
            DataSource ds, long actorUserId, long studentId, long planId, UpdatePlanMetadataCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        SupportPlan plan = requireManageablePlan(ds, actorUserId, studentId, planId);

        Long caseManagerId = (cmd.caseManagerUserId() != null && cmd.caseManagerUserId() > 0)
                ? cmd.caseManagerUserId()
                : null;
        if (caseManagerId != null) {
            requireActiveStaffAtSchool(JdbcClient.create(ds), caseManagerId, plan.schoolId());
        }
        validateReviewAndReevalBounds(cmd.effectiveOn(), cmd.annualReviewDueOn(), cmd.reevalDueOn());

        String lockKey = "sped:plan:student:" + studentId + ":" + plan.planType();
        inAuditedLockedTransaction(ds, actorUserId, lockKey, PLAN_LOCK_SECONDS, conn -> {
            LocalDate computedFapeDue = null;
            LocalDate computedConsentDue = null;
            LocalDate computedImplDue = null;
            if ("iep".equals(plan.planType())) {
                LocalDate clockAnchor = cmd.meetingHeldOn() != null
                        ? cmd.meetingHeldOn()
                        : (cmd.initialIepOn() != null ? cmd.initialIepOn() : cmd.effectiveOn());
                if (clockAnchor != null) {
                    CalendarDates cal = loadCalendarDatesOnConn(conn, plan.schoolId(), null);
                    computedFapeDue = MichiganSpecialProgramsPack.INSTANCE.fapeOfferNoticeDueDate(
                            clockAnchor, cal.instructional(), cal.nonSchool());
                    computedConsentDue = MichiganSpecialProgramsPack.INSTANCE.parentInitialConsentDueDate(
                            computedFapeDue, cal.instructional(), cal.nonSchool());
                    computedImplDue = MichiganSpecialProgramsPack.INSTANCE.iepImplementationDueDate(
                            computedConsentDue, cal.instructional(), cal.nonSchool());
                }
            }
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.support_plans
                    SET effective_on = ?,
                        annual_review_due_on = ?,
                        reeval_due_on = ?,
                        case_manager_user_id = ?,
                        meeting_held_on = ?,
                        initial_iep_date = ?,
                        fape_notice_due_on = COALESCE(fape_notice_due_on, ?),
                        parent_consent_due_on = COALESCE(parent_consent_due_on, ?),
                        implementation_due_on = COALESCE(implementation_due_on, ?),
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ? AND student_id = ?
                    """)) {
                setNullableDate(ps, 1, cmd.effectiveOn());
                setNullableDate(ps, 2, cmd.annualReviewDueOn());
                setNullableDate(ps, 3, cmd.reevalDueOn());
                setNullableLong(ps, 4, caseManagerId);
                setNullableDate(ps, 5, cmd.meetingHeldOn());
                setNullableDate(ps, 6, cmd.initialIepOn());
                setNullableDate(ps, 7, computedFapeDue);
                setNullableDate(ps, 8, computedConsentDue);
                setNullableDate(ps, 9, computedImplDue);
                ps.setLong(10, planId);
                ps.setLong(11, studentId);
                int updated = ps.executeUpdate();
                if (updated == 0) {
                    throw new SpedNotFoundException("Support plan " + planId + " not found for student " + studentId);
                }
            }
            return null;
        });
        return getPlan(ds, actorUserId, studentId, planId);
    }

    /** Updates an existing annual goal in place inside {@link ActorContextConnection}. */
    public void updateGoal(
            DataSource ds, long actorUserId, long studentId, long planId, long goalId, UpdatePlanGoalCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        SupportPlan plan = requireManageablePlan(ds, actorUserId, studentId, planId);

        String domain = requireTrimmed(cmd.domain(), "Goal domain", 80);
        String goalText = requireTrimmed(cmd.goalText(), "Goal text", 2000);
        String baseline = cleanMax(cmd.baseline(), 1000);
        String targetCriteria = cleanMax(cmd.targetCriteria(), 1000);
        String progressStatus = cleanMax(cmd.progressStatus(), 40);
        String standardCode = cleanMax(cmd.standardCode(), 64);
        String evaluationMethod = cleanMax(cmd.evaluationMethod(), 300);
        String schedule = cmd.progressReportingSchedule() == null || cmd.progressReportingSchedule().isBlank()
                ? null
                : normalizeEnum(cmd.progressReportingSchedule(), VALID_PROGRESS_SCHEDULES, "progress_reporting_schedule");
        String responsibleRole = cleanMax(cmd.responsibleRole(), 100);

        try {
            int updated = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.plan_goals
                        SET goal_number = COALESCE(?, goal_number),
                            domain = ?,
                            goal_text = ?,
                            baseline = ?,
                            target_criteria = ?,
                            progress_status = ?,
                            target_date = ?,
                            standard_code = ?,
                            evaluation_method = ?,
                            progress_reporting_schedule = COALESCE(?, progress_reporting_schedule),
                            responsible_role = ?,
                            sort_order = COALESCE(?, sort_order),
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ? AND support_plan_id = ? AND active = 1
                        """)) {
                    if (cmd.goalNumber() == null) {
                        ps.setNull(1, Types.SMALLINT);
                    } else {
                        ps.setShort(1, cmd.goalNumber());
                    }
                    ps.setString(2, domain);
                    ps.setString(3, goalText);
                    setNullableString(ps, 4, baseline);
                    setNullableString(ps, 5, targetCriteria);
                    setNullableString(ps, 6, progressStatus);
                    setNullableDate(ps, 7, cmd.targetDate());
                    setNullableString(ps, 8, standardCode);
                    setNullableString(ps, 9, evaluationMethod);
                    setNullableString(ps, 10, schedule);
                    setNullableString(ps, 11, responsibleRole);
                    if (cmd.sortOrder() == null) {
                        ps.setNull(12, Types.INTEGER);
                    } else {
                        ps.setInt(12, cmd.sortOrder());
                    }
                    ps.setLong(13, goalId);
                    ps.setLong(14, plan.id());
                    return ps.executeUpdate();
                }
            });
            if (updated == 0) {
                throw new SpedNotFoundException("Active goal " + goalId + " not found on plan " + plan.id());
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update plan goal", e);
        }
    }

    /** Soft-deactivates an annual goal ({@code active = 0}) preserving FK integrity with goal progress entries. */
    public void deactivateGoal(DataSource ds, long actorUserId, long studentId, long planId, long goalId) {
        Objects.requireNonNull(ds, "ds");
        SupportPlan plan = requireManageablePlan(ds, actorUserId, studentId, planId);
        try {
            int updated = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.plan_goals
                        SET active = 0, updated_at = SYSUTCDATETIME()
                        WHERE id = ? AND support_plan_id = ? AND active = 1
                        """)) {
                    ps.setLong(1, goalId);
                    ps.setLong(2, plan.id());
                    return ps.executeUpdate();
                }
            });
            if (updated == 0) {
                throw new SpedNotFoundException("Active goal " + goalId + " not found on plan " + plan.id());
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to deactivate plan goal", e);
        }
    }

    /** Updates an active short-term benchmark / objective under an annual goal inside {@link ActorContextConnection}. */
    public PlanGoalBenchmark updateGoalBenchmark(
            DataSource ds,
            long actorUserId,
            long studentId,
            long planId,
            long goalId,
            long benchmarkId,
            UpdatePlanGoalBenchmarkCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        SupportPlan plan = requireManageablePlan(ds, actorUserId, studentId, planId);
        if (cmd.sequenceNumber() < 1) {
            throw new SpedValidationException("sequence_number must be at least 1");
        }
        String text = requireTrimmed(cmd.benchmarkText(), "Benchmark text", 1000);
        String criteria = cleanMax(cmd.targetCriteria(), 500);
        String status = cmd.status() == null || cmd.status().isBlank()
                ? null
                : normalizeEnum(cmd.status(), VALID_BENCHMARK_STATUSES, "status");

        Integer goalMatches = JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.plan_goals WHERE id = ? AND support_plan_id = ?")
                .params(goalId, plan.id())
                .query(Integer.class)
                .single();
        if (goalMatches == null || goalMatches == 0) {
            throw new SpedNotFoundException("Goal " + goalId + " not found on plan " + plan.id());
        }

        try {
            int updated = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.plan_goal_benchmarks
                        SET sequence_number = ?,
                            benchmark_text = ?,
                            target_criteria = ?,
                            target_date = ?,
                            status = COALESCE(?, status),
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ? AND plan_goal_id = ? AND active = 1
                        """)) {
                    ps.setShort(1, (short) cmd.sequenceNumber());
                    ps.setString(2, text);
                    setNullableString(ps, 3, criteria);
                    setNullableDate(ps, 4, cmd.targetDate());
                    setNullableString(ps, 5, status);
                    ps.setLong(6, benchmarkId);
                    ps.setLong(7, goalId);
                    return ps.executeUpdate();
                }
            });
            if (updated == 0) {
                throw new SpedNotFoundException(
                        "Active benchmark " + benchmarkId + " not found on goal " + goalId);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update goal benchmark", e);
        }
        return loadBenchmarkById(JdbcClient.create(ds), benchmarkId)
                .orElseThrow(() -> new SpedNotFoundException("Benchmark " + benchmarkId + " not found"));
    }

    /** Soft-deactivates a short-term benchmark ({@code active = 0}) preserving audit history. */
    public void deleteGoalBenchmark(
            DataSource ds, long actorUserId, long studentId, long planId, long goalId, long benchmarkId) {
        Objects.requireNonNull(ds, "ds");
        SupportPlan plan = requireManageablePlan(ds, actorUserId, studentId, planId);
        Integer goalMatches = JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.plan_goals WHERE id = ? AND support_plan_id = ?")
                .params(goalId, plan.id())
                .query(Integer.class)
                .single();
        if (goalMatches == null || goalMatches == 0) {
            throw new SpedNotFoundException("Goal " + goalId + " not found on plan " + plan.id());
        }
        try {
            int updated = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.plan_goal_benchmarks
                        SET active = 0, updated_at = SYSUTCDATETIME()
                        WHERE id = ? AND plan_goal_id = ? AND active = 1
                        """)) {
                    ps.setLong(1, benchmarkId);
                    ps.setLong(2, goalId);
                    return ps.executeUpdate();
                }
            });
            if (updated == 0) {
                throw new SpedNotFoundException(
                        "Active benchmark " + benchmarkId + " not found on goal " + goalId);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to deactivate goal benchmark", e);
        }
    }

    /** Updates an active accommodation in place inside {@link ActorContextConnection}. */
    public void updateAccommodation(
            DataSource ds,
            long actorUserId,
            long studentId,
            long planId,
            long accommodationId,
            UpdatePlanAccommodationCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        SupportPlan plan = requireManageablePlan(ds, actorUserId, studentId, planId);

        String category = normalizeEnum(cmd.category(), VALID_ACCOMMODATION_CATEGORIES, "category");
        String description = requireTrimmed(cmd.description(), "Accommodation description", 1000);
        String scope = cmd.accommodationScope() == null || cmd.accommodationScope().isBlank()
                ? null
                : normalizeEnum(cmd.accommodationScope(), VALID_ACCOMMODATION_SCOPES, "accommodation_scope");
        String program = cmd.stateAssessmentProgram() == null || cmd.stateAssessmentProgram().isBlank()
                ? null
                : normalizeEnum(cmd.stateAssessmentProgram(), VALID_STATE_ASSESSMENT_PROGRAMS, "state_assessment_program");
        String stateCode = cleanMax(cmd.stateAccommodationCode(), 40);
        String freq = cleanMax(cmd.frequencyOrCondition(), 300);

        try {
            int updated = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.plan_accommodations
                        SET category = ?,
                            description = ?,
                            applies_to_host_schools = ?,
                            sort_order = COALESCE(?, sort_order),
                            accommodation_scope = COALESCE(?, accommodation_scope),
                            state_assessment_program = ?,
                            state_accommodation_code = ?,
                            is_modification = ?,
                            frequency_or_condition = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ? AND support_plan_id = ? AND active = 1
                        """)) {
                    ps.setString(1, category);
                    ps.setString(2, description);
                    ps.setBoolean(3, cmd.appliesToHostSchools());
                    if (cmd.sortOrder() == null) {
                        ps.setNull(4, Types.INTEGER);
                    } else {
                        ps.setInt(4, cmd.sortOrder());
                    }
                    setNullableString(ps, 5, scope);
                    setNullableString(ps, 6, program);
                    setNullableString(ps, 7, stateCode);
                    ps.setBoolean(8, cmd.modification());
                    setNullableString(ps, 9, freq);
                    ps.setLong(10, accommodationId);
                    ps.setLong(11, plan.id());
                    return ps.executeUpdate();
                }
            });
            if (updated == 0) {
                throw new SpedNotFoundException(
                        "Active accommodation " + accommodationId + " not found on plan " + plan.id());
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update plan accommodation", e);
        }
    }

    /** Soft-deactivates an accommodation ({@code active = 0}) preserving audit history. */
    public void deactivateAccommodation(
            DataSource ds, long actorUserId, long studentId, long planId, long accommodationId) {
        Objects.requireNonNull(ds, "ds");
        SupportPlan plan = requireManageablePlan(ds, actorUserId, studentId, planId);
        try {
            int updated = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.plan_accommodations
                        SET active = 0, updated_at = SYSUTCDATETIME()
                        WHERE id = ? AND support_plan_id = ? AND active = 1
                        """)) {
                    ps.setLong(1, accommodationId);
                    ps.setLong(2, plan.id());
                    return ps.executeUpdate();
                }
            });
            if (updated == 0) {
                throw new SpedNotFoundException(
                        "Active accommodation " + accommodationId + " not found on plan " + plan.id());
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to deactivate plan accommodation", e);
        }
    }

    /** Updates an active related-service minute allocation inside {@link ActorContextConnection}. */
    public void updateServiceLog(
            DataSource ds,
            long actorUserId,
            long studentId,
            long planId,
            long serviceLogId,
            UpdatePlanServiceLogCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        SupportPlan plan = requireManageablePlan(ds, actorUserId, studentId, planId);

        String serviceType = requireTrimmed(cmd.serviceType(), "Service type", 100);
        String providerRole = cleanMax(cmd.providerRole(), 100);
        if (cmd.minutesPerPeriod() == null || cmd.minutesPerPeriod().compareTo(BigDecimal.ZERO) < 0) {
            throw new SpedValidationException("Service minutes must be zero or positive");
        }
        String frequencyUnit = normalizeEnum(cmd.frequencyUnit(), VALID_FREQUENCY_UNITS, "frequency_unit");
        String setting = cleanMax(cmd.setting(), 100);

        try {
            int updated = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.plan_service_minutes
                        SET service_type = ?,
                            provider_role = ?,
                            minutes_per_period = ?,
                            frequency_unit = ?,
                            setting = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ? AND support_plan_id = ? AND active = 1
                        """)) {
                    ps.setString(1, serviceType);
                    setNullableString(ps, 2, providerRole);
                    ps.setBigDecimal(3, cmd.minutesPerPeriod());
                    ps.setString(4, frequencyUnit);
                    setNullableString(ps, 5, setting);
                    ps.setLong(6, serviceLogId);
                    ps.setLong(7, plan.id());
                    return ps.executeUpdate();
                }
            });
            if (updated == 0) {
                throw new SpedNotFoundException(
                        "Active service allocation " + serviceLogId + " not found on plan " + plan.id());
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update plan service minutes", e);
        }
    }

    /**
     * Soft-deactivates a related-service minute allocation ({@code active = 0}) so existing
     * {@code dbo.sped_service_delivery_sessions} and {@code dbo.plan_service_providers} FKs stay intact.
     */
    public void deactivateServiceLog(
            DataSource ds, long actorUserId, long studentId, long planId, long serviceLogId) {
        Objects.requireNonNull(ds, "ds");
        SupportPlan plan = requireManageablePlan(ds, actorUserId, studentId, planId);
        try {
            int updated = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.plan_service_minutes
                        SET active = 0, updated_at = SYSUTCDATETIME()
                        WHERE id = ? AND support_plan_id = ? AND active = 1
                        """)) {
                    ps.setLong(1, serviceLogId);
                    ps.setLong(2, plan.id());
                    return ps.executeUpdate();
                }
            });
            if (updated == 0) {
                throw new SpedNotFoundException(
                        "Active service allocation " + serviceLogId + " not found on plan " + plan.id());
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to deactivate plan service minutes", e);
        }
    }

    /** Adds an IEP/504 team participant row to {@code dbo.plan_team_members} and records to {@code dbo.record_changes}. */
    public PlanTeamMember addTeamMember(
            DataSource ds, long actorUserId, long studentId, long planId, AddPlanTeamMemberCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        SupportPlan plan = requireManageablePlan(ds, actorUserId, studentId, planId);

        Long userId = (cmd.userId() != null && cmd.userId() > 0) ? cmd.userId() : null;
        String externalName = cleanMax(cmd.externalName(), 200);
        if (userId == null && externalName == null) {
            throw new SpedValidationException("Either user_id or external_name is required for a team member");
        }
        if (userId != null) {
            requireUserExists(JdbcClient.create(ds), userId);
        }
        String roleLabel = requireTrimmed(cmd.roleLabel(), "Team member role", 100);
        String ideaRequiredRole = cmd.ideaRequiredRole() == null || cmd.ideaRequiredRole().isBlank()
                ? null
                : normalizeEnum(cmd.ideaRequiredRole(), VALID_IDEA_REQUIRED_ROLES, "idea_required_role");
        String attendanceStatus = cmd.attendanceStatus() == null || cmd.attendanceStatus().isBlank()
                ? "attended"
                : normalizeEnum(cmd.attendanceStatus(), VALID_ATTENDANCE_STATUSES, "attendance_status");

        String lockKey = "sped:plan:student:" + studentId + ":" + plan.planType();
        long memberId = inAuditedLockedTransaction(ds, actorUserId, lockKey, PLAN_LOCK_SECONDS, conn -> {
            long insertedId;
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.plan_team_members (
                        support_plan_id, user_id, external_name, role_label, attended_on,
                        idea_required_role, attendance_status
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                    """)) {
                ps.setLong(1, plan.id());
                setNullableLong(ps, 2, userId);
                setNullableString(ps, 3, externalName);
                ps.setString(4, roleLabel);
                setNullableDate(ps, 5, cmd.attendedOn());
                setNullableString(ps, 6, ideaRequiredRole);
                ps.setString(7, attendanceStatus);
                boolean isResultSet = ps.execute();
                while (!isResultSet && ps.getUpdateCount() != -1) {
                    isResultSet = ps.getMoreResults();
                }
                if (!isResultSet) {
                    throw new IllegalStateException("Insert into plan_team_members returned no key");
                }
                try (ResultSet rs = ps.getResultSet()) {
                    if (!rs.next()) {
                        throw new IllegalStateException("Insert into plan_team_members returned no key");
                    }
                    insertedId = rs.getLong(1);
                }
            }
            recordTeamMemberChange(
                    conn,
                    insertedId,
                    "INSERT",
                    "role_label",
                    null,
                    roleLabel + (externalName != null ? " (" + externalName + ")" : " (user:" + userId + ")"),
                    actorUserId);
            return insertedId;
        });

        return loadTeamMemberById(JdbcClient.create(ds), plan.id(), memberId)
                .orElseThrow(() -> new SpedNotFoundException("Team member " + memberId + " not found"));
    }

    /** Updates an IEP/504 team participant row in {@code dbo.plan_team_members} and records to {@code dbo.record_changes}. */
    public PlanTeamMember updateTeamMember(
            DataSource ds,
            long actorUserId,
            long studentId,
            long planId,
            long memberId,
            UpdatePlanTeamMemberCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        SupportPlan plan = requireManageablePlan(ds, actorUserId, studentId, planId);

        Long userId = (cmd.userId() != null && cmd.userId() > 0) ? cmd.userId() : null;
        String externalName = cleanMax(cmd.externalName(), 200);
        if (userId == null && externalName == null) {
            throw new SpedValidationException("Either user_id or external_name is required for a team member");
        }
        if (userId != null) {
            requireUserExists(JdbcClient.create(ds), userId);
        }
        String roleLabel = requireTrimmed(cmd.roleLabel(), "Team member role", 100);
        String ideaRequiredRole = cmd.ideaRequiredRole() == null || cmd.ideaRequiredRole().isBlank()
                ? null
                : normalizeEnum(cmd.ideaRequiredRole(), VALID_IDEA_REQUIRED_ROLES, "idea_required_role");
        String attendanceStatus = cmd.attendanceStatus() == null || cmd.attendanceStatus().isBlank()
                ? null
                : normalizeEnum(cmd.attendanceStatus(), VALID_ATTENDANCE_STATUSES, "attendance_status");

        String lockKey = "sped:plan:student:" + studentId + ":" + plan.planType();
        inAuditedLockedTransaction(ds, actorUserId, lockKey, PLAN_LOCK_SECONDS, conn -> {
            String previousRole;
            try (PreparedStatement find = conn.prepareStatement("""
                    SELECT role_label
                    FROM dbo.plan_team_members
                    WHERE id = ? AND support_plan_id = ?
                    """)) {
                find.setLong(1, memberId);
                find.setLong(2, plan.id());
                try (ResultSet rs = find.executeQuery()) {
                    if (!rs.next()) {
                        throw new SpedNotFoundException(
                                "Team member " + memberId + " not found on plan " + plan.id());
                    }
                    previousRole = rs.getString("role_label");
                }
            }
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.plan_team_members
                    SET user_id = ?,
                        external_name = ?,
                        role_label = ?,
                        attended_on = ?,
                        idea_required_role = ?,
                        attendance_status = COALESCE(?, attendance_status)
                    WHERE id = ? AND support_plan_id = ?
                    """)) {
                setNullableLong(ps, 1, userId);
                setNullableString(ps, 2, externalName);
                ps.setString(3, roleLabel);
                setNullableDate(ps, 4, cmd.attendedOn());
                setNullableString(ps, 5, ideaRequiredRole);
                setNullableString(ps, 6, attendanceStatus);
                ps.setLong(7, memberId);
                ps.setLong(8, plan.id());
                ps.executeUpdate();
            }
            recordTeamMemberChange(
                    conn,
                    memberId,
                    "UPDATE",
                    "role_label",
                    previousRole,
                    roleLabel + (externalName != null ? " (" + externalName + ")" : " (user:" + userId + ")"),
                    actorUserId);
            return null;
        });

        return loadTeamMemberById(JdbcClient.create(ds), plan.id(), memberId)
                .orElseThrow(() -> new SpedNotFoundException("Team member " + memberId + " not found"));
    }

    /** Removes a team participant row from {@code dbo.plan_team_members} and records deletion to {@code dbo.record_changes}. */
    public void removeTeamMember(
            DataSource ds, long actorUserId, long studentId, long planId, long memberId) {
        Objects.requireNonNull(ds, "ds");
        SupportPlan plan = requireManageablePlan(ds, actorUserId, studentId, planId);
        String lockKey = "sped:plan:student:" + studentId + ":" + plan.planType();
        inAuditedLockedTransaction(ds, actorUserId, lockKey, PLAN_LOCK_SECONDS, conn -> {
            String previousSummary;
            try (PreparedStatement find = conn.prepareStatement("""
                    SELECT role_label, external_name, user_id
                    FROM dbo.plan_team_members
                    WHERE id = ? AND support_plan_id = ?
                    """)) {
                find.setLong(1, memberId);
                find.setLong(2, plan.id());
                try (ResultSet rs = find.executeQuery()) {
                    if (!rs.next()) {
                        throw new SpedNotFoundException(
                                "Team member " + memberId + " not found on plan " + plan.id());
                    }
                    String role = rs.getString("role_label");
                    String ext = rs.getString("external_name");
                    long uid = rs.getLong("user_id");
                    previousSummary = role + (ext != null ? " (" + ext + ")" : " (user:" + uid + ")");
                }
            }
            try (PreparedStatement del = conn.prepareStatement("""
                    DELETE FROM dbo.plan_team_members
                    WHERE id = ? AND support_plan_id = ?
                    """)) {
                del.setLong(1, memberId);
                del.setLong(2, plan.id());
                del.executeUpdate();
            }
            recordTeamMemberChange(conn, memberId, "DELETE", "role_label", previousSummary, null, actorUserId);
            return null;
        });
    }

    private static void requireUserExists(JdbcClient jdbc, long userId) {
        Integer count = jdbc.sql("SELECT COUNT(*) FROM dbo.users WHERE id = ?")
                .param(userId)
                .query(Integer.class)
                .single();
        if (count == null || count == 0) {
            throw new SpedValidationException("Referenced staff user " + userId + " was not found");
        }
    }

    private Optional<PlanTeamMember> loadTeamMemberById(JdbcClient jdbc, long planId, long memberId) {
        return jdbc.sql("""
                        SELECT tm.id,
                               tm.support_plan_id,
                               tm.user_id,
                               COALESCE(u.display_name, tm.external_name) AS member_name,
                               tm.role_label,
                               tm.attended_on
                        FROM dbo.plan_team_members tm
                        LEFT JOIN dbo.users u ON u.id = tm.user_id
                        WHERE tm.support_plan_id = ? AND tm.id = ?
                        """)
                .params(planId, memberId)
                .query((rs, n) -> {
                    long uid = rs.getLong("user_id");
                    Long userId = rs.wasNull() ? null : uid;
                    return new PlanTeamMember(
                            rs.getLong("id"),
                            rs.getLong("support_plan_id"),
                            userId,
                            rs.getString("member_name"),
                            rs.getString("role_label"),
                            localDate(rs.getDate("attended_on")));
                })
                .optional();
    }

    private static void recordTeamMemberChange(
            java.sql.Connection conn,
            long memberId,
            String operation,
            String columnName,
            String oldValue,
            String newValue,
            long actorUserId) throws SQLException {
        try (PreparedStatement audit = conn.prepareStatement("""
                INSERT INTO dbo.record_changes
                    (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
                VALUES (N'plan_team_members', ?, ?, ?, ?, ?, ?)
                """)) {
            audit.setLong(1, memberId);
            audit.setString(2, operation);
            audit.setString(3, columnName);
            setNullableString(audit, 4, oldValue);
            setNullableString(audit, 5, newValue);
            audit.setLong(6, actorUserId);
            audit.executeUpdate();
        }
    }

    /**
     * Grants explicit per-plan access to {@code targetUserId} on {@code supportPlanId}. If an active grant already
     * exists for the same user and plan, the prior grant is revoked ({@code revoked_at = SYSUTCDATETIME()}) inside
     * the same transaction before inserting the new grant so full audit history is preserved.
     *
     * <p>Granting {@code clinical_notes} requires the actor to hold Tier 3 ({@link SpedAccessTier#CLINICAL_NOTES})
     * on this plan, preventing privilege escalation.
     */
    public long grantAccess(
            DataSource ds,
            long actorUserId,
            long studentId,
            long supportPlanId,
            long targetUserId,
            String grantLevel) {
        Objects.requireNonNull(ds, "ds");
        String cleanLevel = normalizeEnum(grantLevel, VALID_GRANT_LEVELS, "grant_level");
        SpedAccessDecision decision = requireGrantManager(ds, actorUserId, studentId, supportPlanId);
        if ("clinical_notes".equals(cleanLevel) && !decision.tier().canViewClinicalNotes()) {
            throw new SpedAccessDeniedException(
                    "Only a Tier 3 authorized user may grant clinical_notes access on plan " + supportPlanId);
        }
        if (targetUserId <= 0) {
            throw new SpedValidationException("Target user is required");
        }
        Integer userExists = JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.users WHERE id = ? AND status = N'active'")
                .param(targetUserId)
                .query(Integer.class)
                .single();
        if (userExists == null || userExists == 0) {
            throw new SpedValidationException("Target user is not an active staff account");
        }

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                boolean priorAutoCommit = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    try (PreparedStatement revoke = conn.prepareStatement("""
                            UPDATE dbo.plan_access_grants
                            SET revoked_at = SYSUTCDATETIME()
                            WHERE support_plan_id = ? AND user_id = ? AND revoked_at IS NULL
                            """)) {
                        revoke.setLong(1, supportPlanId);
                        revoke.setLong(2, targetUserId);
                        revoke.executeUpdate();
                    }
                    long grantId;
                    try (PreparedStatement insert = conn.prepareStatement("""
                            INSERT INTO dbo.plan_access_grants
                                (support_plan_id, user_id, grant_level, granted_by_user_id)
                            VALUES (?, ?, ?, ?)
                            """, Statement.RETURN_GENERATED_KEYS)) {
                        insert.setLong(1, supportPlanId);
                        insert.setLong(2, targetUserId);
                        insert.setString(3, cleanLevel);
                        insert.setLong(4, actorUserId);
                        insert.executeUpdate();
                        try (ResultSet keys = insert.getGeneratedKeys()) {
                            if (!keys.next()) {
                                throw new IllegalStateException("Insert into plan_access_grants returned no key");
                            }
                            grantId = keys.getLong(1);
                        }
                    }
                    conn.commit();
                    return grantId;
                } catch (SQLException | RuntimeException ex) {
                    conn.rollback();
                    throw ex;
                } finally {
                    conn.setAutoCommit(priorAutoCommit);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to grant plan access", e);
        }
    }

    /**
     * Revokes an explicit {@code plan_access_grants} row by setting {@code revoked_at = SYSUTCDATETIME()}
     * (never deleting the row so full audit history survives).
     */
    public void revokeAccessGrant(
            DataSource ds, long actorUserId, long studentId, long supportPlanId, long grantId) {
        Objects.requireNonNull(ds, "ds");
        requireGrantManager(ds, actorUserId, studentId, supportPlanId);
        try {
            int updated = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.plan_access_grants
                        SET revoked_at = SYSUTCDATETIME()
                        WHERE id = ? AND support_plan_id = ? AND revoked_at IS NULL
                        """)) {
                    ps.setLong(1, grantId);
                    ps.setLong(2, supportPlanId);
                    return ps.executeUpdate();
                }
            });
            if (updated == 0) {
                throw new SpedNotFoundException("Active access grant " + grantId + " not found on plan " + supportPlanId);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to revoke plan access grant", e);
        }
    }

    // ---- Internal queries & validation ---------------------------------------------------------------

    /**
     * Grant add/revoke requires Tier 2+ on the plan AND management rights for that plan's TYPE
     * ({@code decision.canManagePlanType(planType)}), so a {@code manage_504} role (school_admin) can never grant or
     * revoke access on an IEP.
     */
    private SpedAccessDecision requireGrantManager(
            DataSource ds, long actorUserId, long studentId, long supportPlanId) {
        SpedAccessDecision decision = accessService.requirePlanTier(
                ds, actorUserId, studentId, supportPlanId, SpedAccessTier.FULL_PLAN);
        String planType = JdbcClient.create(ds)
                .sql("SELECT plan_type FROM dbo.support_plans WHERE id = ? AND student_id = ?")
                .params(supportPlanId, studentId)
                .query(String.class)
                .optional()
                .orElseThrow(() -> new SpedNotFoundException("Support plan " + supportPlanId + " not found"));
        if (!decision.canManageGrants() || !decision.canManagePlanType(planType)) {
            throw new SpedAccessDeniedException(
                    "User " + actorUserId + " may not manage access grants on " + planType + " plan " + supportPlanId);
        }
        return decision;
    }

    private SupportPlan requireManageablePlan(DataSource ds, long actorUserId, long studentId, long planId) {
        SpedAccessDecision decision =
                accessService.requirePlanTier(ds, actorUserId, studentId, planId, SpedAccessTier.FULL_PLAN);
        List<SupportPlan> found = loadPlansByIds(JdbcClient.create(ds), studentId, Set.of(planId));
        if (found.isEmpty()) {
            throw new SpedNotFoundException("Support plan " + planId + " not found for student " + studentId);
        }
        SupportPlan plan = found.getFirst();
        if (!decision.canManagePlanType(plan.planType())) {
            throw new SpedAccessDeniedException(
                    "User " + actorUserId + " lacks management permission for " + plan.planType() + " plan " + planId);
        }
        return plan;
    }

    private long resolveStudentHomeSchool(JdbcClient jdbc, long studentId) {
        Optional<Long> openPrimary = jdbc.sql("""
                        SELECT TOP 1 e.school_id
                        FROM dbo.enrollments e
                        WHERE e.student_id = ? AND e.is_primary = 1 AND e.end_date IS NULL
                        ORDER BY e.start_date DESC, e.id DESC
                        """)
                .param(studentId)
                .query(Long.class)
                .optional();
        if (openPrimary.isPresent()) {
            return openPrimary.get();
        }
        return jdbc.sql("SELECT school_id FROM dbo.students WHERE id = ?")
                .param(studentId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new SpedNotFoundException("Student " + studentId + " not found"));
    }

    private List<PlanAccommodation> loadAccommodationsForPlanFiltered(
            JdbcClient jdbc, long planId, boolean hostOnly) {
        String hostClause = hostOnly ? " AND pa.applies_to_host_schools = 1" : "";
        return jdbc.sql("""
                        SELECT pa.id,
                               pa.support_plan_id,
                               sp.plan_type,
                               pa.category,
                               pa.description,
                               pa.applies_to_host_schools,
                               pa.active,
                               pa.sort_order
                        FROM dbo.plan_accommodations pa
                        JOIN dbo.support_plans sp ON sp.id = pa.support_plan_id
                        WHERE pa.support_plan_id = ?
                          AND sp.status = N'active'
                          AND pa.active = 1
                        """ + hostClause + """
                        ORDER BY pa.sort_order ASC, pa.id ASC
                        """)
                .param(planId)
                .query((rs, n) -> new PlanAccommodation(
                        rs.getLong("id"),
                        rs.getLong("support_plan_id"),
                        rs.getString("plan_type"),
                        rs.getString("category"),
                        rs.getString("description"),
                        rs.getBoolean("applies_to_host_schools"),
                        rs.getBoolean("active"),
                        rs.getInt("sort_order")))
                .list();
    }

    private List<SupportPlan> loadPlansByIds(JdbcClient jdbc, long studentId, Set<Long> planIds) {
        List<SupportPlan> merged = new ArrayList<>();
        for (List<Long> chunk : chunks(planIds, IN_CHUNK_SIZE)) {
            merged.addAll(loadPlanChunk(jdbc, studentId, chunk));
        }
        merged.sort(Comparator
                .comparingInt((SupportPlan p) -> statusRank(p.status()))
                .thenComparing(SupportPlan::id, Comparator.reverseOrder()));
        return merged;
    }

    private List<SupportPlan> loadPlanChunk(JdbcClient jdbc, long studentId, List<Long> planIds) {
        String placeholders = String.join(", ", planIds.stream().map(id -> "?").toList());
        List<Object> params = new ArrayList<>();
        params.add(studentId);
        params.addAll(planIds);
        return jdbc.sql("""
                        SELECT sp.id,
                               sp.student_id,
                               st.sis_id,
                               st.first_name,
                               st.last_name,
                               sp.school_id,
                               sc.name AS school_name,
                               sp.plan_type,
                               sp.status,
                               sp.effective_on,
                               sp.annual_review_due_on,
                               sp.reeval_due_on,
                               sp.case_manager_user_id,
                               cm.display_name AS case_manager_name,
                               sp.primary_disability_code,
                               sp.lre_code,
                               sp.summary_json,
                               sp.created_by_user_id,
                               sp.created_at,
                               sp.updated_at
                        FROM dbo.support_plans sp
                        JOIN dbo.students st ON st.id = sp.student_id
                        JOIN dbo.schools sc ON sc.id = sp.school_id
                        LEFT JOIN dbo.users cm ON cm.id = sp.case_manager_user_id
                        WHERE sp.student_id = ?
                          AND sp.id IN (""" + placeholders + """
                        )
                        ORDER BY CASE sp.status WHEN N'active' THEN 0 WHEN N'draft' THEN 1 ELSE 2 END,
                                 sp.id DESC
                        """)
                .params(params)
                .query((rs, n) -> {
                    long cmId = rs.getLong("case_manager_user_id");
                    Long caseManagerId = rs.wasNull() ? null : cmId;
                    long createdById = rs.getLong("created_by_user_id");
                    Long createdBy = rs.wasNull() ? null : createdById;
                    return new SupportPlan(
                            rs.getLong("id"),
                            rs.getLong("student_id"),
                            rs.getString("sis_id"),
                            rs.getString("first_name"),
                            rs.getString("last_name"),
                            rs.getLong("school_id"),
                            rs.getString("school_name"),
                            rs.getString("plan_type"),
                            rs.getString("status"),
                            localDate(rs.getDate("effective_on")),
                            localDate(rs.getDate("annual_review_due_on")),
                            localDate(rs.getDate("reeval_due_on")),
                            caseManagerId,
                            rs.getString("case_manager_name"),
                            rs.getString("primary_disability_code"),
                            rs.getString("lre_code"),
                            rs.getString("summary_json"),
                            createdBy,
                            instant(rs.getTimestamp("created_at")),
                            instant(rs.getTimestamp("updated_at")));
                })
                .list();
    }

    private List<PlanAccommodation> loadAccommodationsForPlan(JdbcClient jdbc, long planId, String planType) {
        return jdbc.sql("""
                        SELECT id, support_plan_id, category, description, applies_to_host_schools, active, sort_order
                        FROM dbo.plan_accommodations
                        WHERE support_plan_id = ?
                        ORDER BY active DESC, sort_order ASC, id ASC
                        """)
                .param(planId)
                .query((rs, n) -> new PlanAccommodation(
                        rs.getLong("id"),
                        rs.getLong("support_plan_id"),
                        planType,
                        rs.getString("category"),
                        rs.getString("description"),
                        rs.getBoolean("applies_to_host_schools"),
                        rs.getBoolean("active"),
                        rs.getInt("sort_order")))
                .list();
    }

    private List<PlanGoal> loadGoalsForPlan(JdbcClient jdbc, long planId) {
        return jdbc.sql("""
                        SELECT id, support_plan_id, domain, goal_text, baseline, target_criteria,
                               progress_status, target_date, active
                        FROM dbo.plan_goals
                        WHERE support_plan_id = ?
                        ORDER BY active DESC, id ASC
                        """)
                .param(planId)
                .query((rs, n) -> new PlanGoal(
                        rs.getLong("id"),
                        rs.getLong("support_plan_id"),
                        rs.getString("domain"),
                        rs.getString("goal_text"),
                        rs.getString("baseline"),
                        rs.getString("target_criteria"),
                        rs.getString("progress_status"),
                        localDate(rs.getDate("target_date")),
                        rs.getBoolean("active")))
                .list();
    }

    private List<PlanServiceLog> loadServiceLogsForPlan(JdbcClient jdbc, long planId) {
        return jdbc.sql("""
                        SELECT id, support_plan_id, service_type, provider_role, minutes_per_period,
                               frequency_unit, setting, active
                        FROM dbo.plan_service_minutes
                        WHERE support_plan_id = ?
                        ORDER BY active DESC, id ASC
                        """)
                .param(planId)
                .query((rs, n) -> new PlanServiceLog(
                        rs.getLong("id"),
                        rs.getLong("support_plan_id"),
                        rs.getString("service_type"),
                        rs.getString("provider_role"),
                        rs.getBigDecimal("minutes_per_period"),
                        rs.getString("frequency_unit"),
                        rs.getString("setting"),
                        rs.getBoolean("active")))
                .list();
    }

    private List<PlanTeamMember> loadTeamMembersForPlan(JdbcClient jdbc, long planId) {
        return jdbc.sql("""
                        SELECT tm.id,
                               tm.support_plan_id,
                               tm.user_id,
                               COALESCE(u.display_name, tm.external_name) AS member_name,
                               tm.role_label,
                               tm.attended_on
                        FROM dbo.plan_team_members tm
                        LEFT JOIN dbo.users u ON u.id = tm.user_id
                        WHERE tm.support_plan_id = ?
                        ORDER BY tm.id ASC
                        """)
                .param(planId)
                .query((rs, n) -> {
                    long uid = rs.getLong("user_id");
                    Long userId = rs.wasNull() ? null : uid;
                    return new PlanTeamMember(
                            rs.getLong("id"),
                            rs.getLong("support_plan_id"),
                            userId,
                            rs.getString("member_name"),
                            rs.getString("role_label"),
                            localDate(rs.getDate("attended_on")));
                })
                .list();
    }

    private List<PlanAccessGrant> loadAccessGrantsForPlan(JdbcClient jdbc, long planId) {
        return jdbc.sql("""
                        SELECT pag.id,
                               pag.support_plan_id,
                               pag.user_id,
                               u.display_name AS user_display_name,
                               u.email AS user_email,
                               pag.grant_level,
                               pag.granted_by_user_id,
                               gb.display_name AS granted_by_name,
                               pag.granted_at,
                               pag.revoked_at
                        FROM dbo.plan_access_grants pag
                        JOIN dbo.users u ON u.id = pag.user_id
                        LEFT JOIN dbo.users gb ON gb.id = pag.granted_by_user_id
                        WHERE pag.support_plan_id = ?
                        ORDER BY CASE WHEN pag.revoked_at IS NULL THEN 0 ELSE 1 END,
                                 pag.granted_at DESC,
                                 pag.id DESC
                        """)
                .param(planId)
                .query((rs, n) -> {
                    long gbId = rs.getLong("granted_by_user_id");
                    Long grantedBy = rs.wasNull() ? null : gbId;
                    return new PlanAccessGrant(
                            rs.getLong("id"),
                            rs.getLong("support_plan_id"),
                            rs.getLong("user_id"),
                            rs.getString("user_display_name"),
                            rs.getString("user_email"),
                            rs.getString("grant_level"),
                            grantedBy,
                            rs.getString("granted_by_name"),
                            instant(rs.getTimestamp("granted_at")),
                            instant(rs.getTimestamp("revoked_at")));
                })
                .list();
    }

    private int countClinicalNotes(JdbcClient jdbc, long planId, long studentId) {
        Integer count = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.plan_clinical_notes
                        WHERE support_plan_id = ? AND student_id = ?
                        """)
                .params(planId, studentId)
                .query(Integer.class)
                .single();
        return count == null ? 0 : count;
    }

    private List<StaffOption> loadActiveStaff(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT id, display_name, email
                        FROM dbo.users
                        WHERE status = N'active'
                        ORDER BY display_name ASC, id ASC
                        """)
                .query((rs, n) -> new StaffOption(
                        rs.getLong("id"),
                        rs.getString("display_name"),
                        rs.getString("email")))
                .list();
    }

    private static String normalizeEnum(String raw, Set<String> allowed, String field) {
        if (raw == null || raw.isBlank()) {
            throw new SpedValidationException(field + " is required");
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (!allowed.contains(normalized)) {
            throw new SpedValidationException("Invalid " + field + ": " + raw);
        }
        return normalized;
    }

    private static String requireTrimmed(String raw, String field, int maxLength) {
        if (raw == null || raw.isBlank()) {
            throw new SpedValidationException(field + " is required");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > maxLength) {
            throw new SpedValidationException(field + " must be at most " + maxLength + " characters");
        }
        return trimmed;
    }

    private static String cleanMax(String raw, int maxLength) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() > maxLength) {
            throw new SpedValidationException("Field exceeds maximum length of " + maxLength);
        }
        return trimmed;
    }

    private static String validateOptionalJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        try {
            JSON.readTree(trimmed);
            return trimmed;
        } catch (RuntimeException e) {
            throw new SpedValidationException("summary_json must be valid JSON");
        }
    }

    private static LocalDate localDate(Date date) {
        return date == null ? null : date.toLocalDate();
    }

    private static Instant instant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }

    private static void setNullableDate(PreparedStatement ps, int idx, LocalDate value) throws SQLException {
        if (value == null) {
            ps.setNull(idx, Types.DATE);
        } else {
            ps.setDate(idx, Date.valueOf(value));
        }
    }

    private static void setNullableLong(PreparedStatement ps, int idx, Long value) throws SQLException {
        if (value == null) {
            ps.setNull(idx, Types.BIGINT);
        } else {
            ps.setLong(idx, value);
        }
    }

    private <T> T inAuditedLockedTransaction(
            DataSource ds,
            long actorUserId,
            String lockKey,
            int timeoutSeconds,
            ActorContextConnection.ConnectionCallback<T> work) {
        if (appLockService != null) {
            return appLockService.withTransactionLock(ds, lockKey, timeoutSeconds, jdbc -> {
                try {
                    return new ActorContextConnection(ds).callAs(actorUserId, work);
                } catch (SQLException e) {
                    throw new IllegalStateException("Support plan write failed under lock " + lockKey, e);
                }
            });
        }
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        return tx.execute(status -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, work);
            } catch (SQLException e) {
                throw new IllegalStateException("Support plan write failed", e);
            }
        });
    }

    private Optional<SupportPlanSections> loadPlanSections(JdbcClient jdbc, long studentId, long planId) {
        return jdbc.sql("""
                        SELECT id, student_id, school_id, school_year_id, program_referral_id,
                               eligibility_evaluation_id, supersedes_plan_id, primary_disability_code,
                               secondary_disability_codes_json, lre_code, lre_gen_ed_pct,
                               esy_required, esy_rationale, specialized_transportation_required,
                               plaafp_academic, plaafp_functional, plaafp_parent_input, plaafp_student_strengths,
                               special_factors_json, supplementary_aids_json, state_assessment_pathway,
                               transition_required, transfer_of_rights_notified_on, meeting_held_on,
                               initial_iep_date, primary_program_service_code, exit_reason_code,
                               exited_on, parent_consent_status, parent_consented_at
                        FROM dbo.support_plans
                        WHERE id = ? AND student_id = ?
                        """)
                .params(planId, studentId)
                .query((rs, n) -> new SupportPlanSections(
                        rs.getLong("id"),
                        rs.getLong("student_id"),
                        rs.getLong("school_id"),
                        nullableLong(rs, "school_year_id"),
                        nullableLong(rs, "program_referral_id"),
                        nullableLong(rs, "eligibility_evaluation_id"),
                        nullableLong(rs, "supersedes_plan_id"),
                        rs.getString("primary_disability_code"),
                        parseStringList(rs.getString("secondary_disability_codes_json")),
                        rs.getString("lre_code"),
                        rs.getBigDecimal("lre_gen_ed_pct"),
                        rs.getBoolean("esy_required"),
                        rs.getString("esy_rationale"),
                        rs.getBoolean("specialized_transportation_required"),
                        rs.getString("plaafp_academic"),
                        rs.getString("plaafp_functional"),
                        rs.getString("plaafp_parent_input"),
                        rs.getString("plaafp_student_strengths"),
                        rs.getString("special_factors_json"),
                        rs.getString("supplementary_aids_json"),
                        rs.getString("state_assessment_pathway"),
                        rs.getBoolean("transition_required"),
                        localDate(rs.getDate("transfer_of_rights_notified_on")),
                        localDate(rs.getDate("meeting_held_on")),
                        localDate(rs.getDate("initial_iep_date")),
                        rs.getString("primary_program_service_code"),
                        rs.getString("exit_reason_code"),
                        localDate(rs.getDate("exited_on")),
                        rs.getString("parent_consent_status"),
                        instant(rs.getTimestamp("parent_consented_at"))))
                .optional();
    }

    private Optional<PlanGoalBenchmark> loadBenchmarkById(JdbcClient jdbc, long id) {
        return jdbc.sql("""
                        SELECT id, plan_goal_id, sequence_number, benchmark_text, target_criteria,
                               target_date, status, active, created_at, updated_at
                        FROM dbo.plan_goal_benchmarks
                        WHERE id = ?
                        """)
                .param(id)
                .query((rs, n) -> mapBenchmark(rs))
                .optional();
    }

    private static PlanGoalBenchmark mapBenchmark(ResultSet rs) throws SQLException {
        return new PlanGoalBenchmark(
                rs.getLong("id"),
                rs.getLong("plan_goal_id"),
                rs.getInt("sequence_number"),
                rs.getString("benchmark_text"),
                rs.getString("target_criteria"),
                localDate(rs.getDate("target_date")),
                rs.getString("status"),
                rs.getBoolean("active"),
                instant(rs.getTimestamp("created_at")),
                instant(rs.getTimestamp("updated_at")));
    }

    private Optional<PlanTransitionPlan> loadTransitionPlan(JdbcClient jdbc, long supportPlanId, long studentId) {
        return jdbc.sql("""
                        SELECT id, support_plan_id, student_id, postsecondary_education_goal,
                               postsecondary_employment_goal, independent_living_goal,
                               transition_assessments_json, course_of_study_summary, linked_edp_id,
                               agency_linkages_json, agency_invite_consent_obtained,
                               transfer_of_rights_age17_notified, transfer_of_rights_notified_on,
                               rights_transferred_at_18_on, court_guardianship_on_file,
                               created_at, updated_at
                        FROM dbo.plan_transition_plans
                        WHERE support_plan_id = ? AND student_id = ?
                        """)
                .params(supportPlanId, studentId)
                .query((rs, n) -> new PlanTransitionPlan(
                        rs.getLong("id"),
                        rs.getLong("support_plan_id"),
                        rs.getLong("student_id"),
                        rs.getString("postsecondary_education_goal"),
                        rs.getString("postsecondary_employment_goal"),
                        rs.getString("independent_living_goal"),
                        rs.getString("transition_assessments_json"),
                        rs.getString("course_of_study_summary"),
                        nullableLong(rs, "linked_edp_id"),
                        rs.getString("agency_linkages_json"),
                        rs.getBoolean("agency_invite_consent_obtained"),
                        rs.getBoolean("transfer_of_rights_age17_notified"),
                        localDate(rs.getDate("transfer_of_rights_notified_on")),
                        localDate(rs.getDate("rights_transferred_at_18_on")),
                        rs.getBoolean("court_guardianship_on_file"),
                        instant(rs.getTimestamp("created_at")),
                        instant(rs.getTimestamp("updated_at"))))
                .optional();
    }

    private static long resolveSchoolYearIdOnConnection(java.sql.Connection conn) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT TOP (1) id FROM dbo.school_years ORDER BY is_current DESC, starts_on DESC, id DESC");
                ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }

    private static Long nullableLong(ResultSet rs, String col) throws SQLException {
        long raw = rs.getLong(col);
        return rs.wasNull() ? null : raw;
    }

    private static List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> parsed = JSON.readValue(json, STRING_LIST);
            return parsed == null ? List.of() : List.copyOf(parsed);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private static String serializeStringList(List<String> items) {
        List<String> clean = new ArrayList<>();
        for (String item : items) {
            if (item != null && !item.isBlank()) {
                clean.add(item.trim());
            }
        }
        String encoded = JSON.writeValueAsString(clean);
        if (encoded.length() > 500) {
            throw new SpedValidationException("secondary_disability_codes_json exceeds 500 characters");
        }
        return encoded;
    }

    private static String validateRequiredJson(String raw, String field) {
        String trimmed = raw.trim();
        try {
            JSON.readTree(trimmed);
            return trimmed;
        } catch (RuntimeException e) {
            throw new SpedValidationException(field + " must be valid JSON");
        }
    }

    private static String cleanOptionalUnbounded(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static void setNullableString(PreparedStatement ps, int idx, String value) throws SQLException {
        if (value == null) {
            ps.setNull(idx, Types.NVARCHAR);
        } else {
            ps.setString(idx, value);
        }
    }
}
