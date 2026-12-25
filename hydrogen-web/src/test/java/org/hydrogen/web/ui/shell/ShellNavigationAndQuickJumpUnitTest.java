package org.hydrogen.web.ui.shell;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.hydrogen.domain.enrollment.QuickJumpResult;
import org.hydrogen.domain.enrollment.QuickJumpService;
import org.hydrogen.domain.enrollment.ScreenMatch;
import org.hydrogen.domain.enrollment.StudentSearchService;
import org.hydrogen.domain.home.HomeReach;
import org.hydrogen.domain.home.HomeReach.PermissionScope;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.hydrogen.web.students.QuickJumpController;
import org.junit.jupiter.api.Test;

/**
 * Pure unit tests for Track 1 shell chrome navigation, Cafeteria &amp; Kiosks areas, mega-menu deduplication,
 * portal workspace gating, contextual reports, sticky school scope URL helpers, favorite normalization,
 * and permission-filtered Quick Jump screen matching.
 */
class ShellNavigationAndQuickJumpUnitTest {

    @Test
    void reorganizedAreasUseSemanticSectionsAndIncludeFinanceAndCafeteriaPos() {
        ShellNavigation.NavigationView baseline = ShellNavigation.baseline();
        assertThat(baseline.areas()).extracting(ShellNavigation.NavArea::id)
                .containsExactly(
                        "daily",
                        "enrollment",
                        "academics",
                        "support",
                        "sped",
                        "families",
                        "operations",
                        "state_data",
                        "district");
        assertThat(baseline.areas()).extracting(ShellNavigation.NavArea::label)
                .containsExactly(
                        "Daily",
                        "Students + Enrollment",
                        "Academics + Scheduling",
                        "Behavior + Support",
                        "Special Ed + Programs",
                        "Families + Comms",
                        "Campus + Finance",
                        "State + Data",
                        "District");

        // Campus + Finance groups Fees under "Finance", Cafeteria + POS under "Cafeteria", and facilities under "Campus".
        ShellNavigation.NavArea campusFinance = findArea(baseline, "operations");
        assertThat(campusFinance.featureSections()).extracting(ShellNavigation.NavSection::heading)
                .containsExactly("Finance", "Cafeteria", "Campus");
        assertThat(findSection(campusFinance, "Finance").links()).extracting(ShellNavigation.NavLink::href)
                .containsExactly("/fees", "/fees/rollover");
        assertThat(findSection(campusFinance, "Cafeteria").links()).extracting(ShellNavigation.NavLink::href)
                .containsExactly(
                        "/cafeteria",
                        "/cafeteria/pos",
                        "/cafeteria/accounts",
                        "/cafeteria/shifts",
                        "/cafeteria/classroom-counts",
                        "/cafeteria/eligibility");
        assertThat(findSection(campusFinance, "Cafeteria").links()).extracting(ShellNavigation.NavLink::label)
                .contains("Point Of Sale System");
        assertThat(campusFinance.reports()).extracting(ShellNavigation.NavLink::href)
                .contains(
                        "/cafeteria/claims",
                        "/cafeteria/eligibility/verification",
                        "/cafeteria/eligibility/carryover",
                        "/cafeteria/eligibility/cep",
                        "/transportation?tab=compliance",
                        "/athletics/coach-sheet");
        assertThat(campusFinance.settings()).extracting(ShellNavigation.NavLink::href)
                .contains("/cafeteria/settings", "/parking/lots");
        assertThat(campusFinance.utilities()).extracting(ShellNavigation.NavLink::href)
                .doesNotContain("/assets/scan");

        // Kiosk Stations lives under District -> Integrations + Devices.
        ShellNavigation.NavArea district = findArea(baseline, "district");
        assertThat(district.modules()).extracting(ShellNavigation.NavModule::id)
                .doesNotContain("cafeteria", "visitors");
        assertThat(findSection(district, "Integrations + Devices").links()).extracting(ShellNavigation.NavLink::href)
                .contains("/integrations", "/admin/midatahub", "/midatahub/snackpack", "/district/kiosks");

        ShellNavigation.NavArea enrollment = findArea(baseline, "enrollment");
        assertThat(enrollment.featureSections()).extracting(ShellNavigation.NavSection::heading)
                .containsExactly("Students", "Admissions", "Registrar");
        assertThat(enrollment.utilities()).extracting(ShellNavigation.NavLink::href)
                .doesNotContain("/assets/scan");

        // Teacher without cafeteria/operations permissions sees neither Campus + Finance nor District.
        ShellNavigation nav = new ShellNavigation();
        ShellNavigation.NavigationView teacherView = nav.forReach(teacherReach(), false);
        assertThat(teacherView.areas()).extracting(ShellNavigation.NavArea::id)
                .doesNotContain("operations", "cafeteria", "kiosks", "district");
    }

