package org.hydrogen.web.ui.shell;

import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.hydrogen.domain.home.HomeReach;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Computes the signed-in user's permission-filtered areas, modules, mega-menu sub-links, and top-level workspaces once
 * per request using {@link HomeReachService}.
 *
 * <p>Both {@code hydrogen}'s left quick-launch rail and {@code orbit}'s 3-column mega-menu, docked rail, and mobile
 * drawer render exclusively from this permission-filtered model. In unauthenticated or minimal smoke-test contexts
 * where no role service or signed-in user is present, {@link #baseline()} returns the baseline module set so existing
 * shell hygiene and smoke tests continue to pass unchanged.
 */
@Component
@ConditionalOnDataWorkspaceRole
public class ShellNavigation {

    private static final Logger log = LoggerFactory.getLogger(ShellNavigation.class);

    public record NavLink(String label, String href) {}

    public record NavModule(
            String id,
            String label,
            String area,
            String href,
            String icon,
            List<NavLink> features,
            List<NavLink> reports,
            List<NavLink> codes,
            List<NavLink> settings,
            List<NavLink> utilities) {

        public boolean hasColumn3() {
            return !codes.isEmpty() || !settings.isEmpty() || !utilities.isEmpty();
        }
    }

    public record NavArea(String id, String label, String icon, List<NavModule> modules) {

        public List<NavLink> features() {
            return collect(NavModule::features);
        }

        public List<NavLink> reports() {
            return collect(NavModule::reports);
        }

        public List<NavLink> codes() {
            return collect(NavModule::codes);
        }

        public List<NavLink> settings() {
            return collect(NavModule::settings);
        }

        public List<NavLink> utilities() {
            return collect(NavModule::utilities);
        }

        public boolean hasColumn3() {
            return !codes().isEmpty() || !settings().isEmpty() || !utilities().isEmpty();
        }

        private List<NavLink> collect(java.util.function.Function<NavModule, List<NavLink>> getter) {
            List<NavLink> out = new ArrayList<>();
            for (NavModule m : modules) {
                out.addAll(getter.apply(m));
            }
            return List.copyOf(out);
        }
    }

    public record WorkspaceItem(String id, String label, String href, String icon) {}

    public record NavigationView(
            List<NavArea> areas,
            List<NavModule> allModules,
            List<WorkspaceItem> workspaces,
            boolean canViewReports,
            boolean canViewOutreach,
            boolean canManageDistrictSettings) {

        public String activeAreaId(String activeModule) {
            if (activeModule != null && !activeModule.isBlank()) {
                for (NavArea area : areas) {
                    for (NavModule mod : area.modules()) {
                        if (mod.label().equalsIgnoreCase(activeModule)) {
                            return area.id();
                        }
                    }
                }
            }
            return areas.isEmpty() ? "daily" : areas.getFirst().id();
        }

        public boolean hasModule(String label) {
            if (label == null) {
                return false;
            }
            for (NavModule mod : allModules) {
                if (mod.label().equalsIgnoreCase(label)) {
                    return true;
                }
            }
            return false;
        }
    }

    private static final NavigationView BASELINE = build(AccessCheck.ALL);

    private final HomeReachService reachService;

    public ShellNavigation() {
        this((HomeReachService) null);
    }

    @Autowired
    public ShellNavigation(ObjectProvider<HomeReachService> reachServiceProvider) {
        this(reachServiceProvider != null ? reachServiceProvider.getIfAvailable() : null);
    }

    public ShellNavigation(HomeReachService reachService) {
        this.reachService = reachService;
    }

    /** Full baseline navigation used only when unauthenticated or when no role service is wired in a minimal test. */
    public static NavigationView baseline() {
        return BASELINE;
    }

    /** Computes the permission-filtered navigation for {@code userId}, falling back to {@link #baseline()} if unavailable. */
    public NavigationView forUser(DataSource ds, Long userId) {
        if (ds == null || userId == null || userId <= 0 || reachService == null) {
            return BASELINE;
        }
        try {
            HomeReach reach = reachService.reachOf(ds, userId);
            return forReach(reach);
        } catch (RuntimeException e) {
            log.debug("Falling back to baseline shell navigation for user {}: {}", userId, e.getMessage());
            return BASELINE;
        }
    }

    /** Computes the permission-filtered navigation from an already-loaded {@link HomeReach}. */
    public NavigationView forReach(HomeReach reach) {
        if (reach == null) {
            return BASELINE;
        }
        return build(AccessCheck.fromReach(reach));
    }

    public boolean canManageDistrictSettings(DataSource ds, long userId) {
        if (ds == null || userId <= 0 || reachService == null) {
            return false;
        }
        HomeReach reach = reachService.reachOf(ds, userId);
        return reach.hasPermission("district.settings") || reach.hasPermission("roles.edit");
    }

    private static NavigationView build(AccessCheck a) {
        boolean hasStabilityLiaison = !a.isBaseline()
                && a.any("special_programs.mckinney_vento_liaison", "special_programs.foster_care_liaison");
        boolean hasNonLiaisonWork = a.isTeaching() || a.any(
                "students.edit_details", "attendance.desk", "attendance.desk_school_wide",
                "gradebook.cover", "sections.view_any", "standards.grade_cover",
                "report_cards.desk", "report_cards.publish", "transcripts.desk",
                "substitutes.desk", "scheduling.view", "scheduling.edit_master",
                "transportation.desk", "transportation.dismissal_desk", "assets.desk",
                "sped.desk", "sped.view_plans", "sped.manage_iep", "sped.manage_504",
                "sped.referrals_manage", "sped.evaluations_manage", "sped.mdr_manage",
                "sped.service_delivery", "sped.service_cosign", "sped.progress_manage",
                "sped.progress_publish", "sped.medicaid_billing", "sped.settings_manage",
                "special_programs.el_manage", "special_programs.gifted_title_i",
                "health.desk", "counseling.desk", "outreach.use", "cafeteria.desk",
                "fees.desk", "integrations.hub", "roles.edit", "district.settings", "staff.manage",
                "calendar.view", "calendar.manage", "academics.grading_setup", "academics.attendance_codes",
                "staff.directory_view", "staff.credentials_manage", "portals.invitations_manage",
                "portals.student_accounts_manage", "attendance.bulk_entry", "attendance.truancy_manage",
                "gradebook.power_tools", "attendance.seating_charts",
                "comms.view", "comms.manage");
        boolean stabilityLiaisonOnly = hasStabilityLiaison && !hasNonLiaisonWork;
        if (stabilityLiaisonOnly) {
            NavModule stabilityMod = new NavModule(
                    "stability",
                    "Stability Liaison",
                    "Support",
                    "/special-programs/stability",
                    "lock",
                    List.of(new NavLink("Sealed Liaison Console", "/special-programs/stability")),
                    List.of(),
                    List.of(),
                    List.of(),
                    List.of());
            NavArea supportArea = new NavArea("support", "Support", "support", List.of(stabilityMod));
            List<WorkspaceItem> liaisonWorkspaces = List.of(
                    new WorkspaceItem("stability", "Stability Liaison", "/special-programs/stability", "lock"));
            return new NavigationView(
                    List.of(supportArea),
                    List.of(stabilityMod),
                    liaisonWorkspaces,
                    false,
                    false,
                    false);
        }

        List<NavArea> areas = new ArrayList<>(4);
        List<NavModule> allModules = new ArrayList<>();

        // ---- 1. Daily ----
        var terms = UiShellContext.terminology();
        List<NavModule> daily = new ArrayList<>();
        daily.add(new NavModule(
                "home", "Home", "Daily", "/home", "apps",
                List.of(new NavLink("Home", "/home")),
                a.any("data.query", "report_cards.desk") ? List.of(new NavLink("Reports Hub", "/reports")) : List.of(),
                List.of(),
                List.of(new NavLink("Account Security", "/account/security")),
                List.of()));

        if (a.any("attendance.desk", "attendance.desk_school_wide", "attendance.bulk_entry", "attendance.truancy_manage")) {
            List<NavLink> feats = new ArrayList<>();
            if (a.any("attendance.desk", "attendance.desk_school_wide")) {
                feats.add(new NavLink("Daily Attendance", "/attendance/clerk"));
                feats.add(new NavLink("Absence Excuses", "/attendance/excuses"));
            }
            if (a.any("attendance.bulk_entry")) {
                feats.add(new NavLink("Bulk Attendance Entry", "/attendance/clerk/bulk"));
            }
            if (a.any("attendance.truancy_manage")) {
                feats.add(new NavLink("Truancy & Chronic Absence", "/attendance/truancy"));
            }
            List<NavLink> codes = a.any("academics.attendance_codes", "district.settings")
                    ? List.of(new NavLink("Attendance Codes", "/district/attendance-codes"))
                    : List.of();
            String primaryHref = !feats.isEmpty() ? feats.getFirst().href() : "/attendance/clerk";
            daily.add(new NavModule(
                    "attendance", "Attendance", "Daily", primaryHref, "event_available",
                    List.copyOf(feats),
                    a.any("data.query", "attendance.count_day_year_round")
                            ? List.of(new NavLink("Attendance Reports", "/reports"))
                            : List.of(),
                    codes, List.of(), List.of()));
        }

        if (a.isTeaching() || a.any("gradebook.cover", "sections.view_any", "standards.grade_cover", "district.settings")) {
            List<NavLink> feats = new ArrayList<>();
            feats.add(new NavLink("Gradebook", "/gradebook"));
            List<NavLink> settings = new ArrayList<>();
            if (a.any("standards.manage")) {
                settings.add(new NavLink("Standards Catalog", "/district/standards"));
            }
            if (a.any("academics.grading_setup", "district.settings")) {
                settings.add(new NavLink(terms.markingPeriodPlural() + " & Scales", "/district/grading-setup"));
            }
            daily.add(new NavModule(
                    "gradebook", "Gradebook", "Daily", "/gradebook", "grading",
                    List.copyOf(feats), List.of(), List.of(), List.copyOf(settings), List.of()));
        }

        if (a.any("report_cards.desk", "report_cards.publish", "report_cards.configure", "transcripts.desk")) {
            List<NavLink> feats = new ArrayList<>();
            feats.add(new NavLink("Report Cards", "/report-cards"));
            daily.add(new NavModule(
                    "report-cards", "Report Cards", "Daily", "/report-cards", "description",
                    List.copyOf(feats),
                    a.any("report_cards.bulk_print", "report_cards.desk")
                            ? List.of(new NavLink("Report Card Packets", "/report-cards"))
                            : List.of(),
                    List.of(), List.of(), List.of()));
        }

        if (a.any("substitutes.desk", "substitutes.assign_coverage", "substitutes.issue_pass", "substitutes.settings")) {
            List<NavLink> feats = new ArrayList<>();
            feats.add(new NavLink("Sub Coverage", "/substitutes"));
            List<NavLink> settings = new ArrayList<>();
            if (a.any("substitutes.settings")) {
                settings.add(new NavLink("Substitute Policies", "/substitutes"));
            }
            daily.add(new NavModule(
                    "substitutes", "Substitutes", "Daily", "/substitutes", "supervisor_account",
                    List.copyOf(feats), List.of(), List.of(), List.copyOf(settings), List.of()));
        }

        addArea(areas, allModules, "daily", "Daily", "apps", daily);

        // ---- 2. Enrollment ----
        List<NavModule> enrollment = new ArrayList<>();
        if (a.any("students.menu", "students.edit_details") || a.hasOfficeAccess()) {
            List<NavLink> feats = new ArrayList<>();
            feats.add(new NavLink("Student Directory", "/students"));
            if (a.any("students.edit_details")) {
                feats.add(new NavLink("Enroll New Student", "/students/new"));
            }
            List<NavLink> codes = new ArrayList<>();
            if (a.any("district.settings")) {
                codes.add(new NavLink("Custom Fields", "/district/custom-fields"));
            }
            enrollment.add(new NavModule(
                    "students", "Students", "Enrollment", "/students", "groups",
                    List.copyOf(feats),
                    a.any("data.query") ? List.of(new NavLink("Enrollment Reports", "/reports")) : List.of(),
                    List.copyOf(codes), List.of(), List.of()));
        }

        if (a.any("students.edit_details", "enrollment_codes.record", "district.settings")) {
            enrollment.add(new NavModule(
                    "pre-enrollment", "Pre-Enrollment", "Enrollment", "/pre-enrollment", "person_add",
                    List.of(new NavLink("New Student Registration", "/pre-enrollment")),
                    List.of(), List.of(), List.of(), List.of()));
        }

        if (a.any("scheduling.view", "scheduling.edit_master", "scheduling.manage_courses")) {
            List<NavLink> feats = new ArrayList<>();
            feats.add(new NavLink("Master Schedule", "/scheduling"));
            List<NavLink> codes = new ArrayList<>();
            if (a.any("scheduling.manage_courses")) {
                codes.add(new NavLink("Course Catalog", "/scheduling"));
            }
            enrollment.add(new NavModule(
                    "scheduling", "Scheduling", "Enrollment", "/scheduling", "calendar_month",
                    List.copyOf(feats), List.of(), List.copyOf(codes), List.of(), List.of()));
        }

        if (a.any("transportation.desk", "transportation.dismissal_desk", "transportation.manage_routes",
                "transportation.driver_roster")) {
            List<NavLink> feats = new ArrayList<>();
            if (a.any("transportation.desk", "transportation.manage_routes", "transportation.driver_roster")) {
                feats.add(new NavLink("Transportation Routes", "/transportation"));
            }
            if (a.any("transportation.dismissal_desk")) {
                feats.add(new NavLink("Daily Dismissal", "/dismissal"));
            }
            List<NavLink> reports = a.any("transportation.compliance")
                    ? List.of(new NavLink("Ridership Compliance", "/transportation"))
                    : List.of();
            enrollment.add(new NavModule(
                    "transportation", "Transportation", "Enrollment", "/transportation", "route",
                    List.copyOf(feats), reports, List.of(), List.of(), List.of()));
        }

        if (a.any("assets.desk", "assets.kiosk_scan", "assets.catalog_manage", "assets.repairs_manage")) {
            List<NavLink> feats = new ArrayList<>();
            feats.add(new NavLink("Devices & Chromebooks", "/assets"));
            List<NavLink> utilities = new ArrayList<>();
            if (a.any("assets.kiosk_scan")) {
                utilities.add(new NavLink("Barcode Scan Kiosk", "/assets/scan"));
            }
            enrollment.add(new NavModule(
                    "assets", "Assets", "Enrollment", "/assets", "devices",
                    List.copyOf(feats), List.of(), List.of(), List.of(), List.copyOf(utilities)));
        }

        addArea(areas, allModules, "enrollment", "Enrollment", "groups", enrollment);

        // ---- 3. Support ----
        List<NavModule> support = new ArrayList<>();
        if (a.any("students.edit_details", "staff.manage", "district.settings")) {
            support.add(new NavModule(
                    "discipline", "Discipline", "Support", "/discipline", "policy",
                    List.of(new NavLink("Discipline Console", "/discipline")),
                    List.of(), List.of(), List.of(), List.of()));
        }

        if (a.any("sped.desk", "sped.view_plans", "sped.manage_iep", "sped.manage_504",
                "sped.referrals_manage", "sped.evaluations_manage", "sped.mdr_manage", "sped.settings_manage",
                "sped.service_delivery", "sped.service_cosign", "sped.progress_manage", "sped.progress_publish",
                "sped.medicaid_billing", "special_programs.el_manage", "special_programs.gifted_title_i")) {
            List<NavLink> feats = new ArrayList<>();
            if (a.any("sped.desk", "sped.view_plans", "sped.manage_iep", "sped.manage_504")) {
                feats.add(new NavLink("IEP & 504 Caseload", "/sped"));
                feats.add(new NavLink("Compliance Deadlines", "/sped/deadlines"));
            }
            if (a.any("sped.referrals_manage", "sped.evaluations_manage")) {
                feats.add(new NavLink("Referrals & Evaluations", "/sped/referrals"));
            }
            if (a.any("sped.mdr_manage")) {
                feats.add(new NavLink("MDR & Behavior", "/sped/mdr"));
            }
            if (a.any("sped.service_delivery")) {
                feats.add(new NavLink("Service Logs", "/sped/services"));
            }
            if (a.any("sped.service_cosign")) {
                feats.add(new NavLink("Clinical Co-Sign", "/sped/services/cosign"));
            }
            if (a.any("sped.progress_manage", "sped.progress_publish")) {
                feats.add(new NavLink("Progress Reports", "/sped/progress"));
            }
            if (a.any("sped.medicaid_billing")) {
                feats.add(new NavLink("Medicaid / SBS", "/sped/medicaid"));
            }
            if (a.any("sped.accommodations_ack")) {
                feats.add(new NavLink("Accommodation Receipts", "/sped/accommodations/my-receipts"));
            }
            if (a.any("special_programs.el_manage")) {
                feats.add(new NavLink("English Learners & WIDA", "/special-programs/el"));
            }
            if (a.any("special_programs.gifted_title_i")) {
                feats.add(new NavLink("Gifted ALP & Title I", "/special-programs/programs"));
            }
            List<NavLink> reports = new ArrayList<>();
            if (a.any("sped.view_plans", "sped.manage_iep", "sped.manage_504")) {
                reports.add(new NavLink("Accommodation Receipts Audit", "/sped/accommodations/audit"));
            }
            List<NavLink> settings = new ArrayList<>();
            if (a.any("sped.settings_manage")) {
                settings.add(new NavLink("Special Ed Settings", "/sped/settings"));
            }
            String primaryHref = !feats.isEmpty()
                    ? feats.getFirst().href()
                    : (!settings.isEmpty() ? settings.getFirst().href() : "/sped");
            support.add(new NavModule(
                    "sped", "Special Ed", "Support", primaryHref, "accessibility_new",
                    List.copyOf(feats), List.copyOf(reports), List.of(), List.copyOf(settings), List.of()));
        }

        if (hasStabilityLiaison) {
            support.add(new NavModule(
                    "stability", "Stability Liaison", "Support", "/special-programs/stability", "lock",
                    List.of(new NavLink("Sealed Liaison Console", "/special-programs/stability")),
                    List.of(), List.of(), List.of(), List.of()));
        }

        if (a.any("health.desk", "health.clinic_log", "health.immunizations", "health.mar")) {
            support.add(new NavModule(
                    "health", "Health", "Support", "/health", "assignment_ind",
                    List.of(new NavLink("Health Clinic", "/health")),
                    List.of(), List.of(), List.of(), List.of()));
        }

        if (a.any("counseling.desk", "counseling.mtss_view", "counseling.edp_view", "counseling.ews_view")) {
            support.add(new NavModule(
                    "counseling", "Counseling", "Support", "/counseling", "psychology",
                    List.of(new NavLink("Counseling & MTSS", "/counseling")),
                    List.of(), List.of(), List.of(), List.of()));
        }

        if (a.any("outreach.use", "outreach.manage", "outreach.district", "comms.view", "comms.manage")) {
            List<NavLink> feats = new ArrayList<>();
            if (a.any("outreach.use", "outreach.manage", "outreach.district")) {
                feats.add(new NavLink("Family Messaging", "/outreach"));
            }
            List<NavLink> settings = new ArrayList<>();
            if (a.any("comms.view", "comms.manage")) {
                settings.add(new NavLink("SMTP & SMS Providers", "/district/communications"));
            }
            String primaryHref = !feats.isEmpty() ? feats.getFirst().href() : "/district/communications";
            support.add(new NavModule(
                    "outreach", "Outreach", "Support", primaryHref, "campaign",
                    List.copyOf(feats), List.of(), List.of(), List.copyOf(settings), List.of()));
        }

        addArea(areas, allModules, "support", "Support", "support", support);

        // ---- 4. District ----
        List<NavModule> district = new ArrayList<>();
        if (a.any("cafeteria.desk", "cafeteria.pos_operate", "cafeteria.accounts_view", "cafeteria.claims_and_gl")) {
            List<NavLink> feats = new ArrayList<>();
            feats.add(new NavLink("Cafeteria", "/cafeteria"));
            if (a.any("cafeteria.accounts_view")) {
                feats.add(new NavLink("Meal Accounts", "/cafeteria/accounts"));
            }
            List<NavLink> reports = a.any("cafeteria.claims_and_gl")
                    ? List.of(new NavLink("USDA Claims", "/cafeteria/claims"))
                    : List.of();
            List<NavLink> utilities = a.any("cafeteria.pos_operate")
                    ? List.of(new NavLink("Cafeteria POS", "/cafeteria/pos"))
                    : List.of();
            district.add(new NavModule(
                    "cafeteria", "Cafeteria", "District", "/cafeteria", "shopping_bag",
                    List.copyOf(feats), reports, List.of(), List.of(), utilities));
        }

        if (a.any("fees.desk", "fees.collect_desk", "fees.view_accounts", "fees.catalog_manage")) {
            List<NavLink> feats = new ArrayList<>();
            feats.add(new NavLink("Fees & Accounts", "/fees"));
            district.add(new NavModule(
                    "fees", "Fees", "District", "/fees", "payments",
                    List.copyOf(feats), List.of(), List.of(), List.of(), List.of()));
        }

        if (a.any("students.menu") && a.any("attendance.desk", "staff.manage", "district.settings")) {
            district.add(new NavModule(
                    "visitors", "Visitors", "District", "/visitors", "badge",
                    List.of(new NavLink("Visitor Check-In", "/visitors")),
                    List.of(), List.of(), List.of(), List.of()));
        }

        if (a.any("data.query", "data.raw_tables", "data.share_district")) {
            district.add(new NavModule(
                    "data", "Data", "District", "/data", "analytics",
                    List.of(new NavLink("Custom Reports & Queries", "/data")),
                    List.of(new NavLink("Reports Hub", "/reports")),
                    List.of(), List.of(), List.of()));
        }

        if (a.any("integrations.hub", "integrations.manage", "integrations.oauth_apps", "integrations.webhooks")) {
            List<NavLink> settings = a.any("comms.view", "comms.manage")
                    ? List.of(new NavLink("Communications Delivery", "/district/communications"))
                    : List.of();
            district.add(new NavModule(
                    "integrations", "Integrations", "District", "/integrations", "sync_alt",
                    List.of(new NavLink("Integration Hub", "/integrations")),
                    List.of(), List.of(), settings, List.of()));
        }

        if (a.any("calendar.view", "calendar.manage", "academics.grading_setup", "academics.attendance_codes")) {
            List<NavLink> feats = new ArrayList<>();
            if (a.any("calendar.view", "calendar.manage")) {
                feats.add(new NavLink("School Calendar & Instructional Days", "/district/calendar"));
                feats.add(new NavLink("School Years & Semesters", "/district/calendar/years"));
            }
            List<NavLink> settings = a.any("academics.grading_setup")
                    ? List.of(new NavLink(terms.markingPeriodPlural() + " & Scales", "/district/grading-setup"))
                    : List.of();
            List<NavLink> codes = a.any("academics.attendance_codes")
                    ? List.of(new NavLink("Attendance Codes", "/district/attendance-codes"))
                    : List.of();
            String primaryHref = !feats.isEmpty()
                    ? feats.getFirst().href()
                    : (!settings.isEmpty() ? settings.getFirst().href() : "/district/attendance-codes");
            district.add(new NavModule(
                    "calendar", "Calendar", "District", primaryHref, "calendar_month",
                    List.copyOf(feats), List.of(), codes, settings, List.of()));
        }

        if (a.any("staff.directory_view", "staff.credentials_manage", "portals.invitations_manage", "portals.student_accounts_manage")) {
            List<NavLink> feats = new ArrayList<>();
            if (a.any("staff.directory_view", "staff.credentials_manage")) {
                feats.add(new NavLink("Staff Directory", "/district/staff"));
                feats.add(new NavLink("Credentials & PIC Audit", "/district/staff?audit=expiring"));
            }
            if (a.any("portals.invitations_manage")) {
                feats.add(new NavLink("Parent Portal Access", "/portals/invitations"));
            }
            if (a.any("portals.student_accounts_manage", "portals.invitations_manage")) {
                feats.add(new NavLink("Student Portal Access", "/portals/invitations/students"));
            }
            String primaryHref = !feats.isEmpty() ? feats.getFirst().href() : "/district/staff";
            district.add(new NavModule(
                    "staff", "Staff", "District", primaryHref, "manage_accounts",
                    List.copyOf(feats), List.of(), List.of(), List.of(), List.of()));
        }

        if (a.any("district.settings")) {
            List<NavLink> feats = List.of(
                    new NavLink("Profile & Branding", "/district/settings"),
                    new NavLink("Buildings & " + terms.buildingPlural(), "/district/settings/schools"),
                    new NavLink("Enabled Features", "/district/settings/modules"));
            List<NavLink> codes = List.of(new NavLink("Custom Fields", "/district/custom-fields"));
            List<NavLink> settings = List.of(new NavLink("Appearance & Display", "/ui/appearance"));
            district.add(new NavModule(
                    "district_settings", "District Settings", "District", "/district/settings", "settings",
                    feats, List.of(), codes, settings, List.of()));
        }

        if (a.any("roles.edit", "district.settings", "staff.manage", "security.passkeys_manage")) {
            List<NavLink> settings = new ArrayList<>();
            if (a.any("district.settings")) {
                settings.add(new NavLink("District Settings", "/district/settings"));
            }
            if (a.any("roles.edit", "staff.manage")) {
                settings.add(new NavLink("Roles & Permissions", "/district/roles"));
            }
            if (a.any("security.passkeys_manage")) {
                settings.add(new NavLink("District Passkeys", "/district/security/passkeys"));
            }
            if (a.any("district.settings", "roles.edit")) {
                settings.add(new NavLink("Appearance & Skins", "/ui/appearance"));
            }
            List<NavLink> codes = a.any("district.settings")
                    ? List.of(new NavLink("Custom Fields", "/district/custom-fields"))
                    : List.of();
            district.add(new NavModule(
                    "roles", "Roles", "District", "/district/roles", "admin_panel_settings",
                    List.of(new NavLink("Roles & Permissions", "/district/roles")),
                    List.of(), codes, List.copyOf(settings), List.of()));
        }

        addArea(areas, allModules, "district", "District", "admin_panel_settings", district);

        // ---- Workspaces popover items ----
        List<WorkspaceItem> workspaces = new ArrayList<>();
        workspaces.add(new WorkspaceItem("admin", "Administrative Portal", "/home", "school"));
        if (a.isTeaching() || a.any("gradebook.cover", "sections.view_any")) {
            workspaces.add(new WorkspaceItem("gradebook", "Gradebook", "/gradebook", "grading"));
        }
        if (a.any("data.query")) {
            workspaces.add(new WorkspaceItem("data", "Data & Reports", "/data", "analytics"));
        }
        workspaces.add(new WorkspaceItem("portal", "Parent / Student Portal", "/portal", "family_restroom"));

        boolean canViewReports = a.any("data.query", "report_cards.desk", "cafeteria.claims_and_gl");
        boolean canViewOutreach = a.any("outreach.use", "outreach.manage", "outreach.district");
        boolean canManageDistrict = a.any("district.settings", "roles.edit");

        return new NavigationView(
                List.copyOf(areas),
                List.copyOf(allModules),
                List.copyOf(workspaces),
                canViewReports,
                canViewOutreach,
                canManageDistrict);
    }

    private static void addArea(
            List<NavArea> areas,
            List<NavModule> allModules,
            String id,
            String label,
            String icon,
            List<NavModule> modules) {
        if (!modules.isEmpty()) {
            areas.add(new NavArea(id, label, icon, List.copyOf(modules)));
            allModules.addAll(modules);
        }
    }

    private interface AccessCheck {
        boolean any(String... permissionKeys);

        boolean isTeaching();

        boolean hasOfficeAccess();

        boolean isBaseline();

        AccessCheck ALL = new AccessCheck() {
            @Override
            public boolean any(String... permissionKeys) {
                return true;
            }

            @Override
            public boolean isTeaching() {
                return true;
            }

            @Override
            public boolean hasOfficeAccess() {
                return true;
            }

            @Override
            public boolean isBaseline() {
                return true;
            }
        };

        static AccessCheck fromReach(HomeReach reach) {
            return new AccessCheck() {
                @Override
                public boolean any(String... permissionKeys) {
                    for (String key : permissionKeys) {
                        if (reach.hasPermission(key)) {
                            return true;
                        }
                    }
                    return false;
                }

                @Override
                public boolean isTeaching() {
                    return reach.hasTeaching();
                }

                @Override
                public boolean hasOfficeAccess() {
                    return reach.hasOffice();
                }

                @Override
                public boolean isBaseline() {
                    return false;
                }
            };
        }
    }
}
