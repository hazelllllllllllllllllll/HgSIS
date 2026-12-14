package org.hydrogen.domain.standards;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.grading.gradebook.GradebookAccessService;
import org.hydrogen.domain.reportcards.ReportCardAccessService;
import org.hydrogen.domain.reportcards.ReportCardModels.PrintRow;
import org.hydrogen.domain.reportcards.ReportCardModels.PrintView;
import org.hydrogen.domain.reportcards.ReportCardModels.PublishRequest;
import org.hydrogen.domain.reportcards.ReportCardModels.PublishResult;
import org.hydrogen.domain.reportcards.ReportCardModels.SnapshotDoc;
import org.hydrogen.domain.reportcards.ReportCardPublishingService;
import org.hydrogen.domain.standards.StandardsModels.CsvPreview;
import org.hydrogen.domain.standards.StandardsModels.EvidenceRequest;
import org.hydrogen.domain.standards.StandardsModels.EvidenceScoreEntry;
import org.hydrogen.domain.standards.StandardsModels.GridCell;
import org.hydrogen.domain.standards.StandardsModels.ImportSummary;
import org.hydrogen.domain.standards.StandardsModels.MarkEntry;
import org.hydrogen.domain.standards.StandardsModels.SectionGrid;
import org.hydrogen.domain.standards.StandardsModels.TranslationCoverage;
import org.hydrogen.domain.standards.StandardsRollupCalculator.EvidenceScore;
import org.hydrogen.state.mi.standards.MichiganK5StandardsPack;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server proof for the K-5 standards gradebook and K-12 report cards ({@code V020} + {@code V021}):
 * exact BigDecimal evidence rollup, direct entry without evidence, Homeroom vs Specials isolation, evidence never
 * overwriting a manual mark, merged cumulative snapshots, immutable archive with REVISED re-issue, en/es PDFs plus
 * Arabic RTL and Bengali print views, family receipts, sis_query isolation and the module kill-switch.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class StandardsAndReportCardServiceTest {

    private static String dbName;
    private static TenantDescriptor tenant;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;

    private static StandardsAccessService access;
    private static StandardsCatalogService catalog;
    private static StandardsGradebookService gradebook;
    private static ReportCardPublishingService publishing;

    private static long schoolA;
    private static long year;
    private static long t1;
    private static long t2;
    private static long homeSec;
    private static long artSec;
    private static long admin;
    private static long teacherHome;
    private static long teacherArt;
    private static long outsider;
    private static long maya;
    private static long noah;
    private static long amir;
    private static long zoe;
    private static long grade7;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("std_rc");
        tenant = new TenantDescriptor(
                "std-rc", "Standards District", Set.of("std-rc.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(6);
        jdbc = JdbcClient.create(ds);

        access = new StandardsAccessService(new GradebookAccessService());
        catalog = new StandardsCatalogService(access, new MichiganK5StandardsPack());
        gradebook = new StandardsGradebookService(access);
        publishing = new ReportCardPublishingService(new ReportCardAccessService(),
                Clock.fixed(Instant.parse("2026-12-14T12:00:00Z"), ZoneOffset.UTC));

        long district = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'std-rc', N'Standards District')", "districts");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES (" + district
                + ", N'Cedar Elementary', N'04123')", "schools");
        year = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)",
                "school_years");
        t1 = insert("INSERT INTO dbo.grading_periods (school_year_id, school_id, code, name, starts_on, ends_on, status) VALUES ("
                + year + ", " + schoolA + ", N'T1', N'Trimester 1', '2026-08-25', '2026-11-20', N'open')", "grading_periods");
        t2 = insert("INSERT INTO dbo.grading_periods (school_year_id, school_id, code, name, starts_on, ends_on, status) VALUES ("
                + year + ", " + schoolA + ", N'T2', N'Trimester 2', '2026-11-23', '2027-03-12', N'open')", "grading_periods");
        insert("INSERT INTO dbo.grading_periods (school_year_id, school_id, code, name, starts_on, ends_on, status) VALUES ("
                + year + ", " + schoolA + ", N'T3', N'Trimester 3', '2027-03-15', '2027-06-12', N'open')", "grading_periods");

        admin = userWithRole("admin@s.test", "school_admin", schoolA);
        teacherHome = userWithRole("homeroom@s.test", "teacher", schoolA);
        teacherArt = userWithRole("art@s.test", "teacher", schoolA);
        outsider = userWithRole("outsider@s.test", "teacher", schoolA);

        long homeCourse = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + district + ", " + schoolA + ", N'GR2-HOME', N'Grade 2 Homeroom', 0.00)", "courses");
        long artCourse = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + district + ", " + schoolA + ", N'ART-K5', N'Art K-5', 0.00)", "courses");
        long mathCourse = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + district + ", " + schoolA + ", N'MATH7', N'Math 7', 1.00)", "courses");
        homeSec = insert("INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number) VALUES ("
                + year + ", " + schoolA + ", " + homeCourse + ", N'01')", "sections");
        artSec = insert("INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number) VALUES ("
                + year + ", " + schoolA + ", " + artCourse + ", N'01')", "sections");
        long mathSec = insert("INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number) VALUES ("
                + year + ", " + schoolA + ", " + mathCourse + ", N'01')", "sections");
        teach(homeSec, teacherHome);
        teach(artSec, teacherArt);

        maya = studentAt("S-1", "Maya", "Perez", "2");
        noah = studentAt("S-2", "Noah", "Rossi", "2");
        amir = studentAt("S-3", "Amir", "Khan", "2");
        zoe = studentAt("S-4", "Zoe", "Tran", "1");
        grade7 = studentAt("S-5", "Ivy", "Walker", "07");
        schedule(maya, homeSec);
        schedule(noah, homeSec);
        schedule(amir, homeSec);
        schedule(maya, artSec);
        schedule(zoe, artSec);
        schedule(grade7, mathSec);
        guardian(noah, "Spanish");
        guardian(zoe, "Arabic");
        guardian(amir, "Bengali");
        jdbc.sql("INSERT INTO dbo.term_marks (student_id, section_id, grading_period_id, school_year_id, school_id, "
                + "percentage, letter_grade, credits_attempted, credits_earned, status) VALUES (?, ?, ?, ?, ?, 88.500, N'B+', 1.00, 1.00, N'posted')")
                .params(grade7, mathSec, t2, year, schoolA).update();

        // One-click Michigan import, then map the homeroom and the multi-grade Specials course.
        ImportSummary imported = catalog.importPack(ds, admin, year, null);
        assertThat(imported.frameworksCreated()).isEqualTo(7);
        catalog.mapCourse(ds, admin, homeCourse, domainId("MDE-2", "ELA"), null);
        catalog.mapCourse(ds, admin, homeCourse, domainId("MDE-2", "MATH"), null);
        catalog.mapCourse(ds, admin, homeCourse, domainId("MDE-ALL_K5", "HABITS"), null);
        catalog.mapCourse(ds, admin, artCourse, domainId("MDE-ALL_K5", "ART"), null);
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    // ---- 1. Exact BigDecimal rollup ---------------------------------------------------------------------

    @Test
    @Order(1)
    void decayingAverageIsExactSkipsUnscoredAndOtherMethodsAreDeterministic() {
        List<EvidenceScore> scores = List.of(
                score(1, "2026-09-01", "scored", "2"),
                score(2, "2026-09-15", "scored", "3"),
                score(3, "2026-10-01", "scored", "4"),
                score(4, "2026-10-10", "absent", null),
                score(5, "2026-10-12", "exempt", "1"),
                score(6, "2026-10-14", "not_assessed", null));
        var s = StandardsRollupCalculator.suggest(scores, "decaying_average", new BigDecimal("65.00"), StandardsModels.ACADEMIC)
                .orElseThrow();
        assertThat(s.weightedValue()).isEqualByComparingTo("3.5275");
        assertThat(s.code()).isEqualTo("4");
        assertThat(s.countedScores()).isEqualTo(3);

        assertThat(StandardsRollupCalculator.suggest(List.of(), "decaying_average", null, StandardsModels.ACADEMIC)).isEmpty();
        var recent = StandardsRollupCalculator.suggest(
                List.of(score(1, "2026-09-01", "scored", "1"), score(2, "2026-09-02", "scored", "2"),
                        score(3, "2026-09-03", "scored", "3"), score(4, "2026-09-04", "scored", "4")),
                "most_recent_3", null, StandardsModels.ACADEMIC).orElseThrow();
        assertThat(recent.weightedValue()).isEqualByComparingTo("3.0000");
        assertThat(recent.code()).isEqualTo("3");
        var mode = StandardsRollupCalculator.suggest(
                List.of(score(1, "2026-09-01", "scored", "2"), score(2, "2026-09-02", "scored", "3"),
                        score(3, "2026-09-03", "scored", "3"), score(4, "2026-09-04", "scored", "4")),
                "mode", null, StandardsModels.ACADEMIC).orElseThrow();
        assertThat(mode.code()).isEqualTo("3");
        var tie = StandardsRollupCalculator.suggest(
                List.of(score(1, "2026-09-01", "scored", "2"), score(2, "2026-09-02", "scored", "3")),
                "mode", null, StandardsModels.ACADEMIC).orElseThrow();
        assertThat(tie.code()).as("mode ties break toward the most recent").isEqualTo("3");
        var mean = StandardsRollupCalculator.suggest(
                List.of(score(1, "2026-09-01", "scored", "1"), score(2, "2026-09-02", "scored", "2")),
                "mean", null, StandardsModels.ACADEMIC).orElseThrow();
        assertThat(mean.weightedValue()).isEqualByComparingTo("1.5000");
        assertThat(mean.code()).as("HALF_UP tie rounds up").isEqualTo("2");
        assertThat(StandardsRollupCalculator.resolveMark("2", "4")).isEqualTo("2");
        assertThat(StandardsRollupCalculator.resolveMark(" ", "4")).isEqualTo("4");
    }

    // ---- 2. Schema invariants and catalog ----------------------------------------------------------------

    @Test
    @Order(2)
    void schemaSeedsPermissionsAndCatalogImportIsIdempotentWithCoverageAndCsv() {
        assertThat(jdbc.sql("SELECT enabled FROM dbo.district_modules WHERE module_key = N'standards_grading'")
                .query(Boolean.class).single()).isTrue();
        List<String> keys = jdbc.sql("SELECT permission_key FROM dbo.permissions WHERE sort_order BETWEEN 620 AND 680 ORDER BY sort_order")
                .query(String.class).list();
        assertThat(keys).containsExactly("standards.manage", "standards.grade_cover", "report_cards.desk", "report_cards.publish",
                "report_cards.bulk_print", "report_cards.configure", "todos.standards_marks_due");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.role_permissions WHERE permission_key = N'standards.manage'")
                .query(Integer.class).single()).isEqualTo(2);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.roles WHERE built_in = 1").query(Integer.class).single()).isGreaterThanOrEqualTo(12);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM sys.columns WHERE object_id = OBJECT_ID(N'dbo.sections') AND name = N'is_homeroom'")
                .query(Integer.class).single()).isEqualTo(1);

        String newTables = "(N'standards_frameworks', N'standards_domains', N'reporting_standards', N'standards_translations', "
                + "N'course_standard_domains', N'standards_evidence_items', N'standards_evidence_standards', N'standards_evidence_scores', "
                + "N'standards_term_marks', N'standards_domain_comments', N'report_card_templates', N'honor_roll_rules', N'report_card_runs', "
                + "N'report_card_snapshots', N'report_card_print_packets', N'report_card_view_receipts')";
        assertThat(jdbc.sql("SELECT COUNT(*) FROM sys.foreign_keys fk JOIN sys.tables t ON t.object_id = fk.parent_object_id "
                + "WHERE t.name IN " + newTables + " AND fk.delete_referential_action <> 0").query(Integer.class).single())
                .as("no cascading foreign keys").isZero();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM sys.columns c JOIN sys.tables t ON t.object_id = c.object_id "
                + "JOIN sys.types ty ON ty.user_type_id = c.user_type_id WHERE t.name IN " + newTables
                + " AND ty.name IN (N'float', N'real')").query(Integer.class).single()).as("no FLOAT/REAL columns").isZero();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM sys.security_policies").query(Integer.class).single()).isZero();

        ImportSummary again = catalog.importPack(ds, admin, year, null);
        assertThat(again.frameworksCreated()).isZero();
        assertThat(again.frameworksSkipped()).isEqualTo(7);
        assertThat(again.standards()).isZero();

        long frameworkId = jdbc.sql("SELECT id FROM dbo.standards_frameworks WHERE code = N'MDE-2'").query(Long.class).single();
        TranslationCoverage cov = catalog.coverage(ds, admin, frameworkId);
        assertThat(cov.percentByLanguage().get("es")).isEqualTo(100);
        assertThat(cov.percentByLanguage().get("ar")).isBetween(1, 99);

        String csv = catalog.exportCsv(ds, admin, frameworkId, year);
        CsvPreview preview = catalog.previewCsv(csv);
        assertThat(preview.ok()).isTrue();
        assertThat(preview.validRows()).isGreaterThan(10);
        assertThatThrownBy(() -> catalog.importCsv(ds, admin, year, null, "bad,header\n1,2"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> catalog.importPack(ds, teacherHome, year, null)).isInstanceOf(SecurityException.class);

        long ela = domainId("MDE-2", "ELA");
        long standardId = standardId("MDE-2", "ELA", "ELA.RL");
        catalog.saveTranslation(ds, admin, "standard", standardId, "ar", "\u0627\u0644\u0642\u0631\u0627\u0621\u0629");
        assertThat(catalog.listStandards(ds, admin, ela).stream().filter(s -> s.id() == standardId).findFirst().orElseThrow()
                .translations()).containsEntry("ar", "\u0627\u0644\u0642\u0631\u0627\u0621\u0629");
    }

    // ---- 3. Direct entry and Homeroom vs Specials isolation ----------------------------------------------

    @Test
    @Order(3)
    void directEntryNeedsNoEvidenceAndHomeroomSpecialsAreIsolated() {
        long rl = standardId("MDE-2", "ELA", "ELA.RL");
        long oa = standardId("MDE-2", "MATH", "MATH.OA");
        long resp = standardId("MDE-ALL_K5", "HABITS", "HAB.RESP");
        long artCr = standardId("MDE-ALL_K5", "ART", "ART.CR");

        // Zero evidence items: direct entry of 4/3/2/1/NA plus habits C/S/R works and posts.
        assertThat(gradebook.saveMarks(ds, teacherHome, homeSec, t1, List.of(
                new MarkEntry(maya, rl, "3", false),
                new MarkEntry(maya, oa, "2", false),
                new MarkEntry(maya, resp, "C", false),
                new MarkEntry(noah, rl, "4", false),
                new MarkEntry(amir, rl, "NA", false)))).isEqualTo(5);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.standards_evidence_items").query(Integer.class).single()).isZero();
        assertThat(jdbc.sql("SELECT numeric_rank FROM dbo.standards_term_marks WHERE student_id = ? AND reporting_standard_id = ? AND grading_period_id = ?")
                .params(amir, rl, t1).query(BigDecimal.class).optional()).as("NA stores no rank").isEmpty();
        assertThatThrownBy(() -> gradebook.saveMarks(ds, teacherHome, homeSec, t1, List.of(new MarkEntry(maya, resp, "4", false))))
                .as("habits use the C/S/R scale").isInstanceOf(IllegalArgumentException.class);

        // Art teacher: Art only, multi-grade grade filter, and never ELA or the homeroom narrative.
        SectionGrid artGrid = gradebook.loadSection(ds, teacherArt, artSec, t1, null, null);
        assertThat(artGrid.domains()).extracting(StandardsModels.DomainTab::code).containsExactly("ART");
        assertThat(artGrid.gradeFilters()).containsExactly("1", "2");
        assertThat(artGrid.gradeFilter()).isEqualTo("1");
        assertThat(artGrid.students()).extracting(StandardsModels.GridStudent::studentId).containsExactly(zoe);
        assertThat(gradebook.loadSection(ds, teacherArt, artSec, t1, null, "2").students())
                .extracting(StandardsModels.GridStudent::studentId).containsExactly(maya);
        assertThatThrownBy(() -> gradebook.saveMarks(ds, teacherArt, artSec, t1, List.of(new MarkEntry(maya, rl, "4", false))))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> gradebook.loadSection(ds, teacherArt, homeSec, t1, null, null)).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> gradebook.loadSection(ds, teacherHome, artSec, t1, null, null)).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> gradebook.loadSection(ds, outsider, homeSec, t1, null, null)).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> gradebook.saveComment(ds, teacherArt, artSec, t1, maya, null, List.of(), "General note"))
                .as("only the homeroom teacher edits the general comment").isInstanceOf(SecurityException.class);
        gradebook.saveComment(ds, teacherHome, homeSec, t1, maya, null, List.of(), "Maya works hard.");
        gradebook.saveComment(ds, teacherHome, homeSec, t1, maya, domainId("MDE-2", "ELA"), List.of(), "Strong reader.");

        assertThat(gradebook.saveMarks(ds, teacherArt, artSec, t1, List.of(new MarkEntry(maya, artCr, "2", false)))).isEqualTo(1);
        assertThat(gradebook.saveMarks(ds, admin, artSec, t1, List.of(new MarkEntry(zoe, artCr, "3", false))))
                .as("standards.grade_cover covers any section").isEqualTo(1);

        assertThat(gradebook.postMarks(ds, teacherHome, homeSec, t1).posted()).isEqualTo(5);
        assertThat(gradebook.postMarks(ds, teacherArt, artSec, t1).posted()).isEqualTo(2);
    }

    // ---- 4. Evidence never overwrites a manual mark ------------------------------------------------------

    @Test
    @Order(4)
    void evidenceSuggestsButNeverOverwritesManualOverrides() {
        long rl = standardId("MDE-2", "ELA", "ELA.RL");
        long ela = domainId("MDE-2", "ELA");
        for (int i = 0; i < 3; i++) {
            String[] mayaCodes = {"2", "3", "4"};
            gradebook.addEvidence(ds, teacherHome, new EvidenceRequest(homeSec, t2, "Check " + (i + 1),
                    LocalDate.of(2026, 12, 1).plusDays(i * 7L), null, false, List.of(rl),
                    List.of(new EvidenceScoreEntry(maya, rl, mayaCodes[i]), new EvidenceScoreEntry(noah, rl, "3"))));
        }
        SectionGrid grid = gradebook.loadSection(ds, teacherHome, homeSec, t2, ela, null);
        GridCell mayaCell = grid.cell(maya, rl);
        assertThat(mayaCell.suggested()).as("decaying average of 2,3,4").isEqualTo("4");
        assertThat(mayaCell.evidenceCount()).isEqualTo(3);
        assertThat(mayaCell.code()).isBlank();
        assertThat(grid.evidence()).hasSize(3);

        // Maya gets a manual 3 (an override of the suggested 4); Noah is empty and gets filled from his suggested 3.
        gradebook.saveMarks(ds, teacherHome, homeSec, t2, List.of(new MarkEntry(maya, rl, "3", false)));
        assertThat(gradebook.fillEmptyFromSuggested(ds, teacherHome, homeSec, t2, ela, null)).isEqualTo(1);
        assertThat(markCode(maya, rl, t2)).isEqualTo("3");
        assertThat(jdbc.sql("SELECT is_override FROM dbo.standards_term_marks WHERE student_id = ? AND reporting_standard_id = ? AND grading_period_id = ?")
                .params(maya, rl, t2).query(Boolean.class).single()).isTrue();
        assertThat(jdbc.sql("SELECT suggested_code FROM dbo.standards_term_marks WHERE student_id = ? AND reporting_standard_id = ? AND grading_period_id = ?")
                .params(maya, rl, t2).query(String.class).single()).isEqualTo("4");
        assertThat(markCode(noah, rl, t2)).isEqualTo("3");
        assertThat(jdbc.sql("SELECT is_override FROM dbo.standards_term_marks WHERE student_id = ? AND reporting_standard_id = ? AND grading_period_id = ?")
                .params(noah, rl, t2).query(Boolean.class).single()).isFalse();
        assertThat(gradebook.fillEmptyFromSuggested(ds, teacherHome, homeSec, t2, ela, null)).isZero();
        assertThat(markCode(maya, rl, t2)).as("manual mark survives a second fill").isEqualTo("3");
    }

    // ---- 5. Publish, merge, cumulative history, languages, immutability, amendment ----------------------

    @Test
    @Order(5)
    void publishMergesHomeroomAndSpecialsKeepsCumulativeHistoryAndAmendsImmutably() throws Exception {
        long rl = standardId("MDE-2", "ELA", "ELA.RL");
        long oa = standardId("MDE-2", "MATH", "MATH.OA");
        long artCr = standardId("MDE-ALL_K5", "ART", "ART.CR");
        // T2: Maya ELA is the manual 3 from the evidence test; add an accommodated Math mark and the Specials marks.
        gradebook.saveMarks(ds, teacherHome, homeSec, t2, List.of(
                new MarkEntry(maya, oa, "3", true),
                new MarkEntry(amir, rl, "2", false)));
        gradebook.saveComment(ds, teacherHome, homeSec, t2, maya, null, List.of(), "Maya works hard.");
        gradebook.saveMarks(ds, teacherArt, artSec, t2, List.of(
                new MarkEntry(maya, artCr, "3", false), new MarkEntry(zoe, artCr, "4", false)));
        gradebook.postMarks(ds, teacherHome, homeSec, t2);
        gradebook.postMarks(ds, teacherArt, artSec, t2);

        assertThatThrownBy(() -> publishing.publish(ds, teacherHome, new PublishRequest(schoolA, t2, "report_card", null, null)))
                .isInstanceOf(SecurityException.class);
        PublishResult result = publishing.publish(ds, admin, new PublishRequest(schoolA, t2, "report_card", "Trimester 2", null));
        assertThat(result.published()).as("4 K-5 cards + 1 grade 7 card").isEqualTo(5);
        assertThat(result.runId()).isPositive();

        SnapshotDoc mayaDoc = publishing.loadSnapshot(ds, admin, snapshotId(maya, 1));
        PrintView en = publishing.printView(mayaDoc, "en");
        assertThat(mayaDoc.row().cardKind()).isEqualTo("k5_standards");
        assertThat(mayaDoc.row().languageCode()).isEqualTo("en");
        assertThat(en.columns()).containsExactly("T1", "T2", "T3");
        assertThat(en.rows().stream().filter(r -> r.kind().equals("domain")).map(PrintRow::label))
                .as("homeroom domains and Specials merged on one card")
                .contains("English Language Arts", "Mathematics", "Art", "Learner & Work Habits");
        PrintRow art = en.rows().stream().filter(r -> r.kind().equals("domain") && r.label().equals("Art")).findFirst().orElseThrow();
        assertThat(art.teacher()).isEqualTo("art@s.test");
        PrintRow elaRow = standardRow(en, "Reading literature");
        assertThat(elaRow.marks()).as("cumulative T1 | T2 | T3").containsExactly("3", "3", "-");
        assertThat(standardRow(en, "Operations and algebraic thinking").marks()).containsExactly("2", "3*", "-");
        assertThat(en.accommodatedNote()).contains("accommodations");
        assertThat(en.legend()).contains("4 = Exceeds Standard");
        assertThat(en.generalComment()).isEqualTo("Maya works hard.");
        assertThat(mayaDoc.pdfBytes()).startsWith("%PDF".getBytes(StandardCharsets.US_ASCII));
        assertThat(mayaDoc.row().renderFormat()).isEqualTo("pdf");

        // Languages: es native PDF, ar RTL print view with English fallback PDF, bn print view.
        SnapshotDoc noahDoc = publishing.loadSnapshot(ds, admin, snapshotId(noah, 1));
        assertThat(noahDoc.row().languageCode()).isEqualTo("es");
        assertThat(noahDoc.row().renderFormat()).isEqualTo("pdf");
        assertThat(publishing.printView(noahDoc, "es").t("title")).isEqualTo("Bolet\u00edn de calificaciones");
        assertThat(publishing.pdfBytes(noahDoc, "es")).startsWith("%PDF".getBytes(StandardCharsets.US_ASCII));
        assertThat(sha256(noahDoc.pdfBytes())).isEqualTo(jdbc.sql("SELECT pdf_sha256 FROM dbo.report_card_snapshots WHERE id = ?")
                .param(noahDoc.row().id()).query(String.class).single());
        SnapshotDoc zoeDoc = publishing.loadSnapshot(ds, admin, snapshotId(zoe, 1));
        assertThat(zoeDoc.row().languageCode()).isEqualTo("ar");
        assertThat(zoeDoc.row().renderFormat()).isEqualTo("html_print");
        PrintView ar = publishing.printView(zoeDoc, "ar");
        assertThat(ar.rtl()).isTrue();
        assertThat(ar.t("title")).isEqualTo("\u0628\u0637\u0627\u0642\u0629 \u0627\u0644\u062a\u0642\u0631\u064a\u0631");
        assertThat(ar.rows().stream().filter(r -> r.kind().equals("domain")).map(PrintRow::label))
                .contains("\u0627\u0644\u0641\u0646\u0648\u0646");
        assertThat(publishing.pdfBytes(zoeDoc, "ar")).startsWith("%PDF".getBytes(StandardCharsets.US_ASCII));
        SnapshotDoc amirDoc = publishing.loadSnapshot(ds, admin, snapshotId(amir, 1));
        assertThat(amirDoc.row().languageCode()).isEqualTo("bn");
        assertThat(amirDoc.row().renderFormat()).isEqualTo("html_print");
        assertThat(publishing.printView(amirDoc, "bn").t("title")).isEqualTo("\u09b0\u09bf\u09aa\u09cb\u09b0\u09cd\u099f \u0995\u09be\u09b0\u09cd\u09a1");
        assertThat(publishing.printView(amirDoc, "bn").rtl()).isFalse();

        // 6-12 card from term_marks; never a standards or GPA/rank surface on K-5.
        SnapshotDoc secondary = publishing.loadSnapshot(ds, admin, snapshotId(grade7, 1));
        assertThat(secondary.row().cardKind()).isEqualTo("secondary_traditional");
        assertThat(publishing.printView(secondary, "en").rows().getFirst().marks()).containsExactly("B+", "88.5", "1.00");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.report_card_snapshots WHERE card_kind = N'k5_standards' "
                + "AND (class_rank IS NOT NULL OR term_unweighted_gpa IS NOT NULL OR honor_roll_status IS NOT NULL)")
                .query(Integer.class).single()).isZero();

        // Decoupled portal release: held until released, without re-issuing any snapshot.
        assertThat(jdbc.sql("SELECT portal_release_at FROM dbo.report_card_runs WHERE id = ?").param(result.runId())
                .query((rs, n) -> rs.getTimestamp(1)).optional()).isEmpty();
        publishing.setPortalRelease(ds, admin, result.runId(), null);
        assertThat(jdbc.sql("SELECT portal_release_at FROM dbo.report_card_runs WHERE id = ?").param(result.runId())
                .query((rs, n) -> rs.getTimestamp(1)).optional()).isPresent();

        // Family receipts.
        long guardianId = jdbc.sql("SELECT guardian_id FROM dbo.student_guardians WHERE student_id = ?").param(noah)
                .query(Long.class).single();
        publishing.recordFamilyView(ds, noahDoc.row().id(), guardianId);
        publishing.recordFamilyView(ds, noahDoc.row().id(), guardianId);
        assertThat(jdbc.sql("SELECT view_count FROM dbo.report_card_view_receipts WHERE snapshot_id = ?").param(noahDoc.row().id())
                .query(Integer.class).single()).isEqualTo(2);
        assertThat(publishing.listRuns(ds, admin, schoolA).getFirst().familiesViewed()).isEqualTo(1);

        // Immutability: updates and deletes of a snapshot fail with error 51020.
        String payloadBefore = mayaDoc.payloadJson();
        assertThatThrownBy(() -> jdbc.sql("UPDATE dbo.report_card_snapshots SET snapshot_payload_json = N'{}' WHERE id = ?")
                .param(mayaDoc.row().id()).update()).hasStackTraceContaining("immutable");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM dbo.report_card_snapshots WHERE id = ?").param(mayaDoc.row().id()).update())
                .hasStackTraceContaining("immutable");

        // Amendment: corrected mark -> v2 REVISED, v1 intact and superseded.
        gradebook.saveMarks(ds, teacherHome, homeSec, t2, List.of(new MarkEntry(maya, rl, "4", false)));
        gradebook.postMarks(ds, teacherHome, homeSec, t2);
        assertThatThrownBy(() -> publishing.reissue(ds, teacherHome, mayaDoc.row().id(), "nope")).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> publishing.reissue(ds, admin, mayaDoc.row().id(), " ")).isInstanceOf(IllegalArgumentException.class);
        long v2Id = publishing.reissue(ds, admin, mayaDoc.row().id(), "Corrected ELA reading mark");
        SnapshotDoc v2 = publishing.loadSnapshot(ds, admin, v2Id);
        assertThat(v2.row().versionNumber()).isEqualTo(2);
        assertThat(v2.row().current()).isTrue();
        assertThat(v2.row().runId()).isEqualTo(mayaDoc.row().runId());
        PrintView v2View = publishing.printView(v2, "en");
        assertThat(v2View.revised()).isTrue();
        assertThat(v2View.issuedLine()).startsWith("REVISED");
        assertThat(standardRow(v2View, "Reading literature").marks()).containsExactly("3", "4", "-");
        SnapshotDoc v1After = publishing.loadSnapshot(ds, admin, mayaDoc.row().id());
        assertThat(v1After.row().current()).isFalse();
        assertThat(v1After.payloadJson()).as("v1 payload untouched").isEqualTo(payloadBefore);
        assertThat(standardRow(publishing.printView(v1After, "en"), "Reading literature").marks()).containsExactly("3", "3", "-");
        assertThat(jdbc.sql("SELECT superseded_by_snapshot_id FROM dbo.report_card_snapshots WHERE id = ?").param(mayaDoc.row().id())
                .query(Long.class).single()).isEqualTo(v2Id);
        assertThatThrownBy(() -> publishing.reissue(ds, admin, mayaDoc.row().id(), "again")).isInstanceOf(IllegalStateException.class);
    }

    // ---- 6. sis_query isolation and the module kill-switch -----------------------------------------------

    @Test
    @Order(6)
    void sisQueryIsDeniedBaseTablesReadsOwnershipChainedViewsAndHonorsTheKillSwitch() throws Exception {
        SisQueryRunner runner = new SisQueryRunner();
        for (String table : List.of("standards_term_marks", "standards_frameworks", "report_card_snapshots", "report_card_runs",
                "report_card_print_packets", "report_card_view_receipts", "standards_domain_comments")) {
            assertThatThrownBy(() -> runner.queryAsUser(tenant, admin, "SELECT id FROM dbo." + table, Duration.ofSeconds(5)))
                    .as("sis_query must be denied dbo." + table)
                    .hasMessageContaining("permission was denied");
        }
        assertThat(runner.queryAsUser(tenant, teacherHome, "SELECT mark_id FROM reporting.standards_marks_v", Duration.ofSeconds(5))
                .rows()).isNotEmpty();
        assertThat(runner.queryAsUser(tenant, admin, "SELECT snapshot_id, version_number, is_current FROM reporting.report_card_snapshots_v",
                Duration.ofSeconds(5)).rows()).isNotEmpty();
        assertThatThrownBy(() -> runner.queryAsUser(tenant, admin, "SELECT pdf_bytes FROM reporting.report_card_snapshots_v",
                Duration.ofSeconds(5))).as("views never expose pdf_bytes");
        assertThat(runner.queryAsUser(tenant, outsider, "SELECT mark_id FROM reporting.standards_marks_v", Duration.ofSeconds(5))
                .rows()).as("an unassigned teacher reaches nothing").isEmpty();

        jdbc.sql("UPDATE dbo.district_modules SET enabled = 0 WHERE module_key = N'standards_grading'").update();
        try {
            assertThat(access.moduleEnabled(ds)).isFalse();
            assertThatThrownBy(() -> gradebook.loadSection(ds, teacherHome, homeSec, t2, null, null)).isInstanceOf(SecurityException.class);
            assertThatThrownBy(() -> catalog.listFrameworks(ds, admin, year)).isInstanceOf(SecurityException.class);
            assertThat(runner.queryAsUser(tenant, teacherHome, "SELECT mark_id FROM reporting.standards_marks_v", Duration.ofSeconds(5))
                    .rows()).as("fail-closed with standards_grading = 0").isEmpty();
            assertThat(runner.queryAsUser(tenant, admin, "SELECT snapshot_id FROM reporting.report_card_snapshots_v", Duration.ofSeconds(5))
                    .rows()).as("report cards stay available").isNotEmpty();
            assertThat(publishing.listRuns(ds, admin, schoolA)).isNotEmpty();
        } finally {
            jdbc.sql("UPDATE dbo.district_modules SET enabled = 1 WHERE module_key = N'standards_grading'").update();
        }
    }

    // ---- Helpers -----------------------------------------------------------------------------------------

    private static EvidenceScore score(long id, String date, String status, String rank) {
        return new EvidenceScore(id, LocalDate.parse(date), status, rank == null ? null : new BigDecimal(rank));
    }

    private static PrintRow standardRow(PrintView view, String labelPrefix) {
        return view.rows().stream().filter(r -> r.kind().equals("standard") && r.label().startsWith(labelPrefix))
                .findFirst().orElseThrow();
    }

    private static String markCode(long student, long standard, long period) {
        return jdbc.sql("SELECT proficiency_code FROM dbo.standards_term_marks WHERE student_id = ? AND reporting_standard_id = ? "
                + "AND grading_period_id = ?").params(student, standard, period).query(String.class).single();
    }

    private static long snapshotId(long student, int version) {
        return jdbc.sql("SELECT id FROM dbo.report_card_snapshots WHERE student_id = ? AND version_number = ?")
                .params(student, version).query(Long.class).single();
    }

    private static long domainId(String frameworkCode, String domainCode) {
        return jdbc.sql("SELECT d.id FROM dbo.standards_domains d JOIN dbo.standards_frameworks f ON f.id = d.framework_id "
                + "WHERE f.code = ? AND d.code = ?").params(frameworkCode, domainCode).query(Long.class).single();
    }

    private static long standardId(String frameworkCode, String domainCode, String standardCode) {
        return jdbc.sql("SELECT rs.id FROM dbo.reporting_standards rs JOIN dbo.standards_domains d ON d.id = rs.domain_id "
                + "JOIN dbo.standards_frameworks f ON f.id = d.framework_id WHERE f.code = ? AND d.code = ? AND rs.code = ?")
                .params(frameworkCode, domainCode, standardCode).query(Long.class).single();
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static void teach(long sectionId, long userId) {
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionId, userId).update();
    }

    private static void schedule(long studentId, long sectionId) {
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(studentId, sectionId).update();
    }

    private static void guardian(long studentId, String language) {
        long g = insert("INSERT INTO dbo.guardians (first_name, last_name, preferred_language) VALUES (N'Pat', N'Guardian', N'"
                + language + "')", "guardians");
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, educational_rights, emergency_priority) VALUES (?, ?, 1, 1)")
                .params(studentId, g).update();
    }

    private static long userWithRole(String email, String roleKey, Long schoolId) {
        long uid = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'" + email + "', N'" + email
                + "', N'active')", "users");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) "
                        + "SELECT ?, r.id, ?, 1 FROM dbo.roles r WHERE r.role_key = ?")
                .params(uid, schoolId, roleKey).update();
        return uid;
    }

    private static long studentAt(String sisId, String first, String last, String grade) {
        long id = insert("INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) "
                + "VALUES (" + schoolA + ", N'" + sisId + "', N'99402" + sisId.replace("-", "") + "', N'99402" + sisId.replace("-", "")
                + "', N'" + first + "', N'" + last + "', '2018-05-01', N'" + grade + "', N'active')", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary) "
                        + "VALUES (?, ?, ?, ?, '2026-08-25', N'active', 1)")
                .params(id, schoolA, year, grade).update();
        return id;
    }

    private static long insert(String sql, String table) {
        jdbc.sql(sql).update();
        return jdbc.sql("SELECT MAX(id) FROM dbo." + table).query(Long.class).single();
    }
}