    @Test
    void megaMenuLinksAreDeduplicatedAndWrongTargetsAreFixed() {
        ShellNavigation.NavigationView baseline = ShellNavigation.baseline();

        for (ShellNavigation.NavArea area : baseline.areas()) {
            assertThat(area.featureSections()).isNotEmpty();
            assertThat(area.featureSections())
                    .extracting(ShellNavigation.NavSection::heading)
                    .doesNotContain("Features", "FEATURES");
            assertNoDuplicateHrefs(area.id() + ".features", area.features());
            assertNoDuplicateHrefs(area.id() + ".reports", area.reports());
            assertNoDuplicateHrefs(area.id() + ".codes", area.codes());
            assertNoDuplicateHrefs(area.id() + ".settings", area.settings());
            assertNoDuplicateHrefs(area.id() + ".utilities", area.utilities());
            assertNoDuplicateHrefs(area.id() + ".kiosks", area.collectKiosks());
        }

        ShellNavigation.NavArea daily = findArea(baseline, "daily");
        assertThat(daily.featureSections()).extracting(ShellNavigation.NavSection::heading)
                .containsExactly("Workspace", "Attendance + Coverage");
        assertThat(daily.reports()).extracting(ShellNavigation.NavLink::href)
                .contains("/reports?area=attendance", "/substitutes/payroll");
        assertThat(daily.utilities()).extracting(ShellNavigation.NavLink::href)
                .contains("/substitutes/import");
        assertThat(daily.settings()).extracting(ShellNavigation.NavLink::href)
                .doesNotContain("/account/settings");

        ShellNavigation.NavArea academics = findArea(baseline, "academics");
        assertThat(academics.featureSections()).extracting(ShellNavigation.NavSection::heading)
                .containsExactly("Grading + Assessment", "Scheduling", "Records + Pathways");
        assertThat(academics.codes()).extracting(ShellNavigation.NavLink::href)
                .contains("/scheduling/builder/requests");
        assertThat(academics.reports()).extracting(ShellNavigation.NavLink::href)
                .contains("/report-cards/bulk-print");

        ShellNavigation.NavArea enrollment = findArea(baseline, "enrollment");
        assertThat(enrollment.reports()).extracting(ShellNavigation.NavLink::href)
                .containsExactly("/reports?area=enrollment", "/printing")
                .doesNotContain("/printing?tab=first-day", "/printing/badges", "/printing/labels", "/printing/letters");
        assertThat(enrollment.reports()).extracting(ShellNavigation.NavLink::label)
                .contains("Print Center")
                .doesNotContain("Bulk Print Center", "First Day Sheets", "Photo ID Badges", "Mailing Labels", "Mail-Merge Letters");
        assertThat(enrollment.codes()).extracting(ShellNavigation.NavLink::href)
                .containsOnlyOnce("/district/custom-fields");

        ShellNavigation.NavArea support = findArea(baseline, "support");
        assertThat(support.featureSections()).extracting(ShellNavigation.NavSection::heading)
                .containsExactly("Behavior", "Student Support");
        assertThat(support.settings()).extracting(ShellNavigation.NavLink::href)
                .contains("/discipline/settings", "/pbis/settings");

        ShellNavigation.NavArea families = findArea(baseline, "families");
        assertThat(families.featureSections()).extracting(ShellNavigation.NavSection::heading)
                .containsExactly("Messaging + Forms", "Conferences + Portals");
        assertThat(families.settings()).extracting(ShellNavigation.NavLink::label)
                .contains("Email + Text Delivery")
                .doesNotContain("SMTP & SMS Providers");

        ShellNavigation.NavArea sped = findArea(baseline, "sped");
        assertThat(sped.featureSections()).extracting(ShellNavigation.NavSection::heading)
                .containsExactly("IEP + 504", "Services + Progress", "Special Programs");
        assertThat(sped.reports()).extracting(ShellNavigation.NavLink::href)
                .contains("/sped/accommodations/audit", "/sped/accommodations/my-receipts");

        ShellNavigation.NavArea stateData = findArea(baseline, "state_data");
        assertThat(stateData.featureSections()).extracting(ShellNavigation.NavSection::heading)
                .containsExactly("Analytics", "State + Federal");
        assertThat(stateData.features()).extracting(ShellNavigation.NavLink::href)
                .contains("/data", "/reports/builder", "/state-reporting/cepi", "/crdc", "/attendance/count-day", "/attendance/count-day/my-attestations");
        assertThat(stateData.reports()).extracting(ShellNavigation.NavLink::href)
                .doesNotContain("/state-reporting/cepi", "/reports");

        ShellNavigation.NavArea district = findArea(baseline, "district");
        assertThat(district.featureSections()).extracting(ShellNavigation.NavSection::heading)
                .containsExactly("Administration", "Integrations + Devices");
        assertThat(district.features()).extracting(ShellNavigation.NavLink::label)
                .contains("District Settings", "Calendar + Instructional Days", "Staff Directory", "Roles + Permissions")
                .doesNotContain("School Calendar & Instructional Days");
        assertThat(district.codes()).isEmpty();
        assertThat(district.settings()).extracting(ShellNavigation.NavLink::label)
                .contains("Backups + DR Ops", "Appearance + Display")
                .doesNotContain("Appearance & Skins");
        assertThat(district.settings()).extracting(ShellNavigation.NavLink::href)
                .contains("/district/operations/backups")
                .doesNotContain("/district/roles", "/district/grading-setup", "/district/attendance-codes", "/district/custom-fields");

        // Standalone Backups & DR Ops fallback when user holds district.backups_manage without district.settings.
        ShellNavigation nav = new ShellNavigation();
        PermissionScope allScope = new PermissionScope(true, Set.of());
        HomeReach backupOpsOnly = new HomeReach(
                42L, false, Set.of(), false, Set.of(), ScopeFilter.NONE,
                Map.of("district.backups_manage", allScope),
                Map.of(),
                Map.of("district.backups_manage", allScope));
        ShellNavigation.NavigationView backupView = nav.forReach(backupOpsOnly, false);
        assertThat(findArea(backupView, "district").settings()).extracting(ShellNavigation.NavLink::href)
                .contains("/district/operations/backups");

        // Path-to-area routing across the reorganized areas.
        assertThat(UiShellContext.areaForPath("/home")).isEqualTo("daily");
        assertThat(UiShellContext.areaForPath("/gradebook")).isEqualTo("academics");
        assertThat(UiShellContext.areaForPath("/assessments")).isEqualTo("academics");
        assertThat(UiShellContext.areaForPath("/scheduling")).isEqualTo("academics");
        assertThat(UiShellContext.areaForPath("/printing/badges")).isEqualTo("enrollment");
        assertThat(UiShellContext.areaForPath("/fees")).isEqualTo("operations");
        assertThat(UiShellContext.areaForPath("/cafeteria")).isEqualTo("operations");
        assertThat(UiShellContext.areaForPath("/cafeteria/pos")).isEqualTo("operations");
        assertThat(UiShellContext.areaForPath("/counseling")).isEqualTo("support");
        assertThat(UiShellContext.areaForPath("/discipline/settings")).isEqualTo("support");
        assertThat(UiShellContext.areaForPath("/forms")).isEqualTo("families");
        assertThat(UiShellContext.areaForPath("/messages")).isEqualTo("families");
        assertThat(UiShellContext.areaForPath("/sped/deadlines")).isEqualTo("sped");
        assertThat(UiShellContext.areaForPath("/attendance/count-day")).isEqualTo("state_data");
        assertThat(UiShellContext.areaForPath("/state-reporting/cepi")).isEqualTo("state_data");
        assertThat(UiShellContext.areaForPath("/integrations")).isEqualTo("district");
        assertThat(UiShellContext.areaForPath("/district/operations/backups")).isEqualTo("district");
    }

