package org.hydrogen.domain.home;

import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.district.ModuleCatalog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Composes a FERPA-safe, aggregate-only Adaptive Modular Home view for Crossover Mode districts
 * (where {@code core_sis} is not active and the district is running 1 or more standalone modules
 * alongside an external host SIS).
 *
 * <p>Every KPI tile, quick action, and focused action item is gated strictly by
 * {@code activeModules} AND the user's {@link HomeReach} permissions, and queries ONLY the tables
 * belonging to active modules. Never exposes student names so Home is safe on shared/classroom displays.
 */
public class ModularHomeService {

    private static final Logger log = LoggerFactory.getLogger(ModularHomeService.class);

    public record QuickAction(String label, String href, String icon, boolean primary) {}

    public record ModuleKpiCard(
            String moduleKey,
            String kicker,
            String title,
            String value,
            String detail,
            String tag,
            String tone,
            String icon,
            String href,
            String linkLabel) {}

    public record ActionItem(
            String moduleKey,
            String severity,
            String title,
            String detail,
            String href,
            String actionLabel) {}

    public record SyncPulse(
            String hostSisLabel,
            int activeStudentsCount,
            String lastSyncStatus,
            Instant lastSyncAt,
            boolean canManageSync) {}

    public record ModularHomeView(
            String bundleLabel,
            List<String> activeModuleLabels,
            boolean showStudentSearch,
            List<QuickAction> quickActions,
            List<ModuleKpiCard> kpiCards,
            List<ActionItem> actionItems,
            SyncPulse syncPulse) {

        public ModularHomeView {
            activeModuleLabels = activeModuleLabels == null ? List.of() : List.copyOf(activeModuleLabels);
            quickActions = quickActions == null ? List.of() : List.copyOf(quickActions);
            kpiCards = kpiCards == null ? List.of() : List.copyOf(kpiCards);
            actionItems = actionItems == null ? List.of() : List.copyOf(actionItems);
        }
    }

