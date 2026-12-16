package org.hydrogen.domain.onboarding;

import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.onboarding.DistrictOnboardingModels.CheckStatus;
import org.hydrogen.domain.onboarding.DistrictOnboardingModels.DataCounts;
import org.hydrogen.domain.onboarding.DistrictOnboardingModels.LaunchStatus;
import org.hydrogen.domain.onboarding.DistrictOnboardingModels.LaunchpadSnapshot;
import org.hydrogen.domain.onboarding.DistrictOnboardingModels.OnboardingAccessDeniedException;
import org.hydrogen.domain.onboarding.DistrictOnboardingModels.OnboardingStage;
import org.hydrogen.domain.onboarding.DistrictOnboardingModels.OnboardingState;
import org.hydrogen.domain.onboarding.DistrictOnboardingModels.OnboardingValidationException;
import org.hydrogen.domain.onboarding.DistrictOnboardingModels.ReadinessCheck;
import org.hydrogen.domain.onboarding.DistrictOnboardingModels.UpdatePlanCommand;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * District Onboarding Launchpad service ({@code V049}):
 * evaluates the live 7-stage readiness engine from SQL Server operational tables,
 * manages handoff planning and check overrides, seeds/clears isolated Sandbox Mode data
 * tagged in {@code dbo.onboarding_external_ids}, and enforces Go-Live sign-off gates.
 *
 * <p>Every mutation runs through {@link ActorContextConnection} so SQL Server's set-based
 * {@code dbo.record_changes} audit triggers capture {@code sis_actor_user_id}.
 */
@Service
public class DistrictOnboardingService {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private static final String SANDBOX_PREFIX = "sandbox:";
    private static final int MAX_LEAD_LENGTH = 120;
    private static final int MAX_NOTES_LENGTH = 10_000;
    private static final int MAX_OVERRIDE_NOTE_LENGTH = 400;

    private static final Set<String> PLACEHOLDER_DISTRICT_NAMES = Set.of(
            "default", "default district", "new district", "unnamed district", "untitled", "my district");

    /** Optional or non-blocking checks that administrators may acknowledge/skip with a note. */
    private static final Set<String> OVERRIDABLE_CHECK_KEYS = Set.of(
            "identity.terminology",
            "identity.modules",
            "import.guardians",
            "comms.smtp",
            "comms.signin_policy",
            "comms.integrations",
            "rollout.staff_roles",
            "rollout.student_access",
            "rollout.guardian_invites");

    private static final Set<String> ALL_CHECK_KEYS = Set.of(
            "identity.district_name",
            "identity.terminology",
            "identity.modules",
            "buildings.schools",
            "buildings.school_year",
            "buildings.terms",
            "buildings.calendar_days",
            "import.staff",
            "import.students",
            "import.guardians",
            "import.sections",
            "academics.grading_scales",
            "academics.attendance_codes",
            "academics.bell_periods",
            "comms.smtp",
            "comms.signin_policy",
            "comms.integrations",
            "rollout.staff_roles",
            "rollout.student_access",
            "rollout.guardian_invites",
            "golive.zero_blockers",
            "golive.sandbox_cleared",
            "golive.district_live");

    private record RawStateRow(
            LaunchStatus status,
            boolean sandboxMode,
            LocalDate targetGoLiveDate,
            String implementationLead,
            String handoffNotes,
            Instant launchedAt,
            String stageOverridesJson) {}

    private record StageOverride(boolean skipped, String note) {}

    private record DistrictIdentityRow(
            String name,
            String shortName,
            String stateDistrictCode,
            String accentColor,
            String terminologyJson) {}

    private record CurrentYearRow(long id, String name, LocalDate startsOn, LocalDate endsOn) {}

    private record SampleStaffSpec(
            String extId, String email, String firstName, String lastName,
            String empNo, String roleKey, int schoolIndex) {}

    private record SampleStudentSpec(
            String extId, String sisId, String firstName, String lastName,
            String gradeLevel, int schoolIndex, int householdIndex) {}

    private record SampleGuardianSpec(
            String extId, String householdExtId, String firstName, String lastName,
            String email, String phone, String street, String relationship) {}

    private record SampleCourseSpec(
            String extId, String sectionExtId, String code, String title,
            String department, String room, int schoolIndex, int teacherIndex) {}

    private static final List<SampleStaffSpec> SANDBOX_STAFF = List.of(
            new SampleStaffSpec("sandbox:staff:1", "sandbox.staff1@sandbox.hydrogen.local", "Elena", "Brooks", "SBX-E001", "teacher", 0),
            new SampleStaffSpec("sandbox:staff:2", "sandbox.staff2@sandbox.hydrogen.local", "Marcus", "Bennett", "SBX-E002", "teacher", 0),
            new SampleStaffSpec("sandbox:staff:3", "sandbox.staff3@sandbox.hydrogen.local", "Priya", "Patel", "SBX-E003", "teacher", 1),
            new SampleStaffSpec("sandbox:staff:4", "sandbox.staff4@sandbox.hydrogen.local", "David", "Kim", "SBX-E004", "school_admin", 1));

    private static final List<SampleGuardianSpec> SANDBOX_GUARDIANS = List.of(
            new SampleGuardianSpec("sandbox:guardian:1", "sandbox:household:1", "Rachel", "Carter", "sandbox.guardian1@sandbox.hydrogen.local", "555-0101", "101 Maple St", "Mother"),
            new SampleGuardianSpec("sandbox:guardian:2", "sandbox:household:2", "Carlos", "Morales", "sandbox.guardian2@sandbox.hydrogen.local", "555-0102", "102 Birch Ave", "Father"),
            new SampleGuardianSpec("sandbox:guardian:3", "sandbox:household:3", "Denise", "Jackson", "sandbox.guardian3@sandbox.hydrogen.local", "555-0103", "103 Cedar Rd", "Guardian"),
            new SampleGuardianSpec("sandbox:guardian:4", "sandbox:household:4", "Wei", "Chen", "sandbox.guardian4@sandbox.hydrogen.local", "555-0104", "104 Oak Ln", "Parent"),
            new SampleGuardianSpec("sandbox:guardian:5", "sandbox:household:5", "Hannah", "Nguyen", "sandbox.guardian5@sandbox.hydrogen.local", "555-0105", "105 Pine Ct", "Mother"),
            new SampleGuardianSpec("sandbox:guardian:6", "sandbox:household:6", "Samuel", "Robinson", "sandbox.guardian6@sandbox.hydrogen.local", "555-0106", "106 Elm Dr", "Father"),
            new SampleGuardianSpec("sandbox:guardian:7", "sandbox:household:7", "Laura", "Alvarez", "sandbox.guardian7@sandbox.hydrogen.local", "555-0107", "107 Spruce Way", "Mother"),
            new SampleGuardianSpec("sandbox:guardian:8", "sandbox:household:8", "Thomas", "Foster", "sandbox.guardian8@sandbox.hydrogen.local", "555-0108", "108 Willow Pl", "Father"));

    private static final List<SampleStudentSpec> SANDBOX_STUDENTS = List.of(
            new SampleStudentSpec("sandbox:student:1", "SBX-1001", "Liam", "Carter", "03", 0, 0),
            new SampleStudentSpec("sandbox:student:2", "SBX-1002", "Sophia", "Morales", "03", 0, 1),
            new SampleStudentSpec("sandbox:student:3", "SBX-1003", "Noah", "Jackson", "03", 0, 2),
            new SampleStudentSpec("sandbox:student:4", "SBX-1004", "Ava", "Chen", "04", 0, 3),
            new SampleStudentSpec("sandbox:student:5", "SBX-1005", "Lucas", "Nguyen", "04", 0, 4),
            new SampleStudentSpec("sandbox:student:6", "SBX-1006", "Mia", "Robinson", "04", 0, 5),
            new SampleStudentSpec("sandbox:student:7", "SBX-1007", "Ethan", "Alvarez", "05", 0, 6),
            new SampleStudentSpec("sandbox:student:8", "SBX-1008", "Harper", "Foster", "05", 0, 7),
            new SampleStudentSpec("sandbox:student:9", "SBX-1009", "Oliver", "Carter", "09", 1, 0),
            new SampleStudentSpec("sandbox:student:10", "SBX-1010", "Amelia", "Morales", "09", 1, 1),
            new SampleStudentSpec("sandbox:student:11", "SBX-1011", "Elijah", "Jackson", "10", 1, 2),
            new SampleStudentSpec("sandbox:student:12", "SBX-1012", "Charlotte", "Chen", "10", 1, 3),
            new SampleStudentSpec("sandbox:student:13", "SBX-1013", "James", "Nguyen", "10", 1, 4),
            new SampleStudentSpec("sandbox:student:14", "SBX-1014", "Evelyn", "Robinson", "11", 1, 5),
            new SampleStudentSpec("sandbox:student:15", "SBX-1015", "Benjamin", "Alvarez", "11", 1, 6));

    private static final List<SampleCourseSpec> SANDBOX_COURSES = List.of(
            new SampleCourseSpec("sandbox:course:1", "sandbox:section:1", "SBX-MATH3", "Grade 3 Mathematics", "Mathematics", "101", 0, 0),
            new SampleCourseSpec("sandbox:course:2", "sandbox:section:2", "SBX-ELA4", "Grade 4 English Language Arts", "English", "102", 0, 1),
            new SampleCourseSpec("sandbox:course:3", "sandbox:section:3", "SBX-ALG1", "Algebra I", "Mathematics", "201", 1, 2),
            new SampleCourseSpec("sandbox:course:4", "sandbox:section:4", "SBX-BIO1", "Biology I", "Science", "202", 1, 3));