    @Test
    void switchPortalOmitsParentStudentPortalWithoutPortalAccessAndMarksActiveWorkspace() {
        ShellNavigation nav = new ShellNavigation();

        ShellNavigation.NavigationView staffWithoutPortal = nav.forReach(adminReach(), false);
        assertThat(staffWithoutPortal.workspaces()).extracting(ShellNavigation.WorkspaceItem::href)
                .contains("/home", "/data")
                .doesNotContain("/portal");

        ShellNavigation.NavigationView staffWithPortal = nav.forReach(adminReach(), true);
        assertThat(staffWithPortal.workspaces()).extracting(ShellNavigation.WorkspaceItem::href)
                .contains("/home", "/data", "/portal");

        assertThat(staffWithPortal.activeWorkspaceId("/home", "Home")).isEqualTo("admin");
        assertThat(staffWithPortal.activeWorkspaceId("/gradebook/sections/1", "Gradebook")).isEqualTo("gradebook");
        assertThat(staffWithPortal.activeWorkspaceId("/reports", "Data")).isEqualTo("data");
        assertThat(staffWithPortal.activeWorkspaceId("/portal", "Portal")).isEqualTo("portal");
    }

    @Test
    void contextualReportsAndAiReportLinkRespectModuleAndPermissions() {
        ShellNavigation nav = new ShellNavigation();
        ShellNavigation.NavigationView admin = nav.forReach(adminReach(), false);
        ShellNavigation.NavigationView teacher = nav.forReach(teacherReach(), false);

        assertThat(admin.canCreateAiReport()).isTrue();
        assertThat(teacher.canCreateAiReport()).isFalse();

        assertThat(admin.contextualReports("Cafeteria")).extracting(ShellNavigation.NavLink::href)
                .contains("/cafeteria/claims", "/cafeteria/eligibility/verification", "/cafeteria/eligibility/cep");
        assertThat(admin.contextualReports("Home")).extracting(ShellNavigation.NavLink::href)
                .contains("/reports?area=attendance", "/reports?area=enrollment", "/cafeteria/claims");
        assertThat(teacher.contextualReports("Home")).isEmpty();

        assertThat(UiShellContext.newReportHref("Cafeteria")).isEqualTo("/ai?newReport=1&area=Cafeteria");
        assertThat(UiShellContext.newReportHref("Home")).isEqualTo("/ai?newReport=1");
        assertThat(UiShellContext.reportsContextHeading("Attendance")).isEqualTo("REPORTS · ATTENDANCE");
        assertThat(UiShellContext.reportsContextHeading("Home")).isEqualTo("REPORTS");
    }

