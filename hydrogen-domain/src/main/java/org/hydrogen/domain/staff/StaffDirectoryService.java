package org.hydrogen.domain.staff;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.enrollment.Problem;
import org.hydrogen.domain.enrollment.ServiceResult;
import org.hydrogen.domain.staff.StaffAccessService.StaffScope;
import static org.hydrogen.domain.staff.StaffModels.*;
import org.hydrogen.domain.staff.StaffModels.*;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Domain service for Staff Directory CRUD, 6-digit Michigan PIC validation &amp; atomic synchronization with
 * {@code dbo.users.state_staff_id}, MDE credentials &amp; endorsements, Michigan REP assignments, and
 * teacher PIC/credential readiness checks ({@code V041}).
 */
public final class StaffDirectoryService {

    public static final Pattern MICHIGAN_PIC = Pattern.compile("^\\d{6}$");
    private static final Pattern EMAIL_PATTERN = Pattern.compile("^[^@\\s]{1,64}@[^@\\s]{1,255}$");
    private static final BigDecimal ZERO_FTE = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
    private static final BigDecimal ONE_FTE = BigDecimal.ONE.setScale(2, RoundingMode.HALF_UP);
    private static final BigDecimal MAX_PROFILE_FTE = new BigDecimal("2.00");
    private static final int DEFAULT_EXPIRY_WINDOW_DAYS = 60;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};

    private final StaffAccessService access;
    private final AppLockService appLockService;
    private final Clock clock;
    private final ZoneId districtZone;

    public StaffDirectoryService(
            StaffAccessService access,
            AppLockService appLockService,
            Clock clock,
            ZoneId districtZone) {
        this.access = Objects.requireNonNull(access, "access");
        this.appLockService = appLockService;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.districtZone = Objects.requireNonNull(districtZone, "districtZone");
    }

    public StaffDirectoryService(StaffAccessService access, AppLockService appLockService) {
        this(access, appLockService, Clock.systemUTC(), ZoneId.of("America/Detroit"));
    }

    public LocalDate today() {
        return LocalDate.now(clock.withZone(districtZone));
    }

    public static boolean isValidMichiganPic(String pic) {
        return pic != null && MICHIGAN_PIC.matcher(pic.trim()).matches();
    }

    // ---- Reference lookups -----------------------------------------------------------------------------

    public List<SchoolOption> listAccessibleSchools(DataSource ds, long actorUserId) {
        StaffScope scope = access.requireDirectoryView(ds, actorUserId);
        return querySchoolsInScope(JdbcClient.create(ds), scope);
    }

    public List<SchoolYearOption> listSchoolYears(DataSource ds, long actorUserId) {
        access.requireDirectoryView(ds, actorUserId);
        return JdbcClient.create(ds).sql("""
                        SELECT id, name, starts_on, ends_on, is_current
                        FROM dbo.school_years
                        ORDER BY is_current DESC, starts_on DESC, id DESC
                        """)
                .query((rs, n) -> new SchoolYearOption(
                        rs.getLong("id"),
                        rs.getString("name"),
                        toLocalDate(rs.getDate("starts_on")),
                        toLocalDate(rs.getDate("ends_on")),
                        rs.getBoolean("is_current")))
                .list();
    }

    public long currentSchoolYearId(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("SELECT TOP (1) id FROM dbo.school_years ORDER BY is_current DESC, starts_on DESC, id DESC")
                .query(Long.class)
                .optional()
                .orElse(0L);
    }

    // ---- Directory listing -----------------------------------------------------------------------------

    public StaffDirectoryResult listStaff(DataSource ds, long actorUserId, StaffFilter rawFilter) {
        Objects.requireNonNull(ds, "ds");
        StaffScope scope = access.requireDirectoryView(ds, actorUserId);
        StaffFilter filter = rawFilter == null ? StaffFilter.all() : rawFilter;
        if (filter.schoolId() != null && !scope.covers(filter.schoolId())) {
            throw new StaffAccessDeniedException("You do not have directory access to the requested school.");
        }

        LocalDate today = today();
        LocalDate expiryCutoff = today.plusDays(filter.expiringWithinDays());
        JdbcClient jdbc = JdbcClient.create(ds);
        long schoolYearId = currentSchoolYearId(ds);

        // Identify all staff users (anyone with a staff_profiles row, an active staff role, or an active section)
        List<RawStaffRow> rows = jdbc.sql("""
                        SELECT u.id AS user_id,
                               u.display_name,
                               u.email,
                               u.status AS user_status,
                               u.state_staff_id,
                               sp.id AS profile_id,
                               sp.pic,
                               sp.employee_number,
                               sp.employment_status,
                               sp.primary_school_id,
                               s.name AS primary_school_name,
                               sp.fte,
                               sp.job_title,
                               sp.phone,
                               sp.room_number
                        FROM dbo.users AS u
                        LEFT JOIN dbo.staff_profiles AS sp ON sp.user_id = u.id
                        LEFT JOIN dbo.schools AS s ON s.id = sp.primary_school_id
                        WHERE sp.id IS NOT NULL
                           OR EXISTS (
                               SELECT 1 FROM dbo.user_role_assignments AS ura
                               WHERE ura.user_id = u.id AND ura.active = 1
                           )
                           OR EXISTS (
                               SELECT 1 FROM dbo.section_teachers AS st
                               WHERE st.user_id = u.id AND st.active = 1
                           )
                        ORDER BY u.display_name ASC, u.id ASC
                        """)
                .query((rs, n) -> new RawStaffRow(
                        rs.getLong("user_id"),
                        rs.getString("display_name"),
                        rs.getString("email"),
                        rs.getString("user_status"),
                        rs.getString("state_staff_id"),
                        nullableLong(rs, "profile_id"),
                        rs.getString("pic"),
                        rs.getString("employee_number"),
                        rs.getString("employment_status"),
                        nullableLong(rs, "primary_school_id"),
                        rs.getString("primary_school_name"),
                        rs.getBigDecimal("fte"),
                        rs.getString("job_title"),
                        rs.getString("phone"),
                        rs.getString("room_number")))
                .list();

        Map<Long, Set<Long>> userSchoolMemberships = loadUserSchoolMemberships(jdbc);
        Map<Long, List<CredLite>> credsByUser = loadCredentialsLite(jdbc);
        Map<Long, Integer> activeSectionCounts = loadActiveSectionCounts(jdbc, schoolYearId);

        List<StaffEndorsementGap> gaps = schoolYearId > 0
                ? evaluateEndorsementGapsInternal(jdbc, scope, schoolYearId, filter.schoolId(), today)
                : List.of();
        Set<Long> usersWithGaps = new LinkedHashSet<>();
        Set<Long> sectionsWithHardGaps = new LinkedHashSet<>();
        for (StaffEndorsementGap gap : gaps) {
            usersWithGaps.add(gap.userId());
            if (gap.issueKind() == EndorsementIssueKind.MISSING_OR_INVALID_PIC
                    || gap.issueKind() == EndorsementIssueKind.MISSING_ACTIVE_CREDENTIAL) {
                sectionsWithHardGaps.add(gap.sectionId());
            }
        }

        List<StaffSummary> scopedAll = new ArrayList<>();
        int totalActive = 0;
        int validPicActive = 0;
        int expiringCount = 0;

        for (RawStaffRow row : rows) {
            if (!isUserVisibleInScope(row.primarySchoolId(), userSchoolMemberships.get(row.userId()), scope)) {
                continue;
            }
            if (filter.schoolId() != null) {
                Set<Long> schools = userSchoolMemberships.getOrDefault(row.userId(), Set.of());
                boolean inSchool = filter.schoolId().equals(row.primarySchoolId()) || schools.contains(filter.schoolId());
                if (!inSchool) {
                    continue;
                }
            }

            String effectivePic = firstNonBlank(row.pic(), row.stateStaffId());
            boolean validPic = isValidMichiganPic(effectivePic);
            String empStatus = row.employmentStatus() != null
                    ? row.employmentStatus()
                    : ("active".equalsIgnoreCase(row.userStatus()) ? "active" : "terminated");
            BigDecimal fte = row.fte() != null ? row.fte().setScale(2, RoundingMode.HALF_UP) : ONE_FTE;

            List<CredLite> userCreds = credsByUser.getOrDefault(row.userId(), List.of());
            int activeCredCount = 0;
            LocalDate soonestExpiry = null;
            boolean hasExpiring = false;
            boolean hasExpired = false;
            boolean hasPermit = false;
            boolean hasNonPermit = false;

            for (CredLite c : userCreds) {
                if ("expired".equals(c.status())) {
                    hasExpired = true;
                }
                if ("active".equals(c.status())) {
                    activeCredCount++;
                    if (isPermitType(c.credentialType())) {
                        hasPermit = true;
                    } else {
                        hasNonPermit = true;
                    }
                    if (c.expiresOn() != null) {
                        if (soonestExpiry == null || c.expiresOn().isBefore(soonestExpiry)) {
                            soonestExpiry = c.expiresOn();
                        }
                        if (c.expiresOn().isBefore(today)) {
                            hasExpired = true;
                        } else if (!c.expiresOn().isAfter(expiryCutoff)) {
                            hasExpiring = true;
                        }
                    }
                }
            }

            boolean isActive = "active".equals(empStatus) || "contracted".equals(empStatus);
            if (isActive) {
                totalActive++;
                if (validPic) {
                    validPicActive++;
                }
                if (hasExpiring || hasExpired) {
                    expiringCount++;
                }
            }

            StaffSummary summary = new StaffSummary(
                    row.userId(),
                    row.displayName(),
                    row.email(),
                    row.userStatus(),
                    row.profileId(),
                    effectivePic,
                    validPic,
                    row.employeeNumber(),
                    empStatus,
                    row.primarySchoolId(),
                    row.primarySchoolName(),
                    fte,
                    row.jobTitle(),
                    row.phone(),
                    row.roomNumber(),
                    activeCredCount,
                    soonestExpiry,
                    hasExpiring,
                    hasExpired,
                    hasPermit && !hasNonPermit,
                    activeSectionCounts.getOrDefault(row.userId(), 0),
                    usersWithGaps.contains(row.userId()));
            scopedAll.add(summary);
        }

        String qLower = filter.query().toLowerCase(Locale.ROOT);
        String statusFilter = filter.employmentStatus().toLowerCase(Locale.ROOT);
        String auditFilter = filter.auditFilter().toLowerCase(Locale.ROOT);

        List<StaffSummary> filtered = scopedAll.stream()
                .filter(s -> {
                    if (!statusFilter.isEmpty() && !"all".equals(statusFilter)) {
                        if (!statusFilter.equalsIgnoreCase(s.employmentStatus())) {
                            return false;
                        }
                    }
                    if (!qLower.isEmpty()) {
                        boolean match = containsIgnoreCase(s.displayName(), qLower)
                                || containsIgnoreCase(s.email(), qLower)
                                || containsIgnoreCase(s.pic(), qLower)
                                || containsIgnoreCase(s.employeeNumber(), qLower)
                                || containsIgnoreCase(s.jobTitle(), qLower);
                        if (!match) {
                            return false;
                        }
                    }
                    return switch (auditFilter) {
                        case "missing_pic" -> !s.validSixDigitPic();
                        case "expiring" -> s.hasExpiringCredential() || s.hasExpiredCredential();
                        case "expired" -> s.hasExpiredCredential();
                        case "endorsement_gaps", "unendorsed" -> s.hasEndorsementGap();
                        default -> true;
                    };
                })
                .toList();

        return new StaffDirectoryResult(
                filtered,
                totalActive,
                validPicActive,
                expiringCount,
                sectionsWithHardGaps.size(),
                gaps);
    }

    // ---- Staff detail ----------------------------------------------------------------------------------

    public Optional<StaffDetail> loadStaffDetail(DataSource ds, long actorUserId, long targetUserId, Long schoolYearId) {
        Objects.requireNonNull(ds, "ds");
        StaffScope scope = access.requireDirectoryView(ds, actorUserId);
        JdbcClient jdbc = JdbcClient.create(ds);
        LocalDate today = today();
        long effectiveYearId = schoolYearId != null && schoolYearId > 0 ? schoolYearId : currentSchoolYearId(ds);

        Optional<RawStaffDetailRow> rowOpt = jdbc.sql("""
                        SELECT u.id AS user_id,
                               u.display_name,
                               u.email,
                               u.status AS user_status,
                               u.state_staff_id,
                               sp.id AS profile_id,
                               sp.pic,
                               sp.employee_number,
                               sp.legal_first_name,
                               sp.legal_middle_name,
                               sp.legal_last_name,
                               sp.legal_name_suffix,
                               sp.birth_date,
                               sp.hire_date,
                               sp.termination_date,
                               sp.employment_status,
                               sp.primary_school_id,
                               s.name AS primary_school_name,
                               sp.fte,
                               sp.job_title,
                               sp.phone,
                               sp.room_number
                        FROM dbo.users AS u
                        LEFT JOIN dbo.staff_profiles AS sp ON sp.user_id = u.id
                        LEFT JOIN dbo.schools AS s ON s.id = sp.primary_school_id
                        WHERE u.id = ?
                        """)
                .param(targetUserId)
                .query((rs, n) -> new RawStaffDetailRow(
                        rs.getLong("user_id"),
                        rs.getString("display_name"),
                        rs.getString("email"),
                        rs.getString("user_status"),
                        rs.getString("state_staff_id"),
                        nullableLong(rs, "profile_id"),
                        rs.getString("pic"),
                        rs.getString("employee_number"),
                        rs.getString("legal_first_name"),
                        rs.getString("legal_middle_name"),
                        rs.getString("legal_last_name"),
                        rs.getString("legal_name_suffix"),
                        toLocalDate(rs.getDate("birth_date")),
                        toLocalDate(rs.getDate("hire_date")),
                        toLocalDate(rs.getDate("termination_date")),
                        rs.getString("employment_status"),
                        nullableLong(rs, "primary_school_id"),
                        rs.getString("primary_school_name"),
                        rs.getBigDecimal("fte"),
                        rs.getString("job_title"),
                        rs.getString("phone"),
                        rs.getString("room_number")))
                .optional();

        if (rowOpt.isEmpty()) {
            return Optional.empty();
        }
        RawStaffDetailRow row = rowOpt.get();

        // Scope check
        if (!scope.districtWide()) {
            Set<Long> memberships = loadUserSchoolMemberships(jdbc).getOrDefault(targetUserId, Set.of());
            if (!isUserVisibleInScope(row.primarySchoolId(), memberships, scope)) {
                throw new StaffAccessDeniedException("You do not have access to this staff member's building.");
            }
        }

        List<String> roleSummaries = jdbc.sql("""
                        SELECT r.name AS role_name, s.name AS school_name
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        LEFT JOIN dbo.schools AS s ON s.id = ura.school_id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                        ORDER BY r.name
                        """)
                .param(targetUserId)
                .query((rs, n) -> {
                    String roleName = rs.getString("role_name");
                    String schoolName = rs.getString("school_name");
                    return schoolName == null ? roleName + " (District)" : roleName + " · " + schoolName;
                })
                .list();

        List<StaffCredential> credentials = jdbc.sql("""
                        SELECT id, user_id, credential_number, credential_type, issued_on, expires_on,
                               endorsements_json, status, notes
                        FROM dbo.staff_credentials
                        WHERE user_id = ?
                        ORDER BY CASE WHEN status = N'active' THEN 0 ELSE 1 END,
                                 CASE WHEN expires_on IS NULL THEN 1 ELSE 0 END,
                                 expires_on ASC, id DESC
                        """)
                .param(targetUserId)
                .query((rs, n) -> {
                    LocalDate expires = toLocalDate(rs.getDate("expires_on"));
                    String status = rs.getString("status");
                    Long daysUntil = expires == null ? null : ChronoUnit.DAYS.between(today, expires);
                    boolean expired = "expired".equals(status) || (expires != null && expires.isBefore(today));
                    boolean expiringSoon = "active".equals(status) && daysUntil != null
                            && daysUntil >= 0 && daysUntil <= DEFAULT_EXPIRY_WINDOW_DAYS;
                    return new StaffCredential(
                            rs.getLong("id"),
                            rs.getLong("user_id"),
                            rs.getString("credential_number"),
                            rs.getString("credential_type"),
                            toLocalDate(rs.getDate("issued_on")),
                            expires,
                            parseEndorsementsJson(rs.getString("endorsements_json")),
                            status,
                            rs.getString("notes"),
                            daysUntil,
                            expiringSoon,
                            expired);
                })
                .list();

        List<StaffRepAssignment> repAssignments = jdbc.sql("""
                        SELECT ra.id, ra.user_id, ra.school_year_id, sy.name AS year_name,
                               ra.school_id, s.name AS school_name, s.state_school_code,
                               ra.rep_assignment_code, ra.rep_field_code, ra.grade_span, ra.fte, ra.active
                        FROM dbo.staff_rep_assignments AS ra
                        JOIN dbo.school_years AS sy ON sy.id = ra.school_year_id
                        JOIN dbo.schools AS s ON s.id = ra.school_id
                        WHERE ra.user_id = ?
                          AND (? = 0 OR ra.school_year_id = ?)
                        ORDER BY ra.active DESC, sy.starts_on DESC, ra.id DESC
                        """)
                .params(targetUserId, effectiveYearId, effectiveYearId)
                .query((rs, n) -> new StaffRepAssignment(
                        rs.getLong("id"),
                        rs.getLong("user_id"),
                        rs.getLong("school_year_id"),
                        rs.getString("year_name"),
                        rs.getLong("school_id"),
                        rs.getString("school_name"),
                        rs.getString("state_school_code"),
                        rs.getString("rep_assignment_code"),
                        rs.getString("rep_field_code"),
                        rs.getString("grade_span"),
                        rs.getBigDecimal("fte").setScale(2, RoundingMode.HALF_UP),
                        rs.getBoolean("active")))
                .list();

        BigDecimal totalActiveRepFte = repAssignments.stream()
                .filter(StaffRepAssignment::active)
                .filter(a -> effectiveYearId == 0 || a.schoolYearId() == effectiveYearId)
                .map(StaffRepAssignment::fte)
                .reduce(ZERO_FTE, BigDecimal::add)
                .setScale(2, RoundingMode.HALF_UP);

        List<StaffTeachingSection> sections = effectiveYearId > 0
                ? jdbc.sql("""
                        SELECT sec.id AS section_id, sec.school_year_id, sec.school_id, s.name AS school_name,
                               c.course_code, c.title AS course_title, sec.section_number, st.teacher_role
                        FROM dbo.section_teachers AS st
                        JOIN dbo.sections AS sec ON sec.id = st.section_id AND sec.active = 1
                        JOIN dbo.courses AS c ON c.id = sec.course_id
                        JOIN dbo.schools AS s ON s.id = sec.school_id
                        WHERE st.user_id = ?
                          AND st.active = 1
                          AND sec.school_year_id = ?
                        ORDER BY c.course_code, sec.section_number
                        """)
                        .params(targetUserId, effectiveYearId)
                        .query((rs, n) -> new StaffTeachingSection(
                                rs.getLong("section_id"),
                                rs.getLong("school_year_id"),
                                rs.getLong("school_id"),
                                rs.getString("school_name"),
                                rs.getString("course_code"),
                                rs.getString("course_title"),
                                rs.getString("section_number"),
                                rs.getString("teacher_role")))
                        .list()
                : List.of();

        List<StaffEndorsementGap> gaps = effectiveYearId > 0
                ? evaluateEndorsementGapsInternal(jdbc, scope, effectiveYearId, null, today).stream()
                        .filter(g -> g.userId() == targetUserId)
                        .toList()
                : List.of();

        String effectivePic = firstNonBlank(row.pic(), row.stateStaffId());
        String empStatus = row.employmentStatus() != null
                ? row.employmentStatus()
                : ("active".equalsIgnoreCase(row.userStatus()) ? "active" : "terminated");
        BigDecimal fte = row.fte() != null ? row.fte().setScale(2, RoundingMode.HALF_UP) : ONE_FTE;

        return Optional.of(new StaffDetail(
                row.userId(),
                row.displayName(),
                row.email(),
                row.userStatus(),
                row.profileId(),
                effectivePic,
                isValidMichiganPic(effectivePic),
                row.employeeNumber(),
                row.legalFirstName(),
                row.legalMiddleName(),
                row.legalLastName(),
                row.legalNameSuffix(),
                row.birthDate(),
                row.hireDate(),
                row.terminationDate(),
                empStatus,
                row.primarySchoolId(),
                row.primarySchoolName(),
                fte,
                row.jobTitle(),
                row.phone(),
                row.roomNumber(),
                roleSummaries,
                credentials,
                repAssignments,
                totalActiveRepFte,
                totalActiveRepFte.compareTo(ONE_FTE) > 0,
                sections,
                gaps));
    }

    // ---- Staff CRUD (atomic PIC sync with dbo.users.state_staff_id) ------------------------------------

    public ServiceResult<Long> createStaffMember(DataSource ds, long actorUserId, CreateStaffCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        access.requireCredentialsManage(ds, actorUserId, cmd.primarySchoolId());

        List<Problem> problems = new ArrayList<>();
        String email = normalizeBlankToNull(cmd.email());
        if (email == null || !EMAIL_PATTERN.matcher(email).matches()) {
            problems.add(Problem.of("email", "Enter a valid staff email address."));
        } else {
            email = email.toLowerCase(Locale.ROOT);
        }
        String first = normalizeBlankToNull(cmd.legalFirstName());
        String last = normalizeBlankToNull(cmd.legalLastName());
        if (first == null) {
            problems.add(Problem.of("legalFirstName", "First name is required."));
        }
        if (last == null) {
            problems.add(Problem.of("legalLastName", "Last name is required."));
        }
        String pic = normalizeBlankToNull(cmd.pic());
        if (pic != null && !isValidMichiganPic(pic)) {
            problems.add(Problem.of("pic", "Michigan PIC must be exactly 6 numeric digits."));
        }
        String empNo = normalizeBlankToNull(cmd.employeeNumber());
        String status = normalizeBlankToNull(cmd.employmentStatus());
        if (status == null) {
            status = "active";
        } else if (!VALID_EMPLOYMENT_STATUSES.contains(status)) {
            problems.add(Problem.of("employmentStatus", "Unsupported employment status."));
        }
        BigDecimal fte = cmd.fte() == null ? ONE_FTE : cmd.fte().setScale(2, RoundingMode.HALF_UP);
        if (fte.compareTo(ZERO_FTE) < 0 || fte.compareTo(MAX_PROFILE_FTE) > 0) {
            problems.add(Problem.of("fte", "FTE must be between 0.00 and 2.00."));
        }
        if (!problems.isEmpty()) {
            return ServiceResult.failed(problems);
        }

        final String finalEmail = email;
        final String displayName = first + " " + last;
        final String finalStatus = status;

        return inLockedAuditedTx(ds, actorUserId, "staff:create:" + finalEmail, jdbc -> {
            Integer emailExists = jdbc.sql("SELECT COUNT(*) FROM dbo.users WHERE email = ?")
                    .param(finalEmail).query(Integer.class).single();
            if (emailExists != null && emailExists > 0) {
                return ServiceResult.failed("email", "A user account with that email address already exists.");
            }
            if (pic != null && isPicTakenByAnother(jdbc, pic, -1L)) {
                return ServiceResult.failed("pic", "That 6-digit Michigan PIC is already assigned to another staff member.");
            }
            if (empNo != null && isEmployeeNumberTakenByAnother(jdbc, empNo, -1L)) {
                return ServiceResult.failed("employeeNumber", "That employee number is already assigned to another staff member.");
            }
            if (cmd.primarySchoolId() != null && !schoolExists(jdbc, cmd.primarySchoolId())) {
                return ServiceResult.failed("primarySchoolId", "Selected primary building was not found.");
            }

            long userId = jdbc.sql("""
                            INSERT INTO dbo.users (email, display_name, status, state_staff_id)
                            VALUES (?, ?, N'active', ?);
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)
                    .params(finalEmail, displayName, nullableString(pic))
                    .query(Long.class)
                    .single();

            jdbc.sql("""
                            INSERT INTO dbo.staff_profiles (
                                user_id, pic, employee_number, legal_first_name, legal_middle_name,
                                legal_last_name, legal_name_suffix, birth_date, hire_date,
                                employment_status, primary_school_id, fte, job_title, phone, room_number
                            )
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """)
                    .params(
                            userId,
                            nullableString(pic),
                            nullableString(empNo),
                            nullableString(first),
                            nullableString(normalizeBlankToNull(cmd.legalMiddleName())),
                            nullableString(last),
                            nullableString(normalizeBlankToNull(cmd.legalNameSuffix())),
                            nullableDate(cmd.birthDate()),
                            nullableDate(cmd.hireDate()),
                            finalStatus,
                            nullableLongParam(cmd.primarySchoolId()),
                            fte,
                            nullableString(normalizeBlankToNull(cmd.jobTitle())),
                            nullableString(normalizeBlankToNull(cmd.phone())),
                            nullableString(normalizeBlankToNull(cmd.roomNumber())))
                    .update();

            return ServiceResult.ok(userId);
        });
    }

    public ServiceResult<Long> updateStaffProfile(
            DataSource ds, long actorUserId, long targetUserId, UpdateStaffProfileCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");

        JdbcClient preCheck = JdbcClient.create(ds);
        Optional<Long> currentSchool = preCheck.sql("""
                        SELECT sp.primary_school_id
                        FROM dbo.users AS u
                        LEFT JOIN dbo.staff_profiles AS sp ON sp.user_id = u.id
                        WHERE u.id = ?
                        """)
                .param(targetUserId)
                .query((rs, n) -> Optional.ofNullable(nullableLong(rs, "primary_school_id")))
                .optional()
                .orElse(null);

        if (currentSchool == null) {
            return ServiceResult.failed("userId", "Staff member was not found.");
        }
        // Require manage scope on current building (if set) AND target building
        StaffScope scope = access.requireCredentialsManage(
                ds, actorUserId, cmd.primarySchoolId() != null ? cmd.primarySchoolId() : currentSchool.orElse(null));
        if (currentSchool.isPresent() && !scope.covers(currentSchool.get())) {
            throw new StaffAccessDeniedException("You do not have permission to edit staff in that building.");
        }

        List<Problem> problems = new ArrayList<>();
        String pic = normalizeBlankToNull(cmd.pic());
        if (pic != null && !isValidMichiganPic(pic)) {
            problems.add(Problem.of("pic", "Michigan PIC must be exactly 6 numeric digits."));
        }
        String empNo = normalizeBlankToNull(cmd.employeeNumber());
        String status = normalizeBlankToNull(cmd.employmentStatus());
        if (status == null) {
            status = "active";
        } else if (!VALID_EMPLOYMENT_STATUSES.contains(status)) {
            problems.add(Problem.of("employmentStatus", "Unsupported employment status."));
        }
        BigDecimal fte = cmd.fte() == null ? ONE_FTE : cmd.fte().setScale(2, RoundingMode.HALF_UP);
        if (fte.compareTo(ZERO_FTE) < 0 || fte.compareTo(MAX_PROFILE_FTE) > 0) {
            problems.add(Problem.of("fte", "FTE must be between 0.00 and 2.00."));
        }
        if (cmd.hireDate() != null && cmd.terminationDate() != null && cmd.terminationDate().isBefore(cmd.hireDate())) {
            problems.add(Problem.of("terminationDate", "Termination date cannot precede hire date."));
        }
        if (!problems.isEmpty()) {
            return ServiceResult.failed(problems);
        }

        final String finalStatus = status;
        return inLockedAuditedTx(ds, actorUserId, "staff:profile:" + targetUserId, jdbc -> {
            if (pic != null && isPicTakenByAnother(jdbc, pic, targetUserId)) {
                return ServiceResult.failed("pic", "That 6-digit Michigan PIC is already assigned to another staff member.");
            }
            if (empNo != null && isEmployeeNumberTakenByAnother(jdbc, empNo, targetUserId)) {
                return ServiceResult.failed("employeeNumber", "That employee number is already assigned to another staff member.");
            }
            if (cmd.primarySchoolId() != null && !schoolExists(jdbc, cmd.primarySchoolId())) {
                return ServiceResult.failed("primarySchoolId", "Selected primary building was not found.");
            }

            // Atomically sync dbo.users.state_staff_id = pic
            jdbc.sql("UPDATE dbo.users SET state_staff_id = ?, updated_at = SYSUTCDATETIME() WHERE id = ?")
                    .params(nullableString(pic), targetUserId)
                    .update();

            Optional<Long> existingProfileId = jdbc.sql("SELECT id FROM dbo.staff_profiles WHERE user_id = ?")
                    .param(targetUserId).query(Long.class).optional();
            long profileId;
            if (existingProfileId.isPresent()) {
                profileId = existingProfileId.get();
                jdbc.sql("""
                                UPDATE dbo.staff_profiles
                                SET pic = ?,
                                    employee_number = ?,
                                    legal_first_name = ?,
                                    legal_middle_name = ?,
                                    legal_last_name = ?,
                                    legal_name_suffix = ?,
                                    birth_date = ?,
                                    hire_date = ?,
                                    termination_date = ?,
                                    employment_status = ?,
                                    primary_school_id = ?,
                                    fte = ?,
                                    job_title = ?,
                                    phone = ?,
                                    room_number = ?,
                                    updated_at = SYSUTCDATETIME()
                                WHERE id = ?
                                """)
                        .params(
                                nullableString(pic),
                                nullableString(empNo),
                                nullableString(normalizeBlankToNull(cmd.legalFirstName())),
                                nullableString(normalizeBlankToNull(cmd.legalMiddleName())),
                                nullableString(normalizeBlankToNull(cmd.legalLastName())),
                                nullableString(normalizeBlankToNull(cmd.legalNameSuffix())),
                                nullableDate(cmd.birthDate()),
                                nullableDate(cmd.hireDate()),
                                nullableDate(cmd.terminationDate()),
                                finalStatus,
                                nullableLongParam(cmd.primarySchoolId()),
                                fte,
                                nullableString(normalizeBlankToNull(cmd.jobTitle())),
                                nullableString(normalizeBlankToNull(cmd.phone())),
                                nullableString(normalizeBlankToNull(cmd.roomNumber())),
                                profileId)
                        .update();
            } else {
                profileId = jdbc.sql("""
                                INSERT INTO dbo.staff_profiles (
                                    user_id, pic, employee_number, legal_first_name, legal_middle_name,
                                    legal_last_name, legal_name_suffix, birth_date, hire_date, termination_date,
                                    employment_status, primary_school_id, fte, job_title, phone, room_number
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                                """)
                        .params(
                                targetUserId,
                                nullableString(pic),
                                nullableString(empNo),
                                nullableString(normalizeBlankToNull(cmd.legalFirstName())),
                                nullableString(normalizeBlankToNull(cmd.legalMiddleName())),
                                nullableString(normalizeBlankToNull(cmd.legalLastName())),
                                nullableString(normalizeBlankToNull(cmd.legalNameSuffix())),
                                nullableDate(cmd.birthDate()),
                                nullableDate(cmd.hireDate()),
                                nullableDate(cmd.terminationDate()),
                                finalStatus,
                                nullableLongParam(cmd.primarySchoolId()),
                                fte,
                                nullableString(normalizeBlankToNull(cmd.jobTitle())),
                                nullableString(normalizeBlankToNull(cmd.phone())),
                                nullableString(normalizeBlankToNull(cmd.roomNumber())))
                        .query(Long.class)
                        .single();
            }
            return ServiceResult.ok(profileId);
        });
    }

    // ---- Credentials CRUD & Expiring Alerts ------------------------------------------------------------

    public ServiceResult<Long> upsertCredential(
            DataSource ds, long actorUserId, long targetUserId, UpsertCredentialCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        ensureCanManageTargetUser(ds, actorUserId, targetUserId);

        List<Problem> problems = new ArrayList<>();
        String number = normalizeBlankToNull(cmd.credentialNumber());
        if (number == null) {
            problems.add(Problem.of("credentialNumber", "Certificate or permit number is required."));
        } else if (number.length() > 64) {
            problems.add(Problem.of("credentialNumber", "Certificate number must be 64 characters or fewer."));
        }
        String type = normalizeBlankToNull(cmd.credentialType());
        if (type == null || !VALID_CREDENTIAL_TYPES.contains(type)) {
            problems.add(Problem.of("credentialType", "Select a valid Michigan MDE credential or permit type."));
        }
        String status = normalizeBlankToNull(cmd.status());
        if (status == null) {
            status = "active";
        } else if (!VALID_CREDENTIAL_STATUSES.contains(status)) {
            problems.add(Problem.of("status", "Select a valid credential status."));
        }
        if (cmd.issuedOn() != null && cmd.expiresOn() != null && cmd.expiresOn().isBefore(cmd.issuedOn())) {
            problems.add(Problem.of("expiresOn", "Expiration date cannot precede issue date."));
        }
        if (!problems.isEmpty()) {
            return ServiceResult.failed(problems);
        }

        List<String> normalizedEndorsements = normalizeEndorsements(cmd.endorsements());
        String endorsementsJson = JSON.writeValueAsString(normalizedEndorsements);
        String notes = normalizeBlankToNull(cmd.notes());
        if (notes != null && notes.length() > 500) {
            notes = notes.substring(0, 500);
        }

        final String finalStatus = status;
        final String finalNotes = notes;
        return inLockedAuditedTx(ds, actorUserId, "staff:cred:" + targetUserId, jdbc -> {
            if (cmd.credentialId() != null && cmd.credentialId() > 0) {
                int updated = jdbc.sql("""
                                UPDATE dbo.staff_credentials
                                SET credential_number = ?,
                                    credential_type = ?,
                                    issued_on = ?,
                                    expires_on = ?,
                                    endorsements_json = ?,
                                    status = ?,
                                    notes = ?,
                                    updated_at = SYSUTCDATETIME()
                                WHERE id = ? AND user_id = ?
                                """)
                        .params(
                                number,
                                type,
                                nullableDate(cmd.issuedOn()),
                                nullableDate(cmd.expiresOn()),
                                endorsementsJson,
                                finalStatus,
                                nullableString(finalNotes),
                                cmd.credentialId(),
                                targetUserId)
                        .update();
                if (updated != 1) {
                    return ServiceResult.failed("credentialId", "Credential record was not found.");
                }
                return ServiceResult.ok(cmd.credentialId());
            }

            long id = jdbc.sql("""
                            INSERT INTO dbo.staff_credentials (
                                user_id, credential_number, credential_type, issued_on, expires_on,
                                endorsements_json, status, notes
                            )
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?);
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)
                    .params(
                            targetUserId,
                            number,
                            type,
                            nullableDate(cmd.issuedOn()),
                            nullableDate(cmd.expiresOn()),
                            endorsementsJson,
                            finalStatus,
                            nullableString(finalNotes))
                    .query(Long.class)
                    .single();
            return ServiceResult.ok(id);
        });
    }

    public ServiceResult<Long> deactivateCredential(
            DataSource ds, long actorUserId, long targetUserId, long credentialId) {
        Objects.requireNonNull(ds, "ds");
        ensureCanManageTargetUser(ds, actorUserId, targetUserId);
        return inLockedAuditedTx(ds, actorUserId, "staff:cred:" + targetUserId, jdbc -> {
            int updated = jdbc.sql("""
                            UPDATE dbo.staff_credentials
                            SET status = N'inactive', updated_at = SYSUTCDATETIME()
                            WHERE id = ? AND user_id = ?
                            """)
                    .params(credentialId, targetUserId)
                    .update();
            if (updated != 1) {
                return ServiceResult.failed("credentialId", "Credential record was not found.");
            }
            return ServiceResult.ok(credentialId);
        });
    }

    public List<ExpiringCredentialAlert> listExpiringCredentials(
            DataSource ds, long actorUserId, int withinDays, Long schoolId) {
        Objects.requireNonNull(ds, "ds");
        StaffScope scope = access.requireDirectoryView(ds, actorUserId);
        if (schoolId != null && !scope.covers(schoolId)) {
            throw new StaffAccessDeniedException("You do not have access to credentials for the requested school.");
        }
        int boundedDays = Math.max(0, Math.min(365, withinDays));
        LocalDate today = today();
        LocalDate cutoff = today.plusDays(boundedDays);
        JdbcClient jdbc = JdbcClient.create(ds);

        List<ExpiringCredentialAlert> raw = jdbc.sql("""
                        SELECT sc.id AS credential_id,
                               u.id AS user_id,
                               u.display_name,
                               u.email,
                               COALESCE(sp.pic, u.state_staff_id) AS pic,
                               sp.primary_school_id,
                               s.name AS primary_school_name,
                               sc.credential_number,
                               sc.credential_type,
                               sc.expires_on
                        FROM dbo.staff_credentials AS sc
                        JOIN dbo.users AS u ON u.id = sc.user_id AND u.status = N'active'
                        LEFT JOIN dbo.staff_profiles AS sp ON sp.user_id = u.id
                        LEFT JOIN dbo.schools AS s ON s.id = sp.primary_school_id
                        WHERE sc.status = N'active'
                          AND sc.expires_on IS NOT NULL
                          AND sc.expires_on <= ?
                          AND (sp.employment_status IS NULL OR sp.employment_status IN (N'active', N'on_leave', N'contracted'))
                        ORDER BY sc.expires_on ASC, u.display_name ASC
                        """)
                .param(Date.valueOf(cutoff))
                .query((rs, n) -> {
                    LocalDate exp = toLocalDate(rs.getDate("expires_on"));
                    long days = ChronoUnit.DAYS.between(today, exp);
                    return new ExpiringCredentialAlert(
                            rs.getLong("credential_id"),
                            rs.getLong("user_id"),
                            rs.getString("display_name"),
                            rs.getString("email"),
                            rs.getString("pic"),
                            nullableLong(rs, "primary_school_id"),
                            rs.getString("primary_school_name"),
                            rs.getString("credential_number"),
                            rs.getString("credential_type"),
                            exp,
                            days,
                            days < 0);
                })
                .list();

        Map<Long, Set<Long>> memberships = scope.districtWide() && schoolId == null
                ? Map.of()
                : loadUserSchoolMemberships(jdbc);

        return raw.stream()
                .filter(a -> isUserVisibleInScope(a.primarySchoolId(), memberships.get(a.userId()), scope))
                .filter(a -> schoolId == null || schoolId.equals(a.primarySchoolId())
                        || memberships.getOrDefault(a.userId(), Set.of()).contains(schoolId))
                .toList();
    }

    // ---- REP Assignments CRUD --------------------------------------------------------------------------

    public ServiceResult<RepAssignmentSaveResult> upsertRepAssignment(
            DataSource ds, long actorUserId, long targetUserId, UpsertRepAssignmentCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        access.requireCredentialsManage(ds, actorUserId, cmd.schoolId());

        List<Problem> problems = new ArrayList<>();
        if (cmd.schoolYearId() <= 0) {
            problems.add(Problem.of("schoolYearId", "Select a school year."));
        }
        if (cmd.schoolId() <= 0) {
            problems.add(Problem.of("schoolId", "Select a building."));
        }
        String code = normalizeBlankToNull(cmd.repAssignmentCode());
        if (code == null || code.length() > 16) {
            problems.add(Problem.of("repAssignmentCode", "Enter a Michigan CEPI REP assignment code (1–16 characters)."));
        }
        BigDecimal fte = cmd.fte() == null ? ONE_FTE : cmd.fte().setScale(2, RoundingMode.HALF_UP);
        if (fte.compareTo(ZERO_FTE) <= 0 || fte.compareTo(ONE_FTE) > 0) {
            problems.add(Problem.of("fte", "REP assignment FTE must be greater than 0.00 and at most 1.00."));
        }
        if (!problems.isEmpty()) {
            return ServiceResult.failed(problems);
        }

        String fieldCode = normalizeBlankToNull(cmd.repFieldCode());
        if (fieldCode != null) {
            fieldCode = fieldCode.toUpperCase(Locale.ROOT);
        }
        String gradeSpan = normalizeBlankToNull(cmd.gradeSpan());
        final String finalFieldCode = fieldCode;

        return inLockedAuditedTx(ds, actorUserId, "staff:rep:" + targetUserId + ":" + cmd.schoolYearId(), jdbc -> {
            if (!schoolExists(jdbc, cmd.schoolId())) {
                return ServiceResult.failed("schoolId", "Selected building was not found.");
            }
            long assignmentId;
            if (cmd.assignmentId() != null && cmd.assignmentId() > 0) {
                int updated = jdbc.sql("""
                                UPDATE dbo.staff_rep_assignments
                                SET school_year_id = ?,
                                    school_id = ?,
                                    rep_assignment_code = ?,
                                    rep_field_code = ?,
                                    grade_span = ?,
                                    fte = ?,
                                    updated_at = SYSUTCDATETIME()
                                WHERE id = ? AND user_id = ?
                                """)
                        .params(
                                cmd.schoolYearId(),
                                cmd.schoolId(),
                                code.toUpperCase(Locale.ROOT),
                                nullableString(finalFieldCode),
                                nullableString(gradeSpan),
                                fte,
                                cmd.assignmentId(),
                                targetUserId)
                        .update();
                if (updated != 1) {
                    return ServiceResult.failed("assignmentId", "REP assignment was not found.");
                }
                assignmentId = cmd.assignmentId();
            } else {
                assignmentId = jdbc.sql("""
                                INSERT INTO dbo.staff_rep_assignments (
                                    user_id, school_year_id, school_id, rep_assignment_code,
                                    rep_field_code, grade_span, fte, active
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, 1);
                                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                                """)
                        .params(
                                targetUserId,
                                cmd.schoolYearId(),
                                cmd.schoolId(),
                                code.toUpperCase(Locale.ROOT),
                                nullableString(finalFieldCode),
                                nullableString(gradeSpan),
                                fte)
                        .query(Long.class)
                        .single();
            }

            BigDecimal totalFte = jdbc.sql("""
                            SELECT COALESCE(SUM(fte), CAST(0.00 AS DECIMAL(4,2)))
                            FROM dbo.staff_rep_assignments
                            WHERE user_id = ? AND school_year_id = ? AND active = 1
                            """)
                    .params(targetUserId, cmd.schoolYearId())
                    .query(BigDecimal.class)
                    .single()
                    .setScale(2, RoundingMode.HALF_UP);

            return ServiceResult.ok(new RepAssignmentSaveResult(
                    assignmentId, totalFte, totalFte.compareTo(ONE_FTE) > 0));
        });
    }

    public ServiceResult<Long> deactivateRepAssignment(
            DataSource ds, long actorUserId, long targetUserId, long assignmentId) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient pre = JdbcClient.create(ds);
        Optional<Long> schoolOpt = pre.sql("SELECT school_id FROM dbo.staff_rep_assignments WHERE id = ? AND user_id = ?")
                .params(assignmentId, targetUserId).query(Long.class).optional();
        if (schoolOpt.isEmpty()) {
            return ServiceResult.failed("assignmentId", "REP assignment was not found.");
        }
        access.requireCredentialsManage(ds, actorUserId, schoolOpt.get());

        return inLockedAuditedTx(ds, actorUserId, "staff:rep:" + targetUserId, jdbc -> {
            int updated = jdbc.sql("""
                            UPDATE dbo.staff_rep_assignments
                            SET active = 0, updated_at = SYSUTCDATETIME()
                            WHERE id = ? AND user_id = ?
                            """)
                    .params(assignmentId, targetUserId)
                    .update();
            if (updated != 1) {
                return ServiceResult.failed("assignmentId", "REP assignment was not found.");
            }
            return ServiceResult.ok(assignmentId);
        });
    }

    // ---- Teacher Endorsement & PIC Readiness Check -----------------------------------------------------

    public List<StaffEndorsementGap> evaluateEndorsementGaps(
            DataSource ds, long actorUserId, long schoolYearId, Long schoolId) {
        Objects.requireNonNull(ds, "ds");
        StaffScope scope = access.requireDirectoryView(ds, actorUserId);
        if (schoolId != null && !scope.covers(schoolId)) {
            throw new StaffAccessDeniedException("You do not have access to the requested school.");
        }
        long effectiveYear = schoolYearId > 0 ? schoolYearId : currentSchoolYearId(ds);
        if (effectiveYear <= 0) {
            return List.of();
        }
        return evaluateEndorsementGapsInternal(JdbcClient.create(ds), scope, effectiveYear, schoolId, today());
    }

    private List<StaffEndorsementGap> evaluateEndorsementGapsInternal(
            JdbcClient jdbc, StaffScope scope, long schoolYearId, Long filterSchoolId, LocalDate today) {
        record SectionTeacherRow(
                long userId,
                String displayName,
                String pic,
                long sectionId,
                long schoolId,
                String schoolName,
                String courseCode,
                String courseTitle,
                String sectionNumber,
                String teacherRole) {}

        List<SectionTeacherRow> assignments = jdbc.sql("""
                        SELECT st.user_id,
                               u.display_name,
                               COALESCE(sp.pic, u.state_staff_id) AS pic,
                               sec.id AS section_id,
                               sec.school_id,
                               s.name AS school_name,
                               c.course_code,
                               c.title AS course_title,
                               sec.section_number,
                               st.teacher_role
                        FROM dbo.section_teachers AS st
                        JOIN dbo.sections AS sec ON sec.id = st.section_id AND sec.active = 1
                        JOIN dbo.courses AS c ON c.id = sec.course_id
                        JOIN dbo.schools AS s ON s.id = sec.school_id
                        JOIN dbo.users AS u ON u.id = st.user_id AND u.status = N'active'
                        LEFT JOIN dbo.staff_profiles AS sp ON sp.user_id = u.id
                        WHERE st.active = 1
                          AND st.teacher_role IN (N'primary', N'co_teacher')
                          AND sec.school_year_id = ?
                        ORDER BY s.name, u.display_name, c.course_code, sec.section_number
                        """)
                .param(schoolYearId)
                .query((rs, n) -> new SectionTeacherRow(
                        rs.getLong("user_id"),
                        rs.getString("display_name"),
                        rs.getString("pic"),
                        rs.getLong("section_id"),
                        rs.getLong("school_id"),
                        rs.getString("school_name"),
                        rs.getString("course_code"),
                        rs.getString("course_title"),
                        rs.getString("section_number"),
                        rs.getString("teacher_role")))
                .list();

        if (assignments.isEmpty()) {
            return List.of();
        }

        Map<Long, List<CredLite>> credsByUser = loadCredentialsLite(jdbc);
        LocalDate sixtyDays = today.plusDays(DEFAULT_EXPIRY_WINDOW_DAYS);
        List<StaffEndorsementGap> gaps = new ArrayList<>();

        for (SectionTeacherRow a : assignments) {
            if (!scope.covers(a.schoolId())) {
                continue;
            }
            if (filterSchoolId != null && !filterSchoolId.equals(a.schoolId())) {
                continue;
            }
            if (!isValidMichiganPic(a.pic())) {
                gaps.add(new StaffEndorsementGap(
                        a.userId(), a.displayName(), a.pic(), a.sectionId(), a.schoolId(), a.schoolName(),
                        a.courseCode(), a.courseTitle(), a.sectionNumber(), a.teacherRole(),
                        EndorsementIssueKind.MISSING_OR_INVALID_PIC,
                        "Teacher is missing a valid 6-digit Michigan PIC required for CEPI TSDL/REP."));
            }
            List<CredLite> userCreds = credsByUser.getOrDefault(a.userId(), List.of());
            List<CredLite> validTeachingCreds = userCreds.stream()
                    .filter(c -> "active".equals(c.status()))
                    .filter(c -> StaffModels.TEACHING_CREDENTIAL_TYPES.contains(c.credentialType()))
                    .filter(c -> c.expiresOn() == null || !c.expiresOn().isBefore(today))
                    .toList();

            if (validTeachingCreds.isEmpty()) {
                gaps.add(new StaffEndorsementGap(
                        a.userId(), a.displayName(), a.pic(), a.sectionId(), a.schoolId(), a.schoolName(),
                        a.courseCode(), a.courseTitle(), a.sectionNumber(), a.teacherRole(),
                        EndorsementIssueKind.MISSING_ACTIVE_CREDENTIAL,
                        "Teacher has no active teaching certificate or permit covering this section."));
            } else {
                boolean allExpiringSoon = validTeachingCreds.stream()
                        .allMatch(c -> c.expiresOn() != null && !c.expiresOn().isAfter(sixtyDays));
                if (allExpiringSoon) {
                    LocalDate soonest = validTeachingCreds.stream()
                            .map(CredLite::expiresOn)
                            .min(Comparator.naturalOrder())
                            .orElse(today);
                    gaps.add(new StaffEndorsementGap(
                            a.userId(), a.displayName(), a.pic(), a.sectionId(), a.schoolId(), a.schoolName(),
                            a.courseCode(), a.courseTitle(), a.sectionNumber(), a.teacherRole(),
                            EndorsementIssueKind.CREDENTIAL_EXPIRING_SOON,
                            "Active teaching credential expires on " + soonest + "."));
                }
            }
        }
        return List.copyOf(gaps);
    }

    // ---- Internal helpers ------------------------------------------------------------------------------

    private void ensureCanManageTargetUser(DataSource ds, long actorUserId, long targetUserId) {
        JdbcClient jdbc = JdbcClient.create(ds);
        Optional<Long> schoolOpt = jdbc.sql("""
                        SELECT sp.primary_school_id
                        FROM dbo.users AS u
                        LEFT JOIN dbo.staff_profiles AS sp ON sp.user_id = u.id
                        WHERE u.id = ?
                        """)
                .param(targetUserId)
                .query((rs, n) -> Optional.ofNullable(nullableLong(rs, "primary_school_id")))
                .optional()
                .orElse(null);
        if (schoolOpt == null) {
            throw new IllegalArgumentException("Staff member was not found.");
        }
        access.requireCredentialsManage(ds, actorUserId, schoolOpt.orElse(null));
    }

    private <T> ServiceResult<T> inLockedAuditedTx(
            DataSource ds, long actorUserId, String lockKey, Function<JdbcClient, ServiceResult<T>> work) {
        try {
            if (appLockService != null) {
                return appLockService.withTransactionLock(ds, lockKey, 5, jdbc -> runAsActor(ds, actorUserId, work));
            }
            TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
            return tx.execute(status -> runAsActor(ds, actorUserId, work));
        } catch (DataIntegrityViolationException e) {
            return ServiceResult.failed("", "Database constraint rejected this change. Check duplicate PIC, email, or employee number.");
        }
    }

    private <T> ServiceResult<T> runAsActor(
            DataSource ds, long actorUserId, Function<JdbcClient, ServiceResult<T>> work) {
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> work.apply(JdbcClient.create(ds)));
        } catch (SQLException e) {
            throw new UncategorizedSQLException("Audited staff write", null, e);
        }
    }

    private static boolean isPicTakenByAnother(JdbcClient jdbc, String pic, long excludeUserId) {
        Integer fromProfiles = jdbc.sql("SELECT COUNT(*) FROM dbo.staff_profiles WHERE pic = ? AND user_id <> ?")
                .params(pic, excludeUserId).query(Integer.class).single();
        if (fromProfiles != null && fromProfiles > 0) {
            return true;
        }
        Integer fromUsers = jdbc.sql("SELECT COUNT(*) FROM dbo.users WHERE state_staff_id = ? AND id <> ?")
                .params(pic, excludeUserId).query(Integer.class).single();
        return fromUsers != null && fromUsers > 0;
    }

    private static boolean isEmployeeNumberTakenByAnother(JdbcClient jdbc, String empNo, long excludeUserId) {
        Integer count = jdbc.sql("SELECT COUNT(*) FROM dbo.staff_profiles WHERE employee_number = ? AND user_id <> ?")
                .params(empNo, excludeUserId).query(Integer.class).single();
        return count != null && count > 0;
    }

    private static boolean schoolExists(JdbcClient jdbc, long schoolId) {
        Integer count = jdbc.sql("SELECT COUNT(*) FROM dbo.schools WHERE id = ?")
                .param(schoolId).query(Integer.class).single();
        return count != null && count > 0;
    }

    private static List<SchoolOption> querySchoolsInScope(JdbcClient jdbc, StaffScope scope) {
        List<SchoolOption> all = jdbc.sql("""
                        SELECT id, name, state_school_code
                        FROM dbo.schools
                        WHERE active = 1
                        ORDER BY name
                        """)
                .query((rs, n) -> new SchoolOption(
                        rs.getLong("id"), rs.getString("name"), rs.getString("state_school_code")))
                .list();
        if (scope.districtWide()) {
            return all;
        }
        return all.stream().filter(s -> scope.covers(s.id())).toList();
    }

    private static Map<Long, Set<Long>> loadUserSchoolMemberships(JdbcClient jdbc) {
        Map<Long, Set<Long>> map = new HashMap<>();
        jdbc.sql("""
                        SELECT user_id, school_id FROM dbo.user_role_assignments
                        WHERE active = 1 AND school_id IS NOT NULL
                        UNION
                        SELECT st.user_id, sec.school_id
                        FROM dbo.section_teachers AS st
                        JOIN dbo.sections AS sec ON sec.id = st.section_id AND sec.active = 1
                        WHERE st.active = 1
                        """)
                .query((rs, n) -> {
                    map.computeIfAbsent(rs.getLong("user_id"), k -> new LinkedHashSet<>())
                            .add(rs.getLong("school_id"));
                    return null;
                }).list();
        return map;
    }

    private static Map<Long, List<CredLite>> loadCredentialsLite(JdbcClient jdbc) {
        Map<Long, List<CredLite>> map = new HashMap<>();
        jdbc.sql("SELECT user_id, credential_type, expires_on, status FROM dbo.staff_credentials")
                .query((rs, n) -> {
                    map.computeIfAbsent(rs.getLong("user_id"), k -> new ArrayList<>())
                            .add(new CredLite(
                                    rs.getString("credential_type"),
                                    toLocalDate(rs.getDate("expires_on")),
                                    rs.getString("status")));
                    return null;
                }).list();
        return map;
    }

    private static Map<Long, Integer> loadActiveSectionCounts(JdbcClient jdbc, long schoolYearId) {
        if (schoolYearId <= 0) {
            return Map.of();
        }
        Map<Long, Integer> map = new HashMap<>();
        jdbc.sql("""
                        SELECT st.user_id, COUNT(DISTINCT st.section_id) AS cnt
                        FROM dbo.section_teachers AS st
                        JOIN dbo.sections AS sec ON sec.id = st.section_id AND sec.active = 1
                        WHERE st.active = 1
                          AND st.teacher_role IN (N'primary', N'co_teacher')
                          AND sec.school_year_id = ?
                        GROUP BY st.user_id
                        """)
                .param(schoolYearId)
                .query((rs, n) -> {
                    map.put(rs.getLong("user_id"), rs.getInt("cnt"));
                    return null;
                }).list();
        return map;
    }

    private static boolean isUserVisibleInScope(Long primarySchoolId, Set<Long> memberships, StaffScope scope) {
        if (scope.districtWide()) {
            return true;
        }
        if (primarySchoolId != null && scope.covers(primarySchoolId)) {
            return true;
        }
        if (memberships != null) {
            for (Long sid : memberships) {
                if (scope.covers(sid)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isPermitType(String credentialType) {
        return "daily_permit".equals(credentialType)
                || "full_year_permit".equals(credentialType)
                || "expert_in_residence".equals(credentialType);
    }

    public static List<String> normalizeEndorsements(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        Set<String> cleaned = new LinkedHashSet<>();
        for (String entry : raw) {
            if (entry == null) {
                continue;
            }
            for (String part : entry.split("[,;\\s]+")) {
                String token = part.trim().toUpperCase(Locale.ROOT);
                if (!token.isEmpty()) {
                    cleaned.add(token.length() <= 32 ? token : token.substring(0, 32));
                }
            }
        }
        return List.copyOf(cleaned);
    }

    public static List<String> parseEndorsementsJson(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> parsed = JSON.readValue(json, STRING_LIST_TYPE);
            return parsed == null ? List.of() : List.copyOf(parsed);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private static String firstNonBlank(String a, String b) {
        String cleanA = normalizeBlankToNull(a);
        return cleanA != null ? cleanA : normalizeBlankToNull(b);
    }

    private static String normalizeBlankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static boolean containsIgnoreCase(String value, String lowerNeedle) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(lowerNeedle);
    }

    private static Object nullableString(String value) {
        return value == null ? new SqlParameterValue(Types.NVARCHAR, null) : value;
    }

    private static Object nullableDate(LocalDate value) {
        return value == null ? new SqlParameterValue(Types.DATE, null) : Date.valueOf(value);
    }

    private static Object nullableLongParam(Long value) {
        return value == null ? new SqlParameterValue(Types.BIGINT, null) : value;
    }

    private static Long nullableLong(java.sql.ResultSet rs, String col) throws SQLException {
        long v = rs.getLong(col);
        return rs.wasNull() ? null : v;
    }

    private static LocalDate toLocalDate(Date d) {
        return d == null ? null : d.toLocalDate();
    }

    private record CredLite(String credentialType, LocalDate expiresOn, String status) {}

    private record RawStaffRow(
            long userId,
            String displayName,
            String email,
            String userStatus,
            String stateStaffId,
            Long profileId,
            String pic,
            String employeeNumber,
            String employmentStatus,
            Long primarySchoolId,
            String primarySchoolName,
            BigDecimal fte,
            String jobTitle,
            String phone,
            String roomNumber) {}

    private record RawStaffDetailRow(
            long userId,
            String displayName,
            String email,
            String userStatus,
            String stateStaffId,
            Long profileId,
            String pic,
            String employeeNumber,
            String legalFirstName,
            String legalMiddleName,
            String legalLastName,
            String legalNameSuffix,
            LocalDate birthDate,
            LocalDate hireDate,
            LocalDate terminationDate,
            String employmentStatus,
            Long primarySchoolId,
            String primarySchoolName,
            BigDecimal fte,
            String jobTitle,
            String phone,
            String roomNumber) {}
}