    // ---- Access Control ---------------------------------------------------------------------------------

    /**
     * Returns {@code true} when {@code actorUserId} is an active user holding either
     * {@code district.onboarding_manage} or {@code district.settings}.
     */
    public boolean hasAccess(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0) {
            return false;
        }
        Long count = JdbcClient.create(ds).sql("""
                        SELECT COUNT(*)
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.role_permissions AS rp ON rp.role_id = ura.role_id
                        JOIN dbo.users AS u ON u.id = ura.user_id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND u.status = N'active'
                          AND rp.permission_key IN (?, ?)
                        """)
                .params(actorUserId,
                        DistrictOnboardingModels.PERM_ONBOARDING_MANAGE,
                        DistrictOnboardingModels.PERM_DISTRICT_SETTINGS)
                .query(Long.class)
                .single();
        return count != null && count > 0;
    }

    /** Throws {@link OnboardingAccessDeniedException} if {@code actorUserId} lacks onboarding access. */
    public void requireAccess(DataSource ds, long actorUserId) {
        if (!hasAccess(ds, actorUserId)) {
            throw new OnboardingAccessDeniedException(
                    "Missing required permission: "
                            + DistrictOnboardingModels.PERM_ONBOARDING_MANAGE
                            + " or "
                            + DistrictOnboardingModels.PERM_DISTRICT_SETTINGS);
        }
    }

    // ---- 7-Stage Readiness Engine -----------------------------------------------------------------------

    /** Evaluates all 7 onboarding stages dynamically against live SQL Server tables. */
    public LaunchpadSnapshot loadLaunchpad(DataSource ds, long actorUserId) {
        requireAccess(ds, actorUserId);
        JdbcClient db = JdbcClient.create(ds);

        RawStateRow rawState = loadStateRow(db);
        Map<String, StageOverride> overrides = parseOverrides(rawState.stageOverridesJson());

        // Core live counts
        int schoolsCount = queryInt(db, "SELECT COUNT(*) FROM dbo.schools WHERE active = 1");
        int schoolYearsCount = queryInt(db, "SELECT COUNT(*) FROM dbo.school_years");
        int termsCount = queryInt(db, "SELECT COUNT(*) FROM dbo.terms");
        int staffCount = queryInt(db, """
                SELECT COUNT(DISTINCT u.id)
                FROM dbo.users AS u
                WHERE u.status = N'active'
                  AND (
                      EXISTS (
                          SELECT 1 FROM dbo.user_role_assignments AS ura
                          WHERE ura.user_id = u.id
                            AND ura.active = 1
                            AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                      )
                      OR EXISTS (
                          SELECT 1 FROM dbo.staff_profiles AS sp
                          WHERE sp.user_id = u.id AND sp.employment_status = N'active'
                      )
                      OR EXISTS (
                          SELECT 1 FROM dbo.section_teachers AS st
                          WHERE st.user_id = u.id AND st.active = 1
                      )
                  )
                """);
        int studentsCount = queryInt(db, "SELECT COUNT(*) FROM dbo.students WHERE status = N'active'");
        int guardiansCount = queryInt(db, "SELECT COUNT(*) FROM dbo.guardians");
        int householdsCount = queryInt(db, "SELECT COUNT(*) FROM dbo.households");
        int sectionsCount = queryInt(db, "SELECT COUNT(*) FROM dbo.sections WHERE active = 1");
        int schedulesCount = queryInt(db, "SELECT COUNT(*) FROM dbo.student_schedules WHERE status = N'active'");

        DataCounts counts = new DataCounts(
                schoolsCount,
                schoolYearsCount,
                termsCount,
                staffCount,
                studentsCount,
                guardiansCount,
                sectionsCount,
                schedulesCount);

        // Stage 1: Identity & Branding
        OnboardingStage stage1 = evaluateStage1Identity(db, overrides);

        // Stage 2: Buildings & Calendar
        OnboardingStage stage2 = evaluateStage2BuildingsAndCalendar(db, schoolsCount, termsCount, overrides);

        // Stage 3: Legacy Data Import
        OnboardingStage stage3 = evaluateStage3LegacyImport(
                staffCount, studentsCount, guardiansCount, householdsCount, sectionsCount, schedulesCount, overrides);

        // Stage 4: Academics & Attendance
        OnboardingStage stage4 = evaluateStage4AcademicsAndAttendance(db, overrides);

        // Stage 5: Communications, SSO & Integrations
        OnboardingStage stage5 = evaluateStage5CommsAndIntegrations(db, overrides);

        // Stage 6: Day-1 Rollout & Printing
        OnboardingStage stage6 = evaluateStage6Day1Rollout(db, studentsCount, schedulesCount, overrides);

        List<OnboardingStage> stages1To4 = List.of(stage1, stage2, stage3, stage4);
        int stage1To4Blockers = (int) stages1To4.stream()
                .flatMap(s -> s.checks().stream())
                .filter(c -> c.status() == CheckStatus.BLOCKER)
                .count();

        // Stage 7: Go-Live Sign-Off
        OnboardingStage stage7 = evaluateStage7GoLive(rawState.status(), rawState.sandboxMode(), stage1To4Blockers);

        List<OnboardingStage> stages = List.of(stage1, stage2, stage3, stage4, stage5, stage6, stage7);

        int completedStages = (int) stages.stream().filter(OnboardingStage::complete).count();
        int totalChecks = stages.stream().mapToInt(OnboardingStage::totalChecks).sum();
        int completedChecks = stages.stream().mapToInt(OnboardingStage::completedChecks).sum();
        int percentComplete = totalChecks == 0 ? 0 : (int) Math.round((completedChecks * 100.0) / totalChecks);
        int blockerCount = (int) stages.stream()
                .flatMap(s -> s.checks().stream())
                .filter(c -> c.status() == CheckStatus.BLOCKER)
                .count();

        OnboardingState state = new OnboardingState(
                rawState.status(),
                rawState.sandboxMode(),
                rawState.targetGoLiveDate(),
                rawState.implementationLead(),
                rawState.handoffNotes(),
                rawState.launchedAt());

        return new LaunchpadSnapshot(
                state,
                counts,
                completedStages,
                stages.size(),
                percentComplete,
                blockerCount,
                stages);
    }

    private OnboardingStage evaluateStage1Identity(JdbcClient db, Map<String, StageOverride> overrides) {
        DistrictIdentityRow district = db.sql("""
                        SELECT TOP (1) name, short_name, state_district_code, accent_color, terminology_json
                        FROM dbo.districts
                        ORDER BY id ASC
                        """)
                .query((rs, rowNum) -> new DistrictIdentityRow(
                        rs.getString("name"),
                        rs.getString("short_name"),
                        rs.getString("state_district_code"),
                        rs.getString("accent_color"),
                        rs.getString("terminology_json")))
                .optional()
                .orElse(null);

        boolean nameCustomized = district != null
                && district.name() != null
                && !district.name().isBlank()
                && !PLACEHOLDER_DISTRICT_NAMES.contains(district.name().trim().toLowerCase(Locale.ROOT));

        ReadinessCheck nameCheck = new ReadinessCheck(
                "identity.district_name",
                "District name & profile customized",
                nameCustomized ? CheckStatus.COMPLETE : CheckStatus.BLOCKER,
                nameCustomized
                        ? "Configured as \"" + district.name().trim() + "\"."
                        : "Set the official district name and branding profile before launch.",
                "/district/settings",
                "Edit district settings",
                false,
                null);

        boolean terminologyConfigured = district != null && hasNonEmptyJsonObject(district.terminologyJson());
        ReadinessCheck termCheck = buildOptionalCheck(
                "identity.terminology",
                "District terminology configured",
                terminologyConfigured,
                terminologyConfigured
                        ? "Custom district terminology labels saved."
                        : "Using standard K-12 labels. Customize or mark reviewed if defaults fit.",
                "/district/settings",
                "Configure terminology",
                true,
                overrides);

        int totalModules = queryInt(db, "SELECT COUNT(*) FROM dbo.district_modules");
        int enabledModules = queryInt(db, "SELECT COUNT(*) FROM dbo.district_modules WHERE enabled = 1");
        int reviewedModules = queryInt(db, "SELECT COUNT(*) FROM dbo.district_modules WHERE updated_by_user_id IS NOT NULL");
        boolean modulesReviewed = reviewedModules > 0;
        ReadinessCheck modulesCheck = buildOptionalCheck(
                "identity.modules",
                "Enabled modules reviewed",
                modulesReviewed,
                modulesReviewed
                        ? enabledModules + " of " + totalModules + " optional module(s) enabled and reviewed."
                        : enabledModules + " of " + totalModules + " optional module(s) enabled (default configuration).",
                "/district/settings/modules",
                "Review modules",
                true,
                overrides);

        return buildStage(
                1,
                "identity",
                "Identity & Branding",
                "Confirm district name, local K-12 terminology, and enabled workspace modules.",
                List.of(nameCheck, termCheck, modulesCheck));
    }

    private OnboardingStage evaluateStage2BuildingsAndCalendar(
            JdbcClient db, int activeSchools, int totalTerms, Map<String, StageOverride> overrides) {
        ReadinessCheck schoolsCheck = new ReadinessCheck(
                "buildings.schools",
                "At least one active school building",
                activeSchools >= 1 ? CheckStatus.COMPLETE : CheckStatus.BLOCKER,
                activeSchools >= 1
                        ? activeSchools + " active school building(s) configured."
                        : "Add or import at least one active school building.",
                "/district/settings/schools",
                "Manage schools",
                false,
                null);

        CurrentYearRow currentYear = db.sql("""
                        SELECT TOP (1) id, name, starts_on, ends_on
                        FROM dbo.school_years
                        WHERE is_current = 1
                        ORDER BY id DESC
                        """)
                .query((rs, rowNum) -> new CurrentYearRow(
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getObject("starts_on", LocalDate.class),
                        rs.getObject("ends_on", LocalDate.class)))
                .optional()
                .orElse(null);

        ReadinessCheck yearCheck = new ReadinessCheck(
                "buildings.school_year",
                "Current school year configured",
                currentYear != null ? CheckStatus.COMPLETE : CheckStatus.BLOCKER,
                currentYear != null
                        ? "Current school year: " + currentYear.name() + "."
                        : "Create a school year and mark it as current.",
                "/district/calendar/years",
                "Configure school years",
                false,
                null);

        int yearTerms = currentYear != null
                ? queryInt(db, "SELECT COUNT(*) FROM dbo.terms WHERE school_year_id = ?", currentYear.id())
                : totalTerms;
        ReadinessCheck termsCheck = new ReadinessCheck(
                "buildings.terms",
                "At least one marking period or term",
                yearTerms >= 1 ? CheckStatus.COMPLETE : CheckStatus.BLOCKER,
                yearTerms >= 1
                        ? yearTerms + " marking period(s) defined for the active year."
                        : "Add at least one semester, trimester, or quarter term.",
                "/district/calendar/years",
                "Add marking periods",
                false,
                null);

        // 1900-01-01 was Monday -> DATEDIFF % 7 in 0..4 is Monday..Friday regardless of @@DATEFIRST.
        int weekdayCalendarDays = currentYear != null
                ? queryInt(db, """
                        SELECT COUNT(*)
                        FROM dbo.calendar_days
                        WHERE school_year_id = ?
                          AND day_type IN (
                              N'instructional', N'half_day', N'count_day',
                              N'pd_counted', N'delayed_start', N'early_release_weather'
                          )
                          AND ((DATEDIFF(DAY, '19000101', calendar_date) % 7) + 7) % 7 < 5
                        """, currentYear.id())
                : 0;
        ReadinessCheck calendarCheck = new ReadinessCheck(
                "buildings.calendar_days",
                "Weekday instructional calendar days generated",
                weekdayCalendarDays >= 1 ? CheckStatus.COMPLETE : CheckStatus.BLOCKER,
                weekdayCalendarDays >= 1
                        ? weekdayCalendarDays + " weekday instructional calendar day(s) generated."
                        : "Generate weekday instructional calendar days for the current school year.",
                "/district/calendar",
                "Generate calendar days",
                false,
                null);

        return buildStage(
                2,
                "buildings_calendar",
                "Buildings & Calendar",
                "Set up active school buildings, the current school year, marking periods, and instructional calendar days.",
                List.of(schoolsCheck, yearCheck, termsCheck, calendarCheck));
    }

    private OnboardingStage evaluateStage3LegacyImport(
            int staffCount,
            int studentsCount,
            int guardiansCount,
            int householdsCount,
            int sectionsCount,
            int schedulesCount,
            Map<String, StageOverride> overrides) {
        ReadinessCheck staffCheck = new ReadinessCheck(
                "import.staff",
                "At least one active staff member or teacher",
                staffCount >= 1 ? CheckStatus.COMPLETE : CheckStatus.BLOCKER,
                staffCount >= 1
                        ? staffCount + " active staff member(s) on file."
                        : "Import or add at least one active staff member or teacher.",
                "/district/onboarding/import",
                "Import staff",
                false,
                null);

        ReadinessCheck studentsCheck = new ReadinessCheck(
                "import.students",
                "At least one active student",
                studentsCount >= 1 ? CheckStatus.COMPLETE : CheckStatus.BLOCKER,
                studentsCount >= 1
                        ? studentsCount + " active student(s) enrolled."
                        : "Import or enroll at least one active student.",
                "/district/onboarding/import",
                "Import students",
                false,
                null);

        boolean hasFamilies = guardiansCount >= 1 || householdsCount >= 1;
        ReadinessCheck guardiansCheck = buildOptionalCheck(
                "import.guardians",
                "Guardian and household contacts imported",
                hasFamilies,
                hasFamilies
                        ? guardiansCount + " guardian(s) and " + householdsCount + " household(s) on file."
                        : "No guardian or household contacts imported yet (optional; can be skipped for initial launch).",
                "/district/onboarding/import",
                "Import guardians",
                true,
                overrides);

        ReadinessCheck sectionsCheck = new ReadinessCheck(
                "import.sections",
                "At least one scheduled section",
                sectionsCount >= 1 ? CheckStatus.COMPLETE : CheckStatus.BLOCKER,
                sectionsCount >= 1
                        ? sectionsCount + " active section(s) with " + schedulesCount + " active student schedule(s)."
                        : "Import or create at least one active class section.",
                "/district/onboarding/import",
                "Import schedules",
                false,
                null);

        return buildStage(
                3,
                "legacy_import",
                "Legacy Data Import",
                "Import staff, active students, family contacts, and scheduled sections from your prior student system.",
                List.of(staffCheck, studentsCheck, guardiansCheck, sectionsCheck));
    }

    private OnboardingStage evaluateStage4AcademicsAndAttendance(JdbcClient db, Map<String, StageOverride> overrides) {
        int gradingScales = queryInt(db, "SELECT COUNT(*) FROM dbo.grading_scales");
        ReadinessCheck scalesCheck = new ReadinessCheck(
                "academics.grading_scales",
                "At least one grading scale configured",
                gradingScales >= 1 ? CheckStatus.COMPLETE : CheckStatus.BLOCKER,
                gradingScales >= 1
                        ? gradingScales + " grading scale(s) configured."
                        : "Create a district or school grading scale before teachers post marks.",
                "/district/grading-setup",
                "Configure grading scales",
                false,
                null);

        int attendanceCodes = queryInt(db, "SELECT COUNT(*) FROM dbo.attendance_codes WHERE active = 1");
        ReadinessCheck codesCheck = new ReadinessCheck(
                "academics.attendance_codes",
                "Active attendance codes configured",
                attendanceCodes >= 1 ? CheckStatus.COMPLETE : CheckStatus.BLOCKER,
                attendanceCodes >= 1
                        ? attendanceCodes + " active attendance code(s) ready."
                        : "Activate at least one attendance code.",
                "/district/attendance-codes",
                "Review attendance codes",
                false,
                null);

        int bellPeriods = queryInt(db, """
                SELECT COUNT(*)
                FROM dbo.bell_periods AS bp
                JOIN dbo.bell_schedules AS bs ON bs.id = bp.bell_schedule_id
                WHERE bs.active = 1
                """);
        ReadinessCheck bellsCheck = new ReadinessCheck(
                "academics.bell_periods",
                "Bell schedule periods configured",
                bellPeriods >= 1 ? CheckStatus.COMPLETE : CheckStatus.BLOCKER,
                bellPeriods >= 1
                        ? bellPeriods + " active bell period(s) configured."
                        : "Add bell schedule periods for your school buildings.",
                "/scheduling",
                "Configure bell schedules",
                false,
                null);

        return buildStage(
                4,
                "academics_attendance",
                "Academics & Attendance",
                "Verify grading scales, attendance codes, and bell schedule periods before teachers take roll.",
                List.of(scalesCheck, codesCheck, bellsCheck));
    }

    private OnboardingStage evaluateStage5CommsAndIntegrations(JdbcClient db, Map<String, StageOverride> overrides) {
        int smtpConfigured = queryInt(db, """
                SELECT COUNT(*)
                FROM dbo.comms_provider_configs
                WHERE provider_type = N'smtp'
                  AND enabled = 1
                  AND host IS NOT NULL
                  AND LEN(LTRIM(RTRIM(host))) > 0
                """);
        ReadinessCheck smtpCheck = buildOptionalCheck(
                "comms.smtp",
                "SMTP email provider configured",
                smtpConfigured >= 1,
                smtpConfigured >= 1
                        ? "District SMTP email provider enabled."
                        : "Configure SMTP relay credentials so sign-in codes and family notices deliver reliably.",
                "/district/communications",
                "Configure email",
                false,
                overrides);

        int passkeyReviewed = queryInt(db,
                "SELECT COUNT(*) FROM dbo.district_passkey_policies WHERE updated_by_user_id IS NOT NULL");
        int activeOidc = queryInt(db, "SELECT COUNT(*) FROM dbo.district_oidc_configs WHERE enabled = 1");
        int activePasskeys = queryInt(db, "SELECT COUNT(*) FROM dbo.user_passkeys WHERE revoked_at IS NULL");
        boolean signinReviewed = passkeyReviewed > 0 || activeOidc > 0 || activePasskeys > 0;
        ReadinessCheck signinCheck = buildOptionalCheck(
                "comms.signin_policy",
                "Passkey & sign-in policy reviewed",
                signinReviewed,
                signinReviewed
                        ? activeOidc + " SSO provider(s) enabled; " + activePasskeys + " active passkey(s) enrolled."
                        : "Review passkey and SSO sign-in settings for district staff.",
                "/district/security/passkeys",
                "Review sign-in policy",
                false,
                overrides);

        int activeIntegrations = queryInt(db,
                "SELECT COUNT(*) FROM dbo.integration_connections WHERE status IN (N'connected', N'attention')");
        ReadinessCheck integrationsCheck = buildOptionalCheck(
                "comms.integrations",
                "Regional Data Hub & integrations checked",
                activeIntegrations >= 1,
                activeIntegrations >= 1
                        ? activeIntegrations + " integration connection(s) configured."
                        : "No external integrations connected yet (optional).",
                "/integrations",
                "Open Integration Hub",
                true,
                overrides);

        return buildStage(
                5,
                "comms_sso_integrations",
                "Communications, SSO & Integrations",
                "Configure outbound email delivery, review sign-in security policy, and check regional data integrations.",
                List.of(smtpCheck, signinCheck, integrationsCheck));
    }

    private OnboardingStage evaluateStage6Day1Rollout(
            JdbcClient db, int activeStudents, int activeSchedules, Map<String, StageOverride> overrides) {
        int assignedStaffRoles = queryInt(db, """
                SELECT COUNT(DISTINCT ura.user_id)
                FROM dbo.user_role_assignments AS ura
                JOIN dbo.roles AS r ON r.id = ura.role_id
                JOIN dbo.users AS u ON u.id = ura.user_id
                WHERE ura.active = 1
                  AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                  AND u.status = N'active'
                  AND r.role_key <> N'district_admin'
                """);
        ReadinessCheck staffRolesCheck = buildOptionalCheck(
                "rollout.staff_roles",
                "Staff roles assigned",
                assignedStaffRoles >= 1,
                assignedStaffRoles >= 1
                        ? assignedStaffRoles + " school staff/teacher user(s) assigned active roles."
                        : "Assign building admin, registrar, clerk, and teacher roles before Day 1.",
                "/staff",
                "Manage staff roles",
                false,
                overrides);

        int studentPortalLogins = queryInt(db, "SELECT COUNT(*) FROM dbo.student_portal_accounts WHERE enabled = 1");
        boolean studentReady = studentPortalLogins >= 1;
        String studentDetail = studentReady
                ? studentPortalLogins + " student portal login(s) enabled; First Day Sheets ready."
                : (activeStudents >= 1 && activeSchedules >= 1
                        ? "0 student portal logins enabled; First Day Sheets are ready to print for scheduled students."
                        : "Provision student portal logins or print First Day Sheets once schedules are loaded.");
        ReadinessCheck studentAccessCheck = buildOptionalCheck(
                "rollout.student_access",
                "Student Portal logins or First Day Sheets ready",
                studentReady,
                studentDetail,
                studentReady || activeSchedules == 0 ? "/portals/invitations/students" : "/printing?tab=first-day",
                studentReady || activeSchedules == 0 ? "Student portal logins" : "Print First Day Sheets",
                false,
                overrides);

        int guardianInvites = queryInt(db,
                "SELECT COUNT(*) FROM dbo.guardian_invitations WHERE status IN (N'pending', N'claimed')");
        int linkedGuardians = queryInt(db, "SELECT COUNT(*) FROM dbo.guardians WHERE user_id IS NOT NULL");
        boolean guardiansReady = guardianInvites >= 1 || linkedGuardians >= 1;
        ReadinessCheck guardianInvitesCheck = buildOptionalCheck(
                "rollout.guardian_invites",
                "Guardian portal invitations ready",
                guardiansReady,
                guardiansReady
                        ? guardianInvites + " invitation(s) issued; " + linkedGuardians + " guardian account(s) linked."
                        : "Generate family portal invitations when ready (optional).",
                "/portals/invitations",
                "Manage guardian invites",
                true,
                overrides);

        return buildStage(
                6,
                "day1_rollout",
                "Day-1 Rollout & Printing",
                "Confirm staff role assignments, student portal accounts or First Day Sheets, and family invitations.",
                List.of(staffRolesCheck, studentAccessCheck, guardianInvitesCheck));
    }

    private OnboardingStage evaluateStage7GoLive(LaunchStatus status, boolean sandboxMode, int stage1To4Blockers) {
        ReadinessCheck blockersCheck = new ReadinessCheck(
                "golive.zero_blockers",
                "Zero critical blockers in Stages 1–4",
                stage1To4Blockers == 0 ? CheckStatus.COMPLETE : CheckStatus.ACTION_NEEDED,
                stage1To4Blockers == 0
                        ? "All critical setup requirements in Stages 1–4 are complete."
                        : stage1To4Blockers + " critical blocker(s) remain in Stages 1–4.",
                "/district/onboarding",
                "Review blockers",
                false,
                null);

        ReadinessCheck sandboxCheck = new ReadinessCheck(
                "golive.sandbox_cleared",
                "Sandbox Mode cleared",
                !sandboxMode ? CheckStatus.COMPLETE : CheckStatus.BLOCKER,
                !sandboxMode
                        ? "Sandbox Mode is off; district holds live configuration only."
                        : "Sandbox Mode is active. Clear sample sandbox data before going live.",
                "/district/onboarding#sandbox",
                "Clear Sandbox Mode",
                false,
                null);

        ReadinessCheck liveCheck = new ReadinessCheck(
                "golive.district_live",
                "District marked Live",
                status == LaunchStatus.LIVE ? CheckStatus.COMPLETE : CheckStatus.ACTION_NEEDED,
                status == LaunchStatus.LIVE
                        ? "District launch sign-off completed."
                        : "Complete sign-off to mark this district Live.",
                "/district/onboarding#go-live",
                "Mark district live",
                false,
                null);

        return buildStage(
                7,
                "go_live",
                "Go-Live Sign-Off",
                "Verify all critical blockers are resolved, clear Sandbox Mode, and mark the district live.",
                List.of(blockersCheck, sandboxCheck, liveCheck));
    }

    private static ReadinessCheck buildOptionalCheck(
            String key,
            String label,
            boolean satisfied,
            String detail,
            String actionHref,
            String actionLabel,
            boolean optional,
            Map<String, StageOverride> overrides) {
        if (satisfied) {
            return new ReadinessCheck(key, label, CheckStatus.COMPLETE, detail, actionHref, actionLabel, optional, null);
        }
        StageOverride ov = overrides.get(key);
        if (ov != null && ov.skipped()) {
            return new ReadinessCheck(
                    key, label, CheckStatus.SKIPPED, detail, actionHref, actionLabel, optional, ov.note());
        }
        return new ReadinessCheck(key, label, CheckStatus.ACTION_NEEDED, detail, actionHref, actionLabel, optional, null);
    }

    private static OnboardingStage buildStage(
            int number, String key, String title, String description, List<ReadinessCheck> checks) {
        int completed = (int) checks.stream()
                .filter(c -> c.status() == CheckStatus.COMPLETE || c.status() == CheckStatus.SKIPPED)
                .count();
        boolean complete = completed == checks.size();
        return new OnboardingStage(number, key, title, description, complete, completed, checks.size(), checks);
    }

    // ---- Plan & Override Mutations ----------------------------------------------------------------------

    /** Updates target go-live date, implementation lead, and handoff notes on the singleton state row. */
    public void updatePlan(DataSource ds, long actorUserId, UpdatePlanCommand cmd) {
        requireAccess(ds, actorUserId);
        Objects.requireNonNull(cmd, "cmd");

        String lead = trimToNull(cmd.implementationLead());
        String notes = trimToNull(cmd.handoffNotes());
        if (lead != null && lead.length() > MAX_LEAD_LENGTH) {
            throw new OnboardingValidationException(
                    "Implementation lead must be " + MAX_LEAD_LENGTH + " characters or fewer.");
        }
        if (notes != null && notes.length() > MAX_NOTES_LENGTH) {
            throw new OnboardingValidationException(
                    "Handoff notes must be " + MAX_NOTES_LENGTH + " characters or fewer.");
        }

        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                ensureSingletonStateRow(conn);
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.district_onboarding_state
                           SET target_go_live_date = ?,
                               implementation_lead = ?,
                               handoff_notes = ?,
                               updated_by_user_id = ?,
                               updated_at = SYSUTCDATETIME()
                         WHERE id = 1
                        """)) {
                    if (cmd.targetGoLiveDate() == null) {
                        ps.setNull(1, Types.DATE);
                    } else {
                        ps.setDate(1, Date.valueOf(cmd.targetGoLiveDate()));
                    }
                    setNullableString(ps, 2, lead);
                    setNullableString(ps, 3, notes);
                    ps.setLong(4, actorUserId);
                    ps.executeUpdate();
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update district onboarding plan", e);
        }
    }

    /** Records or clears an administrator skip/override note for a non-blocking readiness check. */
    public void setStageOverride(DataSource ds, long actorUserId, String checkKey, boolean skipped, String note) {
        requireAccess(ds, actorUserId);

        String cleanKey = trimToNull(checkKey);
        if (cleanKey == null || !ALL_CHECK_KEYS.contains(cleanKey)) {
            throw new OnboardingValidationException("Unknown onboarding readiness check key: " + checkKey);
        }
        if (skipped && !OVERRIDABLE_CHECK_KEYS.contains(cleanKey)) {
            throw new OnboardingValidationException("Required launch check '" + cleanKey + "' cannot be skipped.");
        }
        String cleanNote = trimToNull(note);
        if (cleanNote != null && cleanNote.length() > MAX_OVERRIDE_NOTE_LENGTH) {
            throw new OnboardingValidationException(
                    "Override note must be " + MAX_OVERRIDE_NOTE_LENGTH + " characters or fewer.");
        }

        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                ensureSingletonStateRow(conn);
                String currentJson = "{}";
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT stage_overrides_json FROM dbo.district_onboarding_state WHERE id = 1");
                        ResultSet rs = ps.executeQuery()) {
                    if (rs.next() && rs.getString(1) != null) {
                        currentJson = rs.getString(1);
                    }
                }

                Map<String, Object> map = parseOverrideMap(currentJson);
                if (skipped) {
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("skipped", true);
                    if (cleanNote != null) {
                        entry.put("note", cleanNote);
                    }
                    entry.put("updatedByUserId", actorUserId);
                    entry.put("updatedAt", Instant.now().toString());
                    map.put(cleanKey, entry);
                } else {
                    map.remove(cleanKey);
                }

                String updatedJson = JSON.writeValueAsString(map);
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.district_onboarding_state
                           SET stage_overrides_json = ?,
                               updated_by_user_id = ?,
                               updated_at = SYSUTCDATETIME()
                         WHERE id = 1
                        """)) {
                    ps.setString(1, updatedJson);
                    ps.setLong(2, actorUserId);
                    ps.executeUpdate();
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update onboarding stage override", e);
        }
    }

    // ---- Sandbox Mode -----------------------------------------------------------------------------------

    /**
     * Idempotently seeds realistic sandbox sample data tagged with {@code sandbox:} in
     * {@code dbo.onboarding_external_ids} and turns on {@code sandbox_mode = 1}.
     * Refuses when the district is already {@link LaunchStatus#LIVE} or has committed import jobs.
     */
    public void loadSandboxData(DataSource ds, long actorUserId) {
        requireAccess(ds, actorUserId);
        JdbcClient db = JdbcClient.create(ds);

        RawStateRow state = loadStateRow(db);
        if (state.status() == LaunchStatus.LIVE) {
            throw new OnboardingValidationException("Cannot load Sandbox Mode data after the district is marked live.");
        }
        int committedImports = queryInt(
                db, "SELECT COUNT(*) FROM dbo.onboarding_import_jobs WHERE status = N'committed'");
        if (committedImports > 0) {
            throw new OnboardingValidationException(
                    "Cannot load Sandbox Mode data after live import jobs have been committed.");
        }

        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                boolean manageTx = conn.getAutoCommit();
                if (manageTx) {
                    conn.setAutoCommit(false);
                }
                try {
                    ensureSingletonStateRow(conn);

                    long districtId = requireDistrictId(conn);

                    // 1. Two sample schools
                    long school1Id = ensureSandboxSchool(conn, districtId, "sandbox:school:1", "Maple Grove Elementary", "SBX01");
                    long school2Id = ensureSandboxSchool(conn, districtId, "sandbox:school:2", "Pinecrest High School", "SBX02");
                    long[] schoolIds = {school1Id, school2Id};

                    // 2. School year + 2 terms if none exist
                    CurrentYearRow year = ensureSandboxSchoolYearIfNone(conn);
                    long[] termIds = ensureSandboxTermsIfNone(conn, year);
                    long primaryTermId = termIds[0];

                    // 3. Bell schedules & periods for the two sandbox schools
                    long bellPeriod1Id = ensureSandboxBellPeriod(conn, school1Id, year.id(), "sandbox:bell_period:1");
                    long bellPeriod2Id = ensureSandboxBellPeriod(conn, school2Id, year.id(), "sandbox:bell_period:2");
                    long[] bellPeriodIds = {bellPeriod1Id, bellPeriod2Id};

                    // 4. Four sample staff + role assignments + staff profiles
                    long[] staffIds = new long[SANDBOX_STAFF.size()];
                    for (int i = 0; i < SANDBOX_STAFF.size(); i++) {
                        SampleStaffSpec spec = SANDBOX_STAFF.get(i);
                        staffIds[i] = ensureSandboxStaff(conn, spec, schoolIds[spec.schoolIndex()]);
                    }

                    // 5. Eight sample households & guardians
                    long[] householdIds = new long[SANDBOX_GUARDIANS.size()];
                    long[] guardianIds = new long[SANDBOX_GUARDIANS.size()];
                    for (int i = 0; i < SANDBOX_GUARDIANS.size(); i++) {
                        SampleGuardianSpec spec = SANDBOX_GUARDIANS.get(i);
                        householdIds[i] = ensureSandboxHousehold(conn, spec);
                        guardianIds[i] = ensureSandboxGuardian(conn, spec, householdIds[i]);
                    }

                    // 6. Fifteen sample students + enrollments + family links
                    long[] studentIds = new long[SANDBOX_STUDENTS.size()];
                    long[] enrollmentIds = new long[SANDBOX_STUDENTS.size()];
                    for (int i = 0; i < SANDBOX_STUDENTS.size(); i++) {
                        SampleStudentSpec spec = SANDBOX_STUDENTS.get(i);
                        long schoolId = schoolIds[spec.schoolIndex()];
                        studentIds[i] = ensureSandboxStudent(conn, spec, schoolId);
                        enrollmentIds[i] = ensureSandboxEnrollment(conn, studentIds[i], schoolId, year, spec.gradeLevel());
                        SampleGuardianSpec guardianSpec = SANDBOX_GUARDIANS.get(spec.householdIndex());
                        ensureHouseholdStudentLink(conn, householdIds[spec.householdIndex()], studentIds[i]);
                        ensureStudentGuardianLink(
                                conn, studentIds[i], guardianIds[spec.householdIndex()], guardianSpec.relationship());
                    }

                    // 7. Four sample courses + 4 sample sections + section teachers + student schedules
                    long[] sectionIds = new long[SANDBOX_COURSES.size()];
                    for (int i = 0; i < SANDBOX_COURSES.size(); i++) {
                        SampleCourseSpec spec = SANDBOX_COURSES.get(i);
                        long schoolId = schoolIds[spec.schoolIndex()];
                        long courseId = ensureSandboxCourse(conn, districtId, schoolId, spec);
                        sectionIds[i] = ensureSandboxSection(
                                conn, year.id(), primaryTermId, schoolId, courseId,
                                bellPeriodIds[spec.schoolIndex()], spec);
                        ensureSectionTeacher(conn, sectionIds[i], staffIds[spec.teacherIndex()]);
                    }

                    // Schedule every sandbox student into both sections at their school
                    for (int i = 0; i < SANDBOX_STUDENTS.size(); i++) {
                        SampleStudentSpec spec = SANDBOX_STUDENTS.get(i);
                        int baseSection = spec.schoolIndex() == 0 ? 0 : 2;
                        ensureStudentSchedule(conn, studentIds[i], sectionIds[baseSection], enrollmentIds[i], year.startsOn());
                        ensureStudentSchedule(conn, studentIds[i], sectionIds[baseSection + 1], enrollmentIds[i], year.startsOn());
                    }

                    // 8. Flip sandbox_mode = 1
                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE dbo.district_onboarding_state
                               SET sandbox_mode = 1,
                                   updated_by_user_id = ?,
                                   updated_at = SYSUTCDATETIME()
                             WHERE id = 1
                            """)) {
                        ps.setLong(1, actorUserId);
                        ps.executeUpdate();
                    }

                    if (manageTx) {
                        conn.commit();
                    }
                } catch (Exception e) {
                    if (manageTx) {
                        try {
                            conn.rollback();
                        } catch (SQLException rollbackEx) {
                            e.addSuppressed(rollbackEx);
                        }
                    }
                    if (e instanceof OnboardingValidationException ove) {
                        throw ove;
                    }
                    if (e instanceof SQLException se) {
                        throw se;
                    }
                    throw new IllegalStateException("Failed to load Sandbox Mode data", e);
                } finally {
                    if (manageTx) {
                        conn.setAutoCommit(true);
                    }
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to load Sandbox Mode data", e);
        }
    }

    /**
     * Cleanly deletes ONLY {@code sandbox:}-tagged records in safe reverse-FK order and resets
     * {@code sandbox_mode = 0}. Strictly requires {@code sandbox_mode == true} and {@code status != LIVE}.
     */
    public void clearSandboxData(DataSource ds, long actorUserId) {
        requireAccess(ds, actorUserId);
        JdbcClient db = JdbcClient.create(ds);

        RawStateRow state = loadStateRow(db);
        if (state.status() == LaunchStatus.LIVE) {
            throw new OnboardingValidationException("Cannot clear Sandbox Mode data after the district is marked live.");
        }
        if (!state.sandboxMode()) {
            throw new OnboardingValidationException("Sandbox Mode is not currently active.");
        }

        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                boolean manageTx = conn.getAutoCommit();
                if (manageTx) {
                    conn.setAutoCommit(false);
                }
                try {
                    Map<String, List<Long>> tagged = loadSandboxTaggedIds(conn);
                    List<Long> sectionIds = tagged.getOrDefault("section", List.of());
                    List<Long> courseIds = tagged.getOrDefault("course", List.of());
                    List<Long> studentIds = tagged.getOrDefault("student", List.of());
                    List<Long> guardianIds = tagged.getOrDefault("guardian", List.of());
                    List<Long> householdIds = tagged.getOrDefault("household", List.of());
                    List<Long> staffIds = tagged.getOrDefault("staff", List.of());
                    List<Long> bellPeriodIds = tagged.getOrDefault("bell_period", List.of());
                    List<Long> termIds = tagged.getOrDefault("term", List.of());
                    List<Long> schoolYearIds = tagged.getOrDefault("school_year", List.of());
                    List<Long> schoolIds = tagged.getOrDefault("school", List.of());

                    // Safe reverse-FK deletion order (strictly sandbox:-tagged entities only)
                    deleteByIds(conn, "DELETE FROM dbo.student_schedules WHERE student_id IN ", studentIds);
                    deleteByIds(conn, "DELETE FROM dbo.student_schedules WHERE section_id IN ", sectionIds);
                    deleteByIds(conn, "DELETE FROM dbo.section_teachers WHERE section_id IN ", sectionIds);
                    deleteByIds(conn, "DELETE FROM dbo.section_teachers WHERE user_id IN ", staffIds);
                    deleteByIds(conn, "DELETE FROM dbo.sections WHERE id IN ", sectionIds);
                    deleteByIds(conn, "DELETE FROM dbo.courses WHERE id IN ", courseIds);

                    deleteByIds(conn, "DELETE FROM dbo.student_guardians WHERE student_id IN ", studentIds);
                    deleteByIds(conn, "DELETE FROM dbo.student_guardians WHERE guardian_id IN ", guardianIds);
                    deleteByIds(conn, "DELETE FROM dbo.household_members WHERE student_id IN ", studentIds);
                    deleteByIds(conn, "DELETE FROM dbo.household_members WHERE guardian_id IN ", guardianIds);
                    deleteByIds(conn, "DELETE FROM dbo.household_members WHERE household_id IN ", householdIds);
                    deleteByIds(conn, "DELETE FROM dbo.enrollments WHERE student_id IN ", studentIds);
                    deleteByIds(conn, "DELETE FROM dbo.students WHERE id IN ", studentIds);
                    deleteByIds(conn, "DELETE FROM dbo.guardians WHERE id IN ", guardianIds);
                    deleteByIds(conn, "DELETE FROM dbo.households WHERE id IN ", householdIds);

                    deleteByIds(conn, "DELETE FROM dbo.staff_profiles WHERE user_id IN ", staffIds);
                    deleteByIds(conn, "DELETE FROM dbo.user_role_assignments WHERE user_id IN ", staffIds);
                    deleteByIds(conn, "DELETE FROM dbo.user_school_scopes WHERE user_id IN ", staffIds);
                    deleteByIds(conn, "DELETE FROM dbo.users WHERE id IN ", staffIds);

                    deleteByIds(conn, "DELETE FROM dbo.bell_periods WHERE id IN ", bellPeriodIds);
                    if (!schoolIds.isEmpty()) {
                        deleteByIds(
                                conn,
                                "DELETE FROM dbo.bell_schedules WHERE NOT EXISTS ("
                                        + "SELECT 1 FROM dbo.bell_periods bp WHERE bp.bell_schedule_id = dbo.bell_schedules.id"
                                        + ") AND school_id IN ",
                                schoolIds);
                    }

                    deleteByIds(conn, "DELETE FROM dbo.terms WHERE id IN ", termIds);
                    deleteByIds(conn, "DELETE FROM dbo.calendar_days WHERE school_year_id IN ", schoolYearIds);
                    deleteByIds(conn, "DELETE FROM dbo.school_years WHERE id IN ", schoolYearIds);
                    deleteByIds(conn, "DELETE FROM dbo.schools WHERE id IN ", schoolIds);

                    try (PreparedStatement ps = conn.prepareStatement(
                            "DELETE FROM dbo.onboarding_external_ids WHERE external_id LIKE N'sandbox:%'")) {
                        ps.executeUpdate();
                    }

                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE dbo.district_onboarding_state
                               SET sandbox_mode = 0,
                                   updated_by_user_id = ?,
                                   updated_at = SYSUTCDATETIME()
                             WHERE id = 1
                            """)) {
                        ps.setLong(1, actorUserId);
                        ps.executeUpdate();
                    }

                    if (manageTx) {
                        conn.commit();
                    }
                } catch (Exception e) {
                    if (manageTx) {
                        try {
                            conn.rollback();
                        } catch (SQLException rollbackEx) {
                            e.addSuppressed(rollbackEx);
                        }
                    }
                    if (e instanceof OnboardingValidationException ove) {
                        throw ove;
                    }
                    if (e instanceof SQLException se) {
                        throw se;
                    }
                    throw new IllegalStateException("Failed to clear Sandbox Mode data", e);
                } finally {
                    if (manageTx) {
                        conn.setAutoCommit(true);
                    }
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to clear Sandbox Mode data", e);
        }
    }

    // ---- Go-Live Sign-Off & Reopen ----------------------------------------------------------------------

    /**
     * Marks the district as {@link LaunchStatus#LIVE} once Sandbox Mode is cleared and all required
     * checks in Stages 1–4 have zero critical blockers.
     */
    public void markDistrictLive(DataSource ds, long actorUserId) {
        requireAccess(ds, actorUserId);
        LaunchpadSnapshot snapshot = loadLaunchpad(ds, actorUserId);

        if (snapshot.state().sandboxMode()) {
            throw new OnboardingValidationException(
                    "Cannot mark the district live while Sandbox Mode is active. Clear sandbox data first.");
        }
        long requiredBlockers = snapshot.stages().stream()
                .filter(s -> s.number() >= 1 && s.number() <= 4)
                .flatMap(s -> s.checks().stream())
                .filter(c -> c.status() == CheckStatus.BLOCKER)
                .count();
        if (requiredBlockers > 0) {
            throw new OnboardingValidationException(
                    "Cannot mark the district live with "
                            + requiredBlockers
                            + " critical blocker(s) remaining in Stages 1–4.");
        }

        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                ensureSingletonStateRow(conn);
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.district_onboarding_state
                           SET status = N'live',
                               launched_at = SYSUTCDATETIME(),
                               launched_by_user_id = ?,
                               updated_by_user_id = ?,
                               updated_at = SYSUTCDATETIME()
                         WHERE id = 1
                        """)) {
                    ps.setLong(1, actorUserId);
                    ps.setLong(2, actorUserId);
                    ps.executeUpdate();
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to mark district live", e);
        }
    }

    /** Reopens onboarding setup ({@code status = 'in_setup'}) while keeping {@code sandbox_mode = 0}. */
    public void reopenSetup(DataSource ds, long actorUserId) {
        requireAccess(ds, actorUserId);
        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                ensureSingletonStateRow(conn);
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.district_onboarding_state
                           SET status = N'in_setup',
                               sandbox_mode = 0,
                               updated_by_user_id = ?,
                               updated_at = SYSUTCDATETIME()
                         WHERE id = 1
                        """)) {
                    ps.setLong(1, actorUserId);
                    ps.executeUpdate();
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to reopen district onboarding setup", e);
        }
    }

    // ---- Sandbox Entity Helpers -------------------------------------------------------------------------

    private static long ensureSandboxSchool(
            Connection conn, long districtId, String extId, String name, String stateCode) throws SQLException {
        Long existing = findVerifiedExternalId(conn, "school", extId, "dbo.schools");
        if (existing != null) {
            return existing;
        }
        long id = insertReturningId(conn,
                "INSERT INTO dbo.schools (district_id, name, state_school_code, active) VALUES (?, ?, ?, 1)",
                ps -> {
                    ps.setLong(1, districtId);
                    ps.setString(2, name);
                    ps.setString(3, stateCode);
                });
        upsertExternalId(conn, "school", extId, id);
        return id;
    }

    private static CurrentYearRow ensureSandboxSchoolYearIfNone(Connection conn) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                        SELECT TOP (1) id, name, starts_on, ends_on
                        FROM dbo.school_years
                        ORDER BY is_current DESC, id DESC
                        """);
                ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                return new CurrentYearRow(
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getObject("starts_on", LocalDate.class),
                        rs.getObject("ends_on", LocalDate.class));
            }
        }
        LocalDate startsOn = LocalDate.of(2026, 9, 1);
        LocalDate endsOn = LocalDate.of(2027, 6, 15);
        long id = insertReturningId(conn,
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (?, ?, ?, 1)",
                ps -> {
                    ps.setString(1, "2026-2027");
                    ps.setDate(2, Date.valueOf(startsOn));
                    ps.setDate(3, Date.valueOf(endsOn));
                });
        upsertExternalId(conn, "school_year", "sandbox:school_year:1", id);

        // Seed 5 weekday instructional calendar days for the sandbox school year (Tue Sep 1 – Mon Sep 7, 2026)
        List<LocalDate> sampleWeekdays = List.of(
                LocalDate.of(2026, 9, 1),
                LocalDate.of(2026, 9, 2),
                LocalDate.of(2026, 9, 3),
                LocalDate.of(2026, 9, 4),
                LocalDate.of(2026, 9, 7));
        try (PreparedStatement ps = conn.prepareStatement("""
                IF NOT EXISTS (
                    SELECT 1 FROM dbo.calendar_days
                    WHERE school_year_id = ? AND school_id IS NULL AND calendar_date = ?
                )
                INSERT INTO dbo.calendar_days (school_year_id, school_id, calendar_date, day_type, instructional_minutes)
                VALUES (?, NULL, ?, N'instructional', 375)
                """)) {
            for (LocalDate day : sampleWeekdays) {
                ps.setLong(1, id);
                ps.setDate(2, Date.valueOf(day));
                ps.setLong(3, id);
                ps.setDate(4, Date.valueOf(day));
                ps.executeUpdate();
            }
        }
        return new CurrentYearRow(id, "2026-2027", startsOn, endsOn);
    }

    private static long[] ensureSandboxTermsIfNone(Connection conn, CurrentYearRow year) throws SQLException {
        List<Long> existingTerms = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id FROM dbo.terms WHERE school_year_id = ? ORDER BY is_current DESC, starts_on ASC, id ASC")) {
            ps.setLong(1, year.id());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    existingTerms.add(rs.getLong(1));
                }
            }
        }
        if (!existingTerms.isEmpty()) {
            long first = existingTerms.getFirst();
            long second = existingTerms.size() > 1 ? existingTerms.get(1) : first;
            return new long[] {first, second};
        }

        long midDays = Math.max(1, (year.endsOn().toEpochDay() - year.startsOn().toEpochDay()) / 2);
        LocalDate sem1End = year.startsOn().plusDays(midDays);
        LocalDate sem2Start = sem1End.plusDays(1).isAfter(year.endsOn())
                ? year.endsOn()
                : sem1End.plusDays(1);

        long term1Id = insertReturningId(conn,
                """
                INSERT INTO dbo.terms (school_year_id, school_id, name, starts_on, ends_on, code, term_kind, is_current)
                VALUES (?, NULL, N'Fall Semester', ?, ?, N'S1', N'semester', 1)
                """,
                ps -> {
                    ps.setLong(1, year.id());
                    ps.setDate(2, Date.valueOf(year.startsOn()));
                    ps.setDate(3, Date.valueOf(sem1End));
                });
        upsertExternalId(conn, "term", "sandbox:term:1", term1Id);

        long term2Id = insertReturningId(conn,
                """
                INSERT INTO dbo.terms (school_year_id, school_id, name, starts_on, ends_on, code, term_kind, is_current)
                VALUES (?, NULL, N'Spring Semester', ?, ?, N'S2', N'semester', 0)
                """,
                ps -> {
                    ps.setLong(1, year.id());
                    ps.setDate(2, Date.valueOf(sem2Start));
                    ps.setDate(3, Date.valueOf(year.endsOn()));
                });
        upsertExternalId(conn, "term", "sandbox:term:2", term2Id);

        return new long[] {term1Id, term2Id};
    }

    private static long ensureSandboxBellPeriod(
            Connection conn, long schoolId, long schoolYearId, String extId) throws SQLException {
        Long existing = findVerifiedExternalId(conn, "bell_period", extId, "dbo.bell_periods");
        if (existing != null) {
            return existing;
        }
        Long scheduleId = null;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) id FROM dbo.bell_schedules
                WHERE school_id = ? AND school_year_id = ? AND active = 1
                ORDER BY is_default DESC, id ASC
                """)) {
            ps.setLong(1, schoolId);
            ps.setLong(2, schoolYearId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    scheduleId = rs.getLong(1);
                }
            }
        }
        if (scheduleId == null) {
            scheduleId = insertReturningId(conn,
                    """
                    INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, schedule_kind, is_default, active)
                    VALUES (?, ?, N'Regular Day', N'regular', 1, 1)
                    """,
                    ps -> {
                        ps.setLong(1, schoolId);
                        ps.setLong(2, schoolYearId);
                    });
        }
        final long bellScheduleId = scheduleId;
        long periodId = insertReturningId(conn,
                """
                INSERT INTO dbo.bell_periods
                    (bell_schedule_id, period_number, code, name, starts_at, ends_at,
                     instructional_minutes, is_homeroom, is_attendance_period, sort_order)
                VALUES (?, 1, N'P1', N'Period 1', CAST('08:00:00' AS TIME(0)), CAST('08:55:00' AS TIME(0)),
                        55, 1, 1, 10)
                """,
                ps -> ps.setLong(1, bellScheduleId));
        upsertExternalId(conn, "bell_period", extId, periodId);
        return periodId;
    }

    private static long ensureSandboxStaff(Connection conn, SampleStaffSpec spec, long schoolId) throws SQLException {
        Long existing = findVerifiedExternalId(conn, "staff", spec.extId(), "dbo.users");
        long userId;
        if (existing != null) {
            userId = existing;
        } else {
            userId = insertReturningId(conn,
                    "INSERT INTO dbo.users (email, display_name, status) VALUES (?, ?, N'active')",
                    ps -> {
                        ps.setString(1, spec.email());
                        ps.setString(2, spec.firstName() + " " + spec.lastName());
                    });
            upsertExternalId(conn, "staff", spec.extId(), userId);
        }

        try (PreparedStatement ps = conn.prepareStatement("""
                IF NOT EXISTS (
                    SELECT 1
                    FROM dbo.user_role_assignments AS ura
                    JOIN dbo.roles AS r ON r.id = ura.role_id
                    WHERE ura.user_id = ? AND r.role_key = ? AND ura.school_id = ? AND ura.active = 1
                )
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                SELECT ?, r.id, ?, 1 FROM dbo.roles AS r WHERE r.role_key = ?
                """)) {
            ps.setLong(1, userId);
            ps.setString(2, spec.roleKey());
            ps.setLong(3, schoolId);
            ps.setLong(4, userId);
            ps.setLong(5, schoolId);
            ps.setString(6, spec.roleKey());
            ps.executeUpdate();
        }

        try (PreparedStatement ps = conn.prepareStatement("""
                IF NOT EXISTS (SELECT 1 FROM dbo.staff_profiles WHERE user_id = ?)
                INSERT INTO dbo.staff_profiles
                    (user_id, employee_number, legal_first_name, legal_last_name, employment_status, primary_school_id)
                VALUES (?, ?, ?, ?, N'active', ?)
                """)) {
            ps.setLong(1, userId);
            ps.setLong(2, userId);
            ps.setString(3, spec.empNo());
            ps.setString(4, spec.firstName());
            ps.setString(5, spec.lastName());
            ps.setLong(6, schoolId);
            ps.executeUpdate();
        }

        return userId;
    }

    private static long ensureSandboxHousehold(Connection conn, SampleGuardianSpec spec) throws SQLException {
        Long existing = findVerifiedExternalId(conn, "household", spec.householdExtId(), "dbo.households");
        if (existing != null) {
            return existing;
        }
        long id = insertReturningId(conn,
                "INSERT INTO dbo.households (street_line_1, city, state_code, postal_code) VALUES (?, N'Cedar Rapids', N'MI', N'48104')",
                ps -> ps.setString(1, spec.street()));
        upsertExternalId(conn, "household", spec.householdExtId(), id);
        return id;
    }

    private static long ensureSandboxGuardian(
            Connection conn, SampleGuardianSpec spec, long householdId) throws SQLException {
        Long existing = findVerifiedExternalId(conn, "guardian", spec.extId(), "dbo.guardians");
        long guardianId;
        if (existing != null) {
            guardianId = existing;
        } else {
            guardianId = insertReturningId(conn,
                    """
                    INSERT INTO dbo.guardians
                        (first_name, last_name, email, phone_mobile, preferred_phone_kind)
                    VALUES (?, ?, ?, ?, N'mobile')
                    """,
                    ps -> {
                        ps.setString(1, spec.firstName());
                        ps.setString(2, spec.lastName());
                        ps.setString(3, spec.email());
                        ps.setString(4, spec.phone());
                    });
            upsertExternalId(conn, "guardian", spec.extId(), guardianId);
        }

        try (PreparedStatement ps = conn.prepareStatement("""
                IF NOT EXISTS (
                    SELECT 1 FROM dbo.household_members WHERE household_id = ? AND guardian_id = ?
                )
                INSERT INTO dbo.household_members (household_id, guardian_id) VALUES (?, ?)
                """)) {
            ps.setLong(1, householdId);
            ps.setLong(2, guardianId);
            ps.setLong(3, householdId);
            ps.setLong(4, guardianId);
            ps.executeUpdate();
        }
        return guardianId;
    }

    private static long ensureSandboxStudent(
            Connection conn, SampleStudentSpec spec, long schoolId) throws SQLException {
        Long existing = findVerifiedExternalId(conn, "student", spec.extId(), "dbo.students");
        if (existing != null) {
            return existing;
        }
        long id = insertReturningId(conn,
                """
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status)
                VALUES (?, ?, ?, ?, ?, N'active')
                """,
                ps -> {
                    ps.setLong(1, schoolId);
                    ps.setString(2, spec.sisId());
                    ps.setString(3, spec.firstName());
                    ps.setString(4, spec.lastName());
                    ps.setString(5, spec.gradeLevel());
                });
        upsertExternalId(conn, "student", spec.extId(), id);
        return id;
    }

    private static long ensureSandboxEnrollment(
            Connection conn, long studentId, long schoolId, CurrentYearRow year, String gradeLevel) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) id FROM dbo.enrollments
                WHERE student_id = ? AND school_year_id = ? AND end_date IS NULL
                ORDER BY id ASC
                """)) {
            ps.setLong(1, studentId);
            ps.setLong(2, year.id());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getLong(1);
                }
            }
        }
        return insertReturningId(conn,
                """
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary, enrollment_role, fte)
                VALUES (?, ?, ?, ?, ?, N'active', 1, N'home', 1.00)
                """,
                ps -> {
                    ps.setLong(1, studentId);
                    ps.setLong(2, schoolId);
                    ps.setLong(3, year.id());
                    ps.setString(4, gradeLevel);
                    ps.setDate(5, Date.valueOf(year.startsOn()));
                });
    }

    private static void ensureHouseholdStudentLink(Connection conn, long householdId, long studentId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                IF NOT EXISTS (
                    SELECT 1 FROM dbo.household_members WHERE household_id = ? AND student_id = ?
                )
                INSERT INTO dbo.household_members (household_id, student_id) VALUES (?, ?)
                """)) {
            ps.setLong(1, householdId);
            ps.setLong(2, studentId);
            ps.setLong(3, householdId);
            ps.setLong(4, studentId);
            ps.executeUpdate();
        }
    }

    private static void ensureStudentGuardianLink(
            Connection conn, long studentId, long guardianId, String relationship) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                IF NOT EXISTS (
                    SELECT 1 FROM dbo.student_guardians
                    WHERE student_id = ? AND guardian_id = ? AND ended_at IS NULL
                )
                INSERT INTO dbo.student_guardians
                    (student_id, guardian_id, relationship, educational_rights, lives_with, emergency_priority)
                VALUES (?, ?, ?, 1, 1, 1)
                """)) {
            ps.setLong(1, studentId);
            ps.setLong(2, guardianId);
            ps.setLong(3, studentId);
            ps.setLong(4, guardianId);
            ps.setString(5, relationship);
            ps.executeUpdate();
        }
    }

    private static long ensureSandboxCourse(
            Connection conn, long districtId, long schoolId, SampleCourseSpec spec) throws SQLException {
        Long existing = findVerifiedExternalId(conn, "course", spec.extId(), "dbo.courses");
        if (existing != null) {
            return existing;
        }
        long id = insertReturningId(conn,
                """
                INSERT INTO dbo.courses (district_id, school_id, course_code, title, department, credits, high_school_credit, active)
                VALUES (?, ?, ?, ?, ?, 1.00, ?, 1)
                """,
                ps -> {
                    ps.setLong(1, districtId);
                    ps.setLong(2, schoolId);
                    ps.setString(3, spec.code());
                    ps.setString(4, spec.title());
                    ps.setString(5, spec.department());
                    ps.setBoolean(6, spec.schoolIndex() == 1);
                });
        upsertExternalId(conn, "course", spec.extId(), id);
        return id;
    }

    private static long ensureSandboxSection(
            Connection conn,
            long schoolYearId,
            long termId,
            long schoolId,
            long courseId,
            long bellPeriodId,
            SampleCourseSpec spec) throws SQLException {
        Long existing = findVerifiedExternalId(conn, "section", spec.sectionExtId(), "dbo.sections");
        if (existing != null) {
            return existing;
        }
        long id = insertReturningId(conn,
                """
                INSERT INTO dbo.sections
                    (school_year_id, term_id, school_id, course_id, section_number, bell_period_id, room, max_enrollment, takes_attendance, active)
                VALUES (?, ?, ?, ?, N'01', ?, ?, 30, 1, 1)
                """,
                ps -> {
                    ps.setLong(1, schoolYearId);
                    ps.setLong(2, termId);
                    ps.setLong(3, schoolId);
                    ps.setLong(4, courseId);
                    ps.setLong(5, bellPeriodId);
                    ps.setString(6, spec.room());
                });
        upsertExternalId(conn, "section", spec.sectionExtId(), id);
        return id;
    }

    private static void ensureSectionTeacher(Connection conn, long sectionId, long userId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                IF NOT EXISTS (
                    SELECT 1 FROM dbo.section_teachers
                    WHERE section_id = ? AND user_id = ? AND teacher_role = N'primary' AND active = 1
                )
                INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active)
                VALUES (?, ?, N'primary', 1)
                """)) {
            ps.setLong(1, sectionId);
            ps.setLong(2, userId);
            ps.setLong(3, sectionId);
            ps.setLong(4, userId);
            ps.executeUpdate();
        }
    }

    private static void ensureStudentSchedule(
            Connection conn, long studentId, long sectionId, long enrollmentId, LocalDate startDate) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                IF NOT EXISTS (
                    SELECT 1 FROM dbo.student_schedules
                    WHERE student_id = ? AND section_id = ? AND status = N'active'
                )
                INSERT INTO dbo.student_schedules (student_id, section_id, enrollment_id, start_date, status)
                VALUES (?, ?, ?, ?, N'active')
                """)) {
            ps.setLong(1, studentId);
            ps.setLong(2, sectionId);
            ps.setLong(3, studentId);
            ps.setLong(4, sectionId);
            ps.setLong(5, enrollmentId);
            ps.setDate(6, Date.valueOf(startDate));
            ps.executeUpdate();
        }
    }

    // ---- Low-Level JDBC & JSON Helpers ------------------------------------------------------------------

    private RawStateRow loadStateRow(JdbcClient db) {
        return db.sql("""
                        SELECT status, sandbox_mode, target_go_live_date, implementation_lead,
                               handoff_notes, launched_at, stage_overrides_json
                        FROM dbo.district_onboarding_state
                        WHERE id = 1
                        """)
                .query((rs, rowNum) -> {
                    LocalDateTime launchedLdt = rs.getObject("launched_at", LocalDateTime.class);
                    Instant launchedAt = launchedLdt == null ? null : launchedLdt.toInstant(ZoneOffset.UTC);
                    return new RawStateRow(
                            LaunchStatus.fromDb(rs.getString("status")),
                            rs.getBoolean("sandbox_mode"),
                            rs.getObject("target_go_live_date", LocalDate.class),
                            rs.getString("implementation_lead"),
                            rs.getString("handoff_notes"),
                            launchedAt,
                            rs.getString("stage_overrides_json"));
                })
                .optional()
                .orElse(new RawStateRow(LaunchStatus.IN_SETUP, false, null, null, null, null, "{}"));
    }

    private static void ensureSingletonStateRow(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("""
                    IF NOT EXISTS (SELECT 1 FROM dbo.district_onboarding_state WHERE id = 1)
                        INSERT INTO dbo.district_onboarding_state (id) VALUES (1)
                    """);
        }
    }

    private static long requireDistrictId(Connection conn) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT TOP (1) id FROM dbo.districts ORDER BY id ASC");
                ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                return rs.getLong(1);
            }
        }
        throw new OnboardingValidationException("District record is missing; configure district settings first.");
    }

    private static Long findVerifiedExternalId(
            Connection conn, String entityType, String externalId, String targetTable) throws SQLException {
        Long internalId = null;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT internal_id FROM dbo.onboarding_external_ids
                WHERE entity_type = ? AND external_id = ?
                """)) {
            ps.setString(1, entityType);
            ps.setString(2, externalId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    internalId = rs.getLong(1);
                }
            }
        }
        if (internalId == null) {
            return null;
        }
        try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM " + targetTable + " WHERE id = ?")) {
            ps.setLong(1, internalId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return internalId;
                }
            }
        }
        return null;
    }

    private static void upsertExternalId(
            Connection conn, String entityType, String externalId, long internalId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                IF EXISTS (
                    SELECT 1 FROM dbo.onboarding_external_ids
                    WHERE entity_type = ? AND external_id = ?
                )
                    UPDATE dbo.onboarding_external_ids
                       SET internal_id = ?, updated_at = SYSUTCDATETIME()
                     WHERE entity_type = ? AND external_id = ?
                ELSE
                    INSERT INTO dbo.onboarding_external_ids (entity_type, external_id, internal_id)
                    VALUES (?, ?, ?)
                """)) {
            ps.setString(1, entityType);
            ps.setString(2, externalId);
            ps.setLong(3, internalId);
            ps.setString(4, entityType);
            ps.setString(5, externalId);
            ps.setString(6, entityType);
            ps.setString(7, externalId);
            ps.setLong(8, internalId);
            ps.executeUpdate();
        }
    }

    private static Map<String, List<Long>> loadSandboxTaggedIds(Connection conn) throws SQLException {
        Map<String, List<Long>> map = new HashMap<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT entity_type, internal_id
                FROM dbo.onboarding_external_ids
                WHERE external_id LIKE ?
                """)) {
            ps.setString(1, SANDBOX_PREFIX + "%");
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String type = rs.getString("entity_type");
                    long id = rs.getLong("internal_id");
                    map.computeIfAbsent(type, k -> new ArrayList<>()).add(id);
                }
            }
        }
        return map;
    }

    private static void deleteByIds(Connection conn, String deleteWhereInPrefix, Collection<Long> ids) throws SQLException {
        if (ids == null || ids.isEmpty()) {
            return;
        }
        String placeholders = ids.stream().map(id -> "?").collect(Collectors.joining(", ", "(", ")"));
        try (PreparedStatement ps = conn.prepareStatement(deleteWhereInPrefix + placeholders)) {
            int idx = 1;
            for (Long id : ids) {
                ps.setLong(idx++, id);
            }
            ps.executeUpdate();
        }
    }

    @FunctionalInterface
    private interface StatementBinder {
        void bind(PreparedStatement ps) throws SQLException;
    }

    private static long insertReturningId(Connection conn, String sql, StatementBinder binder) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            binder.bind(ps);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (keys.next()) {
                    return keys.getLong(1);
                }
            }
        }
        throw new SQLException("Expected generated key from INSERT statement.");
    }

    private static int queryInt(JdbcClient db, String sql, Object... params) {
        JdbcClient.StatementSpec spec = db.sql(sql);
        if (params != null && params.length > 0) {
            spec = spec.params(params);
        }
        Integer value = spec.query(Integer.class).single();
        return value == null ? 0 : value;
    }

    private static boolean hasNonEmptyJsonObject(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        try {
            JsonNode node = JSON.readTree(raw);
            return node != null && node.isObject() && node.size() > 0;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static Map<String, StageOverride> parseOverrides(String json) {
        Map<String, Object> raw = parseOverrideMap(json);
        if (raw.isEmpty()) {
            return Map.of();
        }
        Map<String, StageOverride> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : raw.entrySet()) {
            if (entry.getValue() instanceof Map<?, ?> inner) {
                Object skippedObj = inner.get("skipped");
                boolean skipped = Boolean.TRUE.equals(skippedObj)
                        || (skippedObj instanceof String s && Boolean.parseBoolean(s));
                Object noteObj = inner.get("note");
                String note = noteObj == null ? null : trimToNull(noteObj.toString());
                out.put(entry.getKey(), new StageOverride(skipped, note));
            }
        }
        return Collections.unmodifiableMap(out);
    }

    private static Map<String, Object> parseOverrideMap(String json) {
        if (json == null || json.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, Object> parsed = JSON.readValue(json, MAP_TYPE);
            return parsed == null ? new LinkedHashMap<>() : new LinkedHashMap<>(parsed);
        } catch (RuntimeException e) {
            return new LinkedHashMap<>();
        }
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static void setNullableString(PreparedStatement ps, int index, String value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.NVARCHAR);
        } else {
            ps.setString(index, value);
        }
    }
}