    @Test
    void breadcrumbTabLabelFavoriteNormalizationAndScopeUrlHelpersWorkCleanly() {
        assertThat(UiShellContext.effectiveTabLabel("District Settings", "District Settings", "Buildings & Schools"))
                .isEqualTo("Buildings & Schools");
        assertThat(UiShellContext.breadcrumbHeading("District Settings", "District Settings", "Buildings & Schools"))
                .isEqualTo("DISTRICT SETTINGS : BUILDINGS & SCHOOLS");
        assertThat(UiShellContext.effectiveTabLabel("Report Cards", "Report Cards", "Bulk Print Packets"))
                .isEqualTo("Bulk Print Packets");
        assertThat(UiShellContext.breadcrumbHeading("Students", "Students", "Students"))
                .isEqualTo("STUDENTS");
        assertThat(UiShellContext.breadcrumbHeading("Gradebook", "Gradebook", "Gradebook · ALG1 §01"))
                .isEqualTo("GRADEBOOK : ALG1 §01");
        assertThat(UiShellContext.breadcrumbHeading("Gradebook", "Gradebook · ALG1 §01", "Gradebook · ALG1 §01"))
                .isEqualTo("GRADEBOOK : ALG1 §01");

        assertThat(UiShellContext.normalizePathForFavorite("/attendance/clerk?date=2026-12-15&schoolId=2&notice=saved"))
                .isEqualTo("/attendance/clerk?schoolId=2");
        assertThat(UiShellContext.normalizePathForFavorite("/students?q=garcia&error=bad"))
                .isEqualTo("/students");
        assertThat(UiShellContext.normalizePathForFavorite("/transportation?tab=compliance"))
                .isEqualTo("/transportation?tab=compliance");
        assertThat(UiShellContext.normalizePathForFavorite("https://evil.example/x"))
                .isEqualTo("/home");

        assertThat(UiShellController.updateSchoolIdParam("/attendance/clerk?date=2026-12-15", 7L))
                .isEqualTo("/attendance/clerk?date=2026-12-15&schoolId=7");
        assertThat(UiShellController.updateSchoolIdParam("/attendance/clerk?schoolId=3&date=2026-12-15", 9L))
                .isEqualTo("/attendance/clerk?date=2026-12-15&schoolId=9");
        assertThat(UiShellController.updateSchoolIdParam("/students?schoolId=3", null))
                .isEqualTo("/students");
    }

