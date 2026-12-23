package org.hydrogen.web.students;

import jakarta.servlet.http.HttpServletRequest;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.attendance.AttendanceAccessService;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.documents.StudentDocumentAccessService;
import org.hydrogen.domain.enrollment.Neighbors;
import org.hydrogen.domain.enrollment.SearchQuery;
import org.hydrogen.domain.enrollment.Student;
import org.hydrogen.domain.enrollment.StudentSearchService;
import org.hydrogen.domain.health.HealthAccessService;
import org.hydrogen.domain.portals.StudentPortalAccountAccessService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.sped.SpedAccessService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.security.TemplateSecurity;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * What every tab of one student's record shares: whose record, which tab, the search that led here (so
 * Prev and Next step through that search and stay on the same tab), and whether the person can make changes.
 *
 * <p>The search lives in the page address, not in a cookie or the session, so two browser tabs on two
 * different searches never disturb each other.
 *
 * @param tab {@code record}, {@code guardians}, {@code enrollments} or {@code history}
 * @param q the search text the user came from; empty when they came straight to the student
 * @param notice the words to show after a change, or null
 * @param canEdit false when nobody is signed in: the forms say so instead of failing on submit
 */
public record StudentFrame(
        String districtName,
        boolean privacyBlurred,
        Student student,
        String tab,
        String q,
        Neighbors neighbors,
        String notice,
        boolean canEdit) {

    /** Lightweight Tier-1 safety/program indicator chip rendered in {@code layout/student_header.jte}. */
    public record SafetyChip(String label, String href, String chipClass, String icon) {}

    public String tabTitle() {
        return switch (tab == null ? "" : tab) {
            case "guardians" -> "Parents & Guardians";
            case "enrollments" -> "Enrollment & FTE";
            case "schedule" -> "Schedule";
            case "attendance" -> "Attendance";
            case "assessments" -> "Assessments";
            case "transcript" -> "Transcript";
            case "sped" -> "Special Ed & Plans";
            case "health" -> "Health";
            case "transportation" -> "Transportation";
            case "fees" -> "Fees";
            case "assets" -> "Devices";
            case "documents" -> "Documents";
            case "portal-access" -> "Student Portal Access";
            case "history" -> "Change History";
            default -> "Demographics";
        };
    }

    /** The address of {@code section} for this student, carrying the search. */
    public String href(String section) {
        return hrefFor(student.id(), section);
    }

    /** The address of {@code section} for another student (Prev or Next), carrying the search and so the tab. */
    public String hrefFor(long studentId, String section) {
        return "/students/" + studentId + "/" + section + searchSuffix();
    }

    /** The address of this page, for the Privacy Blur toggle to come back to. */
    public String currentPath() {
        return "/students/" + student.id() + "/" + tab + searchSuffix();
    }

    /** The address of the student list for the search that led here. */
    public String listHref() {
        return q.isEmpty() ? "/students" : "/students?q=" + URLEncoder.encode(q, StandardCharsets.UTF_8);
    }

    public String searchSuffix() {
        return encodeQSuffix(q);
    }

    public boolean steps() {
        return neighbors.position() > 0;
    }

    /** Role-scoped Tier-1 safety chips for this student header. */
    public List<SafetyChip> safetyChips() {
        return safetyChipsFor(student.id(), searchSuffix());
    }

    /** Encodes a working-list search query as {@code "?q=..."} or returns {@code ""} when blank. */
    public static String encodeQSuffix(String q) {
        if (q == null || q.trim().isEmpty()) {
            return "";
        }
        return "?q=" + URLEncoder.encode(q.trim(), StandardCharsets.UTF_8);
    }

    /** Whether the current signed-in user holds attendance-desk write permission to log/submit excuses. */
    public static boolean canLogAbsence() {
        ContextSupport sup = ContextSupport.current;
        if (sup == null || sup.attendanceAccess == null) {
            return false;
        }
        DataSource ds = sup.currentDataSource();
        Long actor = currentActorId();
        if (ds == null || actor == null || actor <= 0) {
            return false;
        }
        try {
            return sup.attendanceAccess.clerkWriteAccess(ds, actor).hasAny();
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /** Whether the current user can open {@code /students/{id}/health} (includes teachers with Tier-1 alert access). */
    public static boolean canViewStudentHealth(long studentId) {
        ContextSupport sup = ContextSupport.current;
        if (sup == null || sup.healthAccess == null) {
            return true;
        }
        DataSource ds = sup.currentDataSource();
        Long actor = currentActorId();
        if (ds == null || actor == null || actor <= 0 || studentId <= 0) {
            return false;
        }
        try {
            return sup.healthAccess.studentAccessFor(ds, actor, studentId).canViewAny();
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /** Whether the current user can open {@code /students/{id}/documents}. */
    public static boolean canViewStudentDocuments(long studentId) {
        ContextSupport sup = ContextSupport.current;
        if (sup == null || sup.documentAccess == null) {
            return true;
        }
        DataSource ds = sup.currentDataSource();
        Long actor = currentActorId();
        if (ds == null || actor == null || actor <= 0 || studentId <= 0) {
            return false;
        }
        try {
            return sup.documentAccess.evaluateForStudent(ds, actor, studentId).canView();
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /** Whether the current user can open {@code /students/{id}/portal-access}. */
    public static boolean canViewStudentPortalAccess(long studentId) {
        ContextSupport sup = ContextSupport.current;
        if (sup == null || sup.portalAccess == null) {
            return true;
        }
        DataSource ds = sup.currentDataSource();
        Long actor = currentActorId();
        if (ds == null || actor == null || actor <= 0 || studentId <= 0) {
            return false;
        }
        try {
            return sup.portalAccess.canViewStudent(ds, actor, studentId);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /** Resolves Working-List Prev/Next neighbors for secondary student tabs without altering controller constructors. */
    public static Neighbors resolveNeighbors(long studentId, String q) {
        ContextSupport sup = ContextSupport.current;
        if (sup == null || sup.studentSearch == null || sup.studentScope == null || studentId <= 0) {
            return Neighbors.none();
        }
        DataSource ds = sup.currentDataSource();
        Long actor = currentActorId();
        if (ds == null || actor == null || actor <= 0) {
            return Neighbors.none();
        }
        try {
            String text = q == null ? "" : q.trim();
            SearchQuery query = SearchQuery.parse(text);
            StudentScopeService.ScopeFilter filter = sup.studentScope.viewFilter(ds, actor);
            Neighbors found = sup.studentSearch.neighbors(ds, query, studentId, filter);
            if (found.position() == 0 && query.status() != SearchQuery.Status.ALL) {
                found = sup.studentSearch.neighbors(ds, query.withAllStatuses(), studentId, filter);
            }
            return found.position() > 0 ? found : Neighbors.none();
        } catch (RuntimeException ignored) {
            return Neighbors.none();
        }
    }

    /**
     * Resolves lightweight, role-scoped Tier-1 header safety chips for {@code studentId}:
     * <ul>
     *   <li>Life-Safety Health Alert (if user can view Tier-1 health alerts) -> {@code /students/{id}/health};</li>
     *   <li>{@code Do Not Release} custody alert (if user can view guardians/contacts) -> {@code /students/{id}/guardians};</li>
     *   <li>Active {@code IEP} / {@code 504} badge (if user can view Tier-1 SpEd accommodations) -> {@code /students/{id}/sped}.</li>
     * </ul>
     * Uses only standard flat {@code b3c-chip} semantic alert/warning/info styles (never Tier-3 teal).
     */
    @SuppressWarnings("unchecked")
    public static List<SafetyChip> safetyChipsFor(long studentId, String qSuffix) {
        ContextSupport sup = ContextSupport.current;
        if (sup == null || studentId <= 0) {
            return List.of();
        }
        DataSource ds = sup.currentDataSource();
        Long actor = currentActorId();
        if (ds == null || actor == null || actor <= 0) {
            return List.of();
        }
        String qs = qSuffix == null ? "" : qSuffix;
        HttpServletRequest req = currentRequest();
        String cacheKey = StudentFrame.class.getName() + ".CHIPS." + studentId + "." + qs;
        if (req != null && req.getAttribute(cacheKey) instanceof List<?> cached) {
            return (List<SafetyChip>) cached;
        }

        List<SafetyChip> chips = new ArrayList<>(4);
        JdbcClient jdbc = JdbcClient.create(ds);

        // 1. Life-Safety Health Alert (Tier 1)
        if (sup.healthAccess != null) {
            try {
                HealthAccessService.StudentHealthAccess ha = sup.healthAccess.studentAccessFor(ds, actor, studentId);
                if (ha.moduleEnabled() && ha.canViewTier1()) {
                    record AlertRow(String chipLabel, String compactLabel, String severity) {}
                    jdbc.sql("""
                            SELECT TOP 1 chip_label, compact_chip_label, severity
                            FROM dbo.health_alerts
                            WHERE student_id = ?
                              AND active = 1
                              AND (? = 0 OR applies_to_host_schools = 1)
                            ORDER BY CASE severity
                                         WHEN N'life_threatening' THEN 0
                                         WHEN N'high' THEN 1
                                         ELSE 2
                                     END, id ASC
                            """)
                            .params(studentId, ha.hostSchoolOnly() ? 1 : 0)
                            .query((rs, n) -> new AlertRow(
                                    rs.getString("chip_label"),
                                    rs.getString("compact_chip_label"),
                                    rs.getString("severity")))
                            .optional()
                            .ifPresent(alert -> {
                                String label = (alert.compactLabel() != null && !alert.compactLabel().isBlank())
                                        ? alert.compactLabel().trim()
                                        : ((alert.chipLabel() != null && !alert.chipLabel().isBlank())
                                                ? alert.chipLabel().trim()
                                                : "Health alert");
                                String sev = alert.severity() == null ? "" : alert.severity();
                                String chipClass = ("life_threatening".equalsIgnoreCase(sev) || "high".equalsIgnoreCase(sev))
                                        ? "b3c-chip--alert"
                                        : "b3c-chip--warn";
                                chips.add(new SafetyChip(label, "/students/" + studentId + "/health" + qs, chipClass, "warning"));
                            });
                }
            } catch (RuntimeException ignored) {
                // Fail-closed: omit chip if health schema/service is unavailable.
            }
        }

        // 2. Do Not Release custody alert
        if (sup.studentScope != null) {
            try {
                if (sup.studentScope.canView(ds, actor, studentId)) {
                    List<String> flagsList = jdbc.sql("""
                            SELECT flags_json
                            FROM dbo.student_guardians
                            WHERE student_id = ?
                              AND ended_at IS NULL
                              AND flags_json IS NOT NULL
                            """)
                            .param(studentId)
                            .query(String.class)
                            .list();
                    boolean hasDnr = false;
                    for (String flagsJson : flagsList) {
                        if (hasDoNotReleaseFlag(flagsJson)) {
                            hasDnr = true;
                            break;
                        }
                    }
                    if (hasDnr) {
                        chips.add(new SafetyChip(
                                "Do Not Release",
                                "/students/" + studentId + "/guardians" + qs,
                                "b3c-chip--alert",
                                "warning"));
                    }
                }
            } catch (RuntimeException ignored) {
                // Fail-closed: omit chip if guardian schema/service is unavailable.
            }
        }

        // 3. Active IEP / 504 Tier-1 badge
        if (sup.spedAccess != null) {
            try {
                if (sup.spedAccess.evaluateStudentAccess(ds, actor, studentId).allowed()) {
                    List<String> planTypes = jdbc.sql("""
                            SELECT DISTINCT plan_type
                            FROM dbo.support_plans
                            WHERE student_id = ?
                              AND status = N'active'
                              AND plan_type IN (N'iep', N'plan_504')
                            """)
                            .param(studentId)
                            .query(String.class)
                            .list();
                    boolean hasIep = planTypes.stream().anyMatch(t -> "iep".equalsIgnoreCase(t));
                    boolean has504 = planTypes.stream().anyMatch(t -> "plan_504".equalsIgnoreCase(t));
                    if (hasIep) {
                        chips.add(new SafetyChip(
                                "IEP",
                                "/students/" + studentId + "/sped" + qs,
                                "b3c-chip--info",
                                "accessibility_new"));
                    }
                    if (has504) {
                        chips.add(new SafetyChip(
                                "504",
                                "/students/" + studentId + "/sped" + qs,
                                "b3c-chip--info",
                                "accessibility_new"));
                    }
                }
            } catch (RuntimeException ignored) {
                // Fail-closed: omit chip if SpEd schema/service is unavailable.
            }
        }

        List<SafetyChip> result = List.copyOf(chips);
        if (req != null) {
            req.setAttribute(cacheKey, result);
        }
        return result;
    }

    private static boolean hasDoNotReleaseFlag(String flagsJson) {
        if (flagsJson == null || flagsJson.isBlank()) {
            return false;
        }
        String lower = flagsJson.toLowerCase(Locale.ROOT);
        return lower.contains("do_not_release")
                || lower.contains("no_contact")
                || lower.contains("custody_restriction");
    }

    private static Long currentActorId() {
        AuthUser user = TemplateSecurity.currentUser();
        if (user != null && user.userId() > 0) {
            return user.userId();
        }
        HttpServletRequest req = currentRequest();
        if (req != null && req.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE) instanceof Number id
                && id.longValue() > 0) {
            return id.longValue();
        }
        return null;
    }

    private static HttpServletRequest currentRequest() {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        return attrs instanceof ServletRequestAttributes sra ? sra.getRequest() : null;
    }

    /**
     * Optional Spring bridge holding {@link ObjectProvider}-resolved services so {@link StudentFrame}'s
     * canonical constructor stays unchanged and {@code @WebMvcTest} slice tests never break.
     */
    @Component
    @ConditionalOnHydrogenRole(HydrogenRole.WEB)
    public static final class ContextSupport {

        static volatile ContextSupport current;

        final TenantPoolManager pools;
        final AttendanceAccessService attendanceAccess;
        final HealthAccessService healthAccess;
        final SpedAccessService spedAccess;
        final StudentScopeService studentScope;
        final StudentSearchService studentSearch;
        final StudentPortalAccountAccessService portalAccess;
        final StudentDocumentAccessService documentAccess;

        public ContextSupport(
                ObjectProvider<TenantPoolManager> poolsProvider,
                ObjectProvider<AttendanceAccessService> attendanceAccessProvider,
                ObjectProvider<HealthAccessService> healthAccessProvider,
                ObjectProvider<SpedAccessService> spedAccessProvider,
                ObjectProvider<StudentScopeService> studentScopeProvider,
                ObjectProvider<StudentSearchService> studentSearchProvider,
                ObjectProvider<StudentPortalAccountAccessService> portalAccessProvider) {
            this(
                    poolsProvider,
                    attendanceAccessProvider,
                    healthAccessProvider,
                    spedAccessProvider,
                    studentScopeProvider,
                    studentSearchProvider,
                    portalAccessProvider,
                    null);
        }

        @Autowired
        public ContextSupport(
                ObjectProvider<TenantPoolManager> poolsProvider,
                ObjectProvider<AttendanceAccessService> attendanceAccessProvider,
                ObjectProvider<HealthAccessService> healthAccessProvider,
                ObjectProvider<SpedAccessService> spedAccessProvider,
                ObjectProvider<StudentScopeService> studentScopeProvider,
                ObjectProvider<StudentSearchService> studentSearchProvider,
                ObjectProvider<StudentPortalAccountAccessService> portalAccessProvider,
                ObjectProvider<StudentDocumentAccessService> documentAccessProvider) {
            this.pools = poolsProvider != null ? poolsProvider.getIfAvailable() : null;
            this.attendanceAccess = attendanceAccessProvider != null ? attendanceAccessProvider.getIfAvailable() : null;
            this.healthAccess = healthAccessProvider != null ? healthAccessProvider.getIfAvailable() : null;
            this.spedAccess = spedAccessProvider != null ? spedAccessProvider.getIfAvailable() : null;
            this.studentScope = studentScopeProvider != null ? studentScopeProvider.getIfAvailable() : null;
            this.studentSearch = studentSearchProvider != null ? studentSearchProvider.getIfAvailable() : null;
            this.portalAccess = portalAccessProvider != null ? portalAccessProvider.getIfAvailable() : null;
            this.documentAccess = documentAccessProvider != null ? documentAccessProvider.getIfAvailable() : null;
            current = this;
        }

        DataSource currentDataSource() {
            if (pools == null) {
                return null;
            }
            TenantDescriptor tenant = TenantContext.current().orElse(null);
            return tenant != null ? pools.primaryFor(tenant) : null;
        }
    }
}