    public ModularHomeView loadHome(
            DataSource ds,
            HomeReach reach,
            Long activeSchoolId,
            Set<String> activeModules,
            String bundleLabel,
            String hostSisLabel) {
        Objects.requireNonNull(ds, "ds");
        Set<String> active = activeModules == null ? Set.of() : activeModules;
        JdbcClient db = JdbcClient.create(ds);

        List<String> activeLabels = new ArrayList<>();
        boolean anyStudentModule = false;
        for (ModuleCatalog.ModuleDefinition def : ModuleCatalog.MODULES) {
            if (active.contains(def.key())) {
                activeLabels.add(def.shortLabel());
                if (def.studentFacing()) {
                    anyStudentModule = true;
                }
            }
        }
        boolean showSearch = anyStudentModule && (reach == null || reach.hasPermission("students.menu"));

        List<QuickAction> actions = new ArrayList<>();
        List<ModuleKpiCard> cards = new ArrayList<>();
        List<ActionItem> items = new ArrayList<>();

        // 1. MTSS & Early Warning
        if (active.contains(ModuleCatalog.MTSS) && canAny(reach, "counseling.desk", "mtss.sync_manage", "district.settings")) {
            int activePlans = safeCount(db,
                    activeSchoolId == null
                            ? "SELECT COUNT(*) FROM dbo.mtss_intervention_plans WHERE status = N'active'"
                            : "SELECT COUNT(*) FROM dbo.mtss_intervention_plans WHERE status = N'active' AND school_id = ?",
                    activeSchoolId);
            int groupsCount = safeCount(db,
                    activeSchoolId == null
                            ? "SELECT COUNT(*) FROM dbo.mtss_intervention_groups WHERE active = 1"
                            : "SELECT COUNT(*) FROM dbo.mtss_intervention_groups WHERE active = 1 AND school_id = ?",
                    activeSchoolId);
            int highRisk = safeCount(db,
                    activeSchoolId == null
                            ? "SELECT COUNT(*) FROM dbo.student_ews_snapshots WHERE risk_tier = N'high_risk'"
                            : "SELECT COUNT(*) FROM dbo.student_ews_snapshots WHERE risk_tier = N'high_risk' AND school_id = ?",
                    activeSchoolId);

            addAction(actions, "Log group session", "/counseling/mtss/groups", "groups", actions.isEmpty());
            addAction(actions, "MTSS plans", "/counseling/mtss", "assignment", false);
            cards.add(new ModuleKpiCard(
                    ModuleCatalog.MTSS, "MTSS", "Active Tier 2 / 3 plans",
                    String.valueOf(activePlans), groupsCount + " active intervention groups",
                    groupsCount + " groups", "blue", "assignment", "/counseling/mtss", "Open MTSS"));
            cards.add(new ModuleKpiCard(
                    ModuleCatalog.MTSS, "Early Warning", "High-risk students",
                    String.valueOf(highRisk), "Flagged by attendance, behavior & grades",
                    highRisk > 0 ? "Needs review" : "On track", highRisk > 0 ? "orange" : "green",
                    "warning", "/counseling/ews", "Open EWS"));
            if (highRisk > 0) {
                items.add(new ActionItem(ModuleCatalog.MTSS, "warning",
                        highRisk + " high-risk students in Early Warning",
                        "Review risk flags and assign Tier 2/3 intervention plans.",
                        "/counseling/ews", "Review EWS"));
            }
        }

        // 2. Behavior & PBIS
        if (active.contains(ModuleCatalog.BEHAVIOR)
                && (reach == null || reach.hasTeaching() || canAny(reach, "discipline.desk", "discipline.refer", "pbis.award", "district.settings"))) {
            int openRefs = safeCount(db,
                    activeSchoolId == null
                            ? "SELECT COUNT(*) FROM dbo.discipline_incidents WHERE status IN (N'open', N'under_review')"
                            : "SELECT COUNT(*) FROM dbo.discipline_incidents WHERE status IN (N'open', N'under_review') AND school_id = ?",
                    activeSchoolId);
            int pbisToday = safeCount(db,
                    activeSchoolId == null
                            ? "SELECT COUNT(*) FROM dbo.pbis_point_ledger WHERE entry_type = N'earn' AND CAST(created_at AS DATE) = CAST(SYSUTCDATETIME() AS DATE)"
                            : "SELECT COUNT(*) FROM dbo.pbis_point_ledger WHERE entry_type = N'earn' AND CAST(created_at AS DATE) = CAST(SYSUTCDATETIME() AS DATE) AND school_id = ?",
                    activeSchoolId);
            addAction(actions, "Log behavior referral", "/discipline", "policy", actions.isEmpty());
            cards.add(new ModuleKpiCard(
                    ModuleCatalog.BEHAVIOR, "Behavior", "Open referrals",
                    String.valueOf(openRefs), pbisToday + " PBIS recognitions today",
                    openRefs > 0 ? "Queue active" : "All clear", openRefs > 0 ? "orange" : "green",
                    "policy", "/discipline", "Open Behavior"));
            if (openRefs > 0) {
                items.add(new ActionItem(ModuleCatalog.BEHAVIOR, "warning",
                        openRefs + " behavior referrals awaiting resolution",
                        "Open Smart Resolution to assign consequences or family outreach.",
                        "/discipline", "Resolve referrals"));
            }
        }

        // 3. Digital Hall Pass (active + overdue passes currently out in hallways)
        if (active.contains(ModuleCatalog.HALL_PASS)
                && (reach == null || reach.hasTeaching() || canAny(reach, "hallpass.issue", "hallpass.monitor", "district.settings"))) {
            int activePasses = safeCount(db,
                    activeSchoolId == null
                            ? "SELECT COUNT(*) FROM dbo.hall_passes WHERE status IN (N'active', N'overdue')"
                            : "SELECT COUNT(*) FROM dbo.hall_passes WHERE status IN (N'active', N'overdue') AND school_id = ?",
                    activeSchoolId);
            addAction(actions, "Hall pass monitor", "/hall-pass", "badge", actions.isEmpty());
            cards.add(new ModuleKpiCard(
                    ModuleCatalog.HALL_PASS, "Hall Pass", "Students out right now",
                    String.valueOf(activePasses), "Live hallway movement & encounter guards",
                    "Live", activePasses > 12 ? "orange" : "blue",
                    "badge", "/hall-pass", "Open Hall Pass"));
        }

        // 4. Hallway TV Signage
        if (active.contains(ModuleCatalog.TV_SIGNAGE)
                && canAny(reach, "campus.signage_manage", "district.kiosks_manage", "district.settings")) {
            int pairedTvs = safeCount(db,
                    activeSchoolId == null
                            ? "SELECT COUNT(*) FROM dbo.kiosk_stations WHERE kiosk_mode = N'tv_signage' AND status = N'paired'"
                            : "SELECT COUNT(*) FROM dbo.kiosk_stations WHERE kiosk_mode = N'tv_signage' AND status = N'paired' AND school_id = ?",
                    activeSchoolId);
            int activeDecks = safeCount(db,
                    activeSchoolId == null
                            ? "SELECT COUNT(*) FROM dbo.signage_decks WHERE active = 1"
                            : "SELECT COUNT(*) FROM dbo.signage_decks WHERE active = 1 AND (school_id = ? OR school_id IS NULL)",
                    activeSchoolId);
            int activeEmergencies = safeCount(db,
                    activeSchoolId == null
                            ? "SELECT COUNT(*) FROM dbo.signage_emergency_overrides WHERE active = 1"
                            : "SELECT COUNT(*) FROM dbo.signage_emergency_overrides WHERE active = 1 AND (school_id = ? OR school_id IS NULL)",
                    activeSchoolId);
            addAction(actions, "TV Signage Studio", "/signage", "devices", actions.isEmpty());
            cards.add(new ModuleKpiCard(
                    ModuleCatalog.TV_SIGNAGE, "TV Signage", "Paired hallway TVs",
                    String.valueOf(pairedTvs), activeDecks + " active slide decks",
                    activeEmergencies > 0 ? "ALERT ACTIVE" : "Broadcasting",
                    activeEmergencies > 0 ? "red" : "indigo",
                    "devices", "/signage", "Open Signage Hub"));
            if (activeEmergencies > 0) {
                items.add(new ActionItem(ModuleCatalog.TV_SIGNAGE, "critical",
                        activeEmergencies + " emergency TV takeover active",
                        "Review or clear the emergency screen override.",
                        "/signage", "Manage alert"));
            }
        }

        // 5. Special Education & 504
        if (active.contains(ModuleCatalog.SPECIAL_ED)
                && canAny(reach, "sped.desk", "sped.view_plans", "sped.manage_iep", "sped.manage_504", "district.settings")) {
            int activeIeps = safeCount(db,
                    "SELECT COUNT(*) FROM dbo.support_plans WHERE status = N'active' AND plan_type IN (N'iep', N'plan_504')",
                    null);
            addAction(actions, "Special Programs", "/sped", "verified", actions.isEmpty());
            cards.add(new ModuleKpiCard(
                    ModuleCatalog.SPECIAL_ED, "Special Programs", "Active IEPs & 504s",
                    String.valueOf(activeIeps), "Compliance timelines, service logs & forms",
                    "IDEA / 504", "purple", "verified", "/sped", "Open SpEd"));
        }

        // 6. Health Clinic
        if (active.contains(ModuleCatalog.HEALTH) && canAny(reach, "health.desk", "district.settings")) {
            int visitsToday = safeCount(db,
                    activeSchoolId == null
                            ? "SELECT COUNT(*) FROM dbo.health_clinic_visits WHERE CAST(checked_in_at AS DATE) = CAST(SYSUTCDATETIME() AS DATE)"
                            : "SELECT COUNT(*) FROM dbo.health_clinic_visits WHERE CAST(checked_in_at AS DATE) = CAST(SYSUTCDATETIME() AS DATE) AND school_id = ?",
                    activeSchoolId);
            addAction(actions, "Health clinic", "/health", "assignment_ind", actions.isEmpty());
            cards.add(new ModuleKpiCard(
                    ModuleCatalog.HEALTH, "Health Clinic", "Clinic visits today",
                    String.valueOf(visitsToday), "Medications, screenings & immunizations",
                    "Today", "blue", "assignment_ind", "/health", "Open Clinic"));
        }

        // 7. Custom Forms & Open Enrollment
        if (active.contains(ModuleCatalog.FORMS)
                && canAny(reach, "students.edit_details", "district.settings", "registrar.residency_review")) {
            int activeForms = safeCount(db, "SELECT COUNT(*) FROM dbo.digital_form_templates WHERE active = 1", null);
            int pendingApps = safeCount(db, "SELECT COUNT(*) FROM dbo.pre_enrollment_packets WHERE status = N'submitted'", null);
            addAction(actions, "Custom Forms", "/forms", "description", actions.isEmpty());
            cards.add(new ModuleKpiCard(
                    ModuleCatalog.FORMS, "Forms & Enrollment", "Active digital forms",
                    String.valueOf(activeForms), pendingApps + " enrollment packets submitted",
                    pendingApps > 0 ? pendingApps + " pending" : "Active", "indigo",
                    "description", "/forms", "Open Forms"));
        }

        // 8. Visitors & Transportation
        if (active.contains(ModuleCatalog.VISITORS) && canAny(reach, "visitors.desk", "attendance.desk", "district.settings")) {
            int visitorsIn = safeCount(db,
                    activeSchoolId == null
                            ? "SELECT COUNT(*) FROM dbo.visitor_entries WHERE checked_out_at IS NULL"
                            : "SELECT COUNT(*) FROM dbo.visitor_entries WHERE checked_out_at IS NULL AND school_id = ?",
                    activeSchoolId);
            cards.add(new ModuleKpiCard(
                    ModuleCatalog.VISITORS, "Front Desk", "Visitors signed in",
                    String.valueOf(visitorsIn), "Active badges & front-desk log",
                    "Live", "blue", "how_to_reg", "/visitors", "Open Visitors"));
        }
        if (active.contains(ModuleCatalog.TRANSPORTATION)
                && canAny(reach, "transportation.desk", "transportation.dismissal_desk", "district.settings")) {
            int routes = safeCount(db, "SELECT COUNT(*) FROM dbo.transport_routes WHERE active = 1", null);
            cards.add(new ModuleKpiCard(
                    ModuleCatalog.TRANSPORTATION, "Transportation", "Active bus routes",
                    String.valueOf(routes), "Live afternoon dismissal & rider manifests",
                    "Routes", "orange", "route", "/transportation", "Open Dismissal"));
        }

        // 9. Family Messaging & Communications Hub
        if (active.contains(ModuleCatalog.OUTREACH)
                && canAny(reach, "comms.post", "comms.manage", "outreach.use", "comms.view", "district.settings")) {
            int activePosts = safeCount(db,
                    activeSchoolId == null
                            ? "SELECT COUNT(*) FROM dbo.comms_posts WHERE status = N'published'"
                            : "SELECT COUNT(*) FROM dbo.comms_posts WHERE status = N'published' AND (school_id = ? OR school_id IS NULL)",
                    activeSchoolId);
            int broadcasts = safeCount(db,
                    activeSchoolId == null
                            ? "SELECT COUNT(*) FROM dbo.outreach_broadcasts"
                            : "SELECT COUNT(*) FROM dbo.outreach_broadcasts WHERE school_id = ? OR school_id IS NULL",
                    activeSchoolId);
            if (canAny(reach, "comms.post", "comms.manage", "outreach.use", "district.settings")) {
                addAction(actions, "New Family Post", "/comms/new", "campaign", actions.isEmpty());
                addAction(actions, "Communications Hub", "/comms", "mail", false);
            }
            cards.add(new ModuleKpiCard(
                    ModuleCatalog.OUTREACH, "Communications Hub", "Active family posts",
                    String.valueOf(activePosts),
                    broadcasts + " broadcasts · Smart Digest, RSVPs & sign-ups",
                    "Comms Hub", "blue", "mail", "/comms", "Open Comms Hub"));
        }

        // 10. Cafeteria, Fees, Assets, Sub Coverage, Counseling, Standards, Data, Integrations, County Hub
        if (active.contains(ModuleCatalog.CAFETERIA)
                && canAny(reach, "cafeteria.desk", "cafeteria.pos_operate", "district.settings")) {
            cards.add(new ModuleKpiCard(
                    ModuleCatalog.CAFETERIA, "Cafeteria", "Serving-line POS",
                    "Ready", "Meal accounts, menus & USDA claims",
                    "Nutrition", "green", "shopping_bag", "/cafeteria", "Open Cafeteria"));
        }
        if (active.contains(ModuleCatalog.FEES) && canAny(reach, "fees.desk", "district.settings")) {
            cards.add(new ModuleKpiCard(
                    ModuleCatalog.FEES, "Finance", "Student fees & athletics",
                    "Active", "Fee ledger, checkout & eligibility clearance",
                    "Ledger", "indigo", "payments", "/fees", "Open Fees"));
        }
        if (active.contains(ModuleCatalog.ASSETS) && canAny(reach, "assets.desk", "assets.kiosk_scan", "district.settings")) {
            int devices = safeCount(db,
                    activeSchoolId == null
                            ? "SELECT COUNT(*) FROM dbo.assets"
                            : "SELECT COUNT(*) FROM dbo.assets WHERE home_school_id = ?",
                    activeSchoolId);
            cards.add(new ModuleKpiCard(
                    ModuleCatalog.ASSETS, "1:1 Devices", "Tracked devices",
                    String.valueOf(devices), "Chromebooks, checkouts & repair tickets",
                    "Inventory", "blue", "devices", "/assets", "Open Devices"));
        }
        if (active.contains(ModuleCatalog.SUBSTITUTE) && canAny(reach, "substitutes.desk", "district.settings")) {
            cards.add(new ModuleKpiCard(
                    ModuleCatalog.SUBSTITUTE, "Sub Coverage", "Substitute desk",
                    "Active", "Daily absences, QR passes & sub binders",
                    "Coverage", "purple", "supervisor_account", "/substitutes", "Open Sub Desk"));
        }
        if (active.contains(ModuleCatalog.COUNSELING) && canAny(reach, "counseling.desk", "district.settings")) {
            cards.add(new ModuleKpiCard(
                    ModuleCatalog.COUNSELING, "Counseling", "Caseloads & EDPs",
                    "Active", "Student caseloads and 7–12 readiness plans",
                    "Support", "indigo", "support_agent", "/counseling", "Open Counseling"));
        }
        if (active.contains(ModuleCatalog.STANDARDS)
                && (reach == null || reach.hasTeaching() || canAny(reach, "standards.grade_cover", "district.settings"))) {
            cards.add(new ModuleKpiCard(
                    ModuleCatalog.STANDARDS, "Academics", "K–5 Standards Gradebook",
                    "Active", "Standards evidence scoring & report cards",
                    "Standards", "blue", "checklist", "/standards", "Open Standards"));
        }
        if (active.contains(ModuleCatalog.DATA_WORKSPACE) && canAny(reach, "reports.view", "data_workspace.query", "district.settings")) {
            cards.add(new ModuleKpiCard(
                    ModuleCatalog.DATA_WORKSPACE, "Analytics", "Custom reports & SQL",
                    "Ready", "Saved district reports and count digests",
                    "Reports", "blue", "analytics", "/data", "Open Reports"));
        }
        if (active.contains(ModuleCatalog.INTEGRATIONS) && canAny(reach, "integrations.hub", "district.settings")) {
            cards.add(new ModuleKpiCard(
                    ModuleCatalog.INTEGRATIONS, "Integrations", "Rostering & connectors",
                    "Connected", "OneRoster, Clever, LMS & webhooks",
                    "Sync Hub", "indigo", "hub", "/integrations", "Open Integrations"));
        }
        if (active.contains(ModuleCatalog.COUNTY_HUB) && canAny(reach, "consortium.manage", "district.settings")) {
            cards.add(new ModuleKpiCard(
                    ModuleCatalog.COUNTY_HUB, "County Hub", "ISD aggregate console",
                    "Ready", "Small-cell-suppressed consortium snapshots",
                    "Consortium", "purple", "public", "/consortium", "Open County Hub"));
        }

        // Cap quick actions to top 3 so the command bar stays ultra clean
        List<QuickAction> topActions = actions.size() > 3 ? actions.subList(0, 3) : actions;

        // Sync pulse bar for Crossover Mode (always shows synced student count & Host SIS freshness)
        int studentCount = safeCount(db,
                activeSchoolId == null
                        ? "SELECT COUNT(*) FROM dbo.students WHERE status = N'active'"
                        : "SELECT COUNT(DISTINCT e.student_id) FROM dbo.enrollments e JOIN dbo.students s ON s.id = e.student_id WHERE e.school_id = ? AND e.end_date IS NULL AND s.status = N'active'",
                activeSchoolId);
        SyncPulse syncPulse = loadSyncPulse(db, hostSisLabel, studentCount, reach);

        return new ModularHomeView(
                bundleLabel == null || bundleLabel.isBlank() ? "Modular Package" : bundleLabel,
                activeLabels,
                showSearch,
                topActions,
                cards,
                items,
                syncPulse);
    }