    @Test
    void quickJumpMatchesAllPermittedScreensAndDeniesUnauthorizedScreens() {
        ShellNavigation nav = new ShellNavigation();
        QuickJumpService quickJump = new QuickJumpService(new StudentSearchService());

        List<ScreenMatch> adminScreens = QuickJumpController.permittedScreensFrom(nav.forReach(adminReach(), false));
        assertThat(quickJump.jump(null, "Attendance", ScopeFilter.NONE, adminScreens).target())
                .isEqualTo("/attendance/clerk");
        assertThat(quickJump.jump(null, "Gradebook", ScopeFilter.NONE, adminScreens).target())
                .isEqualTo("/gradebook");
        assertThat(quickJump.jump(null, "Special Ed", ScopeFilter.NONE, adminScreens).target())
                .isEqualTo("/sped");
        assertThat(quickJump.jump(null, "Cafeteria", ScopeFilter.NONE, adminScreens).target())
                .isEqualTo("/cafeteria");
        assertThat(quickJump.jump(null, "District Settings", ScopeFilter.NONE, adminScreens).target())
                .isEqualTo("/district/settings");
        assertThat(quickJump.jump(null, "Calendar", ScopeFilter.NONE, adminScreens).target())
                .isEqualTo("/district/calendar");
        assertThat(quickJump.jump(null, "Staff", ScopeFilter.NONE, adminScreens).target())
                .isEqualTo("/district/staff");
        assertThat(quickJump.jump(null, "Reports", ScopeFilter.NONE, adminScreens).target())
                .isEqualTo("/reports");
        assertThat(quickJump.jump(null, "gradesheet", ScopeFilter.NONE, adminScreens).target())
                .isEqualTo("/gradebook");

        List<ScreenMatch> teacherScreens = QuickJumpController.permittedScreensFrom(nav.forReach(teacherReach(), false));
        assertThat(quickJump.jump(null, "Gradebook", ScopeFilter.NONE, teacherScreens).target())
                .isEqualTo("/gradebook");
        QuickJumpResult deniedCafeteria = quickJump.jump(null, "Cafeteria", ScopeFilter.NONE, teacherScreens);
        assertThat(deniedCafeteria.target()).isNull();
        QuickJumpResult deniedSped = quickJump.jump(null, "Special Ed", ScopeFilter.NONE, teacherScreens);
        assertThat(deniedSped.target()).isNull();
        QuickJumpResult deniedDistrict = quickJump.jump(null, "District Settings", ScopeFilter.NONE, teacherScreens);
        assertThat(deniedDistrict.target()).isNull();
    }

    @Test
    void districtAdminSidebarFiltersGroupsByPermissionAndUsesPlusLabels() {
        ShellNavigation nav = new ShellNavigation();

        // Full baseline admin sees all 6 grouped sections with "Item + Other Item" labels.
        ShellNavigation.NavigationView baseline = ShellNavigation.baseline();
        assertThat(baseline.districtAdminNav())
                .extracting(ShellNavigation.AdminNavGroup::heading)
                .containsExactly(
                        "General",
                        "Calendar + academics",
                        "People + access",
                        "Sign-in + integrations",
                        "Communication + AI",
                        "Operations + migration");
        assertThat(baseline.districtAdminItemCount()).isGreaterThanOrEqualTo(25);

        // Teacher with zero district admin permissions sees an empty sidebar (rendered full-width).
        ShellNavigation.NavigationView teacherView = nav.forReach(teacherReach(), false);
        assertThat(teacherView.districtAdminNav()).isEmpty();
        assertThat(teacherView.districtAdminItemCount()).isZero();

        // Registrar with only Snack-Pack access sees only 1 item (so sidebar auto-hides to full-width).
        PermissionScope all = new PermissionScope(true, Set.of());
        Map<String, PermissionScope> snackOnly = Map.of("integrations.midatahub_snackpack_view", all);
        HomeReach registrarReach = new HomeReach(
                3L, true, Set.of(1L), false, Set.of(), ScopeFilter.NONE, snackOnly, Map.of(), snackOnly);
        ShellNavigation.NavigationView registrarView = nav.forReach(registrarReach, false);
        assertThat(registrarView.districtAdminNav()).hasSize(1);
        assertThat(registrarView.districtAdminItemCount()).isEqualTo(1);
        assertThat(registrarView.districtAdminNav().getFirst().items())
                .extracting(ShellNavigation.AdminNavItem::id)
                .containsExactly("snackpack");
    }

    @Test
    void mtssStandaloneNavigationHasFiveFocusedAreasAndOmitsSisOnlyAreas() {
        ShellNavigation.NavigationView mtssBaseline = ShellNavigation.mtssStandaloneBaseline();
        assertThat(mtssBaseline.areas()).extracting(ShellNavigation.NavArea::id)
                .containsExactly("mtss", "assessments", "behavior", "students", "district");
        assertThat(mtssBaseline.areas()).extracting(ShellNavigation.NavArea::label)
                .containsExactly(
                        "MTSS + Interventions",
                        "Assessments + IRIP",
                        "Behavior + PBIS",
                        "Students + Families",
                        "District + Sync");

        // SIS-only areas and modules are omitted in Hydrogen MTSS Standalone edition.
        assertThat(mtssBaseline.areas()).extracting(ShellNavigation.NavArea::id)
                .doesNotContain("daily", "academics", "enrollment", "operations", "cafeteria", "state_data", "sped");
        assertThat(mtssBaseline.allModules()).extracting(ShellNavigation.NavModule::id)
                .doesNotContain("attendance", "gradebook", "cafeteria", "state_reporting", "scheduling", "fees");

        ShellNavigation.NavArea mtss = findArea(mtssBaseline, "mtss");
        assertThat(mtss.features()).extracting(ShellNavigation.NavLink::href)
                .containsExactly(
                        "/home",
                        "/counseling/mtss",
                        "/counseling/mtss/groups",
                        "/counseling/ews",
                        "/counseling/referrals",
                        "/counseling/rules");

        ShellNavigation.NavArea assessments = findArea(mtssBaseline, "assessments");
        assertThat(assessments.features()).extracting(ShellNavigation.NavLink::href)
                .containsExactly(
                        "/assessments",
                        "/counseling/mtss?iripOnly=true",
                        "/district/mtss-sync");

        ShellNavigation.NavArea behavior = findArea(mtssBaseline, "behavior");
        assertThat(behavior.features()).extracting(ShellNavigation.NavLink::href)
                .containsExactly(
                        "/pbis",
                        "/pbis/cico",
                        "/counseling",
                        "/counseling/edp");

        ShellNavigation.NavArea students = findArea(mtssBaseline, "students");
        assertThat(students.features()).extracting(ShellNavigation.NavLink::href)
                .containsExactly(
                        "/students",
                        "/messages",
                        "/outreach",
                        "/portals/invitations");

        ShellNavigation.NavArea district = findArea(mtssBaseline, "district");
        assertThat(district.features()).extracting(ShellNavigation.NavLink::href)
                .containsExactly(
                        "/district/mtss-sync",
                        "/integrations",
                        "/district/settings",
                        "/district/staff",
                        "/district/roles",
                        "/district/security/sso");

        for (ShellNavigation.NavArea area : mtssBaseline.areas()) {
            assertNoDuplicateHrefs("mtss." + area.id() + ".features", area.features());
        }

        // Permission filtering still applies in MTSS standalone mode (teacher sees MTSS/students, not district admin).
        ShellNavigation nav = new ShellNavigation();
        ShellNavigation.NavigationView teacherMtss = nav.forReachMtssStandalone(teacherReach());
        assertThat(teacherMtss.areas()).extracting(ShellNavigation.NavArea::id)
                .contains("mtss", "assessments", "behavior", "students")
                .doesNotContain("district");
    }