    private static boolean canAny(HomeReach reach, String... permissions) {
        if (reach == null) {
            return true;
        }
        for (String p : permissions) {
            if (reach.hasPermission(p)) {
                return true;
            }
        }
        return false;
    }

    private static void addAction(List<QuickAction> actions, String label, String href, String icon, boolean primary) {
        actions.add(new QuickAction(label, href, icon, primary));
    }

    private static SyncPulse loadSyncPulse(JdbcClient db, String hostSisLabel, int studentCount, HomeReach reach) {
        String effectiveHost = (hostSisLabel != null && !hostSisLabel.isBlank()) ? hostSisLabel : "External Host SIS";
        boolean canManageSync = reach != null
                && (reach.hasPermission("mtss.sync_manage")
                        || reach.hasPermission("integrations.hub")
                        || reach.hasPermission("district.settings"));
        try {
            record SyncRow(String status, Instant finishedAt) {}
            SyncRow latest = db.sql("""
                            SELECT TOP (1) status, COALESCE(finished_at, started_at) AS ts
                            FROM dbo.mtss_sync_runs
                            WHERE dry_run = 0
                            ORDER BY id DESC
                            """)
                    .query((rs, n) -> {
                        var ts = rs.getTimestamp("ts");
                        return new SyncRow(rs.getString("status"), ts == null ? null : ts.toInstant());
                    })
                    .optional()
                    .orElse(null);
            if (latest != null) {
                return new SyncPulse(effectiveHost, studentCount, latest.status(), latest.finishedAt(), canManageSync);
            }
        } catch (RuntimeException ex) {
            if (!isMissingTableOrColumn(ex)) {
                log.debug("Could not read dbo.mtss_sync_runs for ModularHomeService: {}", ex.getMessage());
            }
        }
        return new SyncPulse(effectiveHost, studentCount, "ready", null, canManageSync);
    }

    private static int safeCount(JdbcClient db, String sql, Long schoolId) {
        try {
            var spec = db.sql(sql);
            if (schoolId != null) {
                spec = spec.param(schoolId);
            }
            Integer val = spec.query(Integer.class).single();
            return val == null ? 0 : val;
        } catch (RuntimeException ex) {
            if (!isMissingTableOrColumn(ex)) {
                log.debug("ModularHomeService count query failed: {}", ex.getMessage());
            }
            return 0;
        }
    }

    private static boolean isMissingTableOrColumn(Throwable t) {
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            if (cur instanceof SQLException sqlEx && (sqlEx.getErrorCode() == 207 || sqlEx.getErrorCode() == 208)) {
                return true;
            }
        }
        return false;
    }
}