    @Test
    void districtAdminNavIncludesMtssDataSyncHubInBothEditions() {
        List<ShellNavigation.AdminNavItem> fullSisItems = ShellNavigation.baseline().districtAdminNav().stream()
                .flatMap(g -> g.items().stream())
                .toList();
        assertThat(fullSisItems)
                .anySatisfy(item -> {
                    assertThat(item.id()).isEqualTo("mtss_sync");
                    assertThat(item.href()).isEqualTo("/district/mtss-sync");
                    assertThat(item.icon()).isEqualTo("sync");
                });

        List<ShellNavigation.AdminNavItem> mtssItems = ShellNavigation.mtssStandaloneBaseline().districtAdminNav().stream()
                .flatMap(g -> g.items().stream())
                .toList();
        assertThat(mtssItems)
                .anySatisfy(item -> {
                    assertThat(item.id()).isEqualTo("mtss_sync");
                    assertThat(item.href()).isEqualTo("/district/mtss-sync");
                });
        assertThat(ShellNavigation.mtssStandaloneBaseline().districtAdminNav())
                .extracting(ShellNavigation.AdminNavGroup::heading)
                .containsExactly(
                        "General",
                        "People + access",
                        "Data sync + sign-in",
                        "Families + communication");
        assertThat(mtssItems)
                .extracting(ShellNavigation.AdminNavItem::id)
                .contains("profile", "schools", "modules", "appearance", "staff", "roles", "mtss_sync", "sso", "rostering", "midatahub", "comms", "portal_invites")
                .doesNotContain("calendar", "years", "attendance_codes", "grading_setup", "standards", "custom_fields",
                        "federation", "snackpack", "ai_settings", "onboarding", "legacy_import", "migration", "backups",
                        "kiosks", "consortium");

        // Dedicated mtss.sync_manage permission alone exposes Data Sync Hub in the District Admin sidebar.
        ShellNavigation nav = new ShellNavigation();
        PermissionScope all = new PermissionScope(true, Set.of());
        Map<String, PermissionScope> syncOnly = Map.of("mtss.sync_manage", all);
        HomeReach syncAdminReach = new HomeReach(
                9L, false, Set.of(), false, Set.of(), ScopeFilter.NONE, syncOnly, Map.of(), syncOnly);
        ShellNavigation.NavigationView syncView = nav.forReach(syncAdminReach, false);
        assertThat(syncView.districtAdminNav())
                .flatExtracting(ShellNavigation.AdminNavGroup::items)
                .extracting(ShellNavigation.AdminNavItem::id)
                .containsExactly("mtss_sync");
    }

    private static ShellNavigation.NavArea findArea(ShellNavigation.NavigationView view, String id) {
        return view.areas().stream()
                .filter(a -> id.equals(a.id()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing area: " + id));
    }

    private static ShellNavigation.NavSection findSection(ShellNavigation.NavArea area, String heading) {
        return area.featureSections().stream()
                .filter(s -> heading.equals(s.heading()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing section '" + heading + "' in area " + area.id()));
    }

    private static void assertNoDuplicateHrefs(String label, List<ShellNavigation.NavLink> links) {
        List<String> hrefs = links.stream().map(ShellNavigation.NavLink::href).toList();
        assertThat(hrefs).as(label).doesNotHaveDuplicates();
    }

    private static HomeReach teacherReach() {
        return new HomeReach(
                2L,
                false,
                Set.of(),
                false,
                Set.of(10L),
                ScopeFilter.NONE,
                Map.of(),
                Map.of(),
                Map.of());
    }

    private static HomeReach adminReach() {
        PermissionScope all = new PermissionScope(true, Set.of());
        Map<String, PermissionScope> perms = new LinkedHashMap<>();
        for (String key : List.of(
                "students.menu", "students.edit_details",
                "attendance.desk", "attendance.desk_school_wide", "attendance.count_day_year_round",
                "gradebook.cover", "sections.view_any",
                "report_cards.desk", "report_cards.bulk_print",
                "substitutes.desk", "substitutes.import", "substitutes.settings",
                "scheduling.view", "scheduling.manage_courses",
                "transportation.desk", "transportation.dismissal_desk", "transportation.compliance",
                "assets.desk", "assets.kiosk_scan",
                "sped.desk", "sped.view_plans", "sped.manage_iep",
                "cafeteria.desk", "cafeteria.pos_operate", "cafeteria.accounts_view",
                "cafeteria.claims_and_gl", "cafeteria.eligibility_view_confidential",
                "cafeteria.eligibility_manage", "cafeteria.cep_audit", "cafeteria.settings_manage",
                "data.query", "calendar.view", "staff.directory_view",
                "district.settings", "roles.edit", "comms.view")) {
            perms.put(key, all);
        }
        return new HomeReach(1L, true, Set.of(), true, Set.of(), ScopeFilter.UNRESTRICTED, perms, Map.of(), perms);
    }
}
